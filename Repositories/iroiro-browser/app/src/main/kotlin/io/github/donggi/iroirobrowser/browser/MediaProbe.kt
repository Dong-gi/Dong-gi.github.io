package io.github.donggi.iroirobrowser.browser

import android.os.Handler
import android.os.Looper
import io.github.donggi.iroirobrowser.core.Streams
import io.github.donggi.iroirobrowser.core.adblock.Domains
import io.github.donggi.iroirobrowser.core.adblock.Request
import io.github.donggi.iroirobrowser.core.media.HlsPlaylist
import io.github.donggi.iroirobrowser.download.HopHeaders
import io.github.donggi.iroirobrowser.net.HttpFetcher
import io.github.donggi.iroirobrowser.proxy.NetworkPath
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * 받기 전에 묻는 작은 것 — 영상 파일의 크기(받기 확인 창)와 HLS 재생목록이 마스터인지(찾은 미디어에서
 * 그 아래 재생목록을 숨긴다).
 *
 * **내려받기와 같은 길**로 묻는다 — 앱의 HTTP, 길은 [NetworkPath.httpRoute](중계, 예외 규칙에 든 사설망 주소는 바로 — 홉마다. 프록시를 켰는데
 * 중계가 없으면 묻지 않는다, 직접 나가지 않는다),
 * 머리는 내려받기와 같은 [HopHeaders.fromPage] — 쪽의 User-Agent·Referer(홉마다 쪽에서 짓는다)·쿠키. **쿠키는 묻는 것마다 다르다**: 크기
 * ([size] — 사용자가 그 미디어를 골라 받기 확인 창이 뜰 때 묻는다)는 내려받기처럼 그 주소의 쿠키를 싣고, 재생목록([playlist] — 쪽이 요청하기만 하면 저절로 돈다)은
 * 그 미디어를 찾은 쪽과 호스트가 같거나 한쪽이 다른 쪽의 하위 이름인 홉에만 싣고 받는다([cookiesFor]). 내려받기의 일꾼과 따로 돌고(받는
 * 중에도 바로 답한다) 다시 해 보지 않으며 시간 제한도 짧다 — 답이 없으면 '모름' 일 뿐이다.
 */
class MediaProbe(private val network: NetworkPath) {

    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newFixedThreadPool(2) { r -> Thread(r, "web-probe").apply { isDaemon = true } }

    /**
     * 크기(바이트) — `Range: bytes=0-0` 에 대한 `Content-Range` 의 끝, 범위를 모르는 서버(200)면 `Content-Length`. 모르면 -1. 답은 메인 스레드로.
     * 본문은 읽지 않는다(범위를 모르는 서버가 통째로 보내도 곧 끊는다). [page] 는 그 미디어를 찾은 쪽 — Referer 를 홉마다 그것에서 짓는다.
     */
    fun size(url: String, userAgent: String, page: String?, done: (Long) -> Unit) = submit(done, -1L) {
        fetcher().get(url, headersFor = { u -> HopHeaders.fromPage(userAgent, page, u, RANGE_FIRST_BYTE) }, onSetCookie = HopHeaders.storeCookies).use { r ->
            when (r.code) {
                206 -> RANGE_TOTAL.find(r.header("Content-Range").orEmpty())?.groupValues?.get(1)?.toLongOrNull() ?: -1L
                200 -> r.contentLength
                else -> -1L
            }
        }
    }

