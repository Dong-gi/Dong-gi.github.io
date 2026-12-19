#!/usr/bin/env bash
#
# setup-squid.sh — Oracle Linux 8 에 "TLS로 감싼 HTTP 포워드 프록시"를 구성한다.
#
#   [Web 앱] --TLS--> :10443 (Squid https_port | stunnel) --> Squid --> Internet
#
# 전제
#   * nginx 가 이미 443/80 을 점유하고 있다 → 프록시는 **별도 포트**를 쓴다.
#   * certbot 이 이미 인증서를 자동 갱신하고 있다 → **발급하지 않고 재사용**한다.
#     (포워드 프록시는 URL 경로가 없어 nginx location 으로 분기할 수 없다.
#      CONNECT 는 authority-form 이라 경로 자체가 존재하지 않는다.)
#
# 하는 일
#   * 기존 Let's Encrypt lineage 를 찾아 도메인 커버리지·유효기간 검증
#   * Squid 설치 + Basic 인증
#   * Squid 빌드에 OpenSSL 이 없으면 stunnel 로 자동 폴백
#   * 갱신 시 인증서를 프록시용 디렉터리로 복사하는 deploy 훅 추가 (기존 훅에 영향 없음)
#   * SELinux / firewalld / iptables 처리
#   * 멱등(idempotent): 여러 번 실행해도 안전
#
# 사용법
#   sudo bash setup-squid.sh --domain proxy.example.com --user myproxyuser \
#                            [--ask-password | --password-file <파일|-> | --new-password] \
#                            [--port 10443] [--cert-name <lineage>] [--tls auto|native|stunnel]
#
# 비밀번호 — 명령줄 인자로는 받지 않는다(프로세스 목록·셸 기록·sudo 기록에 남는다).
#   (주지 않음)       계정이 이미 있으면 그 비밀번호를 그대로 두고, 없으면 24자 난수를
#                     만들어 끝에 한 번만 보인다
#   --ask-password    터미널에서 두 번 묻는다(화면에 찍히지 않는다)
#   --password-file   그 파일의 첫 줄('-' 이면 표준 입력의 첫 줄) — 비대화형으로 돌릴 때
#   --new-password    있는 계정이라도 24자 난수를 새로 만든다
#   직접 정하는 비밀번호는 16바이트 이상이어야 한다(영숫자면 16자).
#
# 주의: OCI 콘솔의 VCN Security List / NSG 인그레스 규칙은 셸에서 열 수 없다.
#       README.md 의 1단계를 먼저 수행할 것.
#
# -E: ERR 트랩을 함수 안까지 전파시킨다 (아래 report_unexpected 용)
set -Eeuo pipefail

#=============================================================================
# 상수
#=============================================================================
readonly SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
readonly CONF_DIR="${SCRIPT_DIR}/conf"

# 인증서 검사 공통 함수: cert_san_list / cert_covers_domain / cert_not_after
# shellcheck source=lib/cert.sh
source "${SCRIPT_DIR}/lib/cert.sh"

readonly SQUID_CONF="/etc/squid/squid.conf"
readonly SQUID_CONF_BACKUP="/etc/squid/squid.conf.orig"
readonly SQUID_PASSWD="/etc/squid/passwd"
readonly TLS_DIR="/etc/squid/tls"
readonly STUNNEL_CONF="/etc/stunnel/squid-tls.conf"
readonly DEPLOY_HOOK="/etc/letsencrypt/renewal-hooks/deploy/90-proxy-tls.sh"
readonly STATE_FILE="/etc/squid/.setup-state"
readonly LETSENCRYPT_LIVE="/etc/letsencrypt/live"

# stunnel 폴백 시 Squid 가 로컬에서만 듣는 평문 포트
readonly SQUID_PLAIN_PORT=3128

# nginx 가 쓰는 포트. 여기에 프록시를 올리려 하면 막는다.
readonly RESERVED_PORTS=(80 443)

readonly C_INFO=$'\033[1;34m'
readonly C_OK=$'\033[1;32m'
readonly C_WARN=$'\033[1;33m'
readonly C_ERR=$'\033[1;31m'
readonly C_OFF=$'\033[0m'

#=============================================================================
# 로깅 / 오류 보고
#=============================================================================
log()  { printf '%s[ .. ]%s %s\n' "$C_INFO" "$C_OFF" "$*"; }
ok()   { printf '%s[ OK ]%s %s\n' "$C_OK"   "$C_OFF" "$*"; }
warn() { printf '%s[WARN]%s %s\n' "$C_WARN" "$C_OFF" "$*" >&2; }

# die() 로 끝났는지 구분하기 위한 플래그. 아래 ERR 트랩이 참조한다.
DIE_CALLED=0
die()  { DIE_CALLED=1; printf '%s[FAIL]%s %s\n' "$C_ERR" "$C_OFF" "$*" >&2; exit 1; }

