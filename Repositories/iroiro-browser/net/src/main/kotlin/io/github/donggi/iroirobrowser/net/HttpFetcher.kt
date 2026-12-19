package io.github.donggi.iroirobrowser.net

import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.Proxy
import java.net.URL

/**
 * 앱이 직접 내는 HTTP(내려받기·찾은 미디어 미리 읽기·광고 목록·출구 확인). 길은 **홉마다** [route] 에 묻는다 — 중계(`Proxy.Type.HTTP`),
 * `Proxy.NO_PROXY`(바로), 또는 null(길이 아직 없다 — [NoRoute]). **이 클래스는 길을 고르지 않는다.** 고르는 것은 앱의 `NetworkPath` 하나다
 * (예외 규칙에 든 사설망 주소는 바로, 나머지는 중계 — 출구 확인은 늘 중계).
 *
 * 넘겨주기(리다이렉트)를 손으로 따른다: 플랫폼은 http↔https 사이를 따르지 않고, 홉마다 쿠키가 다르다([headersFor] 를 홉마다 다시 부른다).
 * **홉마다 길도 다시 고른다** — 사설망의 페이지가 인터넷으로, 인터넷이 사설망으로 넘겨줄 수 있다(앞 홉의 길을 그대로 쓰면 인터넷 주소가 바로
 * 나가거나, 사설망 주소가 원격 프록시로 가서 닿지 못한다). 넘겨주기 응답의 `Set-Cookie` 도 [onSetCookie] 로 넘긴다(브라우저의 쿠키 저장소에
 * 넣으라고). http·https 밖의 곳으로는 가지 않는다. [httpsOnly] 면 **https 밖의 홉**(처음 주소·넘겨주기 모두)에 붙지 않는다 — 광고 목록처럼
 * 중간에서 바꿔 치면 안 되는 것(https 목록이 http 로 넘겨주면 평문으로 받게 된다).
 */
