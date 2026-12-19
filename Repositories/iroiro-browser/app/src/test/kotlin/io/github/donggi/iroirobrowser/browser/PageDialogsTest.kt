package io.github.donggi.iroirobrowser.browser

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 2026-12 보안 감사의 쪽·창 항목 — 다른 앱으로 열기(사슬·지금 탭), HTTP 인증(지금 탭·같은 사이트), 내려받기 창(지금 탭·보내는 곳), JS 대화상자
 * (지금 탭·거듭 띄우기), 새 탭에서 열기·세션의 스킴, 광고 이름 모으기의 상한, blob 바꿔치기(출처). 판단은 순수 함수로 보고, 안드로이드에 묶인
 * 이음새는 **소스로** 박는다.
 */
class PageDialogsTest {

    private val main = File("src/main/kotlin/io/github/donggi/iroirobrowser")

    private fun source(path: String): String = File(main, path).readText().replace(Char(13).toString(), "")

    /** [head] 로 시작하는 함수의 몸 — 다음 함수의 머리(네 칸·여덟 칸 들여 쓴 `fun`) 앞까지. */
    private fun body(text: String, head: String): String {
        val start = text.indexOf(head)
        assertTrue(start >= 0, "$head 를 찾지 못했다")
        val next = Regex("(?m)^ {4}( {4})?(private |internal |override )?fun ").find(text, start + head.length)?.range?.first ?: text.length
        return text.substring(start, next)
    }

    // ── 25. 다른 앱으로 열기 ─────────────────────────────────────────────────────────────────────────────────

    @Test
    fun 다른_앱은_누른_이동이나_사용자가_시작한_사슬의_넘겨주기에서만_묻는다() {
        val now = 100_000L
        assertTrue(ExternalLinks.mayAsk(mainFrame = true, gesture = true, redirect = false, startedAt = 0, now = now), "누른 고리")
        assertFalse(ExternalLinks.mayAsk(mainFrame = false, gesture = true, redirect = false, startedAt = now, now = now), "하위 틀")
        assertFalse(ExternalLinks.mayAsk(mainFrame = true, gesture = false, redirect = false, startedAt = now, now = now), "쪽의 스크립트가 연 이동")
        assertFalse(ExternalLinks.mayAsk(mainFrame = true, gesture = false, redirect = true, startedAt = 0, now = now), "누르지 않고 시작한 이동의 302")
        assertTrue(ExternalLinks.mayAsk(mainFrame = true, gesture = false, redirect = true, startedAt = now - 2_000, now = now), "누름으로 시작한 사슬의 302")
        assertTrue(ExternalLinks.mayAsk(true, false, true, now - ExternalLinks.CHAIN_MS, now), "딱 시한")
        assertFalse(ExternalLinks.mayAsk(true, false, true, now - ExternalLinks.CHAIN_MS - 1, now), "시한이 지난 사슬")
        assertFalse(ExternalLinks.mayAsk(true, false, true, now + 1, now), "거꾸로 간 시계")
    }

    @Test
    fun 사슬은_누른_이동이_열고_넘겨주기와_사슬_안의_이동이_잇고_표가_없을_때의_새_이동이_끊는다() {
        val now = 100_000L
        val live = now - 3_000
        assertEquals(ExternalLinks.Chain.START, ExternalLinks.chainStep(gesture = true, redirect = false, startedAt = 0, now = now))
        assertEquals(ExternalLinks.Chain.START, ExternalLinks.chainStep(true, false, live, now), "누르면 새 사슬")
        assertEquals(ExternalLinks.Chain.KEEP, ExternalLinks.chainStep(gesture = false, redirect = true, startedAt = 0, now = now))
        assertEquals(ExternalLinks.Chain.KEEP, ExternalLinks.chainStep(true, true, live, now), "넘겨주기는 사슬을 시작한 곳을 바꾸지 않는다")
        // 사슬 안(10초)의 누르지 않은 새 이동 — 누름 뒤 스크립트의 location.href, 누른 팝업의 첫 이동 — 은 잇는다.
        assertEquals(ExternalLinks.Chain.KEEP, ExternalLinks.chainStep(false, false, live, now))
        // 표가 없거나 지났으면 끊는다.
        assertEquals(ExternalLinks.Chain.BREAK, ExternalLinks.chainStep(false, false, 0, now))
        assertEquals(ExternalLinks.Chain.BREAK, ExternalLinks.chainStep(false, false, now - ExternalLinks.CHAIN_MS - 1, now))
        assertEquals(ExternalLinks.Chain.BREAK, ExternalLinks.chainStep(false, false, now + 5, now), "거꾸로 간 시계")
    }