# set -e 로 조용히 죽는 사고를 막는다.
#
# 특히 `set -o pipefail` 과 SIGPIPE 조합이 위험하다. 파이프 오른쪽이 먼저
# 끝나면(`head -c`, `grep -q`, `awk '{exit}'` 등) 왼쪽이 SIGPIPE 로 죽고
# 종료 코드 141 이 되며, pipefail 이 그것을 파이프라인 상태로 올려 set -e 가
# 스크립트를 죽인다. 메시지가 전혀 없어 원인 파악이 어렵다.
# 이 스크립트는 그런 파이프라인을 쓰지 않도록 정리했지만, 재발 시 조용히
# 죽지 않도록 트랩을 남겨둔다.
REPORTED=0
report_unexpected() {
    local code="$1" line="$2"
    (( DIE_CALLED )) && return 0
    # errtrace 때문에 서브셸과 대입문에서 두 번 발화할 수 있다. 한 번만 보고한다.
    (( REPORTED )) && return 0
    REPORTED=1

    printf '%s[FAIL]%s 예기치 않은 실패: %s 라인 %s, 종료 코드 %s\n' \
        "$C_ERR" "$C_OFF" "$(basename "${BASH_SOURCE[0]}")" "$line" "$code" >&2

    if [[ "$code" == "141" ]]; then
        printf '        141 = SIGPIPE. 파이프 오른쪽이 먼저 끝나 왼쪽이 죽은 경우다.\n' >&2
    fi
    printf '        재현: bash -x %s %s\n' "$0" "$ORIGINAL_ARGS" >&2
    printf '        (비밀번호를 만지는 함수는 추적을 끄지만, -x 출력을 남과 나누기 전에 훑어볼 것)\n' >&2
}

ORIGINAL_ARGS="$*"
trap 'report_unexpected "$?" "$LINENO"' ERR

#=============================================================================
# 인자 파싱
#=============================================================================
DOMAIN=""
CERT_NAME=""
PROXY_USER=""
PROXY_PASSWORD=""
PROXY_PORT="10443"
TLS_MODE="auto"
GENERATED_PASSWORD=0
KEEP_PASSWORD=0
PASSWORD_SOURCE=""      # "" | ask | file | new
PASSWORD_FILE=""

# 직접 정하는 비밀번호의 최소 길이. 만드는 난수는 24자다.
readonly MIN_PASSWORD_LENGTH=16
# htpasswd 가 받는 가장 긴 비밀번호(MAX_STRING_LEN 256 - 1).
readonly MAX_PASSWORD_LENGTH=255

# 머리 주석의 '사용법' 을 '-E:' 주석 앞까지 보인다. 파이프를 쓰지 않는다(SIGPIPE).
usage() {
    awk 'NR == 1 { next } /^# -E:/ { exit } { sub(/^# ?/, ""); print }' "${BASH_SOURCE[0]}"
    exit "${1:-0}"
}

# 비밀번호를 얻는 길을 하나만 고르게 한다.
set_password_source() {
    [[ -z "$PASSWORD_SOURCE" || "$PASSWORD_SOURCE" == "$1" ]] \
        || die "--ask-password·--password-file·--new-password 는 하나만 쓴다"
    PASSWORD_SOURCE="$1"
}

parse_args() {
    while [[ $# -gt 0 ]]; do
        case "$1" in
            --domain)    DOMAIN="${2:?--domain 값 누락}";           shift 2 ;;
            --cert-name) CERT_NAME="${2:?--cert-name 값 누락}";     shift 2 ;;
            --user)      PROXY_USER="${2:?--user 값 누락}";         shift 2 ;;
            --ask-password)  set_password_source ask;  shift ;;
            --password-file) set_password_source file
                             PASSWORD_FILE="${2:?--password-file 값 누락 (파일 경로 또는 -)}"; shift 2 ;;
            --new-password)  set_password_source new;  shift ;;
            # 값을 받으면 이미 argv·셸 기록에 남은 뒤다. 쓰지 않고 멈춘다(값을 화면에 다시 찍지 않는다).
            --password|--password=*)
                         die "비밀번호를 명령줄 인자로 받지 않는다(프로세스 목록·셸 기록·sudo 기록에 남는다). --ask-password 나 --password-file 을 쓴다. 이미 친 비밀번호는 바꾸는 편이 낫다." ;;
            --port)      PROXY_PORT="${2:?--port 값 누락}";         shift 2 ;;
            --tls)       TLS_MODE="${2:?--tls 값 누락}";            shift 2 ;;
            -h|--help)   usage 0 ;;
            *)           die "알 수 없는 옵션: $1 (--help 참고)" ;;
        esac
    done

    [[ -n "$DOMAIN" ]]     || die "--domain 은 필수다 (Web 앱이 접속할 호스트명 = 인증서의 이름)"
    [[ -n "$PROXY_USER" ]] || die "--user 는 필수다 (프록시 Basic 인증 계정)"
    # htpasswd 파일은 '계정:해시' 한 줄이다 — ':' 와 제어 문자는 줄을 깨뜨린다.
    [[ "$PROXY_USER" != *:* && "$PROXY_USER" != *[[:cntrl:]]* ]] \
        || die "--user 에 ':' 나 제어 문자를 쓸 수 없다"

    # lineage 이름을 따로 주지 않으면 도메인과 같다고 본다 (certbot 기본 동작).
    [[ -n "$CERT_NAME" ]] || CERT_NAME="$DOMAIN"

    [[ "$PROXY_PORT" =~ ^[0-9]+$ ]] && (( PROXY_PORT >= 1 && PROXY_PORT <= 65535 )) \
        || die "--port 는 1-65535 범위의 숫자여야 한다: $PROXY_PORT"

    for reserved in "${RESERVED_PORTS[@]}"; do
        if [[ "$PROXY_PORT" == "$reserved" ]]; then
            die "포트 ${reserved} 는 nginx 가 쓰고 있다. 프록시는 별도 포트를 써야 한다 (기본 10443)."
        fi
    done

    case "$TLS_MODE" in
        auto|native|stunnel) ;;
        *) die "--tls 는 auto|native|stunnel 중 하나여야 한다: $TLS_MODE" ;;
    esac
}

