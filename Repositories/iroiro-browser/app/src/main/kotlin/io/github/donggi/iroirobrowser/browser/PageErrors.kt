package io.github.donggi.iroirobrowser.browser

import io.github.donggi.iroirobrowser.net.LocalRelay
import io.github.donggi.iroirobrowser.proxy.NetworkPath.Phase

/**
 * 주 문서가 열리지 않은 까닭을 고른다. 재료는 넷이다:
 *
 * - WebView 의 연결 오류 — `net::ERR_…` 이름(설명 글)을 먼저 보고, 모르는 이름이면 `WebViewClient.ERROR_*` 코드로 어림한다(크로미움이 코드를
 *   어떻게 묶는지는 판마다 바뀔 수 있어 이름이 더 믿을 만하다).
 * - 중계가 만든 응답의 표(`X-Iroiro-Relay` — `not-configured`·`upstream-auth`·…) — http 쪽에서만 보인다. https 는 터널이 실패해
 *   WebView 가 `ERR_TUNNEL_CONNECTION_FAILED` 만 알린다.
 * - 프록시 서버(Squid)의 오류 쪽에 달린 `X-Squid-Error`.
 * - **그때의 길의 상태**(`NetworkPath.Phase`) — 프록시가 닿지 않거나 계정이 거절됐으면 연결 오류의 까닭은 그것이다. 원격이 그 목적지만
 *   거절했으면 중계는 '닿음' 으로 알리므로(길은 멀쩡하다) 터널 실패를 '프록시가 이 사이트로 잇지 않았다' 로 읽는다.
 *
 * 화면에 묶이지 않은 판정이라 기기 없이 시험한다. 글은 화면([ErrorCover])이 고른다.
 */
object PageErrors {

    enum class Reason {
        /** 프록시를 켰지만 프록시 주소를 넣지 않았다 — 중계가 막는다. */
        NOT_CONFIGURED,

        /** 이 기기 안의 주소(127.x·localhost) — 프록시를 켠 동안 이 브라우저는 열지 않는다(중계가 막는다). */
        LOCAL_ADDRESS,

        /** 로컬 망 권한이 없다(Android 17 부터) — 사설망의 주소로 바로 가는 연결을 시스템이 말없이 막는다. */
        LOCAL_NETWORK,
        PROXY_UNREACHABLE,
        PROXY_AUTH,

        /** 프록시 서버에는 닿았는데 이 목적지로 잇지 않았다(서버가 막았거나 사이트에 닿지 못했다). */
        PROXY_REFUSED,

        /** WebView 가 앱 안의 중계에 닿지 못했거나 중계와 계정이 맞지 않았다(길을 다시 세우는 순간 등). */
        RELAY,

        /** 중계에는 닿았는데 중계가 이 요청을 처리하지 못했다(뜻밖의 예외·자리 없음·받지 않는 요청 — `LocalRelay.OWN_FAILURES`). 프록시의 탓이 아니다. */
        RELAY_ERROR,
        NAME_NOT_RESOLVED,
        OFFLINE,
        TIMEOUT,
        CONNECTION,

        /** 인증서를 믿을 수 없다(넘기지 않는다). */
        CERTIFICATE,
        TLS,
        REDIRECTS,

        /** 사이트가 내용 없는 오류 응답을 주었다. */
        SITE_ERROR,
        UNKNOWN,
        RENDERER_CRASHED,
        RENDERER_KILLED,
    }

    /** 오류가 온 길. */
    sealed interface Source {
        /** WebView 의 연결 오류 — [code] 는 `WebViewClient.ERROR_*`, [name] 은 설명 글(`net::ERR_…`). */
        data class Network(val code: Int, val name: String) : Source

        /** 중계가 만든 응답 — [marker] 는 `X-Iroiro-Relay` 머리의 값. */
        data class Relay(val marker: String, val status: Int) : Source

        /** 프록시 서버의 오류 쪽 — [squidError] 는 `X-Squid-Error` 머리의 값(`ERR_ACCESS_DENIED 0`). */
        data class Proxy(val squidError: String, val status: Int) : Source

        data object Certificate : Source

        /** 렌더러가 사라졌다 — [crashed] 면 쪽이 멈추게 했고, 아니면 시스템이 메모리를 찾으려 닫았다. */
        data class Renderer(val crashed: Boolean) : Source
    }

    /** 까닭과, 까닭이 '포트' 를 말할 때 그 포트(https 의 443 이 아닌 것 — 프록시 서버가 흔히 막는다). */
    data class Verdict(val reason: Reason, val port: Int? = null)