    /** HLS 재생목록을 읽는다 — 읽지 못하면 null. 넘겨주기를 따랐으면 상대 주소는 마지막 주소에 대어 푼다(재생기도 그렇게 푼다). [page] 는 [size] 와 같다. */
    fun playlist(url: String, userAgent: String, page: String?, done: (HlsPlaylist?) -> Unit) = submit(done, null) {
        // 이 읽기는 사용자가 고른 것이 아니다 — 쪽이 `.m3u8` 주소를 요청하기만 하면 저절로 돈다. 그래서 쪽과 다른 사이트의 주소에는(넘겨주기의
        // 홉마다) 쿠키를 싣지도, 답의 쿠키를 저장하지도 않는다([cookiesFor]) — 싣는다면 쪽 하나가 사용자의 로그인 쿠키(SameSite 와 상관없이)를 실은
        // GET 을 아무 사이트에나 보내게 할 수 있다. 쿠키가 있어야 읽히는 다른 사이트의 재생목록은 '모름' 이 된다(받기를 고르면 그때 쿠키와 함께 읽는다).
        fetcher().get(
            url,
            headersFor = { u -> HopHeaders.fromPage(userAgent, page, u, cookies = cookiesFor(page, u)) },
            onSetCookie = { u, values -> if (cookiesFor(page, u)) HopHeaders.storeCookies(u, values) },
        ).use { r ->
            if (r.code != 200) return@use null
            // 상한을 넘으면 재생목록이 아니다 — 모름.
            val bytes = try {
                Streams.readAll(r.body, MAX_PLAYLIST_BYTES)
            } catch (e: Streams.TooLarge) {
                return@use null
            }
            HlsPlaylist.parse(bytes.decodeToString(), r.url)
        }
    }

    fun shutdown() {
        executor.shutdownNow()
    }

    private fun <T> submit(done: (T) -> Unit, fallback: T, work: () -> T) {
        try {
            executor.execute {
                val result = try {
                    work()
                } catch (e: IOException) {
                    fallback
                } catch (e: HlsPlaylist.Invalid) {
                    fallback
                } catch (e: RuntimeException) {
                    // 잘못된 주소 따위(URL·HttpURLConnection 의 IllegalArgumentException) — 모름.
                    fallback
                }
                main.post { done(result) }
            }
        } catch (e: RejectedExecutionException) {
            // 화면이 닫혔다.
        }
    }

    /** 부를 때마다 지금 길로 — 길이 아직 없으면 [HttpFetcher.get] 이 연결을 열지 않고 [HttpFetcher.NoRoute](모름). */
    private fun fetcher(): HttpFetcher = HttpFetcher(network.httpRoute(), connectTimeoutMs = TIMEOUT_MS, readTimeoutMs = TIMEOUT_MS)

    companion object {
        /**
         * 저절로 도는 미리 읽기가 홉 [hop] 에 쿠키를 싣고 받아도 되는가 — 그 미디어를 찾은 쪽 [page] 와 **호스트가 같거나 한쪽이 다른 쪽의 하위
         * 이름**일 때만(둘 다 http·https). 등록 도메인 어림(`Domains.registrable`)은 쓰지 않는다 — 목록에 없는 접미사(`co.il`·블로그 호스팅)에서는
         * 남의 사이트가 같은 사이트가 된다. 쪽을 모르면 싣지 않는다. 홉의 주소는 [HttpFetcher] 가 먼저 걸렀다(사용자 정보·역슬래시 없음).
         */
        internal fun cookiesFor(page: String?, hop: String): Boolean {
            if (page == null || !isHttp(page) || !isHttp(hop)) return false
            val pageHost = Request.hostOf(page)
            val hopHost = Request.hostOf(hop)
            if (pageHost.isEmpty() || hopHost.isEmpty()) return false
            if (pageHost == hopHost) return true
            // IP 글자는 같을 때만 — 이름의 꼬리 견주기를 숫자에 쓰지 않는다.
            if (ipLike(pageHost) || ipLike(hopHost)) return false
            return Domains.isSameOrSubdomain(hopHost, pageHost) || Domains.isSameOrSubdomain(pageHost, hopHost)
        }

        private fun isHttp(url: String): Boolean = url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true)

        /** IP 글자로 읽힐 수 있는 호스트 — 대괄호(IPv6)이거나 마지막 마디가 숫자로 시작한다(최상위 도메인은 숫자로 시작하지 않는다). */
        private fun ipLike(host: String): Boolean = host.startsWith("[") || host.substringAfterLast('.').firstOrNull()?.isDigit() != false

        private const val TIMEOUT_MS = 10_000
        private const val MAX_PLAYLIST_BYTES = 2 * 1024 * 1024
        private val RANGE_FIRST_BYTE = mapOf("Range" to "bytes=0-0")
        private val RANGE_TOTAL = Regex("""bytes\s+\d+-\d+/(\d+)""")
    }
}