#=============================================================================
# 비밀번호 — argv 를 거치지 않는다
#=============================================================================

# 계정이 이미 비밀번호 파일에 있는가. awk 가 파일을 직접 읽는다(파이프 없음).
# 계정 이름은 ENVIRON 으로 넘긴다 — awk -v 는 역슬래시 이스케이프를 풀어 'a\\b' 를 다른 이름으로 본다.
proxy_user_exists() {
    [[ -f "$SQUID_PASSWD" ]] || return 1
    PROXY_USER_LOOKUP="$PROXY_USER" \
        awk -F: '$1 == ENVIRON["PROXY_USER_LOOKUP"] { found = 1 } END { exit !found }' "$SQUID_PASSWD"
}

# 터미널에서 두 번 묻는다. read 는 셸 내장이라 값이 다른 프로세스의 argv 에 실리지 않는다.
# 비밀번호를 만지는 함수는 첫 줄에서 xtrace 를 끈다(bash -x 로 재현할 때 값이 찍히지 않게).
# `local -` 는 함수가 끝날 때 셸 옵션을 되돌린다(bash 4.4+).
read_password_tty() {
    local -; set +x
    [[ -t 0 ]] || die "--ask-password 는 터미널에서만 쓴다. 비대화형이면 --password-file 을 쓴다."
    local again=""
    IFS= read -rsp "프록시 비밀번호(${MIN_PASSWORD_LENGTH}바이트 이상): " PROXY_PASSWORD \
        || die "비밀번호를 읽지 못했다"
    printf '\n' >&2
    IFS= read -rsp "한 번 더: " again || die "비밀번호를 읽지 못했다"
    printf '\n' >&2
    [[ "$PROXY_PASSWORD" == "$again" ]] || die "두 번 입력한 비밀번호가 다르다"
}

# 파일(또는 '-' 면 표준 입력)의 첫 줄. 끝의 CR(윈도에서 만든 파일)은 뗀다.
#
# @param $1 파일 경로 또는 -
read_password_file() {
    local -; set +x
    local src="$1" line=""
    if [[ "$src" == "-" ]]; then
        IFS= read -r line || [[ -n "$line" ]] || die "표준 입력에서 비밀번호를 읽지 못했다"
    else
        # 일반 파일이 아니어도(/dev/fd/N 등) 읽을 수 있으면 받는다.
        [[ -e "$src" ]] || die "비밀번호 파일이 없다: $src"
        [[ ! -d "$src" ]] || die "비밀번호 파일 자리에 폴더가 있다: $src"
        [[ -r "$src" ]] || die "비밀번호 파일을 읽을 권한이 없다: $src"
        IFS= read -r line < "$src" || [[ -n "$line" ]] || die "비밀번호 파일의 첫 줄이 비었다: $src"
    fi
    PROXY_PASSWORD="${line%$'\r'}"
}

# 길이는 바이트로 잰다(htpasswd 의 상한이 바이트다). LC_ALL=C 아래의 ${#} 는 바이트 수다.
check_password_strength() {
    local -; set +x
    [[ "$PROXY_PASSWORD" != *[[:cntrl:]]* ]] || die "비밀번호에 제어 문자를 넣을 수 없다"
    local n
    n="$(LC_ALL=C; printf '%s' "${#PROXY_PASSWORD}")"
    (( n >= MIN_PASSWORD_LENGTH )) \
        || die "비밀번호는 ${MIN_PASSWORD_LENGTH}바이트 이상이어야 한다 (받은 것 ${n}바이트 — 한글 한 글자는 3바이트). 정하기 어렵다면 --new-password 로 24자 난수를 만든다."
    (( n <= MAX_PASSWORD_LENGTH )) \
        || die "비밀번호는 ${MAX_PASSWORD_LENGTH}바이트까지다 (받은 것 ${n}바이트)"
}

resolve_password() {
    local -; set +x
    case "$PASSWORD_SOURCE" in
        ask)  read_password_tty;                  check_password_strength ;;
        file) read_password_file "$PASSWORD_FILE"; check_password_strength ;;
        new)
            PROXY_PASSWORD="$(generate_password 24)"
            GENERATED_PASSWORD=1
            ;;
        "")
            # 다시 돌릴 때(템플릿만 새로 쓰려고) 폰에 넣어 둔 비밀번호를 몰래 바꾸지 않는다.
            if proxy_user_exists; then
                KEEP_PASSWORD=1
            else
                PROXY_PASSWORD="$(generate_password 24)"
                GENERATED_PASSWORD=1
            fi
            ;;
    esac
}