    /**
     * 까닭을 고른다. [proxyOn] 은 프록시를 켰는가, [phase] 는 오류가 났을 때의 길의 상태(오류 직후에 온 길의 소식은 부르는 쪽이 옮겨 담는다 —
     * 중계의 소식은 같은 실패의 WebView 오류보다 조금 늦게 올 수 있다. [isPathFailure]). [localBlocked] 는 그 주소가 로컬 망으로 바로 가는데
     * 로컬 망 권한이 없었는가(Android 17 부터 — 부르는 쪽이 권한과 길을 보고 정한다).
     */
    fun verdict(source: Source, url: String, proxyOn: Boolean, phase: Phase, localBlocked: Boolean = false): Verdict {
        val path = if (proxyOn) failingPhase(phase) else null
        val reason = when (source) {
            is Source.Renderer -> return Verdict(if (source.crashed) Reason.RENDERER_CRASHED else Reason.RENDERER_KILLED)
            Source.Certificate -> return Verdict(Reason.CERTIFICATE)
            // 중계가 막은 이 기기 안의 주소 — https 는 터널 실패로만 보이므로(표가 없다) 주소로 안다. 길의 상태보다 먼저다.
            is Source.Network -> if (proxyOn && "ERR_TUNNEL_CONNECTION_FAILED" in source.name && isLocalAddress(url)) {
                return Verdict(Reason.LOCAL_ADDRESS)
            } else {
                val r = networkReason(source)
                // 로컬 망 권한 없이 사설망으로 바로 간 연결 — 시스템이 말없이 막아 시간 초과·연결 실패로만 보인다. 길과 상관이 없다(바로 간다).
                if (localBlocked && r in LOCAL_BLOCKABLE) return Verdict(Reason.LOCAL_NETWORK)
                // 길이 망가졌으면 연결 쪽 오류의 까닭은 길이다(사이트 탓이 아니다).
                if (path != null && r in PATH_SENSITIVE) path else r
            }
            is Source.Relay -> relayReason(source.marker, path)
            is Source.Proxy -> squidReason(source.squidError)
        }
        val port = if (reason == Reason.PROXY_REFUSED) unusualTlsPort(url) else null
        return Verdict(reason, port)
    }

    /**
     * 주 문서의 오류 응답(400 이상)이 **프록시가 만든 것**이면 그 길([Source.Relay]·[Source.Proxy]), 사이트의 것이면 null. 재료는 응답의 머리
     * ([relayMarker] 는 `X-Iroiro-Relay`, [squidError] 는 `X-Squid-Error` — 없으면 null)인데 **사이트도 그 머리를 달 수 있어** 그대로 믿지 않는다
     * (믿으면 쪽 하나가 '프록시 주소를 넣지 않았다 — 스위치로 끄라' 는 이 앱의 덮개를 띄운다):
     *
     * - 프록시가 만든 응답은 **평문 http 주소에만** 온다 — https 는 터널이 실패해 연결 오류로만 보이고, 터널 안의 응답은 모두 사이트의 것이다.
     * - 중계의 표는 **중계가 방금 그 까닭으로 응답을 만들었을 때만**([relayAnswered] — `LocalRelay.answeredRecently`: 이 프로세스 안의 기억이라
     *   쪽이 꾸미지 못한다. 쪽이 할 수 있는 것은 진짜 실패에 때를 맞추는 것뿐이다).
     * - 프록시 서버의 머리는 확인할 길이 없다 — 프록시를 정해 켠 동안([proxyConfigured])의 http 주소에서만 읽는다. 그 까닭([squidReason])은 모두
     *   '이 사이트' 에 관한 것이라, 꾸며도 제 쪽이 열리지 않았다는 말이 될 뿐이다.
     */
    fun proxyAnswer(
        url: String,
        status: Int,
        relayMarker: String?,
        squidError: String?,
        proxyConfigured: Boolean,
        relayAnswered: (String) -> Boolean,
    ): Source? {
        if (!url.startsWith("http://", ignoreCase = true)) return null
        if (relayMarker != null && relayAnswered(relayMarker)) return Source.Relay(relayMarker, status)
        if (squidError != null && proxyConfigured) return Source.Proxy(squidError, status)
        return null
    }

    /** 덮개를 띄우지 않는 오류 — 사용자가 멈췄거나 다른 탐색이 앞선 것(`ERR_ABORTED`), 다른 앱으로 넘긴 스킴. */
    fun isIgnored(source: Source): Boolean =
        source is Source.Network && (IGNORED.any { source.name.contains(it) } || source.code == ERROR_UNSUPPORTED_SCHEME)