class HttpFetcher(
    private val route: Route,
    private val connectTimeoutMs: Int = 20_000,
    private val readTimeoutMs: Int = 30_000,
    private val maxRedirects: Int = 10,
    private val httpsOnly: Boolean = false,
) {

    /**
     * 홉 하나의 길 — 그 홉의 주소(자바가 읽은 그대로)를 받아 쓸 프록시를 돌려준다. null 이면 길이 아직 없다(프록시를 켰는데 중계가 서지
     * 않았다) — [get] 이 연결을 열지 않고 [NoRoute] 를 던진다. 이름을 풀지 않아야 한다(이 함수가 DNS 를 물으면 그것이 새는 길이다).
     */
    fun interface Route {
        fun proxyFor(url: URL): Proxy?
    }

    class Response internal constructor(
        /** 넘겨주기를 다 따른 뒤의 주소 — 그 몸이 담은 상대 주소는 여기에 대어 푼다(재생기도 그렇게 푼다). */
        val url: String,
        val code: Int,
        private val connection: HttpURLConnection,
        /** 따른 넘겨주기의 수(0 — 처음 주소가 답했다). */
        val redirects: Int = 0,
    ) : Closeable {
        val contentLength: Long get() = connection.contentLengthLong
        val contentType: String? get() = connection.contentType

        fun header(name: String): String? = connection.getHeaderField(name)

        val body: InputStream by lazy {
            Guarded(guarded { if (code < 400) connection.inputStream else connection.errorStream ?: ByteArrayInputStream(ByteArray(0)) })
        }

        override fun close() {
            runCatching { body.close() }
            connection.disconnect()
        }
    }

    class TooManyRedirects(url: String) : IOException("too many redirects: $url")
    class UnsupportedScheme(url: String) : IOException("not http(s): $url")

    /** 이 홉의 길이 없다([Route] 가 null) — 아무 데도 붙지 않았다. */
    class NoRoute : IOException("no route (proxy not ready)")

    /**
     * 이 홉의 주소를 받지 않는다 — 사용자 정보(`@`)·역슬래시·제어 글자가 있거나 호스트가 ASCII 이름·IP 가 아니다. 그런 주소는 같은 사이트 판정·
     * 쿠키 저장소·실제 연결이 호스트를 서로 다르게 읽어, 쿠키와 쪽의 머리가 엉뚱한 곳에 실린다(넘겨주기의 Location 으로 온다). 아무 데도 붙지 않았다.
     */
    class UnsafeUrl : IOException("unsafe url")

    /** https 만 받는데([httpsOnly]) 이 홉이 https 가 아니다 — 아무 데도 붙지 않았다. */
    class InsecureHop : IOException("not https")

    fun get(
        url: String,
        headersFor: (String) -> Map<String, String> = { emptyMap() },
        onSetCookie: (url: String, values: List<String>) -> Unit = { _, _ -> },
    ): Response {
        var current = url
        var hops = 0
        while (true) {
            val u = parse(current)
            // 홉마다 다시 고른다(클래스 머리말) — 앞 홉의 길을 들고 가지 않는다.
            val proxy = route.proxyFor(u) ?: throw NoRoute()
            val c = u.openConnection(proxy) as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = connectTimeoutMs
            c.readTimeout = readTimeoutMs
            c.useCaches = false
            val headers = headersFor(current)
            val code = try {
                for ((name, value) in headers) c.setRequestProperty(name, value)
                c.responseCode
            } catch (e: IOException) {
                c.disconnect()
                throw e
            } catch (e: RuntimeException) {
                // 플랫폼의 HTTP 가 던진 런타임 예외 — 머리 값의 제어 글자(서버가 준 값을 되돌려 보낼 때), 서버의 이상한 답. 이 요청의 실패다
                // (부른 쪽은 IOException 만 받아 낸다 — 일꾼 스레드 밖으로 나가면 앱이 죽는다).
                c.disconnect()
                throw IOException("http stack failed: ${e.javaClass.simpleName}", e)
            }
            val cookies = c.headerFields.entries.filter { it.key?.equals("Set-Cookie", ignoreCase = true) == true }.flatMap { it.value }
            if (cookies.isNotEmpty()) onSetCookie(current, cookies)
            val location = c.getHeaderField("Location")
            if (code in REDIRECTS && location != null) {
                c.disconnect()
                if (++hops > maxRedirects) throw TooManyRedirects(url)
                if (!plain(location)) throw UnsafeUrl()
                current = try {
                    URL(u, location).toString()
                } catch (e: MalformedURLException) {
                    throw IOException("bad redirect: $location", e)
                }
                continue
            }
            return Response(current, code, c, hops)
        }
    }

    private fun parse(url: String): URL {
        if (!plain(url)) throw UnsafeUrl()
        val u = try {
            URL(url)
        } catch (e: MalformedURLException) {
            throw IOException("bad url", e)
        }
        if (u.protocol != "http" && u.protocol != "https") throw UnsupportedScheme(url)
        if (!hopAllowed(u.protocol, httpsOnly)) throw InsecureHop()
        if (u.userInfo != null || !plainAuthority(u.authority.orEmpty())) throw UnsafeUrl()
        return u
    }

    /**
     * 응답의 몸 — 플랫폼의 HTTP 가 **읽는 중에** 던지는 런타임 예외를 IOException 으로 바꾼다. 서버가 고른 값 하나로 난다(`Content-Length: -2` 면
     * 안드로이드의 OkHttp 가 몸을 읽을 때 IllegalArgumentException 을 던진다 — 소스로 읽은 것). 부른 쪽은 IOException 만 받아 낸다.
     */
    internal class Guarded(input: InputStream) : FilterInputStream(input) {
        override fun read(): Int = guarded { `in`.read() }

        override fun read(b: ByteArray, off: Int, len: Int): Int = guarded { `in`.read(b, off, len) }

        override fun skip(n: Long): Long = guarded { `in`.skip(n) }

        override fun available(): Int = guarded { `in`.available() }

        override fun close() = guarded { `in`.close() }
    }

    companion object {
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)

        /** 이 [scheme](소문자 — `URL.protocol`)의 홉에 붙을까 — [httpsOnly] 면 https 만. 홉마다(넘겨주기도) 연결을 열기 전에 본다. */
        internal fun hopAllowed(scheme: String, httpsOnly: Boolean): Boolean = !httpsOnly || scheme == "https"

        /** [block] 이 던진 런타임 예외를 IOException 으로. */
        internal inline fun <T> guarded(block: () -> T): T = try {
            block()
        } catch (e: RuntimeException) {
            throw IOException("http stack failed: ${e.javaClass.simpleName}", e)
        }

        /** 역슬래시(92)·제어 글자가 없는가 — 크로미움·OkHttp 는 역슬래시를 `/` 로 읽어, 그런 주소는 읽는 곳마다 호스트가 갈린다. */
        private fun plain(text: String): Boolean = text.none { it.code == 92 || it < ' ' || it.code == 0x7f }

        /**
         * 받는 권한부 — `호스트[:포트]` 뿐이다. 호스트는 ASCII 글자·숫자·`.`·`-`·`_` 이거나 대괄호로 싼 IPv6. 사용자 정보(`@`)·`%`·ASCII 밖의
         * 글자가 있으면 이 앱의 판정(`Request.hostOf`)·WebView 의 쿠키 저장소·연결(OkHttp)이 서로 다른 호스트를 읽을 수 있다.
         */
        internal fun plainAuthority(authority: String): Boolean {
            val host: String
            val rest: String
            if (authority.startsWith("[")) {
                val close = authority.indexOf(']')
                if (close < 0) return false
                host = authority.substring(1, close)
                rest = authority.substring(close + 1)
                if (host.isEmpty() || !host.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) return false
            } else {
                val colon = authority.indexOf(':')
                host = if (colon < 0) authority else authority.substring(0, colon)
                rest = if (colon < 0) "" else authority.substring(colon)
                if (host.isEmpty() || !host.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '.' || it == '-' || it == '_' }) return false
            }
            return rest.isEmpty() || (rest.length in 2..6 && rest[0] == ':' && rest.drop(1).all { it in '0'..'9' })
        }
    }
}