# 영숫자 난수 비밀번호를 만든다.
#
# `tr -dc ... </dev/urandom | head -c N` 을 쓰지 않는 이유:
#   head 가 N 바이트 후 종료하면 tr 이 SIGPIPE 로 죽어 종료 코드 141 이 되고,
#   pipefail + set -e 조합에서 스크립트 전체가 조용히 죽는다.
#   openssl 은 유한한 출력을 내고 스스로 끝나므로 그 문제가 없다.
#
# @param $1 길이
generate_password() {
    local -; set +x
    local length="$1" pool
    # base64 는 +/= 를 포함하므로 제거한다. 넉넉히 뽑아 잘라 쓴다.
    pool="$(openssl rand -base64 $(( length * 3 )) | tr -dc 'A-Za-z0-9')"
    [[ "${#pool}" -ge "$length" ]] || die "비밀번호 생성 실패 (openssl rand 확인)"
    printf '%s' "${pool:0:length}"
}

#=============================================================================
# 사전 점검
#=============================================================================
require_root() {
    [[ "$(id -u)" -eq 0 ]] || die "root 권한이 필요하다: sudo bash $0 ..."
}

require_oracle_linux8() {
    local id version
    [[ -r /etc/os-release ]] || die "/etc/os-release 를 읽을 수 없다"
    # shellcheck disable=SC1091
    id="$(. /etc/os-release && echo "${ID:-}")"
    version="$(. /etc/os-release && echo "${VERSION_ID:-}")"

    if [[ "$id" != "ol" ]]; then
        warn "Oracle Linux 가 아니다 (ID=$id). RHEL 계열이면 대체로 동작하지만 검증되지 않았다."
    elif [[ "${version%%.*}" != "8" ]]; then
        warn "Oracle Linux 8 이 아니다 (VERSION_ID=$version). 패키지 경로가 다를 수 있다."
    else
        ok "Oracle Linux ${version} 확인"
    fi
}

# 프록시로 쓸 포트가 이미 점유돼 있으면 미리 알려준다.
check_port_available() {
    local holder
    if ! command -v ss >/dev/null 2>&1; then
        warn "ss 명령이 없어 포트 점유 검사를 생략한다."
        return
    fi
    # awk 에 exit 를 두면 ss 가 SIGPIPE 로 죽어 pipefail 이 141 을 올린다.
    # 전부 읽게 하고 첫 줄만 취한다.
    holder="$(ss -tlnpH 2>/dev/null | awk -v p=":${PROXY_PORT}\$" '$4 ~ p {print $6}')"
    holder="${holder%%$'\n'*}"

    if [[ -n "$holder" ]]; then
        # 재실행(멱등) 상황에서 squid 자신이 잡고 있는 것은 정상이다.
        if [[ "$holder" == *squid* || "$holder" == *stunnel* ]]; then
            ok "포트 ${PROXY_PORT} 는 이미 이 구성이 사용 중이다 (재구성으로 진행)"
        else
            die "포트 ${PROXY_PORT} 가 이미 사용 중이다: ${holder}. --port 로 다른 포트를 지정하라."
        fi
    else
        ok "포트 ${PROXY_PORT} 사용 가능"
    fi
}

#=============================================================================
# 기존 인증서 검증 (발급하지 않는다)
#=============================================================================

# systemd 유닛/타이머 존재 여부를 SIGPIPE 없이 확인하는 헬퍼들.
# `systemctl ... | grep -q` 는 grep 조기 종료로 판정이 뒤집힐 수 있다.
has_certbot_timer() {
    local timers
    timers="$(systemctl list-timers --all --no-pager 2>/dev/null || true)"
    [[ "$timers" == *certbot* ]]
}

has_nginx_unit() {
    local units
    units="$(systemctl list-unit-files --no-pager 2>/dev/null || true)"
    [[ "$units" == *nginx.service* ]]
}

