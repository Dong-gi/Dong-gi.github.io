# Web 프록시 서버 구성

Web 이 쓰는 프록시 — **TLS 로 감싼 HTTP 포워드 프록시**(Squid, Basic 인증) — 를 Oracle Linux 8 서버에 세운다.
nginx·certbot 이 이미 도는 서버에 **별도 포트(기본 10443)** 로 얹고, nginx 와 인증서 갱신은 건드리지 않는다.

예시의 `proxy.example.com`·`myproxyuser` 는 자기 값으로 바꾼다.

```
server/setup-squid.sh   구성 — 여러 번 돌려도 된다
server/verify.sh        자체 점검
server/uninstall.sh     되돌리기
server/lib/·conf/       함수·설정 템플릿
```

## 전제 조건

- certbot 이 인증서를 자동 갱신하고 있고, 프록시로 쓸 이름이 그 인증서에 있다(`sudo certbot certificates` 의 `Domains:`).
  **이 도구는 인증서를 발급하지 않는다** — 기존 것을 재사용하고, 갱신 때 복사하는 훅만 더한다.
- 새 이름을 쓰려면 인증서에 더한다. 기존 이름을 **모두** 다시 적는다(빠진 이름은 인증서에서 사라진다):
  `sudo certbot certonly --cert-name <lineage> --nginx -d <기존 이름들> -d proxy.example.com`
- nginx 가 443·80 을 쓰고 있어도 된다 — 그대로 둔다.

## 1단계 — OCI 인그레스 규칙

셸에서 열 수 없으니 먼저 한다. OCI 콘솔 → Networking → VCN → Subnet → Security List(또는 인스턴스의 NSG) → Ingress Rules 추가:

| Source CIDR | Protocol | Destination Port |
|---|---|---|
| `0.0.0.0/0` | TCP | `10443` |

폰의 IP 는 바뀌므로 소스를 좁히지 않는다 — 접근은 Basic 인증이 막는다.

## 2단계 — 서버 구성

zip 을 서버에 올려(scp 등) 푼다. **zip 에는 실행 권한이 담기지 않으므로 스크립트는 `bash` 로 돌린다.**

```bash
unzip web-proxy-server.zip            # unzip 이 없으면: sudo dnf install -y unzip
cd web-proxy-server/server
sudo bash setup-squid.sh --domain proxy.example.com --user myproxyuser
```

처음 돌리면 24자 난수 비밀번호를 만들어 **끝에 한 번만** 보인다 — 그 자리에서 적어 둔다. 다시 돌릴 때(템플릿을 새로 쓰려고)
계정이 이미 있으면 비밀번호를 그대로 둔다.

**비밀번호는 명령줄 인자로 받지 않는다** — 인자는 프로세스 목록·셸 기록(`~/.bash_history`)·sudo 기록(`/var/log/secure`)에 남는다.
`--password` 를 주면 아무것도 하지 않고 멈춘다. 직접 정하려면 스크립트가 묻게 한다(16바이트 이상 — 영숫자면 16자):

```bash
sudo bash setup-squid.sh --domain proxy.example.com --user myproxyuser --ask-password
```

| 옵션 | 기본값 | |
|---|---|---|
| `--domain` | (필수) | Web 이 붙을 이름 = 인증서에 든 이름 |
| `--user` | (필수) | Basic 인증 계정 |
| `--ask-password` | | 터미널에서 두 번 묻는다(화면에 찍히지 않는다). 16바이트 이상 |
| `--password-file` | | 그 파일의 첫 줄(`-` 이면 표준 입력) — 비대화형으로 돌릴 때. 16바이트 이상 |
| `--new-password` | | 계정이 있어도 24자 난수를 새로 만든다 |
| (셋 다 없음) | | 계정이 있으면 그대로, 없으면 24자 난수 |
| `--port` | `10443` | 80·443 은 거부한다(nginx) |
| `--cert-name` | `--domain` 값 | certbot lineage 이름이 다를 때 |
| `--tls` | `auto` | `native`(Squid 가 TLS) · `stunnel`(폴백) 강제 |

