package io.github.donggi.iroirobrowser.core.adblock

import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdBlockerTest {

    private fun blocker(vararg lines: String) = AdBlocker(listOf(FilterParser.parse(lines.joinToString("\n"))))

    private fun AdBlocker.blocks(url: String, page: String = "https://site.test/", types: Int = RequestType.SCRIPT): Boolean =
        shouldBlock(url, page(page), types) != null

    private fun pattern(p: String, url: String): Boolean {
        val u = url.lowercase()
        val r = Request.hostRange(u)
        return UrlPattern.parse(p)!!.matches(u, r.first, r.last + 1)
    }

    // ── 무늬 ──

    @Test
    fun 호스트_앵커는_이름_경계에서만() {
        assertTrue(pattern("||example.com/ads/", "https://example.com/ads/x.js"))
        assertTrue(pattern("||example.com/ads/", "https://sub.example.com/ads/"))
        assertFalse(pattern("||example.com/ads/", "https://notexample.com/ads/"))
        assertFalse(pattern("||example.com/ads/", "https://example.com.evil.test/ads/"))
        assertFalse(pattern("||example.com/ads/", "https://other.test/?u=example.com/ads/"))
    }

    @Test
    fun 구분_글자와_끝() {
        assertTrue(pattern("/banner/*/img^", "http://example.com/banner/foo/img"))
        assertTrue(pattern("/banner/*/img^", "http://example.com/banner/foo/img?x"))
        assertFalse(pattern("/banner/*/img^", "http://example.com/banner/foo/imgx"))
        assertTrue(pattern("^ad^", "http://x.test/ad/b"))
        assertTrue(pattern("^ad^", "http://x.test/p?ad=1"))
        assertFalse(pattern("^ad^", "http://x.test/head/b"))
    }

    @Test
    fun 처음과_끝의_앵커() {
        assertTrue(pattern("|https://ads.", "https://ads.example.com/"))
        assertFalse(pattern("|https://ads.", "http://x.test/https://ads."))
        assertTrue(pattern("swf|", "http://x.test/a.swf"))
        assertFalse(pattern("swf|", "http://x.test/a.swf?x"))
        assertTrue(pattern("/ad.js|", "http://x.test/ad.js?no/ad.js"))
    }

    @Test
    fun 별과_대소문자() {
        assertTrue(pattern("*", "http://x.test/"))
        assertTrue(pattern("/ads/*.gif", "http://x.test/ads/a/b.gif"))
        assertTrue(pattern("||Example.com/ADS", "https://example.com/ads"))
    }

    // ── 규칙과 선택지 ──

    @Test
    fun 호스트_규칙은_그_이름과_아래_이름() {
        val b = blocker("||ads.example.com^")
        assertTrue(b.blocks("https://ads.example.com/x.js"))
        assertTrue(b.blocks("https://a.ads.example.com/x.js"))
        assertTrue(b.blocks("https://ads.example.com:8443/x.js"))
        assertFalse(b.blocks("https://example.com/x.js"))
        assertFalse(b.blocks("https://ads.example.com.evil.test/x.js"))
    }

    @Test
    fun 제삼자() {
        val b = blocker("||tracker.test^\$third-party")
        assertTrue(b.blocks("https://tracker.test/t.js", page = "https://news.test/"))
        assertFalse(b.blocks("https://tracker.test/t.js", page = "https://www.tracker.test/"))
        val first = blocker("||cdn.test/ads^\$~third-party")
        assertTrue(first.blocks("https://cdn.test/ads/x", page = "https://cdn.test/"))
        assertFalse(first.blocks("https://cdn.test/ads/x", page = "https://other.test/"))
    }

    @Test
    fun 종류() {
        val b = blocker("||cdn.test/ad.js\$script", "||img.test^\$image")
        assertTrue(b.blocks("https://cdn.test/ad.js", types = RequestType.SCRIPT))
        assertFalse(b.blocks("https://cdn.test/ad.js", types = RequestType.IMAGE))
        assertTrue(b.blocks("https://img.test/a.png", types = RequestType.IMAGE))
        assertFalse(b.blocks("https://img.test/a.css", types = RequestType.STYLESHEET))
        // 어림이 여러 종류를 돌려주면 종류를 좁힌 막는 규칙은 그 모두를 덮을 때만 걸린다 — 확실할 때만 막는다.
        assertFalse(b.blocks("https://cdn.test/ad.js", types = RequestType.SCRIPT or RequestType.XHR))
        assertTrue(blocker("||cdn.test/ad.js\$script,xmlhttprequest").blocks("https://cdn.test/ad.js", types = RequestType.SCRIPT or RequestType.XHR))
        assertTrue(blocker("||cdn.test/ad.js").blocks("https://cdn.test/ad.js", types = RequestType.SCRIPT or RequestType.XHR))
        val negated = blocker("||x.test^\$~image")
        assertFalse(negated.blocks("https://x.test/a", types = RequestType.IMAGE))
        assertTrue(negated.blocks("https://x.test/a", types = RequestType.SCRIPT))
        assertTrue(negated.blocks("https://x.test/a", types = RequestType.SCRIPT or RequestType.XHR))
        assertFalse(negated.blocks("https://x.test/a", types = RequestType.SCRIPT or RequestType.IMAGE))
    }

    @Test
    fun 종류를_모르는_요청은_좁힌_규칙이_막지_않는다() {
        // EasyPrivacy 의 `*$ping,third-party` — 겹치기만 해도 막으면 종류를 모르는 모든 제3자 요청(측정 서버·영상 CDN)이 막힌다.
        val ping = blocker("*\$ping,third-party")
        val oca = "https://ipv4-c001-x.1.oca.nflxvideo.net/speedtest/range/0-2048?c=us"
        assertFalse(ping.blocks(oca, page = "https://fast.com/", types = RequestType.guess(oca, "*/*", false, "GET")))
        // POST 는 XHR 이거나 핑 — 핑만 막는 규칙에는 확실하지 않고, 핑·XHR 을 함께 막는 규칙에는 확실하다.
        val post = RequestType.guess("https://collector.test/hit", "*/*", false, "POST")
        assertFalse(ping.blocks("https://collector.test/hit", page = "https://news.test/", types = post))
        val pingXhr = blocker("/api/collect|\$ping,xmlhttprequest")
        val collect = "https://site.test/api/collect"
        assertTrue(pingXhr.blocks(collect, types = RequestType.guess(collect, "*/*", false, "POST")))
        assertFalse(pingXhr.blocks(collect, types = RequestType.guess(collect, "*/*", false, "GET")))
        // 종류를 적지 않은 규칙은 종류를 몰라도 막는다.
        assertTrue(blocker("||ads.test^").blocks("https://ads.test/x", types = RequestType.guess("https://ads.test/x", "*/*", false)))
        // 예외는 하나라도 겹치면 걸린다 — 의심스러우면 통과시킨다.
        val ex = blocker("||cdn.test^", "@@||cdn.test/api^\$xmlhttprequest")
        assertFalse(ex.blocks("https://cdn.test/api/items", types = RequestType.guess("https://cdn.test/api/items", "*/*", false)))
        assertTrue(ex.blocks("https://cdn.test/api/lib.js", types = RequestType.guess("https://cdn.test/api/lib.js", "*/*", false)))
    }

    @Test
    fun 쪽의_도메인() {
        val b = blocker("/sponsor.js\$domain=a.test|~b.a.test")
        assertTrue(b.blocks("https://cdn.test/sponsor.js", page = "https://a.test/"))
        assertTrue(b.blocks("https://cdn.test/sponsor.js", page = "https://www.a.test/"))
        assertFalse(b.blocks("https://cdn.test/sponsor.js", page = "https://b.a.test/"))
        assertFalse(b.blocks("https://cdn.test/sponsor.js", page = "https://c.test/"))
    }

    @Test
    fun 예외_중요_badfilter() {
        val b = blocker("||ads.example.com^", "@@||ads.example.com/ok.js")
        assertTrue(b.blocks("https://ads.example.com/no.js"))
        assertFalse(b.blocks("https://ads.example.com/ok.js"))
        val important = blocker("||ads.example.com^\$important", "@@||ads.example.com^")
        assertTrue(important.blocks("https://ads.example.com/x.js"))
        val bad = blocker("||ads.example.com^", "||ads.example.com^\$badfilter")
        assertFalse(bad.blocks("https://ads.example.com/x.js"))
        assertEquals(0, bad.networkRuleCount)
    }

    @Test
    fun 쪽_단위_예외() {
        val b = blocker("||ads.test^", "@@||trusted.test^\$document", "##.ad", "@@||plain.test^\$generichide", "plain.test##.own", "@@||bare.test^\$elemhide")
        assertTrue(b.blocks("https://ads.test/x.js", page = "https://news.test/"))
        assertFalse(b.blocks("https://ads.test/x.js", page = "https://www.trusted.test/a"))
        // `$document` 예외는 그 쪽의 요청을 풀 뿐, 다른 쪽에서 그 호스트로 가는 요청을 풀지 않는다.
        assertTrue(b.page("https://news.test/").let { !it.allowAll })
        val classes = listOf("ad", "own")
        assertEquals("", b.startCss(b.page("https://trusted.test/")) + b.genericCss(b.page("https://trusted.test/"), classes, emptyList()))
        assertTrue(b.startCss(b.page("https://plain.test/")).contains(".own"))
        assertEquals("", b.genericCss(b.page("https://plain.test/"), classes, emptyList()))
        assertEquals("", b.startCss(b.page("https://bare.test/")) + b.genericCss(b.page("https://bare.test/"), classes, emptyList()))
        assertTrue(b.genericCss(b.page("https://news.test/"), classes, emptyList()).contains(".ad{display:none!important}"))
    }

    @Test
    fun hosts_꼴과_정규식() {
        val b = blocker("0.0.0.0 ads.hosts.test", "127.0.0.1 localhost", "/ads[0-9]+\\.js/")
        assertTrue(b.blocks("https://ads.hosts.test/a"))
        assertFalse(b.blocks("http://localhost/a"))
        assertTrue(b.blocks("https://x.test/ads12.js"))
        assertFalse(b.blocks("https://x.test/adsx.js"))
    }

    @Test
    fun 쓸_수_없는_규칙은_건너뛴다() {
        val parsed = FilterParser.parse(
            listOf(
                "||x.test^\$csp=script-src 'none'",
                "||x.test^\$removeparam=utm",
                "||popup.test^\$popup",
                "||doc.test^\$document",
                "example.test##+js(nowebrtc)",
                "##.ad:has-text(광고)",
                "example.test#%#window.x=1",
                "example.test##^script:has-text(ad)",
                "! 주석",
                "[Adblock Plus 2.0]",
            ).joinToString("\n"),
        )
        assertTrue(parsed.network.isEmpty(), parsed.network.joinToString())
        assertTrue(parsed.cosmetic.isEmpty())
        assertEquals(8, parsed.skipped)
    }

    @Test
    fun 막고_바꿔_주기는_막기만() {
        val b = blocker("||ads.test/ad.js\$script,redirect=noop.js")
        assertTrue(b.blocks("https://ads.test/ad.js"))
    }

    @Test
    fun 요소_숨김() {
        val b = blocker(
            "##.ad-banner", "example.test##.sponsored", "example.test#@#.ad-banner", "~foo.test##.x", "#@#.never", "##.never",
            "##a[href^=\"https://ad.\"]", "##div:not(.keep)",
        )
        val classes = listOf("ad-banner", "x", "never", "sponsored")
        fun all(host: String) = b.page("https://$host/").let { b.startCss(it) + b.genericCss(it, classes, emptyList()) }
        val onExample = all("www.example.test")
        assertTrue(onExample.contains(".sponsored{"))
        assertFalse(onExample.contains(".ad-banner{"))
        val onOther = all("other.test")
        assertTrue(onOther.contains(".ad-banner{"))
        assertFalse(onOther.contains(".sponsored{"))
        assertTrue(onOther.contains(".x{"))
        assertFalse(all("foo.test").contains(".x{"))
        assertFalse(onOther.contains(".never{"))
        // 열쇠 없는 일반 규칙은 쪽을 열 때 바로, 열쇠 있는 것은 쪽에 그 이름이 있을 때만.
        val start = b.startCss(b.page("https://other.test/"))
        assertTrue(start.contains("a[href^=\"https://ad.\"]{"))
        assertTrue(start.contains("div:not(.keep){"))
        assertFalse(start.contains(".ad-banner{"))
        assertEquals("", b.genericCss(b.page("https://other.test/"), listOf("nothing"), emptyList()))
    }

    @Test
    fun 선택자의_열쇠() {
        assertEquals(".ad-banner", CosmeticEngine.keyOf(".ad-banner"))
        assertEquals("#top_ad", CosmeticEngine.keyOf("div#top_ad > span"))
        assertEquals(".a", CosmeticEngine.keyOf("[data-x=\".y\"] .a"))
        assertNull(CosmeticEngine.keyOf("a[href*=\".ads.\"]"))
        assertNull(CosmeticEngine.keyOf("div:not(.keep)"))
        assertNull(CosmeticEngine.keyOf(".a\\:b"))
    }

    // ── 도구 ──

    @Test
    fun 종류_어림() {
        assertEquals(RequestType.DOCUMENT, RequestType.guess("https://x.test/", "text/html", isMainFrame = true))
        assertEquals(RequestType.SUBDOCUMENT, RequestType.guess("https://x.test/f", "text/html,application/xhtml+xml", false))
        assertEquals(RequestType.STYLESHEET, RequestType.guess("https://x.test/a", "text/css,*/*;q=0.1", false))
        assertEquals(RequestType.IMAGE, RequestType.guess("https://x.test/a", "image/avif,image/webp,*/*", false))
        assertEquals(RequestType.SCRIPT, RequestType.guess("https://x.test/a.js?v=1", "*/*", false))
        assertEquals(RequestType.FONT, RequestType.guess("https://x.test/f.woff2", "*/*", false))
        val unknown = RequestType.guess("https://x.test/api", "*/*", false)
        assertTrue(unknown and RequestType.SCRIPT != 0 && unknown and RequestType.XHR != 0 && unknown and RequestType.IMAGE == 0)
        // 핑은 언제나 POST 다 — GET 은 핑이 아니고, POST 는 XHR 이거나 핑이다(확장자를 보지 않는다).
        assertEquals(0, unknown and RequestType.PING)
        assertEquals(RequestType.XHR or RequestType.PING, RequestType.guess("https://x.test/a.js", "*/*", false, "POST"))
        assertEquals(RequestType.SUBDOCUMENT, RequestType.guess("https://x.test/form", "text/html", false, "POST"))
        assertEquals(RequestType.MEDIA, RequestType.guess("https://x.test/seg1.ts", "*/*", false))
    }

    @Test
    fun 등록_도메인_어림() {
        assertEquals("example.co.kr", Domains.registrable("www.example.co.kr"))
        assertEquals("example.com", Domains.registrable("a.b.example.com"))
        assertEquals("user.github.io", Domains.registrable("user.github.io"))
        assertEquals("10.0.2.2", Domains.registrable("10.0.2.2"))
        assertTrue(Domains.isThirdParty("cdn.other.com", "www.example.com"))
        assertFalse(Domains.isThirdParty("img.example.com", "www.example.com"))
        assertEquals(listOf("a.b.example.com", "b.example.com", "example.com", "com"), Domains.suffixes("a.b.example.com"))
    }

    @Test
    fun 주소의_호스트_자리() {
        assertEquals("example.com", Request.hostOf("https://user:pw@Example.com:8443/a?b#c"))
        assertEquals("[::1]", Request.hostOf("http://[::1]:8080/x"))
        assertEquals("", Request.hostOf("data:text/plain,x"))
    }

    @Test
    fun 막은_규칙을_돌려준다() {
        val b = blocker("||ads.test^")
        assertNotNull(b.shouldBlock("https://ads.test/x", b.page("https://n.test/"), RequestType.IMAGE))
        assertNull(b.shouldBlock("https://ok.test/x", b.page("https://n.test/"), RequestType.IMAGE))
        // 쪽을 모르면(앱이 아직 주 문서를 보지 못했다) 도메인 조건 없는 규칙만 걸린다.
        assertNotNull(b.shouldBlock("https://ads.test/x", null, RequestType.IMAGE))
    }

    // ── 시간 상한(쪽이 지은 주소가 요청 스레드를 세우지 못하게) ──

    /** [block] 이 [ms] 안에 끝나는가 — 제곱·지수 시간이면 여기서 깨진다(그 스레드는 데몬이라 시험이 끝나면 함께 끝난다). */
    private fun within(ms: Long, block: () -> Unit) {
        var failure: Throwable? = null
        val t = Thread {
            try {
                block()
            } catch (e: Throwable) {
                failure = e
            }
        }.apply {
            isDaemon = true
            start()
        }
        t.join(ms)
        assertFalse(t.isAlive, "${ms}ms 안에 끝나지 않았다")
        failure?.let { throw it }
    }

    @Test
    fun 정규식_규칙은_그대로_맞는다() {
        val b = blocker("/^https?:\\/\\/ads\\d+\\.example\\//", "/banner[0-9]{3}\\.gif/\$image", "/\\/Track\\/[a-f0-9]{8}/\$match-case")
        assertTrue(b.blocks("https://ads12.example/x.js"))
        assertFalse(b.blocks("https://ads.example/x.js"))
        assertTrue(b.blocks("https://cdn.test/BANNER123.gif", types = RequestType.IMAGE), "대소문자를 가리지 않는다")
        assertFalse(b.blocks("https://cdn.test/banner12.gif", types = RequestType.IMAGE))
        assertTrue(b.blocks("https://t.test/Track/0123abcd"))
        assertFalse(b.blocks("https://t.test/track/0123abcd"), "\$match-case")
    }

    @Test
    fun 받지_않는_정규식_규칙은_건너뛴다() {
        // 앞뒤 보기·되돌아 가리키기·모둠의 교집합 — 되짚지 않는 엔진([ListRegex])이 받지 않는다. 목록 넷에는 없다(RealListsBenchmark).
        val parsed = FilterParser.parse(listOf("/ads(?=\\d)/", "/(a)\\1/", "/[a-z&&[^x]]/", "/ok\\d/").joinToString("\n"))
        assertEquals(listOf("/ok\\d/"), parsed.network.map { it.text })
        assertEquals(3, parsed.skipped)
    }

    @Test
    fun 되짚는_엔진에서_터지는_정규식도_긴_주소에서_곧바로_끝나고_켜진_채다() {
        // `(a+)+$` 는 되짚는 엔진(java.util.regex)에서 이런 주소에 길이의 지수 시간이다. 이 엔진은 길이에 비례하고 예산 안이라 끄지 않는다.
        val off = CopyOnWriteArrayList<String>()
        val b = AdBlocker(listOf(FilterParser.parse("/(a+)+\$/")), onRegexDisabled = { off += it.text })
        val long = "https://x.test/" + "a".repeat(100_000) + "!"
        within(3_000) { assertNull(b.shouldBlock(long, b.page("https://site.test/"), RequestType.SCRIPT)) }
        assertTrue(off.isEmpty())
        assertNotNull(b.shouldBlock("https://x.test/aaa", b.page("https://site.test/"), RequestType.SCRIPT), "켜진 채 맞는다")
    }

    @Test
    fun 예산을_넘은_정규식_규칙은_그_요청에_맞지_않고_꺼진다() {
        // 동시에 살아 있는 실이 많은 넓은 무늬 — 긴 주소에서 한 글자에 수백 걸음이다.
        val wide = "/^.*" + "(?:a?|b?)".repeat(40) + "y/"
        val off = CopyOnWriteArrayList<NetworkRule>()
        val b = AdBlocker(listOf(FilterParser.parse("$wide\n||ads.test^")), onRegexDisabled = { off += it })
        val page = b.page("https://site.test/")
        val long = "https://x.test/" + "x".repeat(50_000) + "y" // 맞는 주소지만 예산을 넘는다
        within(3_000) { assertNull(b.shouldBlock(long, page, RequestType.SCRIPT), "예산을 넘은 요청에는 맞지 않은 것으로 친다") }
        assertEquals(listOf(wide), off.map { it.text })
        assertTrue(off.single().regexDisabled)
        // 꺼진 뒤에는 짧은 주소에도 맞지 않고, 다시 알리지 않는다. 다른 규칙은 그대로다.
        assertNull(b.shouldBlock("https://x.test/y", page, RequestType.SCRIPT))
        assertNull(b.shouldBlock(long, page, RequestType.SCRIPT))
        assertEquals(1, off.size)
        assertNotNull(b.shouldBlock("https://ads.test/x.js", page, RequestType.SCRIPT))
        // 새 엔진(목록을 다시 받거나 켜고 끌 때 짓는다)에서는 되살아난다.
        val fresh = AdBlocker(listOf(FilterParser.parse(wide)))
        assertNotNull(fresh.shouldBlock("https://x.test/y", fresh.page("https://site.test/"), RequestType.SCRIPT))
    }

    @Test
    fun 목록_하나의_정규식_규칙은_수와_명령_합에_상한이_있다() {
        // 짧은 정규식 규칙을 끝없이 넣은 목록 — 규칙마다의 명령 상한(ListRegex.MAX_PROGRAM)으로는 묶이지 않아 엔진을 지을 때 메모리가 바닥났다.
        val many = (0 until FilterParser.MAX_REGEX_RULES + 500).map { "/ad${it}x/" } + "||ads.test^"
        val parsed = FilterParser.parse(many.joinToString("\n"))
        assertEquals(FilterParser.MAX_REGEX_RULES, parsed.network.count { it.regex != null })
        assertEquals(500, parsed.skipped, "넘은 것은 건너뛴다")
        assertTrue(parsed.network.any { it.host == "ads.test" }, "정규식이 아닌 규칙은 그대로")
        assertEquals("/ad0x/", parsed.network.first().text, "앞에서부터 받는다")
        // 명령 합 — 규칙 하나가 4천 명령 남짓이면 상한에서 멈춘다. 그 뒤에도 남은 자리에 드는 작은 규칙은 받는다.
        val big = (0 until 200).map { i -> "/$i" + "a{999}b{999}c{999}d{999}" + "/" }
        val heavy = FilterParser.parse((big + "/tiny/").joinToString("\n"))
        val sizes = heavy.network.mapNotNull { it.regex?.size }
        assertTrue(sizes.sum() <= FilterParser.MAX_REGEX_PROGRAM)
        assertTrue(sizes.size in 2 until 200, "${sizes.size}")
        assertEquals("/tiny/", heavy.network.last().text)
        assertEquals(200 + 1 - sizes.size, heavy.skipped)
        // 판단.
        assertTrue(FilterParser.regexFits(0, 0, ListRegex.MAX_PROGRAM))
        assertTrue(FilterParser.regexFits(FilterParser.MAX_REGEX_RULES - 1, FilterParser.MAX_REGEX_PROGRAM - 10L, 10))
        assertFalse(FilterParser.regexFits(FilterParser.MAX_REGEX_RULES - 1, FilterParser.MAX_REGEX_PROGRAM - 10L, 11))
        assertFalse(FilterParser.regexFits(FilterParser.MAX_REGEX_RULES, 0, 1))
    }

    @Test
    fun 요청_하나가_정규식들에_쓰는_걸음은_합에_상한이_있고_규칙을_끄지_않는다() {
        val url = "https://x.test/" + "a".repeat(2_000) + "matchme"
        val lower = url.lowercase()
        val own = ListRegex.budgetFor(url.length)
        fun steps(rule: String) = ListRegex.compile(rule.trim('/'), ignoreCase = true)!!.stepsFor(lower)
        val site = "https://site.test/"

        // 가벼운 정규식 수백 개 — 상한이 목록의 정규식 규칙 수에 비례하므로 뒤의 규칙까지 본다(못 박은 상한이면 요청마다 늘 밀렸다).
        val light = (0 until 150).map { "/a+q$it/" }
        val lightTotal = light.sumOf { steps(it) }
        assertTrue(lightTotal > ListRegex.requestBudgetFor(url.length), "전제 — 규칙 수를 보지 않는 바탕 상한은 넘는다($lightTotal)")
        val off = CopyOnWriteArrayList<NetworkRule>()
        val hits = CopyOnWriteArrayList<Long>()
        val many = AdBlocker(listOf(FilterParser.parse((light + "/matchme/").joinToString("\n"))), { off += it }, { hits += it })
        assertEquals(151, many.regexRuleCount)
        assertTrue(lightTotal + steps("/matchme/") <= ListRegex.requestBudgetFor(url.length, 151), "전제 — 목록의 몫 안($lightTotal)")
        assertNotNull(many.shouldBlock(url, many.page(site), RequestType.SCRIPT), "수백 개 뒤의 규칙도 본다")
        assertTrue(off.isEmpty() && hits.isEmpty())

        // 무거운 규칙 — 하나하나는 제 예산 안이지만 반 넘게 쓴다. 합이 상한에 닿으면 그 요청에서 남은 정규식 규칙을 보지 않고, 끄지는 않는다.
        val count = 24
        val cap = ListRegex.requestBudgetFor(url.length, count + 1)
        val matchme = steps("/matchme/")
        val heavyCore = (1..200).map { "a?".repeat(it) + "q" }.first { p ->
            val s = steps("/$p/")
            s in own / 2..own * 9 / 10 && cap % s > 2 * matchme
        }
        val heavy = (0 until count).map { "/$heavyCore$it/" }
        val each = steps(heavy[0])
        assertTrue(heavy.all { steps(it) == each } && each <= own, "전제 — 하나하나는 예산 안($each / $own)")
        assertTrue(each * count > cap, "전제 — 합은 상한을 넘는다")
        val capped = AdBlocker(listOf(FilterParser.parse((heavy + "/matchme/").joinToString("\n"))), { off += it }, { hits += it })
        val page = capped.page(site)
        assertNull(capped.shouldBlock(url, page, RequestType.SCRIPT), "상한에 닿은 뒤의 정규식 규칙은 이 요청에서 보지 않는다")
        assertTrue(off.isEmpty(), "끄지 않는다")
        assertEquals(listOf(1L), hits, "닿은 것을 알린다(1·2·4… 번째)")
        // 남은 걸음이 모자라 멈춘 규칙은, 다음부터 남은 걸음이 제 예산보다 적으면 돌리지 않고 건너뛴다 — 요청마다 남은 합을 다 먹지 않으므로
        // 몇 요청 안에 뒤의 가벼운 규칙이 돈다.
        val reached = (1..count).firstOrNull { capped.shouldBlock(url, page, RequestType.SCRIPT) != null }
        assertNotNull(reached, "뒤의 가벼운 규칙이 끝내 돈다")
        assertTrue(off.isEmpty(), "그래도 끄지 않는다")
        assertTrue(hits.size >= 2 && hits.zipWithNext().all { (a, b) -> b == 2 * a })
        // 다음 요청은 다시 제 상한을 받는다 — 짧은 주소면 모두 돈다.
        assertNotNull(capped.shouldBlock("https://x.test/matchme", page, RequestType.SCRIPT))
        // 그 규칙 하나뿐이면 긴 주소에도 맞는다.
        assertTrue(blocker("/matchme/").blocks(url))

        // 예외는 따로 된 합을 받는다 — 막는 정규식들($important — 먼저 본다)이 합을 다 써도 예외의 정규식은 본다(못 보면 풀어 줄 요청을 막는다).
        // 막는 쪽이 요청마다 규칙을 건너뛰게 된 뒤에도 그렇다.
        val important = heavy.map { "$it\$important" }
        val withException = AdBlocker(listOf(FilterParser.parse((important + "||x.test^" + "@@/matchme/").joinToString("\n"))))
        repeat(count + 2) { assertNull(withException.shouldBlock(url, withException.page(site), RequestType.SCRIPT), "$it 번째") }
        assertNotNull(withException.shouldBlock("https://x.test/a.js", withException.page(site), RequestType.SCRIPT))
        // 무거운 목록 뒤의 다른 목록에 든 예외도.
        val split = AdBlocker(listOf(FilterParser.parse(important.joinToString("\n")), FilterParser.parse("||x.test^\n@@/matchme/")))
        repeat(count + 2) { assertNull(split.shouldBlock(url, split.page(site), RequestType.SCRIPT), "$it 번째") }

        // 목록마다 제 몫 — 무거운 목록이 제 몫을 다 써도 다른 목록의 정규식은 첫 요청부터 본다(한 목록이 다른 목록을 굶기지 못한다).
        val hits2 = CopyOnWriteArrayList<Long>()
        val own2 = AdBlocker(listOf(FilterParser.parse(heavy.joinToString("\n")), FilterParser.parse("/matchme/")), { off += it }, { hits2 += it })
        assertNotNull(own2.shouldBlock(url, own2.page(site), RequestType.SCRIPT), "다른 목록의 몫으로 본다")
        assertEquals(listOf(1L), hits2, "무거운 목록은 제 몫에 닿았다")
        assertTrue(off.isEmpty())
        // 목록 하나의 몫은 규칙 하나 예산의 MAX_REQUEST_FACTOR 배까지 — 규칙 1,000개의 목록이어도.
        assertEquals(16L, ListRegex.MAX_REQUEST_FACTOR)
        assertEquals(ListRegex.MAX_REQUEST_FACTOR, ListRegex.requestFactor(FilterParser.MAX_REGEX_RULES))
        assertEquals(ListRegex.REQUEST_BUDGET_FACTOR, ListRegex.requestFactor(0))
        assertEquals(ListRegex.REQUEST_BUDGET_FACTOR + 1, ListRegex.requestFactor(ListRegex.RULES_PER_EXTRA_BUDGET))

        // 예외는 건너뛰지 않는다 — 막는 쪽처럼 '멈춘 적 있는 규칙' 을 건너뛰면 풀어 줄 예외가 빠질 수 있다. 무거운 예외들이 몫을 다 쓰면 그 뒤의
        // 예외는 요청마다 같은 자리에서 몫에 닿는다(막는 쪽과 달리 차례가 바뀌지 않는다).
        val heavyAllow = heavy.map { "@@$it" }
        val allowCapped = AdBlocker(listOf(FilterParser.parse((heavyAllow + "@@/matchme/" + "||x.test^").joinToString("\n"))))
        repeat(count + 2) { assertNotNull(allowCapped.shouldBlock(url, allowCapped.page(site), RequestType.SCRIPT), "$it 번째") }
        assertNull(allowCapped.shouldBlock("https://x.test/matchme", allowCapped.page(site), RequestType.SCRIPT), "짧은 주소면 닿지 않는다")
    }

    @Test
    fun 모든_목록을_합한_정규식_몫에도_상한이_있고_고르게_깎는다() {
        val total = ListRegex.MAX_TOTAL_FACTOR.toDouble()
        // 들어 있는 넷 꼴(EasyList·EasyPrivacy·uBO·YousList 의 정규식 18·7·28·0개) — 합 상한 안이라 제 몫을 다 받는다. 정규식이 없는 목록은 0.
        val builtin = intArrayOf(18, 7, 28, 0)
        assertEquals(listOf(5.0, 4.0, 5.0, 0.0), ListRegex.shares(builtin).toList())
        // 무거운 목록(정규식 1,000개 — 몫 16)을 여럿 더해도 합은 상한을 넘지 않고, 작은 몫(들어 있는 넷)은 그대로, 큰 것들은 남은 것을 똑같이 나눈다.
        for (heavy in 1..40) {
            val rules = builtin + IntArray(heavy) { FilterParser.MAX_REGEX_RULES }
            val shares = ListRegex.shares(rules)
            assertTrue(shares.sum() <= total + 1e-9, "$heavy: ${shares.sum()}")
            val big = shares.drop(builtin.size)
            assertTrue(big.all { kotlin.math.abs(it - big[0]) < 1e-9 }, "$heavy — 큰 것끼리 같은 몫")
            assertTrue(big[0] <= ListRegex.MAX_REQUEST_FACTOR)
            if (heavy <= 3) {
                assertEquals(listOf(5.0, 4.0, 5.0, 0.0), shares.take(4).toList(), "$heavy — 들어 있는 넷은 깎이지 않는다")
                assertEquals(minOf(16.0, (total - 14) / heavy), big[0], 1e-9)
            } else {
                assertTrue(shares.take(4).sum() < 14.0, "$heavy — 넷부터는 함께 깎인다")
            }
            if (heavy == 1) assertEquals(16.0, big[0])
        }
        // 목록이 아주 많으면 작은 몫도 함께 깎인다 — 그래도 모두 같은 몫이고 합은 상한이다.
        val crowd = ListRegex.shares(IntArray(64) { 5 })
        assertEquals(total, crowd.sum(), 1e-9)
        assertTrue(crowd.all { kotlin.math.abs(it - total / 64) < 1e-9 })
        // 엔진도 그 몫으로 — 무거운 목록 다섯이어도 요청 하나가 쓰는 걸음의 합이 상한 안이다.
        val engine = AdBlocker(List(5) { k -> FilterParser.parse((0 until 200).joinToString("\n") { "/a?a?a?q$k-$it/" }) } + FilterParser.parse("/ok/"))
        assertTrue(engine.regexShares.sum() <= total + 1e-9)
        assertEquals(4.0, engine.regexShares.last(), "규칙 하나의 목록은 제 몫을 다")
    }

    @Test
    fun 목록의_숨김_규칙은_제_규칙_밖으로_넘치지_않는다() {
        // 숨김 규칙은 한 <style> 에 이어 붙는다(CosmeticEngine.css) — 한 줄이 뒤 규칙(사용자가 숨긴 요소 포함)을 삼키거나 규칙을 들여오면 안 된다.
        val backslash = 92.toChar()
        val bad = listOf(
            "@import url(https://evil.test/x.css);a",
            "@media print",
            // 맨 윗자리의 <!-- · --> 는 버려진다 — 그 뒤의 @ 가 맨 앞이 된다.
            "<!--@media print",
            "--> @media print",
            " <!-- --> @import \"https://evil.test/x.css\"",
            "a /" + "* x",
            "a *" + "/ b",
            "a;b",
            "a[href=\"x",
            "a[title='x",
            "div:not(.a",
            "a[x",
            "a[x]]",
            "a)",
            ":is(a]",
            "a[x=\"y" + backslash + "\"]",
            "a$backslash",
            "a" + 1.toChar() + "b",
            "a" + 0x7f.toChar(),
            "a[x=\"" + 12.toChar() + "\"]",
            // 따옴표 없는 url( 은 따옴표·괄호를 다르게 읽는다 — 짝이 맞아 보여도 뒤를 삼킨다. 이스케이프로 쓴 이름도 같다.
            "x url(a\")(\")",
            "x URL(a)",
            "x u" + backslash + "72l(a)",
            "x " + backslash + "75 rl(a)",
            "x u" + backslash + "52 L(a)",
        )
        for (sel in bad) {
            assertFalse(FilterParser.closedSelector(sel) && FilterParser.isPlainSelector(sel), sel)
            assertTrue(FilterParser.parse("##$sel").cosmetic.isEmpty(), sel)
        }
        // 따옴표 안의 `;`·주석 꼴·괄호는 글자일 뿐이다 — 목록의 속성 선택자가 그대로 산다.
        val good = listOf(
            "a[href^=\"http://x/" + "*;(\"]",
            "[style*=\"a;b\"]",
            "div:not([class*=\"ad\"])",
            "a[title='it" + backslash + "'s']",
            ".a$backslash:b",
            "a[href*=\"/" + "*\"]",
            "#ad > div:nth-child(2n+1)",
            "a[href^=\"https://ad.\"]",
            "div[style=\"a: b;\tc: d\"]",
            "a:not(.curl)",
            "x-url-box:has(> .a)",
            "[data-u=\"url(x)\"]",
        )
        for (sel in good) {
            assertTrue(FilterParser.isPlainSelector(sel), sel)
            assertEquals(listOf(sel), FilterParser.parse("example.test##$sel").cosmetic.map { it.selector }, sel)
        }
    }

    @Test
    fun 첫_조각을_되풀이한_긴_주소도_곧바로_끝난다() {
        // 첫 조각이 맞는 자리마다 뒤의 조각을 주소 끝까지 찾으면 길이의 제곱이다(UrlPattern.matches). 뒤 조각의 머리 글자가 자주 나오게
        // 했다 — 드물면 JVM 의 indexOf(벡터 명령)가 워낙 빨라 이 PC 에서는 제곱이 3초 안에 숨는다(폰은 훨씬 느리다).
        val repeated = "https://x.test" + "/ads/".repeat(100_000)
        val range = Request.hostRange(repeated)
        within(3_000) { assertFalse(UrlPattern.parse("/ads/*/adx.gif")!!.matches(repeated, range.first, range.last + 1)) }
        assertTrue(UrlPattern.parse("/ads/*/adx.gif")!!.matches("$repeated/adx.gif", range.first, range.last + 1))
        // `||` — 첫 조각이 맞는 이름 경계가 수만 개인 호스트.
        val host = "https://" + "a.".repeat(100_000) + "test/" + "/a".repeat(50_000)
        val hostRange = Request.hostRange(host)
        within(3_000) { assertFalse(UrlPattern.parse("||a.*/ax.gif")!!.matches(host, hostRange.first, hostRange.last + 1)) }
        val short = "https://a.test/ax.gif"
        assertTrue(UrlPattern.parse("||a.*/ax.gif")!!.matches(short, Request.hostRange(short).first, Request.hostRange(short).last + 1))
    }

    @Test
    fun 같은_낱말을_되풀이한_긴_주소도_곧바로_끝난다() {
        // 낱말을 나오는 대로 모두 담으면 되풀이마다 그 낱말의 규칙들을 다시 맞춘다(Request.tokens) — 규칙 하나를 맞추는 데 주소를 한 번
        // 훑으면(여기서는 `-` 마다 견준다) 길이의 제곱이다.
        val b = blocker("-banner/ad.gif", "||ads.test^")
        within(3_000) { assertFalse(b.blocks("https://x.test/" + "banner-".repeat(100_000))) }
        assertTrue(b.blocks("https://x.test/x-banner/ad.gif"))
    }

    @Test
    fun 이름이_많은_호스트도_곧바로_끝난다() {
        // 상위 이름을 모두 늘어놓으면 글자가 호스트 길이의 제곱만큼 쌓인다(Domains.suffixes — 광고 차단의 호스트 표).
        val b = blocker("||ads.test^")
        val host = "a.".repeat(100_000) + "ads.test"
        within(3_000) { assertTrue(b.blocks("https://$host/x.js")) }
        within(3_000) { assertFalse(b.blocks("https://" + "a.".repeat(100_000) + "example.test/x.js")) }
    }

    @Test
    fun 긴_호스트의_상위_이름은_DNS_이름의_상한까지만() {
        assertEquals(listOf("a.b.example.com", "b.example.com", "example.com", "com"), Domains.suffixes("a.b.example.com"))
        val labels = List(60) { "l$it" + "x".repeat(it % 7) }
        val big = labels.joinToString(".")
        assertTrue(big.length > Domains.MAX_NAME)
        val all = labels.indices.map { labels.drop(it).joinToString(".") }
        assertEquals(all.filter { it.length <= Domains.MAX_NAME }, Domains.suffixes(big))
        assertEquals(emptyList(), Domains.suffixes("x".repeat(300) + ".com".repeat(0)))
        assertEquals(listOf("b.c", "c"), Domains.suffixes("a".repeat(300) + ".b.c"))
    }

    @Test
    fun 무늬_맞추기는_앞_판과_답이_같다() {
        // 가장 앞의 자리 하나로 족하다는 것(UrlPattern.matches)이 답을 바꾸지 않는지 — 모든 자리를 해 보는 맞추기와 무작위로 견준다.
        val r = Random(16)
        val segment = "ab/.^-"
        var compared = 0
        repeat(6_000) {
            val text = buildString {
                when (r.nextInt(4)) {
                    0 -> append("||")
                    1 -> append("|")
                }
                repeat(1 + r.nextInt(3)) { k ->
                    if (k > 0 || r.nextInt(4) == 0) append('*')
                    repeat(1 + r.nextInt(3)) { append(segment[r.nextInt(segment.length)]) }
                }
                if (r.nextInt(4) == 0) append('*')
                if (r.nextInt(3) == 0) append('|')
            }
            val pattern = UrlPattern.parse(text) ?: return@repeat
            val old = OldUrlPattern.parse(text) ?: error("앞 판은 읽었다: $text")
            repeat(30) {
                val url = "https://" + List(1 + r.nextInt(3)) { "ab".random(r).toString().repeat(1 + r.nextInt(2)) }.joinToString(".") +
                    "/" + buildString { repeat(r.nextInt(12)) { append("ab/.^-?=_".random(r)) } }
                val range = Request.hostRange(url)
                assertEquals(old.matches(url, range.first, range.last + 1), pattern.matches(url, range.first, range.last + 1), "$text ← $url")
                compared++
            }
        }
        assertTrue(compared > 100_000)
    }

    /** 첫 조각이 맞는 자리마다 해 보는 [UrlPattern] 맞추기 — 견주기 시험의 기준. */
    private class OldUrlPattern(
        private val segments: List<String>,
        private val hostAnchor: Boolean,
        private val startAnchor: Boolean,
        private val endAnchor: Boolean,
    ) {
        fun matches(url: String, hostStart: Int, hostEnd: Int): Boolean {
            if (segments.isEmpty()) return true
            val first = segments[0]
            if (hostAnchor) {
                var p = hostStart
                while (p in hostStart until maxOf(hostStart + 1, hostEnd)) {
                    if (matchFrom(url, first, p) && rest(url, p + first.length, 1)) return true
                    val dot = url.indexOf('.', p)
                    if (dot < 0 || dot >= hostEnd) break
                    p = dot + 1
                }
                return false
            }
            if (startAnchor) return matchFrom(url, first, 0) && rest(url, first.length, 1)
            var from = 0
            while (true) {
                val p = find(url, first, from)
                if (p < 0) return false
                if (rest(url, p + first.length, 1)) return true
                from = p + 1
            }
        }

        private fun rest(url: String, pos: Int, index: Int): Boolean {
            if (index == segments.size) return !endAnchor || pos == url.length
            val seg = segments[index]
            if (index == segments.size - 1 && endAnchor) {
                val at = url.length - seg.length
                if (at >= pos && matchFrom(url, seg, at)) return true
                return seg.endsWith('^') && at + 1 >= pos && matchFrom(url, seg, at + 1)
            }
            val p = find(url, seg, pos)
            return p >= 0 && rest(url, p + consumed(url, seg, p), index + 1)
        }

        private fun matchFrom(url: String, seg: String, at: Int): Boolean {
            var i = at
            for (k in seg.indices) {
                val c = seg[k]
                if (c == '^') {
                    if (i == url.length) return k == seg.length - 1
                    if (!UrlPattern.isSeparator(url[i])) return false
                } else {
                    if (i >= url.length || url[i] != c) return false
                }
                i++
            }
            return true
        }

        private fun find(url: String, seg: String, from: Int): Int {
            var p = from
            val head = seg[0]
            while (p <= url.length) {
                if (head != '^') {
                    p = url.indexOf(head, p)
                    if (p < 0) return -1
                }
                if (matchFrom(url, seg, p)) return p
                p++
            }
            return -1
        }

        private fun consumed(url: String, seg: String, p: Int): Int = if (p + seg.length > url.length) url.length - p else seg.length

        companion object {
            fun parse(text: String): OldUrlPattern? {
                var p = text
                var hostAnchor = false
                var startAnchor = false
                var endAnchor = false
                if (p.startsWith("||")) {
                    hostAnchor = true
                    p = p.substring(2)
                } else if (p.startsWith("|")) {
                    startAnchor = true
                    p = p.substring(1)
                }
                if (p.endsWith("|") && !p.endsWith("\\|")) {
                    endAnchor = true
                    p = p.dropLast(1)
                }
                p = p.lowercase()
                if (p.startsWith("*")) {
                    hostAnchor = false
                    startAnchor = false
                }
                if (p.endsWith("*")) endAnchor = false
                val segments = p.split('*').filter { it.isNotEmpty() }
                if (segments.isEmpty() && (hostAnchor || startAnchor || endAnchor)) return null
                return OldUrlPattern(segments, hostAnchor, startAnchor, endAnchor)
            }
        }
    }
}