    /**
     * 같은 주소의 앞 오류를 새 오류로 바꿀까 — 앞 것이 더 자세하면 두고(중계의 표·인증서 뒤에 WebView 가 덧붙이는 뭉뚱그린 오류가
     * 덮지 않게), 그 밖에는 바꾼다.
     */
    fun replaces(old: Verdict?, sameUrl: Boolean, new: Verdict): Boolean = when {
        old == null || !sameUrl -> true
        // 연결을 맺은 뒤의 오류(인증서·TLS·넘겨주기·사이트의 답)와 중계·프록시의 것은 로컬 망 권한에 막히지 않았다는 뜻이다 — 그 뒤에 덧붙는
        // 뭉뚱그린 오류가 '권한' 으로 읽혀도 덮지 않는다. 오프라인·렌더러 오류는 덮는다(망을 켜고 다시 시도한 것이 권한에 막혔을 수 있다).
        new.reason == Reason.LOCAL_NETWORK && old.reason in NOT_LOCAL_BLOCKED -> false
        else -> new.reason !in GENERIC || old.reason in GENERIC
    }

    /** 길이 망가진 상태인가 — 오류 직후에 이 상태가 오면 그것이 그 오류의 까닭이다. */
    fun isPathFailure(phase: Phase): Boolean = failingPhase(phase) != null

    private fun failingPhase(phase: Phase): Reason? = when (phase) {
        Phase.NOT_CONFIGURED -> Reason.NOT_CONFIGURED
        Phase.UNREACHABLE -> Reason.PROXY_UNREACHABLE
        Phase.AUTH_REJECTED -> Reason.PROXY_AUTH
        else -> null
    }

    /** 중계의 표의 까닭. [path] 는 길이 망가졌을 때의 까닭(멀쩡하면 null) — 모르는 표와 시간 초과는 그것이 먼저다. */
    private fun relayReason(marker: String, path: Reason?): Reason = when {
        marker == "not-configured" -> Reason.NOT_CONFIGURED
        marker == "loopback-blocked" -> Reason.LOCAL_ADDRESS
        marker == "upstream-auth" -> Reason.PROXY_AUTH
        marker == "upstream-unreachable" || marker == "upstream-closed" -> Reason.PROXY_UNREACHABLE
        marker.startsWith("upstream-status-") -> Reason.PROXY_REFUSED
        // 원격 프록시가 시간 안에 답하지 않았다(중계의 `upstream-timeout`) — Squid 의 시간 초과 쪽과 같은 까닭으로. 사이트가 느린 것인지
        // 프록시까지의 길이 멈춘 것인지 중계는 모른다 — 길이 망가졌으면 길의 까닭이다(WebView 의 시간 초과와 같게 — PATH_SENSITIVE).
        marker == "upstream-timeout" -> path ?: Reason.TIMEOUT
        // 중계 자신의 일 — '프록시에 닿지 못했다' 가 아니다.
        marker in LocalRelay.OWN_FAILURES -> Reason.RELAY_ERROR
        // 모르는 표는 길의 상태로, 그것도 모르면 '프록시에 닿지 못함'.
        else -> path ?: Reason.PROXY_UNREACHABLE
    }

    private fun squidReason(header: String): Reason = when (header.trim().substringBefore(' ')) {
        "ERR_DNS_FAIL" -> Reason.NAME_NOT_RESOLVED
        "ERR_READ_TIMEOUT", "ERR_LIFETIME_EXP", "ERR_CONNECT_TIMEOUT" -> Reason.TIMEOUT
        "ERR_CONNECT_FAIL", "ERR_ZERO_SIZE_OBJECT", "ERR_READ_ERROR", "ERR_WRITE_ERROR" -> Reason.CONNECTION
        else -> Reason.PROXY_REFUSED
    }

    private fun networkReason(s: Source.Network): Reason {
        val n = s.name
        return when {
            "ERR_NAME_NOT_RESOLVED" in n || "ERR_NAME_RESOLUTION_FAILED" in n -> Reason.NAME_NOT_RESOLVED
            "ERR_INTERNET_DISCONNECTED" in n -> Reason.OFFLINE
            "ERR_TIMED_OUT" in n || "ERR_CONNECTION_TIMED_OUT" in n -> Reason.TIMEOUT
            "ERR_TUNNEL_CONNECTION_FAILED" in n -> Reason.PROXY_REFUSED
            "ERR_PROXY_" in n || "ERR_UNEXPECTED_PROXY_AUTH" in n -> Reason.RELAY
            "ERR_CERT_" in n -> Reason.CERTIFICATE
            "ERR_SSL_" in n || "ERR_BAD_SSL_CLIENT_AUTH_CERT" in n -> Reason.TLS
            "ERR_TOO_MANY_REDIRECTS" in n -> Reason.REDIRECTS
            "ERR_HTTP_RESPONSE_CODE_FAILURE" in n || "ERR_EMPTY_RESPONSE" in n || "ERR_INVALID_RESPONSE" in n -> Reason.SITE_ERROR
            CONNECTION_NAMES.any { it in n } -> Reason.CONNECTION
            else -> when (s.code) {
                ERROR_HOST_LOOKUP -> Reason.NAME_NOT_RESOLVED
                ERROR_TIMEOUT -> Reason.TIMEOUT
                ERROR_CONNECT, ERROR_IO -> Reason.CONNECTION
                ERROR_FAILED_SSL_HANDSHAKE -> Reason.TLS
                ERROR_REDIRECT_LOOP -> Reason.REDIRECTS
                else -> Reason.UNKNOWN
            }
        }
    }