verify_existing_certificate() {
    local live_dir="${LETSENCRYPT_LIVE}/${CERT_NAME}"
    log "기존 Let's Encrypt 인증서 확인: ${live_dir}"

    if [[ ! -s "${live_dir}/fullchain.pem" || ! -s "${live_dir}/privkey.pem" ]]; then
        printf '%s[FAIL]%s %s\n' "$C_ERR" "$C_OFF" \
            "lineage 를 찾을 수 없다: ${live_dir}" >&2
        if [[ -d "$LETSENCRYPT_LIVE" ]]; then
            echo "  사용 가능한 lineage:" >&2
            find "$LETSENCRYPT_LIVE" -mindepth 1 -maxdepth 1 -type d -printf '    %f\n' >&2
            echo "  → --cert-name 으로 지정하라." >&2
        fi
        exit 1
    fi

    if ! cert_covers_domain "${live_dir}/fullchain.pem" "$DOMAIN"; then
        printf '%s[FAIL]%s %s\n' "$C_ERR" "$C_OFF" \
            "인증서가 ${DOMAIN} 를 커버하지 않는다." >&2
        echo "  인증서의 SAN:" >&2
        cert_san_list "${live_dir}/fullchain.pem" | sed 's/^/    /' >&2
        cat >&2 <<EOF
  해결 방법 중 하나를 택하라:
    1) 커버되는 이름을 --domain 으로 지정한다 (가장 간단).
    2) 기존 인증서에 이름을 추가한다:
         sudo certbot certonly --cert-name ${CERT_NAME} --nginx \\
              -d <기존 이름들 전부> -d ${DOMAIN}
       (--nginx 는 이미 동작 중인 인증 방식을 그대로 쓰라는 뜻이다.
        기존 이름을 빼면 그 이름이 인증서에서 사라진다.)
EOF
        exit 1
    fi

    if ! openssl x509 -in "${live_dir}/fullchain.pem" -noout -checkend 0 >/dev/null 2>&1; then
        die "인증서가 이미 만료됐다. 'sudo certbot renew' 로 먼저 갱신하라."
    fi

    ok "인증서 확인: ${DOMAIN} 커버, 만료 $(cert_not_after "${live_dir}/fullchain.pem")"

    # 갱신 자동화가 살아 있는지 확인만 한다 (건드리지 않는다).
    if has_certbot_timer; then
        ok "certbot 갱신 타이머 동작 중 (기존 설정 유지)"
    else
        warn "certbot 갱신 타이머를 찾을 수 없다. cron 등 다른 방식이라면 무시해도 된다."
        warn "Let's Encrypt 는 만료 알림 메일을 보내지 않는다(2025-06-04 종료). verify.sh 를 주기적으로 돌릴 것."
    fi
}

#=============================================================================
# 패키지
#=============================================================================
install_packages() {
    log "패키지 설치"
    # certbot 은 설치하지 않는다 — 이미 운영 중인 것을 그대로 쓴다.
    local pkgs=(squid httpd-tools policycoreutils-python-utils)
    dnf install -y "${pkgs[@]}" >/dev/null || die "패키지 설치 실패: ${pkgs[*]}"
    ok "설치 완료: ${pkgs[*]}"
}

# Squid 바이너리가 OpenSSL 지원으로 빌드됐는지 판별한다.
# OL8 의 squid 패키지 빌드 옵션은 마이너 버전에 따라 달라질 수 있으므로 런타임에 확인한다.
#
# `squid -v | grep -q` 형태를 쓰지 않는다 — grep -q 의 조기 종료가 squid 에
# SIGPIPE 를 유발해 pipefail 이 141 을 올리고 판정이 뒤집힐 수 있다.
squid_has_openssl() {
    local banner
    banner="$(squid -v 2>/dev/null || true)"
    [[ "$banner" == *"--with-openssl"* ]]
}

resolve_tls_mode() {
    case "$TLS_MODE" in
        native)
            squid_has_openssl \
                || die "squid 가 --with-openssl 없이 빌드되어 native TLS 를 쓸 수 없다. --tls stunnel 을 사용하라."
            ;;
        stunnel)
            ;;
        auto)
            if squid_has_openssl; then
                TLS_MODE="native"
            else
                TLS_MODE="stunnel"
                warn "squid 에 OpenSSL 지원이 없어 stunnel 폴백을 선택했다."
            fi
            ;;
    esac

    if [[ "$TLS_MODE" == "stunnel" ]]; then
        dnf install -y stunnel >/dev/null || die "stunnel 설치 실패"
    fi
    ok "TLS 종단 방식: ${TLS_MODE}"
}

