package io.github.donggi.iroirobrowser.proxy

import io.github.donggi.iroirobrowser.core.Streams
import io.github.donggi.iroirobrowser.net.HttpFetcher
import io.github.donggi.iroirobrowser.net.LocalRelay
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.ProtocolException
import java.net.SocketException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * 앱의 HTTP(내려받기·광고 목록)가 실패한 까닭을 사람의 말로. 중계가 막은 것(정하지 않음·원격 불통·계정 거절)은 https 면 `CONNECT` 의 502 로
 * (까닭의 표가 보이지 않는다 — '프록시를 거치지 못했다'), http 면 `X-Iroiro-Relay` 머리가 달린 응답으로 온다(표마다 까닭을 가른다 — [describeStatus]).
 *
 * **플랫폼이 준 영어 글(`Connection reset`·`unexpected end of stream` 따위)은 그대로 보이지 않는다** — 갈래를
 * 알 수 있으면 그 말로, 모르면 '연결에 문제가 생겼습니다' 로. 이 앱이 스스로 적은 까닭(한국어)은 그대로 둔다. 순수 함수라 기기 없이 시험한다.
 */
object NetErrors {

    fun describe(e: IOException): String {
        val message = e.message.orEmpty()
        return when {
            // 프록시를 켰는데 중계가 아직 서지 않았다 — 아무 데도 붙지 않았다(NetworkPath.httpRoute).
            e is HttpFetcher.NoRoute -> PROXY_NOT_READY
            e is HttpFetcher.UnsupportedScheme -> "http·https 가 아닌 주소입니다"
            e is HttpFetcher.UnsafeUrl -> "받지 않는 꼴의 주소입니다(사용자 정보·역슬래시가 든 주소)"
            e is HttpFetcher.InsecureHop -> "https 가 아닌 곳으로 넘겨줘 받지 않았습니다"
            e is HttpFetcher.TooManyRedirects -> "넘겨주기가 너무 많습니다"
            e is Streams.TooLarge -> "받은 것이 너무 큽니다"
            e is InterruptedIOException -> TIMED_OUT
            "CONNECT: 502" in message -> RELAY_BLOCKED
            "CONNECT: 407" in message || "authenticate with proxy" in message -> PROXY_AUTH_REJECTED
            e is UnknownHostException -> "이름을 찾지 못했습니다"
            e is ConnectException -> "연결하지 못했습니다"
            // 이 앱이 스스로 적은 까닭(받다가 끊겼습니다·범위가 맞지 않습니다·프록시가 준비되지 않았습니다 …).
            message.any { it in '가'..'힣' } -> message
            e is SSLException -> "보안 연결을 맺지 못했습니다"
            e is SocketException || e is EOFException || e is ProtocolException -> "연결이 끊겼습니다"
            // 플랫폼 HTTP(OkHttp)의 'unexpected end of stream on …' — 상대가 답하다 끊었다.
            message.contains("end of stream", ignoreCase = true) -> "연결이 끊겼습니다"
            else -> "연결에 문제가 생겼습니다"
        }
    }

    /** 오류 응답(200·304 가 아닌 것)의 까닭 — 중계가 만든 것이면 그렇게. */
    fun describeStatus(response: HttpFetcher.Response): String = describeStatus(response.code, proxyHeader(response, LocalRelay.MARKER))

    /**
     * 프록시가 단 머리 — **평문 http 의 답에서만** 읽는다. https 는 터널 안이라 중계·Squid 의 답이 올 수 없다(터널을 열지 못하면 답이 아니라
     * 연결 오류다) — 거기 달린 같은 이름의 머리는 사이트가 단 것이다.
     */
    private fun proxyHeader(response: HttpFetcher.Response, name: String): String? =
        if (response.url.startsWith("https:", ignoreCase = true)) null else response.header(name)

    /**
     * [describeStatus] 의 판정 — [marker] 는 `X-Iroiro-Relay` 머리의 값(없으면 null). 표마다 까닭이 다르다: 원격이 시간 안에 답하지 않은 것·
     * 계정 거절·이 기기 안의 주소·중계 자신의 일을 '프록시를 정하지 않았거나 닿지 못합니다' 로 뭉뚱그리지 않는다. 모르는 표는 길의 탓으로.
     */
    internal fun describeStatus(code: Int, marker: String?): String = when {
        marker == null -> "HTTP $code"
        marker == "upstream-timeout" -> TIMED_OUT
        marker == "upstream-auth" -> PROXY_AUTH_REJECTED
        // 평문 길에서 사이트가 낸 407(프록시의 도전이 없다 — 중계가 502 로 바꿔 준 것) — 프록시 탓이 아니라 그 사이트의 답이다.
        marker == "upstream-status-407" -> "HTTP 407"
        marker == "loopback-blocked" -> "이 기기 안의 주소는 받지 않습니다"
        marker in LocalRelay.OWN_FAILURES -> "앱 안의 중계가 이 요청을 처리하지 못했습니다"
        else -> RELAY_BLOCKED
    }

    /**
     * 목적지가 아니라 **프록시가 만든 답**인가 — 중계(`X-Iroiro-Relay`)나 원격 Squid(`X-Squid-Error` — 접근 목록이 막은 http 요청). 그런 403 은
     * 주소가 만료된 것이 아니다.
     */
    fun isProxyAnswer(response: HttpFetcher.Response): Boolean =
        proxyHeader(response, LocalRelay.MARKER) != null || proxyHeader(response, "X-Squid-Error") != null

    const val RELAY_BLOCKED = "프록시를 거치지 못했습니다 — 프록시를 정하지 않았거나 닿지 못합니다"
    const val PROXY_NOT_READY = "프록시가 준비되지 않았습니다"
    private const val TIMED_OUT = "응답이 없습니다(시간 초과)"
    private const val PROXY_AUTH_REJECTED = "프록시가 계정을 받지 않았습니다"
}