    /** https 주소의 포트가 443 이 아니면 그 포트 — Squid 의 기본 설정은 CONNECT 를 443(SSL_ports)에만 연다. */
    private fun unusualTlsPort(url: String): Int? {
        if (!url.startsWith("https://", ignoreCase = true)) return null
        val authority = url.substring("https://".length).substringBefore('/').substringBefore('?').substringBefore('#').substringAfterLast('@')
        // IPv6 리터럴(`[::1]:8443`)은 괄호 뒤의 콜론만 본다.
        val port = authority.substringAfter(']', authority).substringAfterLast(':', "").toIntOrNull() ?: return null
        return port.takeIf { it != 443 }
    }

    /** 중계가 막는 이 기기 안의 주소인가 — `LocalRelay.isLoopbackTarget` 과 같은 규칙(localhost·그 아래 이름·127.x.x.x·`[::1]`·0.0.0.0). */
    private fun isLocalAddress(url: String): Boolean {
        val authority = url.substringAfter("://", "").substringBefore('/').substringBefore('?').substringBefore('#').substringAfterLast('@')
        val host = (if (authority.startsWith("[")) authority.substringBefore(']') + "]" else authority.substringBefore(':'))
            .lowercase().trimEnd('.')
        if (host == "localhost" || host.endsWith(".localhost") || host == "[::1]" || host == "0.0.0.0") return true
        val parts = host.split('.')
        return parts.size == 4 && parts[0] == "127" && parts.all { p -> p.length in 1..3 && p.all { it in '0'..'9' } }
    }

    // WebViewClient.ERROR_* (android.webkit — 바뀌지 않는 공개 상수). 시험이 플랫폼 없이 돌게 값으로 둔다.
    private const val ERROR_HOST_LOOKUP = -2
    private const val ERROR_CONNECT = -6
    private const val ERROR_IO = -7
    private const val ERROR_TIMEOUT = -8
    private const val ERROR_REDIRECT_LOOP = -9
    private const val ERROR_UNSUPPORTED_SCHEME = -10
    private const val ERROR_FAILED_SSL_HANDSHAKE = -11

    private val IGNORED = listOf("ERR_ABORTED", "ERR_UNKNOWN_URL_SCHEME", "ERR_BLOCKED_BY_CLIENT")
    private val CONNECTION_NAMES = listOf(
        "ERR_CONNECTION_", "ERR_ADDRESS_UNREACHABLE", "ERR_ADDRESS_INVALID", "ERR_NETWORK_CHANGED", "ERR_NETWORK_ACCESS_DENIED",
        "ERR_SOCKET_NOT_CONNECTED", "ERR_NETWORK_IO_SUSPENDED",
    )

    /** 길이 망가졌을 때 까닭을 길로 돌릴 오류(사이트를 탓할 수 없는 것). */
    private val PATH_SENSITIVE = setOf(
        Reason.CONNECTION, Reason.TIMEOUT, Reason.PROXY_REFUSED, Reason.RELAY, Reason.SITE_ERROR, Reason.UNKNOWN,
    )

    /** 뭉뚱그린 까닭 — 더 자세한 앞 오류를 덮지 않는다. */
    private val GENERIC = setOf(Reason.UNKNOWN, Reason.SITE_ERROR)

    /** 로컬 망 권한에 막힌 것이 아님을 말해 주는 앞 까닭 — 연결을 맺은 뒤의 것과 중계·프록시의 것. */
    private val NOT_LOCAL_BLOCKED = setOf(
        Reason.CERTIFICATE, Reason.TLS, Reason.REDIRECTS, Reason.SITE_ERROR,
        Reason.NOT_CONFIGURED, Reason.LOCAL_ADDRESS, Reason.PROXY_UNREACHABLE, Reason.PROXY_AUTH, Reason.PROXY_REFUSED,
        Reason.RELAY, Reason.RELAY_ERROR,
    )

    /** 연결을 맺지 못한 꼴의 까닭 — 로컬 망 권한이 없으면 그것이 까닭이다. 맺은 뒤의 것(인증서·TLS·넘겨주기·사이트의 답)은 아니다. */
    private val LOCAL_BLOCKABLE = setOf(Reason.TIMEOUT, Reason.CONNECTION, Reason.NAME_NOT_RESOLVED, Reason.UNKNOWN)
}