#=============================================================================
# 인증서 배포 훅
#=============================================================================
# /etc/letsencrypt 를 서비스가 직접 읽게 하지 않는 이유
#   1) archive/ 퍼미션이 root 전용이라 squid/stunnel 이 읽을 수 없다
#   2) SELinux 라벨(cert_t)이 squid_conf_t 와 달라 접근이 거부된다
# 갱신 훅으로 전용 디렉터리에 복사하고 라벨을 맞춘다.
#
# 파일명을 90- 으로 두어 기존 훅(nginx reload 등)보다 나중에 실행되게 한다.
install_cert_deploy_hook() {
    log "인증서 배포 훅 설치: ${DEPLOY_HOOK}"

    install -d -m 0750 "$TLS_DIR"
    install -d -m 0755 "$(dirname "$DEPLOY_HOOK")"

    sed -e "s|@CERT_NAME@|${CERT_NAME}|g" \
        -e "s|@TLS_DIR@|${TLS_DIR}|g" \
        -e "s|@TLS_MODE@|${TLS_MODE}|g" \
        "${CONF_DIR}/certbot-deploy-hook.sh.tmpl" > "$DEPLOY_HOOK"
    chmod 0755 "$DEPLOY_HOOK"

    # 초기 1회는 직접 실행한다 (다음 갱신까지 기다릴 수 없으므로).
    RENEWED_LINEAGE="${LETSENCRYPT_LIVE}/${CERT_NAME}" "$DEPLOY_HOOK" \
        || die "인증서 배포 훅 실행 실패"

    [[ -s "${TLS_DIR}/fullchain.pem" ]] \
        || die "인증서 복사가 되지 않았다: ${TLS_DIR}/fullchain.pem"

    ok "인증서 배포 완료 (기존 갱신 자동화에 편승)"
}

#=============================================================================
# 인증 계정
#=============================================================================
# 비밀번호는 htpasswd -i(표준 입력)로 넘긴다 — -b 는 비밀번호를 argv 에 싣는다.
# printf 는 셸 내장이라 그 자체로는 프로세스 목록에 나타나지 않는다. 끝의 줄바꿈은 붙이지 않는다.
create_proxy_user() {
    local -; set +x
    if (( KEEP_PASSWORD )); then
        ok "계정 ${PROXY_USER} 은 이미 있다 — 비밀번호를 그대로 둔다 (바꾸려면 --ask-password·--password-file·--new-password)"
    else
        log "프록시 계정 등록: ${PROXY_USER}"
        local create=() err
        [[ -f "$SQUID_PASSWD" ]] || create=(-c)
        # htpasswd 의 오류 글(표준 오류)만 받아 둔다. 비밀번호는 그 글에 실리지 않는다.
        if ! err="$(printf '%s' "$PROXY_PASSWORD" \
                | htpasswd ${create[@]+"${create[@]}"} -i "$SQUID_PASSWD" "$PROXY_USER" 2>&1 >/dev/null)"; then
            die "htpasswd 로 계정을 등록하지 못했다(${SQUID_PASSWD}): ${err:-까닭을 알리지 않았다}"
        fi
        ok "계정 등록 완료"
    fi
    chown root:squid "$SQUID_PASSWD"
    chmod 0640 "$SQUID_PASSWD"
}

#=============================================================================
# Squid 설정
#=============================================================================
# 이 서버의 인터페이스 주소(hostname -I — 루프백·링크 로컬은 빠진다)를 빈칸으로 이어 낸다.
# IP 꼴이 아닌 것(영역 표시 % 등)은 버린다 — sed 의 바꿀 글과 squid.conf 에 그대로 들어간다.
local_addresses() {
    local raw a out=""
    local -a words=()
    raw="$(hostname -I 2>/dev/null || true)"
    read -ra words <<< "$raw" || true
    for a in "${words[@]}"; do
        # IPv4(점) 이나 IPv6(콜론) 꼴만 — 글롭이나 16진 낱말이 주소로 들어가지 않게.
        [[ "$a" =~ ^[0-9A-Fa-f:.]+$ && "$a" =~ [.:] ]] || continue
        [[ " $out " == *" $a "* ]] && continue
        out+="${out:+ }${a}"
    done
    printf '%s' "$out"
}

write_squid_conf() {
    log "squid.conf 생성 (${TLS_MODE} 모드)"

    [[ -f "$SQUID_CONF_BACKUP" ]] || cp -a "$SQUID_CONF" "$SQUID_CONF_BACKUP" 2>/dev/null || true

    local tmpl listen_port
    if [[ "$TLS_MODE" == "native" ]]; then
        tmpl="${CONF_DIR}/squid-native-tls.conf.tmpl"
        listen_port="$PROXY_PORT"
    else
        tmpl="${CONF_DIR}/squid-plain.conf.tmpl"
        listen_port="$SQUID_PLAIN_PORT"
    fi

    # basic_ncsa_auth 경로는 아키텍처에 따라 lib64/lib 로 갈린다.
    # `find | head -n1` 은 head 조기 종료 → find SIGPIPE → 141 위험이 있어 쓰지 않는다.
    local ncsa_auth=""
    local candidate
    for candidate in /usr/lib64/squid/basic_ncsa_auth /usr/lib/squid/basic_ncsa_auth; do
        if [[ -x "$candidate" ]]; then
            ncsa_auth="$candidate"
            break
        fi
    done
    [[ -n "$ncsa_auth" ]] || die "basic_ncsa_auth 헬퍼를 찾을 수 없다 (squid 패키지 확인)"

    # 서버 자신의 인터페이스 주소 — 손님이 그 주소로 돌아 들어오지 못하게(acl to_self).
    # 모르면 그 두 줄을 뺀다(빈 dst ACL 을 남기지 않는다).
    local self_addrs self_sed
    self_addrs="$(local_addresses)"
    if [[ -n "$self_addrs" ]]; then
        self_sed=(-e "s|@SELF_ADDRS@|${self_addrs}|g")
        ok "자기 주소로 돌아 들어오기 막음: ${self_addrs}"
    else
        self_sed=(-e '/@SELF_ADDRS@/d' -e '/^http_access deny to_self$/d')
        warn "이 서버의 인터페이스 주소를 알지 못해 to_self 를 빼고 쓴다 (사설·루프백·링크 로컬은 그대로 막는다)"
    fi

    sed -e "s|@PORT@|${listen_port}|g" \
        -e "s|@TLS_DIR@|${TLS_DIR}|g" \
        -e "s|@PASSWD_FILE@|${SQUID_PASSWD}|g" \
        -e "s|@NCSA_AUTH@|${ncsa_auth}|g" \
        -e "s|@VISIBLE_HOSTNAME@|proxy|g" \
        "${self_sed[@]}" \
        "$tmpl" > "$SQUID_CONF"

    squid -k parse >/dev/null 2>&1 || {
        squid -k parse || true
        die "squid.conf 문법 검사 실패 (위 출력 참고)"
    }
    ok "squid.conf 검증 통과"
}