    @Test
    fun 사슬_안의_스크립트_이동의_넘겨주기는_묻고_누름_없이_시작한_302_사슬은_막는다() {
        // 표를 탭처럼 굴린다 — shouldOverrideUrlLoading 이 하는 일(PageClients)을 순수하게 옮긴 것. 여기서는 넘겨주기(redirect)가 intent: 로
        // 가는 홉이고 나머지는 https 의 홉이다(웹 홉은 묻는 데까지 가지 않는다).
        fun asks(start: Long, steps: List<Triple<Boolean, Boolean, Long>>): List<Boolean> {
            var mark = start
            return steps.map { (gesture, redirect, now) ->
                when (ExternalLinks.chainStep(gesture, redirect, mark, now)) {
                    ExternalLinks.Chain.START -> mark = now
                    ExternalLinks.Chain.KEEP -> Unit
                    ExternalLinks.Chain.BREAK -> mark = 0
                }
                val ask = redirect && ExternalLinks.mayAsk(true, gesture, redirect, mark, now)
                if (ask) mark = 0 // 물었으면 사슬을 다 쓴다(PageClient)
                ask
            }
        }
        fun run(start: Long, steps: List<Triple<Boolean, Boolean, Long>>): Pair<Long, Boolean> = 0L to asks(start, steps).last()
        // 누름(1,000) → 스크립트가 location.href 로 https 에(2,000 — 누름 없음) → 302 로 intent:(2,500): 묻는다.
        assertTrue(run(0, listOf(Triple(true, false, 1_000L), Triple(false, false, 2_000L), Triple(false, true, 2_500L))).second)
        // 누른 팝업(표를 openWindow 가 1,000 에 적었다) → 첫 이동(누름 없음) → 302 로 intent:: 묻는다.
        assertTrue(run(1_000, listOf(Triple(false, false, 1_200L), Triple(false, true, 1_400L))).second)
        // 누름 없이 시작한 이동(표 없음) → 302 로 intent:: 묻지 않는다(감사가 짚은 길).
        assertFalse(run(0, listOf(Triple(false, false, 1_000L), Triple(false, true, 1_500L))).second)
        // 누름 뒤 10초가 지나 스크립트가 이동 → 302: 묻지 않는다.
        assertFalse(run(0, listOf(Triple(true, false, 1_000L), Triple(false, false, 1_000L + ExternalLinks.CHAIN_MS + 1), Triple(false, true, 12_500L))).second)
        // 눌러 들어간 쪽이 500 ms 마다 스크립트 이동 → 302 → intent: 를 되풀이해도 한 번만 묻는다.
        val spam = mutableListOf(Triple(true, false, 1_000L))
        for (k in 1..18) {
            spam += Triple(false, false, 1_000L + k * 500)
            spam += Triple(false, true, 1_000L + k * 500 + 50)
        }
        assertEquals(1, asks(0, spam).count { it }, "한 사슬에서 한 번")
        // 사슬 안이라도 누르지 않은 이동이 곧바로 다른 앱 고리면 묻지 않는다(그 이동의 넘겨주기만 묻는다).
        assertFalse(ExternalLinks.mayAsk(true, gesture = false, redirect = false, startedAt = 1_000, now = 2_000))
    }

    @Test
    fun 다른_앱_창의_제목은_거쳐_온_호스트를_다를_때만_적는다() {
        assertEquals("b.test", ExternalLinks.viaHost("a.test", "b.test"))
        assertNull(ExternalLinks.viaHost("a.test", "A.TEST"))
        assertNull(ExternalLinks.viaHost("a.test", ""))
        val client = body(source("browser/PageClients.kt"), "override fun shouldOverrideUrlLoading(")
        assertTrue(client.contains("tab.userNavLastHost = PageDialogs.hostOf(url.toString())"), "웹 홉마다 적는다")
        val ask = client.indexOf("host.askExternal(tab, url.toString())")
        assertTrue(client.lastIndexOf("tab.userNavAt = 0", ask) > client.indexOf("ExternalLinks.mayAsk("), "물었으면 사슬을 다 쓴다")
        assertTrue(client.contains("tab.jsDialogs.pressedTo(tab.userNavHost, PageDialogs.hostOf(url.toString()))"), "눌러 다른 사이트로")
        val confirm = body(source("browser/BrowserActivity.kt"), "private fun confirmExternal(")
        assertTrue(confirm.contains("ExternalLinks.viaHost(from, it.userNavLastHost)"))
        assertTrue(confirm.contains("R.string.external_title_via"))
        assertTrue(confirm.indexOf("if (externalDialog?.isShowing == true)") in 0 until confirm.indexOf("AlertDialog.Builder"), "떠 있는 동안 새로 묻지 않는다")
        assertTrue(confirm.contains(".setOnDismissListener { externalDialog = null }"))
    }