**옛 판(`--password '…'` 인자)으로 구성한 서버**는 그 비밀번호가 `/var/log/secure`·셸 기록에 남아 있다. 새 판으로 한 번
`sudo bash setup-squid.sh --domain … --user … --new-password` 를 돌려 비밀번호를 바꾸고(끝에 한 번 보이는 값을 Web 에 넣는다),
셸 기록의 그 줄을 지운다(`history -d <번호>` 뒤 `history -w`, 또는 `~/.bash_history` 를 고친다). `verify.sh --password` 로 돌린 줄도 같다.

하는 일: 포트·인증서(SAN·만료) 검사 → 패키지(squid·httpd-tools) → TLS 방식(Squid 에 OpenSSL 이 없으면 stunnel) → 갱신 훅
(`/etc/letsencrypt/renewal-hooks/deploy/90-proxy-tls.sh`) → 계정(`htpasswd -i` — 비밀번호를 표준 입력으로) → squid.conf → SELinux·방화벽(firewalld·iptables 에 10443/tcp) → 기동 → nginx 확인.

### 접근 규칙 — squid.conf

두 방식(native·stunnel)의 템플릿이 같은 규칙을 쓴다. 위에서부터:

| 규칙 | 뜻 |
|---|---|
| `deny !Safe_ports` · `deny CONNECT !SSL_ports` | 이상한 포트를 막고, CONNECT 는 443·10443 에만 |
| `deny manager` + `cachemgr_passwd disable all` | Squid 관리 페이지(cache manager)는 **아무에게도** 열지 않는다. stunnel 방식에서는 손님이 모두 127.0.0.1 로 보이므로 `allow localhost manager` 같은 출발지 기준 허용을 두면 모든 손님이 비밀번호 없이 관리 페이지를 본다 |
| `deny !authenticated` | 계정 없는 요청에 407 — 오픈 프록시가 되지 않는다 |
| `deny to_localhost` | 서버의 루프백(127.0.0.0/8·`::1` 등 — Squid 내장 ACL) |
| `deny to_metadata` | 링크 로컬(`169.254.0.0/16`·`fe80::/10`) — 클라우드 메타데이터(`169.254.169.254`)가 여기 있다 |
| `deny to_private` | 사설·공유 대역(`0.0.0.0/8`·`10/8`·`100.64/10`·`172.16/12`·`192.168/16`)과 IPv6 ULA(`fc00::/7`) — 서버 VNIC 의 사설 주소(nginx 의 사설 IP 허용 목록을 비켜 가는 길), 같은 VCN 의 다른 호스트 |
| `deny to_self` | 설치할 때 서버의 인터페이스에 붙어 있던 주소(`hostname -I`) — 위 대역에 들지 않는 공인 IPv6 등. 주소를 알지 못하면 이 줄은 빠진다 |
| `allow all` | 나머지(인증된 손님의 인터넷) |

막지 **않는** 것: 서버의 **공인 IPv4**(OCI 는 VNIC 에 사설 주소만 두고 공인 주소는 바깥에서 1:1 로 바꾼다 — 인터페이스에 없어
`to_self` 에 들지 않는다). 그 주소로 돌아 들어오는 연결은 인터넷의 누구나 하는 것과 같은 길로 닿는다고 보고 막지 않았다 — 막으면 같은
서버에 둔 자기 사이트(블로그 등)를 프록시로 열지 못한다(확인하지 않았다 — 서버의 서비스가 '출발지가 자기 공인 IP' 를 믿으면 위험하다).
사설망이 위 대역 밖(공인 대역을 사설로 쓰는 회사망 등)이어도 막지 못한다. 서버의 주소가 바뀌면 `setup-squid.sh` 를 다시 돌린다.