write_stunnel_conf() {
    [[ "$TLS_MODE" == "stunnel" ]] || return 0

    log "stunnel 설정 생성"
    install -d -m 0755 /etc/stunnel /var/log/stunnel
    sed -e "s|@PORT@|${PROXY_PORT}|g" \
        -e "s|@BACKEND_PORT@|${SQUID_PLAIN_PORT}|g" \
        -e "s|@TLS_DIR@|${TLS_DIR}|g" \
        "${CONF_DIR}/stunnel-squid.conf.tmpl" > "$STUNNEL_CONF"
    chmod 0644 "$STUNNEL_CONF"
    ok "stunnel 설정 완료: ${STUNNEL_CONF}"
}

#=============================================================================
# SELinux
#=============================================================================
selinux_enabled() {
    command -v getenforce >/dev/null 2>&1 && [[ "$(getenforce)" != "Disabled" ]]
}

# 포트 라벨을 지정한다.
#
# 미정의 포트는 -a(추가), 이미 다른 타입으로 정의된 포트는 -m(수정)이 필요하다.
# `semanage port -l` 을 파싱해 분기하는 대신 -a 를 먼저 시도하고 실패하면 -m 을
# 쓴다. 출력 형식에 의존하지 않고, grep -q 파이프라인(SIGPIPE 위험)도 없앤다.
selinux_label_port() {
    local port="$1" type="$2"
    semanage port -a -t "$type" -p tcp "$port" 2>/dev/null \
        || semanage port -m -t "$type" -p tcp "$port" 2>/dev/null \
        || warn "SELinux 포트 라벨 지정 실패: ${port}/tcp → ${type}"
}

configure_selinux() {
    if ! selinux_enabled; then
        warn "SELinux 가 비활성이라 관련 설정을 생략한다."
        return
    fi
    log "SELinux 설정"

    # 프록시는 임의의 목적지 포트로 나가야 한다.
    setsebool -P squid_connect_any on || warn "setsebool squid_connect_any 실패"

    # 인증서 디렉터리를 squid 가 읽을 수 있게 라벨링한다.
    semanage fcontext -a -t squid_conf_t "${TLS_DIR}(/.*)?" 2>/dev/null \
        || semanage fcontext -m -t squid_conf_t "${TLS_DIR}(/.*)?" 2>/dev/null || true
    restorecon -R "$TLS_DIR" 2>/dev/null || true

    if [[ "$TLS_MODE" == "native" ]]; then
        # squid 가 이 포트를 bind 할 수 있게 squid_port_t 로 라벨링한다.
        # (기본 squid_port_t 는 3128/3130/3401/4827 뿐이다. 그 밖의 포트는
        #  미정의이거나 http_port_t 등 다른 타입이므로 -a 또는 -m 이 필요하다.)
        # nginx 는 80/443 만 쓰므로 이 변경이 nginx 에 영향을 주지 않는다.
        selinux_label_port "$PROXY_PORT" squid_port_t
    else
        setsebool -P stunnel_can_network_connect on 2>/dev/null || true
        selinux_label_port "$PROXY_PORT" http_port_t
    fi

    ok "SELinux 설정 완료"
}