    @Test
    fun 사용자가_연_주소는_모두_userLoad_로_사슬의_표를_적는다() {
        val activity = source("browser/BrowserActivity.kt")
        val user = body(activity, "private fun userLoad(")
        assertTrue(user.contains("markUserNavigation(tab, url)") && user.contains("load(tab, url)"))
        val mark = body(activity, "private fun markUserNavigation(")
        assertTrue(mark.contains("tab.userNavAt = SystemClock.elapsedRealtime()"))
        assertTrue(mark.contains("tab.jsDialogs.userNavigated()"), "사용자가 고른 JS 막기를 푼다")
        assertTrue(body(activity, "private fun navigateTo(").contains("userLoad(tab, url)"), "주소창·시작 화면")
        assertTrue(body(activity, "private fun openInNewTab(").contains("userLoad(tab, url)"), "새 탭에서 열기")
        assertTrue(activity.contains("DownloadCenter.takePageToOpen()?.let { url -> userLoad(newTab(select = true), url) }"), "알림의 원래 페이지 열기")
        val result = activity.substring(activity.indexOf("if (requestCode == REQ_LIBRARY)"))
        assertTrue(result.substring(0, result.indexOf("return")).contains("userLoad(target, url)"), "북마크·방문 기록")
        // 표 없는 load( 는 넷뿐이다 — userLoad 자신, 세션 되살리기, 다른 앱이 없을 때의 대신 열 주소, 로컬 망 권한 뒤 그 탭이 묻던 주소 다시 열기. 새 길이 load( 를 직접 부르면 여기서 깨진다
        // (사용자가 연 주소면 userLoad 를, 쪽이 연 것이면 이 목록에 더하고 까닭을 적는다).
        val calls = Regex("(?<![A-Za-z.])load\\(([^()]*)\\)").findAll(activity).map { it.groupValues[1] }.filter { ":" !in it }.toList()
        assertEquals(listOf("tab, tab.url", "tab, url", "tab, url", "target, fallback"), calls.sorted(), "표 없는 load( 를 부르는 곳")
        assertTrue(body(activity, "private fun openExternalApp(").contains("load(target, fallback)"))
        assertTrue(body(activity, "private fun reopenAfterLocalNetworkGrant(").contains("load(tab, url)"), "권한 창 뒤 다시 열기")
        // 사용자가 고른 새로 고침·다시 시도도 사용자 이동이다.
        val reload = body(activity, "private fun userReload(")
        assertTrue(reload.contains("markUserNavigation(") && reload.contains("reloadTab(tab)"))
        assertTrue(activity.contains("if (tab.loading) tab.webView?.stopLoading() else userReload(tab)"), "막대의 단추")
        assertTrue(activity.contains("trace(\"pull refresh tab=${'$'}{tab.id}\")\n            userReload(tab)"), "당겨서 새로 고침")
        // 덮개의 다시 시도 — 로컬 망 권한으로 막힌 것이면 권한을 청하고 돌아가고, 아니면 사용자 이동으로 다시 연다.
        val retry = activity.substring(activity.indexOf("trace(\"cover retry tab=${'$'}{tab.id}\")"))
        assertTrue(retry.substring(0, retry.indexOf("\n        }")).trimEnd().endsWith("userReload(tab)"), "덮개의 다시 시도")
    }

    @Test
    fun 다른_앱으로_열기의_배선은_탭을_넘기고_지금_탭이_아니면_묻지_않는다() {
        val client = body(source("browser/PageClients.kt"), "override fun shouldOverrideUrlLoading(")
        assertTrue(client.contains("ExternalLinks.chainStep(request.hasGesture(), request.isRedirect, tab.userNavAt, now)"))
        assertTrue(client.contains("ExternalLinks.mayAsk(request.isForMainFrame, request.hasGesture(), request.isRedirect, tab.userNavAt, now)"))
        assertTrue(client.contains("host.askExternal(tab, url.toString())"))
        assertFalse(client.contains("request.hasGesture() || request.isRedirect"), "예전 판정")
        // 사슬의 표는 웹 스킴의 이동에도 적는다 — 그래서 웹 스킴이면 돌아가기 전에 본다.
        assertTrue(client.indexOf("chainStep(") < client.indexOf("if (ExternalLinks.isWebScheme(url)) return false"))
        val activity = source("browser/BrowserActivity.kt")
        val ask = body(activity, "override fun askExternal(")
        assertTrue(ask.contains("if (tab != current"))
        assertTrue(body(activity, "private fun confirmExternal(").contains("R.string.external_title_from"))
        val open = body(activity, "private fun openExternalApp(")
        assertTrue(open.contains("if (target != null && target in tabs) load(target, fallback)"), "대신 열 주소는 청한 탭에")
        assertTrue(body(activity, "private fun navigateTo(").contains("userLoad(tab, url)"), "주소창도 사슬을 연다")
        assertTrue(body(activity, "override fun openWindow(").contains("if (userGesture)"), "누른 팝업도")
    }