### 자체 점검 — verify.sh

```bash
sudo bash verify.sh --ask-password
```

서비스·nginx·리스닝 소켓·인증서(복사본과 원본)·TLS 핸드셰이크·프록시 동작(관리 페이지 403·인증 없으면 407·CONNECT·평문 HTTP·
루프백·메타데이터·서버 자신의 인터페이스 주소로 가는 요청 403)·SELinux 를 본다. 비밀번호를 주지 않으면 인증이 필요한 항목은 건너뛴다
(관리 페이지 403 과 인증 없는 407 은 비밀번호 없이도 본다). curl 에도 계정을 인자가 아니라
표준 입력(`-K -`)으로 넘긴다. FAIL 이 있으면 종료 코드 1.

Let's Encrypt 는 만료 알림 메일을 보내지 않으니(2025-06-04 종료) 주기적으로 돌린다. 예(비밀번호 없이 — 인증서·도달성만):

```bash
sudo cp -r . /opt/proxy
echo '0 4 * * 1 root bash /opt/proxy/verify.sh' | sudo tee /etc/cron.d/proxy-verify
```

인증 항목까지 cron 으로 보려면 root 만 읽는 파일에 비밀번호를 두고 `--password-file /etc/squid/verify-password` 를 붙인다
(`sudo install -m 0600 /dev/null /etc/squid/verify-password` 뒤 편집기로 한 줄). 평문 비밀번호가 서버 디스크에 남는다는 뜻이다 — 필요할 때만.

### 되돌리기 — uninstall.sh

```bash
sudo bash uninstall.sh
```

squid·stunnel·설정·계정·TLS 복사본·훅·SELinux·방화벽 포트를 되돌린다. nginx 와 `/etc/letsencrypt` 의 인증서는 건드리지 않는다.
패키지·OCI 인그레스 규칙·로그는 남는다.

## 3단계 — Web 에 넣기

Web › 설정 › 프록시:

| 칸 | 값 |
|---|---|
| 호스트 | `--domain` 값 — IP 가 아니라 인증서의 이름 |
| 포트 | `10443`(또는 `--port`) |
| 사용자·비밀번호 | 서버에서 만든 계정 |

저장하고 브라우저 화면 왼쪽 위 스위치를 켠다. 연결 상태에 서버 쪽 출구 IP·나라가 보이면 된다(‘출구가 한국입니다’ 면 프록시를 거치지 않는 것이다).

## 4단계 — 검증

| 무엇 | 방법 | 기대 |
|---|---|---|
| 출구 | Web 의 연결 상태 | 서버의 공인 IP·리전의 나라 |
| fail-closed | 서버에서 `sudo systemctl stop squid` 뒤 페이지 열기 | ‘프록시에 닿지 못합니다’ — 직접 연결로 새지 않는다. 끝나면 `sudo systemctl start squid` |
| 기존 사이트 | nginx 의 사이트 열기 | 평소와 같다 |

## 트러블슈팅