#=============================================================================
# 방화벽
#=============================================================================
# OCI 이미지는 firewalld 를 쓰는 경우와 iptables 규칙이 직접 박힌 경우가 섞여 있다.
# 둘 다 처리한다. (OCI 콘솔의 Security List/NSG 는 별도로 열어야 한다.)
# 80/443 은 nginx 를 위해 이미 열려 있을 것이므로 건드리지 않는다.
configure_firewall() {
    log "방화벽 설정: ${PROXY_PORT}/tcp"

    if systemctl is-active --quiet firewalld 2>/dev/null; then
        firewall-cmd --permanent --add-port="${PROXY_PORT}/tcp" >/dev/null 2>&1 || true
        firewall-cmd --reload >/dev/null 2>&1 || true
        ok "firewalld: ${PROXY_PORT}/tcp 허용"
    fi

    if command -v iptables >/dev/null 2>&1; then
        if ! iptables -C INPUT -p tcp -m state --state NEW --dport "$PROXY_PORT" -j ACCEPT 2>/dev/null; then
            iptables -I INPUT 1 -p tcp -m state --state NEW --dport "$PROXY_PORT" -j ACCEPT 2>/dev/null || true
        fi
        # OL8 OCI 이미지는 /etc/sysconfig/iptables 에 규칙을 보존한다.
        if [[ -f /etc/sysconfig/iptables ]]; then
            iptables-save > /etc/sysconfig/iptables 2>/dev/null || true
        fi
        ok "iptables: ${PROXY_PORT}/tcp 허용"
    fi

    warn "OCI 콘솔 → VCN → Security List / NSG 에 ${PROXY_PORT}/tcp 인그레스 규칙을 직접 추가해야 한다."
}

#=============================================================================
# 서비스 기동
#=============================================================================
start_services() {
    log "서비스 기동"

    systemctl enable squid >/dev/null 2>&1 || true
    systemctl restart squid || {
        journalctl -u squid -n 30 --no-pager || true
        die "squid 기동 실패 (위 로그 참고)"
    }
    ok "squid 기동"

    if [[ "$TLS_MODE" == "stunnel" ]]; then
        systemctl enable stunnel >/dev/null 2>&1 || true
        systemctl restart stunnel || {
            journalctl -u stunnel -n 30 --no-pager || true
            die "stunnel 기동 실패 (위 로그 참고)"
        }
        ok "stunnel 기동"
    fi
}

# 프록시를 올리는 과정에서 nginx 를 건드리지 않았는지 확인한다.
verify_nginx_intact() {
    has_nginx_unit || return 0
    if systemctl is-active --quiet nginx; then
        ok "nginx 정상 동작 중 (기존 서비스 영향 없음)"
    else
        warn "nginx 가 멈춰 있다. 이 스크립트는 nginx 를 건드리지 않았지만 확인이 필요하다."
    fi
}

# verify.sh·uninstall.sh 가 root 로 source 한다 — 값은 printf %q 로 셸의 글로 가린다.
save_state() {
    (
        umask 077
        {
            echo "# setup-squid.sh 가 생성. uninstall.sh / verify.sh 가 참조한다."
            printf 'DOMAIN=%q\n' "$DOMAIN"
            printf 'CERT_NAME=%q\n' "$CERT_NAME"
            printf 'PROXY_PORT=%q\n' "$PROXY_PORT"
            printf 'PROXY_USER=%q\n' "$PROXY_USER"
            printf 'TLS_MODE=%q\n' "$TLS_MODE"
            printf 'SQUID_PLAIN_PORT=%q\n' "$SQUID_PLAIN_PORT"
            printf 'INSTALLED_AT=%q\n' "$(date -Iseconds)"
        } > "$STATE_FILE"
    )
    chmod 0600 "$STATE_FILE"
}

print_summary() {
    local -; set +x
    cat <<EOF

${C_OK}================ 구성 완료 ================${C_OFF}

  프록시 주소   : ${DOMAIN}:${PROXY_PORT}
  프로토콜      : HTTPS (TLS 로 감싼 HTTP 포워드 프록시)
  TLS 종단      : ${TLS_MODE}
  인증서        : ${LETSENCRYPT_LIVE}/${CERT_NAME} (기존 것 재사용)
  계정          : ${PROXY_USER}
EOF
    if [[ "$GENERATED_PASSWORD" -eq 1 ]]; then
        cat <<EOF
  비밀번호      : ${PROXY_PASSWORD}
                  ${C_WARN}↑ 지금 저장하라. 다시 표시되지 않는다.${C_OFF}
EOF
    elif [[ "$KEEP_PASSWORD" -eq 1 ]]; then
        echo "  비밀번호      : (전과 같다 — 바꾸지 않았다)"
    else
        echo "  비밀번호      : (입력한 값)"
    fi
    cat <<EOF

  Web 앱의 설정 › 프록시에 위 값을 넣는다(앱은 이 포트에 TLS 로 붙는다).

  자체 점검:  sudo bash ${SCRIPT_DIR}/verify.sh --ask-password
  제거:       sudo bash ${SCRIPT_DIR}/uninstall.sh

EOF
}

#=============================================================================
main() {
    parse_args "$@"
    require_root
    # 오래 걸리는 설치 전에 묻는다.
    resolve_password
    require_oracle_linux8
    check_port_available
    verify_existing_certificate
    install_packages
    resolve_tls_mode
    install_cert_deploy_hook
    create_proxy_user
    write_squid_conf
    write_stunnel_conf
    configure_selinux
    configure_firewall
    start_services
    verify_nginx_intact
    save_state
    print_summary
}

main "$@"