    // ── 26. HTTP 인증 ─────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun 사이트_인증은_주_문서와_같은_사이트일_때만_묻는다() {
        val docs = listOf("https://www.example.com/a", null, "", "https://login.example.com/start")
        assertTrue(PageDialogs.siteLoginAllowed("example.com", docs))
        assertTrue(PageDialogs.siteLoginAllowed("files.example.com", docs), "같은 등록 도메인의 다른 이름")
        assertTrue(PageDialogs.siteLoginAllowed("WWW.Example.COM.", docs), "대소문자·끝의 점")
        assertFalse(PageDialogs.siteLoginAllowed("evil.test", docs), "쪽 안의 남의 그림·틀")
        assertFalse(PageDialogs.siteLoginAllowed("example.com.evil.test", docs))
        assertFalse(PageDialogs.siteLoginAllowed("", docs))
        assertFalse(PageDialogs.siteLoginAllowed("example.com", listOf(null, "")), "주 문서를 모른다")
        // 여는 중인 주 문서(다른 사이트로 가는 탐색의 401)도 주 문서다.
        assertTrue(PageDialogs.siteLoginAllowed("intranet.test", listOf("https://news.example/", "https://intranet.test/")))
        assertTrue(PageDialogs.siteLoginAllowed("a.co.kr", listOf("https://www.a.co.kr/")))
        assertFalse(PageDialogs.siteLoginAllowed("b.co.kr", listOf("https://www.a.co.kr/")), "두 단계 접미사")
        assertTrue(PageDialogs.siteLoginAllowed("10.0.0.5", listOf("http://10.0.0.5:8080/")), "IP")
        assertFalse(PageDialogs.siteLoginAllowed("10.0.0.6", listOf("http://10.0.0.5/")))
    }

    @Test
    fun 영역_이름은_다듬고_줄여_따옴표로_싼다() {
        assertEquals("‘Admin area’", PageDialogs.quotedRealm("  Admin\narea "))
        assertEquals("", PageDialogs.quotedRealm(" \u0007 "))
        assertEquals("‘abc’", PageDialogs.quotedRealm("a\u202Eb\u2066c"), "방향 제어 문자를 뺀다")
        val long = PageDialogs.quotedRealm("x".repeat(500))
        assertEquals("‘" + "x".repeat(PageDialogs.REALM_MAX) + "…’", long)
        assertEquals("‘" + "y".repeat(PageDialogs.REALM_MAX) + "’", PageDialogs.quotedRealm("y".repeat(PageDialogs.REALM_MAX)), "딱 상한")
    }

    @Test
    fun 인증_창의_배선은_지금_탭과_사이트를_보고_중계의_407_은_그대로다() {
        val client = source("browser/PageClients.kt")
        val auth = body(client, "override fun onReceivedHttpAuthRequest(")
        assertTrue(auth.contains("host.network.isRelayChallenge(relay, authHost, realm)"), "중계의 407 은 먼저, 그대로")
        assertTrue(auth.contains("host.askSiteLogin(tab, authHost, realm, handler)"))
        val ask = body(source("browser/BrowserActivity.kt"), "override fun askSiteLogin(")
        assertTrue(ask.contains("tab != current"))
        assertTrue(ask.contains("PageDialogs.siteLoginAllowed(host, mainDocuments)"))
        assertTrue(ask.contains("handler.cancel()"))
        assertTrue(ask.contains("PageDialogs.quotedRealm(realm)"))
    }

    // ── 28. 내려받기 확인 창 ──────────────────────────────────────────────────────────────────────────────────

    @Test
    fun 내려받기_창은_지금_탭에만_뜨고_보내는_곳을_적는다() {
        val activity = source("browser/BrowserActivity.kt")
        val download = body(activity, "private fun onDownload(")
        val deferred = download.indexOf("if (tab != current)")
        assertTrue(deferred >= 0 && deferred < download.indexOf("AlertDialog.Builder"), "뒤의 탭이면 창 전에 알림 줄로")
        assertTrue(deferred < download.indexOf("onBlobDownload("), "blob 도")
        assertTrue(download.contains("messages.show(getString(R.string.download_background"))
        assertTrue(download.contains("R.string.download_detail, name, size, downloadSource(tab, url)"))
        val blob = body(activity, "private fun onBlobDownload(")
        assertTrue(blob.contains("R.string.download_detail, name, size, downloadSource(tab, url)"))
        assertTrue(blob.contains("bridge.declineBlob(offer)"), "묻는 사이 탭을 바꾸면 거둔다")
        assertTrue(body(activity, "private fun downloadSource(").contains("PageBridge.blobOriginHost(url)"), "blob 은 안쪽 출처")
        val strings = File("src/main/res/values/strings.xml").readText()
        assertTrue(strings.contains("<string name=\"download_detail\">%1\$s\\n%2\$s\\n보내는 곳: %3\$s</string>"))
    }

    @Test
    fun 뒤의_탭의_내려받기와_로그인은_그_탭을_고를_때까지_한_번만_알린다() {
        val activity = source("browser/BrowserActivity.kt")
        val download = body(activity, "private fun onDownload(")
        assertTrue(download.contains("val first = tab.pendingDownload == null"))
        assertTrue(download.contains("if (!first) return"), "두 번째부터는 알림 줄을 다시 띄우지 않고 마지막 것만 둔다")
        assertTrue(download.indexOf("tab.pendingDownload = {") < download.indexOf("if (!first) return"))
        val select = body(activity, "private fun select(")
        assertTrue(select.contains("tab.pendingDownload = null") && select.contains("tab.authNoticed = false"), "고르면 버리고 다시 알릴 수 있게")
        val login = body(activity, "override fun askSiteLogin(")
        assertTrue(login.contains("tab != current && sameSite && !tab.authNoticed"), "같은 사이트의 뒤 탭만, 한 번")
        assertTrue(login.contains("R.string.login_background"))
        assertTrue(login.contains("if (live) reloadTab(tab)"), "누르면 그 탭으로 가서 다시 불러 묻는다 — 접힌 탭은 고르기가 이미 다시 연다")
        assertTrue(login.indexOf("val live = tab.webView != null && !tab.crashed") < login.indexOf("select(tab)"))
        assertTrue(login.indexOf("handler.cancel()") < login.indexOf("messages.show("), "취소는 그대로 — 알림만 더한다")
    }

    @Test
    fun 커밋되지_않고_끝난_주_문서_이동의_주소는_인증_판정에서_뺀다() {
        val activity = source("browser/BrowserActivity.kt")
        val i = activity.indexOf("tab.abortedFrom = if (committed) null else from")
        assertTrue(i >= 0)
        val after = activity.substring(i, i + 900)
        assertTrue(after.contains("if (!committed && tab.lastNavigation === navigation)"), "그새 다음 이동이 시작했으면(같은 주소라도) 지우지 않는다")
        assertTrue(after.contains("if (tab.mainUrl == from || tab.mainUrl == navigation.url) tab.mainUrl = \"\""), "그 이동의 것일 때만 지운다")
        assertTrue(activity.contains("origins[navigation] = navigation.url\n                    tab.redirectUrl = null\n                    tab.lastNavigation = navigation"))
        assertTrue(after.contains("if (tab.redirectUrl == navigation.url) tab.redirectUrl = null"))
    }

    // ── 29. JS 대화상자 ───────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun JS_대화상자는_짧은_사이에_거듭_띄우면_막고_다른_호스트로_가면_처음부터() {
        val gate = PageDialogs.JsGate()
        var t = 1_000L
        repeat(PageDialogs.JS_MAX_IN_WINDOW) {
            assertEquals(PageDialogs.JsDecision.SHOW, gate.decide("a.test", t))
            t += 500
        }
        assertEquals(PageDialogs.JsDecision.BLOCKED_NOW, gate.decide("a.test", t), "넘으면 막기 시작 — 한 번 알린다")
        assertEquals(PageDialogs.JsDecision.BLOCKED, gate.decide("a.test", t + 100))
        assertEquals(PageDialogs.JsDecision.BLOCKED, gate.decide("a.test", t + 60_000), "같은 사이트에 있는 동안(다시 불러도) 막는다")
        assertEquals(PageDialogs.JsDecision.SHOW, gate.decide("b.test", t + 60_000), "다른 사이트로 가면 처음부터")
        assertEquals(PageDialogs.JsDecision.SHOW, gate.decide("a.test", t + 60_001), "돌아와도 처음부터")
    }

    @Test
    fun JS_대화상자의_셈은_사이트로_해서_하위_이름으로_옮겨_다녀도_처음부터가_아니다() {
        val gate = PageDialogs.JsGate()
        assertEquals(PageDialogs.JsDecision.SHOW, gate.decide("a1.evil.test", 0))
        assertEquals(PageDialogs.JsDecision.SHOW, gate.decide("a2.evil.test", 1))
        assertEquals(PageDialogs.JsDecision.SHOW, gate.decide("A3.Evil.Test.", 2))
        assertEquals(PageDialogs.JsDecision.BLOCKED_NOW, gate.decide("a4.evil.test", 3), "와일드카드 이름으로 옮겨도 같은 셈")
        assertEquals(PageDialogs.JsDecision.BLOCKED, gate.decide("evil.test", 4))
        // 두 단계 접미사는 그 아래 이름이 사이트다.
        val kr = PageDialogs.JsGate()
        repeat(3) { kr.decide("www.a.co.kr", it.toLong()) }
        assertEquals(PageDialogs.JsDecision.SHOW, kr.decide("www.b.co.kr", 5), "다른 사이트")
    }

    @Test
    fun 사용자가_고른_막기는_사이트를_옮겨도_사용자가_시작한_다음_이동까지_간다() {
        val gate = PageDialogs.JsGate()
        assertEquals(PageDialogs.JsDecision.SHOW, gate.decide("a.test", 0))
        gate.block()
        assertEquals(PageDialogs.JsDecision.BLOCKED, gate.decide("a.test", 100_000), "시간이 지나도")
        assertEquals(PageDialogs.JsDecision.BLOCKED, gate.decide("other.test", 100_001), "쪽이 다른 사이트로 옮겨 가도")
        gate.userNavigated()
        assertEquals(PageDialogs.JsDecision.SHOW, gate.decide("other.test", 100_002), "사용자가 이동을 시작하면 푼다")
        // 저절로 막은 것도 사용자가 시작한 이동(같은 사이트로 다시 열기·새로 고침)이면 푼다 — 쪽이 다시 거듭 띄우면 다시 막는다.
        val auto = PageDialogs.JsGate()
        repeat(4) { auto.decide("a.test", it.toLong()) }
        assertEquals(PageDialogs.JsDecision.BLOCKED, auto.decide("a.test", 10))
        auto.userNavigated()
        repeat(3) { assertEquals(PageDialogs.JsDecision.SHOW, auto.decide("a.test", 20L + it)) }
        assertEquals(PageDialogs.JsDecision.BLOCKED_NOW, auto.decide("a.test", 30))
        auto.unblock()
        assertEquals(PageDialogs.JsDecision.SHOW, auto.decide("a.test", 31), "다시 허용")
    }

    @Test
    fun 사용자가_고른_막기는_눌러_다른_사이트로_가면_풀리고_같은_사이트나_스크립트_이동이면_그대로() {
        val gate = PageDialogs.JsGate()
        gate.block()
        gate.pressedTo("shop.a.test", "www.a.test")
        assertEquals(PageDialogs.JsDecision.BLOCKED, gate.decide("www.a.test", 1), "같은 사이트 안")
        gate.pressedTo("www.a.test", "")
        assertEquals(PageDialogs.JsDecision.BLOCKED, gate.decide("www.a.test", 2), "호스트 없는 곳(intent: 등)")
        // 스크립트가 다른 사이트로 옮겨 간 것(pressedTo 를 부르지 않는다)은 그대로 막는다.
        assertEquals(PageDialogs.JsDecision.BLOCKED, gate.decide("bank.test", 3))
        gate.pressedTo("www.a.test", "bank.test")
        assertEquals(PageDialogs.JsDecision.SHOW, gate.decide("bank.test", 4), "눌러 간 다른 사이트의 confirm 은 띄운다")
    }

    @Test
    fun JS_대화상자의_셈은_창_밖의_것을_잊고_사용자가_막고_다시_허용할_수_있다() {
        val gate = PageDialogs.JsGate()
        assertEquals(PageDialogs.JsDecision.SHOW, gate.decide("a.test", 0))
        assertEquals(PageDialogs.JsDecision.SHOW, gate.decide("a.test", 1))
        assertEquals(PageDialogs.JsDecision.SHOW, gate.decide("a.test", 2))
        // 창(JS_WINDOW_MS)이 지나면 앞의 것은 세지 않는다.
        assertEquals(PageDialogs.JsDecision.SHOW, gate.decide("a.test", PageDialogs.JS_WINDOW_MS + 2))
        assertEquals(PageDialogs.JsDecision.SHOW, gate.decide("a.test", PageDialogs.JS_WINDOW_MS * 3))
        gate.block()
        assertEquals(PageDialogs.JsDecision.BLOCKED, gate.decide("a.test", PageDialogs.JS_WINDOW_MS * 3 + 1), "사용자가 막았다")
        gate.unblock()
        assertEquals(PageDialogs.JsDecision.SHOW, gate.decide("a.test", PageDialogs.JS_WINDOW_MS * 3 + 3))
        // 거꾸로 간 시계 — 앞의 기록을 버린다(막히지 않는다).
        val back = PageDialogs.JsGate()
        repeat(3) { back.decide("c.test", 50_000) }
        assertEquals(PageDialogs.JsDecision.SHOW, back.decide("c.test", 10))
    }

    @Test
    fun 막는_동안_떠나기_확인은_떠나게_두고_글은_다듬는다() {
        assertTrue(PageDialogs.skipConfirms(PageDialogs.JsKind.BEFORE_UNLOAD))
        assertFalse(PageDialogs.skipConfirms(PageDialogs.JsKind.ALERT))
        assertFalse(PageDialogs.skipConfirms(PageDialogs.JsKind.CONFIRM))
        assertFalse(PageDialogs.skipConfirms(PageDialogs.JsKind.PROMPT))
        assertEquals("a\nb\tc", PageDialogs.cleanMessage("a\nb\tc\u0000"))
        assertEquals("abc", PageDialogs.cleanMessage("a\u202Eb\u200Fc"), "방향 제어 문자")
        val long = PageDialogs.cleanMessage("z".repeat(5_000))
        assertEquals(PageDialogs.MESSAGE_MAX + 1, long.length)
        assertTrue(long.endsWith("…"))
        assertEquals("😀", PageDialogs.cleanMessage("😀"), "BMP 밖 글자")
    }

    @Test
    fun JS_대화상자는_넷_다_화면이_받고_지금_탭이_아니면_취소한다() {
        val chrome = source("browser/PageClients.kt")
        for (name in listOf("onJsAlert", "onJsConfirm", "onJsPrompt", "onJsBeforeUnload")) {
            val f = body(chrome, "override fun $name(")
            assertTrue(f.contains("host.jsDialog(tab, PageDialogs.JsKind."), name)
            assertTrue(f.contains("return true"), "$name — 늘 처리한다(WebView 의 기본 창을 띄우지 않는다)")
        }
        val activity = source("browser/BrowserActivity.kt")
        val js = body(activity, "override fun jsDialog(")
        val refused = js.indexOf("if (tab != current")
        assertTrue(refused >= 0 && refused < js.indexOf("tab.jsDialogs.decide("))
        assertTrue(js.contains("result.cancel()"))
        assertTrue(js.contains("PageDialogs.JsDecision.BLOCKED_NOW"))
        // 창은 플랫폼 AlertDialog — 제목에 청한 틀의 호스트, '이 쪽의 창 막기', 어떤 길로 닫혀도 결과를 끝낸다.
        val show = activity.substring(activity.indexOf("private fun showJsDialog("), activity.indexOf("private fun askNotificationPermission("))
        assertTrue(show.contains("AlertDialog.Builder(this)"))
        assertTrue(show.contains("getString(R.string.js_title, from)"))
        assertTrue(show.contains("R.string.js_block"))
        assertTrue(show.contains("setOnDismissListener"))
        assertTrue(show.contains("fun settle(") && !show.contains("finish"), "지역 함수는 settle — Activity.finish 와 헷갈리지 않게")
        assertTrue(show.contains("PageDialogs.cleanMessage(message)"))
    }

    // ── 27. 새 탭에서 열기·세션 ──────────────────────────────────────────────────────────────────────────────

    @Test
    fun 새_탭에서_열기와_세션은_http_s_만() {
        for (url in listOf("https://a.test/", "http://a.test/x", "HTTPS://A.TEST/")) assertTrue(ExternalLinks.opensInNewTab(url), url)
        for (url in listOf("javascript:alert(1)", "data:text/html,x", "blob:https://a.test/1", "about:blank", "intent://x#Intent;end", "httpx://a", "")) {
            assertFalse(ExternalLinks.opensInNewTab(url), url)
        }
        assertEquals("https://a.test/", SessionStore.savable("https://a.test/"))
        for (url in listOf("javascript:alert(1)", "blob:https://a.test/1", "data:text/plain,x", "about:blank", "")) assertEquals("", SessionStore.savable(url), url)
        assertEquals("", SessionStore.savable("https://a.test/" + "q".repeat(SessionStore.MAX_URL)), "8 KB 넘음")
        val activity = source("browser/BrowserActivity.kt")
        assertTrue(body(activity, "private fun linkItems(").contains("if (ExternalLinks.opensInNewTab(url))"))
        assertTrue(body(activity, "private fun imageItems(").contains("val web = ExternalLinks.opensInNewTab(src)"))
        assertTrue(body(activity, "private fun saveSessionNow(").contains("SessionStore.savable("))
        assertTrue(source("browser/SessionStore.kt").contains("Saved(savable(o.optString(\"url\"))"), "옛 파일도")
    }

    // ── 30. 광고 이름 모으기 ─────────────────────────────────────────────────────────────────────────────────

    @Test
    fun 이름_모으기는_긴_이름을_건너뛰고_큰_답을_버리고_일꾼에서_읽는다() {
        assertTrue(PageNames.COLLECT.contains("r=/^[-_A-Za-z0-9]{1,${PageNames.MAX_NAME}}$/"), "이름 꼴")
        assertTrue(PageNames.COLLECT.contains("r.test(x.id)") && PageNames.COLLECT.contains("r.test(y)"))
        assertTrue(PageNames.COLLECT.contains("k<20000&&n<${PageNames.SCRIPT_BUDGET}"), "요소마다")
        assertTrue(PageNames.COLLECT.contains("j<l.length&&n<${PageNames.SCRIPT_BUDGET}"), "클래스마다(요소 하나가 클래스 수만 개를 가져도)")
        assertTrue(PageNames.isName("ad-slot_1"))
        assertTrue(PageNames.isName("x".repeat(PageNames.MAX_NAME)))
        for (bad in listOf("", "x".repeat(PageNames.MAX_NAME + 1), "한글", "a\"b", "a b", "a\\b", "a" + Char(1))) assertFalse(PageNames.isName(bad), bad)
        // 정직한 쪽의 답은 버려지지 않는다 — 이름 글자 합 + 이름마다 따옴표 둘·쉼표 하나, 그리고 겉.
        assertTrue(PageNames.SCRIPT_BUDGET + PageNames.MAX_NAME + (8_000 + 4_000) * 3 + 32 <= PageNames.MAX_RESULT_CHARS)
        assertTrue(PageNames.COLLECT.contains("Object.create(null)"))
        assertFalse(PageNames.COLLECT.contains("\\"), "역슬래시 없음")
        assertTrue(PageNames.accepts("{}"))
        assertTrue(PageNames.accepts("x".repeat(PageNames.MAX_RESULT_CHARS)))
        assertFalse(PageNames.accepts("x".repeat(PageNames.MAX_RESULT_CHARS + 1)))
        assertFalse(PageNames.accepts(null))
        val activity = source("browser/BrowserActivity.kt")
        val collect = body(activity, "private fun adCollect(")
        val gate = collect.indexOf("PageNames.accepts(result)")
        val worker = collect.indexOf("namesWorker.execute {")
        val parse = collect.indexOf("parseNames(result)")
        assertTrue(gate in 0 until worker && worker < parse, "답의 크기를 먼저 보고, 읽기는 일꾼에서")
        assertTrue(collect.indexOf("main.post {") > parse, "결과는 메인 스레드로")
        val parseNames = activity.substring(activity.indexOf("private fun parseNames("))
        assertTrue(parseNames.substring(0, parseNames.indexOf("catch (")).contains(".filter(PageNames::isName)"), "앱도 같은 꼴로 거른다")
        assertTrue(body(activity, "override fun onDestroy(").contains("namesWorker.shutdownNow()"))
    }

    // ── 19. blob 바꿔치기 ────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun blob_주소에서_출처를_뽑는다() {
        assertEquals("https://a.example", PageBridge.blobOrigin("blob:https://a.example/3f1c-uuid"))
        assertEquals("https://a.example", PageBridge.blobOrigin("BLOB:HTTPS://A.Example:443/x"), "대소문자·기본 포트")
        assertEquals("http://a.example:8080", PageBridge.blobOrigin("blob:http://a.example:8080/x"))
        assertEquals("https://[::1]:8443", PageBridge.blobOrigin("blob:https://[::1]:8443/x"))
        assertEquals("https://a.example", PageBridge.blobOrigin("blob:https://a.example"))
        assertNull(PageBridge.blobOrigin("blob:null/3f1c"), "불투명한 출처")
        assertNull(PageBridge.blobOrigin("https://a.example/x"), "blob 이 아니다")
        assertNull(PageBridge.blobOrigin("blob:https://u@a.example/x"), "사용자 정보")
        assertNull(PageBridge.blobOrigin("blob:https://a.example\\b.example/x"), "역슬래시")
        assertNull(PageBridge.blobOrigin("blob:https://a.example:99999/x"), "포트")
        assertNull(PageBridge.blobOrigin("blob:https://a.example:x/y"))
        assertNull(PageBridge.blobOrigin("blob:https:///x"), "빈 호스트")
        assertNull(PageBridge.blobOrigin("blob:1ab://a/x"), "스킴")
        assertEquals("a.example", PageBridge.blobOriginHost("blob:https://a.example:8443/x"))
        assertEquals("[::1]", PageBridge.blobOriginHost("blob:https://[::1]/x"))
        assertEquals("", PageBridge.blobOriginHost("blob:null/x"))
    }

    @Test
    fun 틀의_출처는_같은_꼴로_적고_blob_은_같은_출처의_틀에만_묻는다() {
        assertEquals("https://a.example", PageBridge.originKey("HTTPS", "A.example", -1))
        assertEquals("https://a.example", PageBridge.originKey("https", "a.example", 443))
        assertEquals("http://a.example:8443", PageBridge.originKey("http", "a.example", 8443))
        assertEquals("https://[::1]", PageBridge.originKey("https", "[::1]", -1))
        assertEquals("https://[::1]", PageBridge.originKey("https", "::1", -1))
        assertNull(PageBridge.originKey(null, null, -1), "불투명한 출처(샌드박스 틀)")
        assertNull(PageBridge.originKey("https", "", -1))
        val frames = listOf(
            "top" to "https://a.example",
            "ad" to "https://ads.test",
            "same" to "https://a.example",
            "sub" to "https://sub.a.example",
            "port" to "https://a.example:8443",
            "opaque" to null,
        )
        assertEquals(listOf("top", "same"), PageBridge.blobFrames(frames, "blob:https://a.example/1"), "같은 출처만 — 같은 사이트의 다른 이름도 아니다")
        assertEquals(listOf("ad"), PageBridge.blobFrames(frames, "blob:https://ads.test/2"))
        assertEquals(emptyList(), PageBridge.blobFrames(frames, "blob:null/3"))
        assertEquals(emptyList(), PageBridge.blobFrames(frames, "blob:https://b.example/4"))
    }

    @Test
    fun blob_의_배선은_출처를_보고_갈고리는_그_출처에만_건다() {
        val bridge = source("browser/PageBridge.kt")
        val find = body(bridge, "fun findBlob(")
        assertTrue(find.contains("blobFrames("))
        assertFalse(find.contains("frames.values.forEach { post(it.proxy, ask) }"), "모든 틀에 묻지 않는다")
        val start = body(bridge, "private fun onBlobStart(")
        assertTrue(start.contains("origin != req.origin"), "답의 출처를 다시 본다")
        assertTrue(body(bridge, "private fun onBlobNone(").contains("if (origin != req.origin) return"))
        assertTrue(body(bridge, "private fun onBlobChunk(").contains("if (origin != t.offer.origin) return"))
        val arm = body(bridge, "fun armBlob(")
        assertTrue(arm.contains("addHook(view, BridgeScripts.BLOB_HOOK, token, setOf(origin))"))
        assertFalse(arm.contains("setOf(\"*\")"))
        assertTrue(body(bridge, "fun install(").contains("addHook(view, BridgeScripts.BLOB_HOOK, token, setOf(it))"), "새 WebView 에도 그 출처에만")
        assertTrue(body(bridge, "private fun onHello(").contains("frameOrigin == blobOrigin"), "blob-arm 도 같은 출처의 틀에만")
        val hook = body(source("browser/BrowserActivity.kt"), "private fun offerBlobHook(")
        assertTrue(hook.contains("bridge.armBlob(view, Request.hostOf(tab.committedUrl), url)"))
        // 출처를 읽을 수 없는 blob(blob:null/…)은 묻지 않고, 갈고리를 걸지 못해도 받지 못한다고 알린다.
        val opaque = hook.indexOf("PageBridge.blobOrigin(url) == null")
        assertTrue(opaque in 0 until hook.indexOf("AlertDialog.Builder"))
        assertEquals(2, Regex("R.string.download_blob_unsupported").findAll(hook).count())
    }
}