| 증상 | 조치 |
|---|---|
| `set: pipefail: invalid option name`, `$'\r'`, `bash\r` 오류 | 파일이 CRLF 로 바뀌었다(Windows 에서 열어 저장). server 폴더에서 `sed -i 's/\r$//' *.sh lib/*.sh conf/*.tmpl` |
| `sudo: ./setup-squid.sh: command not found` | 실행 권한이 없다 — `sudo bash setup-squid.sh …` |
| 메시지 없이 종료 코드 141 | SIGPIPE — ERR 트랩이 줄 번호를 찍는다. `bash -x` 로 다시 돌려 본다(비밀번호를 만지는 함수는 추적을 끄지만, 출력을 남과 나누기 전에 훑어본다) |
| ‘인증서가 … 커버하지 않는다’ | 보인 SAN 에 맞게 `--domain` 을 고치거나, 안내된 `certbot certonly` 로 이름을 더한다 |
| ‘포트 … 가 이미 사용 중이다’ | `sudo ss -tlnp \| grep 10443` 로 확인하고 `--port` 를 바꾼다 |
| Web: ‘프록시에 닿지 못합니다’ | OCI 인그레스(1단계) → 서버에서 `sudo bash verify.sh` |
| Web: ‘프록시가 계정을 거절했습니다’ | 비밀번호 확인. 새로 정하려면 서버에서 `sudo htpasswd /etc/squid/passwd <계정>`(비밀번호를 묻는다 — `-b` 로 인자에 넣지 않는다, 16자 이상) 뒤 `sudo squid -k reconfigure` |
| `ERROR: Unknown TLS option NO_SSLv2` | 옛 템플릿으로 만든 squid.conf 다. `https_port` 줄의 `options=` 에서 `NO_SSLv2,` 를 뺀다(최근 OpenSSL 에는 SSLv2 가 없다) |
| 인증서 오류 | 호스트에 IP 나 SAN 에 없는 이름을 넣었다 |
| 갱신 뒤 프록시만 옛 인증서 | 훅은 nginx 의 갱신을 지키려고 실패해도 0 으로 끝난다. `sudo RENEWED_LINEAGE=/etc/letsencrypt/live/<lineage> /etc/letsencrypt/renewal-hooks/deploy/90-proxy-tls.sh` 로 다시 돌리고 로그를 본다 |
| 특정 사이트만 차단·캡차 | 데이터센터 IP 차단 — 사이트의 정책이다 |
| SELinux AVC 거부 | `sudo ausearch -m AVC -ts recent \| audit2why` |

로그:

```bash
sudo journalctl -u squid -n 100 --no-pager
sudo journalctl -u stunnel -n 100 --no-pager      # stunnel 폴백일 때
sudo tail -f /var/log/stunnel/squid-tls.log        # stunnel 폴백일 때
sudo tail -f /var/log/squid/cache.log
sudo grep proxy-tls-hook /var/log/letsencrypt/letsencrypt.log
```

## 알려진 한계

- 프록시 이름의 DNS 조회는 폰의 망(통신사)에서 일어난다 — 통신사가 막지 않는 이름을 쓴다.
- 비표준 포트(10443)는 443 보다 눈에 띈다. 443 을 nginx 와 함께 쓰려면 SNI 분기(`ssl_preread`)가 필요하다 — 이 도구는 하지 않는다.
- HTTP 프록시는 TCP 만 지난다(UDP·QUIC 은 안 된다).
- 확인하지 않은 것: stunnel 폴백에서 SELinux 가 10443 bind 를 막을 수 있다(verify.sh 가 AVC 를 본다 — 걸리면 `--tls native` 나 `audit2allow`).
  셀룰러의 10443 아웃바운드는 통신사·APN 마다 다를 수 있다.

## 법적 고려

지역 차단 우회는 관할 지역의 법률과 사이트 약관에 저촉될 수 있다. 학습·실험용이며, 이 글은 법률 자문이 아니다.

## 출처

- [Squid wiki — Feature: HTTPS](https://wiki.squid-cache.org/Features/HTTPS) — `https_port` 포워드 프록시
- [Let's Encrypt — Expiration Notification Service Has Ended](https://letsencrypt.org/2025/06/26/expiration-notification-service-has-ended)
- [Oracle Linux 8: Configuring the Firewall](https://docs.oracle.com/en/operating-systems/oracle-linux/8/firewall/OL8-FIREWALL.pdf)
- [Opening up port 80 and 443 for Oracle Cloud servers](https://dev.to/armiedema/opening-up-port-80-and-443-for-oracle-cloud-servers-j35) — OCI 는 Security List/NSG 와 OS 방화벽이 따로 있다
- [nginx — ngx_stream_ssl_preread_module](https://nginx.org/en/docs/stream/ngx_stream_ssl_preread_module.html) — SNI 분기
