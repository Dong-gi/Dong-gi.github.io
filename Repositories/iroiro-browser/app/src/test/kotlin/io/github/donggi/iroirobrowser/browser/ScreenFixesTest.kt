package io.github.donggi.iroirobrowser.browser

import io.github.donggi.iroirobrowser.proxy.NetworkPath.Phase
import io.github.donggi.iroirobrowser.ui.Ui
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 2026-11-30 검토가 남긴 후보 가운데 브라우저 화면과 가로채기·녹화의 고침. 판단은 순수 함수로 떼어 여기서 보고(접을 탭·오류 쪽의 제목·넘길 수
 * 있는 주소·쓰기 대기의 상한), 화면(안드로이드)에 묶인 이음새는 [CrashGuardsTest] 처럼 **소스로** 박는다 — 고침을 되돌리면 깨진다.
 */
class ScreenFixesTest {

    private val main = File("src/main/kotlin/io/github/donggi/iroirobrowser")

    private fun source(path: String): String = File(main, path).readText().replace(Char(13).toString(), "")

    /** [head] 로 시작하는 함수의 몸 — 다음 함수의 머리(네 칸·여덟 칸 들여 쓴 `fun`) 앞까지. */
    private fun body(text: String, head: String): String {
        val start = text.indexOf(head)
        assertTrue(start >= 0, "$head 를 찾지 못했다")
        val next = Regex("(?m)^ {4}( {4})?(private |internal |override )?fun ").find(text, start + head.length)?.range?.first ?: text.length
        return text.substring(start, next)
    }

    private val activity by lazy { source("browser/BrowserActivity.kt") }

    private fun tab(id: Long, shown: Long, opener: Long? = null) = Tab(id, null).apply {
        lastShown = shown
        openerId = opener
    }

    private fun error(url: String) = PageError(url, PageErrors.Source.Certificate, Phase.OK, proxyOn = true, at = 0)

    // ── 살아 있는 탭 줄이기 ───────────────────────────────────────────────────────────────────────────────────

    @Test
    fun 지금_탭을_연_탭은_접지_않는다() {
        val opener = tab(1, shown = 10)
        val popup = tab(2, shown = 20, opener = 1)
        // 살아 있는 탭 수 1 — 새 창을 고르는 순간 연 탭이 접히면(WebView 가 사라지면) 새 창은 내용을 건네받지 못해 빈 탭이 된다.
        assertEquals(emptyList(), Tab.toFreeze(listOf(opener, popup), limit = 1, current = popup) { false })
        // 다른 탭으로 가면 그 둘 가운데 오래 안 본 것부터 접힌다.
        val other = tab(3, shown = 30)
        assertEquals(listOf(opener, popup), Tab.toFreeze(listOf(opener, popup, other), limit = 1, current = other) { false })
    }

    @Test
    fun 접을_탭은_넘는_만큼_오래_안_본_것부터_고르고_받는_중인_탭은_건너뛴다() {
        val a = tab(1, shown = 10)
        val b = tab(2, shown = 20)
        val c = tab(3, shown = 30)
        val d = tab(4, shown = 40)
        assertEquals(emptyList(), Tab.toFreeze(listOf(a, b, c), limit = 3, current = c) { false }, "상한 안")
        assertEquals(listOf(a), Tab.toFreeze(listOf(c, a, b, d), limit = 3, current = d) { false })
        assertEquals(listOf(a, b), Tab.toFreeze(listOf(a, b, c, d), limit = 2, current = d) { false })
        // 받는 중(뒤에서 재생·녹화·가로채기·blob 넘겨받기)이면 건너뛴다 — 다른 탭이 모두 그러면 아무것도 접지 않는다.
        assertEquals(listOf(b), Tab.toFreeze(listOf(a, b, c, d), limit = 3, current = d) { it == a })
        assertEquals(emptyList(), Tab.toFreeze(listOf(a, b, c, d), limit = 1, current = d) { true })
        // 화면이 그 판단으로 접는다 — blob 을 넘겨받는 탭도 쥔 것으로 친다.
        val trim = body(activity, "private fun trimLiveTabs(")
        assertTrue(trim.contains("Tab.toFreeze(tabs.filter { it.webView != null }, app.settings.liveTabs, current)"))
        assertTrue(trim.contains("it == bgTab || it.bridge?.holdsPage == true"))
        assertTrue(source("browser/PageBridge.kt").contains("val holdsPage: Boolean get() = busy || transfers.isNotEmpty()"))
    }

    @Test
    fun 되살리기_전에_다시_접혀도_접어_둔_기록을_잃지_않는다() {
        // 길을 기다리는 동안(되살리기가 미뤄졌다) 다시 접히면 빈 WebView 의 기록으로 덮지 않는다.
        val freeze = body(activity, "private fun freeze(")
        assertTrue(freeze.contains("val awaitingThaw = tab.frozen != null && tab.url == tab.committedUrl"))
        assertTrue(freeze.contains("if (!awaitingThaw) tab.frozen = if (view.saveState(state) != null) state else null"))
        // 고를 때는 놓지 않고, 실제로 되돌릴 때 놓는다.
        assertFalse(body(activity, "private fun select(").contains("tab.frozen = null"))
        val thaw = body(activity, "private fun thaw(")
        assertTrue(thaw.indexOf("if (tab.frozen !== state) return@whenReady") in 0 until thaw.indexOf("tab.frozen = null"))
        assertTrue(thaw.indexOf("tab.frozen = null") in 0 until thaw.indexOf("view.restoreState(state)"))
    }

    // ── 오류 쪽의 제목·덮개 ───────────────────────────────────────────────────────────────────────────────────

    @Test
    fun 열지_못한_주소_위의_제목은_그_주소의_제목으로_적지_않는다() {
        val t = Tab(1, null)
        t.url = "https://example.com/"
        assertFalse(t.errorOnUrl, "오류가 없다")
        t.error = error("https://example.com/")
        assertTrue(t.errorOnUrl, "그 주소의 오류 쪽이 떠 있다")
        // 앞 쪽이 남은 채 다른 주소의 오류(인증서)가 덮였으면 앞 쪽의 제목은 그대로 적는다.
        t.error = error("https://other.test/")
        assertFalse(t.errorOnUrl)
        assertFalse(Tab(2, null).errorOnUrl, "빈 탭")
        // 화면은 그 제목을 탭·세션·방문 기록에 적기 전에 그만둔다 — 다 연 뒤에 WebView 에 묻는 길도.
        val title = body(activity, "override fun onTitle(")
        assertTrue(title.indexOf("if (tab.errorOnUrl) return") in 0 until title.indexOf("tab.title = title"))
        assertTrue(title.indexOf("if (tab.errorOnUrl) return") in 0 until title.indexOf("app.library.retitle("))
        assertTrue(body(activity, "override fun onFinished(").contains("if (tab.title.isBlank() && !tab.errorOnUrl) tab.webView?.title"))
    }

    @Test
    fun 커밋되지_않은_오류의_덮개에서_뒤로_가기는_덮개만_걷는다() {
        val t = Tab(1, null)
        t.url = "https://a.test/"
        t.committedUrl = "https://a.test/"
        assertFalse(t.coversLivePage, "덮개가 없다")
        val e = error("https://b.test/")
        t.error = e
        assertTrue(t.coversLivePage, "앞 쪽이 덮개 아래에 그대로 있다")
        e.committed = true
        assertFalse(t.coversLivePage, "오류 쪽이 커밋됐다 — 뒤로 가면 앞 쪽이다")
        e.committed = false
        e.dismissed = true
        assertFalse(t.coversLivePage, "이미 걷었다")
        e.dismissed = false
        t.committedUrl = ""
        t.url = "https://b.test/"
        assertFalse(t.coversLivePage, "아래에 쪽이 없다(새 탭)")
        // WebView 의 뒤로 가기보다 먼저 본다.
        val back = body(activity, "private fun handleBack(")
        val at = back.indexOf("tab?.coversLivePage == true && errorCover.isShowing ->")
        assertTrue(at in 0 until back.indexOf("tab?.webView?.canGoBack() == true"))
        assertTrue(back.substring(at).contains("coverActions.dismiss()"))
    }

    // ── 다른 앱·클립보드에 넘기는 주소 ────────────────────────────────────────────────────────────────────────

    @Test
    fun 아주_긴_주소는_넘기지_않고_띄우다_난_런타임_예외는_잡는다() {
        assertTrue(Ui.canHandOff("https://example.com/"))
        assertTrue(Ui.canHandOff("a".repeat(Ui.MAX_HANDOFF_URL)))
        assertFalse(Ui.canHandOff("a".repeat(Ui.MAX_HANDOFF_URL + 1)))
        // 공유는 같은 글을 세 번쯤, 링크 복사는 두 번 싣는다(글자마다 2 바이트) — 바인더 한도(1 MB)의 절반을 넘지 않게.
        assertTrue(Ui.MAX_HANDOFF_URL.toLong() * 2 * 3 <= 512 * 1024)
        val share = body(activity, "private fun share(")
        assertTrue(share.indexOf("if (!Ui.canHandOff(url))") in 0 until share.indexOf("startActivity("))
        assertTrue(share.contains("catch (e: RuntimeException)"))
        val outside = body(activity, "private fun openOutside(")
        assertTrue(outside.indexOf("if (!Ui.canHandOff(url))") in 0 until outside.indexOf("startActivity("))
        assertTrue(outside.contains("catch (e: RuntimeException)"))
        assertFalse(outside.contains("catch (e: ActivityNotFoundException)"), "그것만 잡으면 TransactionTooLargeException 을 싼 런타임 예외가 앱을 죽인다")
        val copy = body(source("ui/Ui.kt"), "fun copyLink(")
        assertTrue(copy.indexOf("canHandOff(url) && try {") in 0 until copy.indexOf("setPrimaryClip("))
        assertTrue(copy.contains("catch (e: RuntimeException)"))
    }

    // ── 가로채기·녹화 ─────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun 초기_조각_꼴의_덩이도_쓰기_대기의_상한을_끝없이_넘지_못한다() {
        val max = CaptureSession.MAX_PENDING
        val hard = CaptureSession.MAX_PENDING_INIT
        assertTrue(hard > max)
        assertTrue(CaptureSession.accepts(0, max, init = false), "상한까지")
        assertFalse(CaptureSession.accepts(1, max, init = false), "넘으면 조각은 버린다")
        assertTrue(CaptureSession.accepts(max, 64L * 1024, init = true), "초기 조각은 넘겨도 받는다")
        assertTrue(CaptureSession.accepts(hard - 8, 8, init = true))
        // 8 바이트짜리 moov 를 앞에 붙인 덩이를 끝없이 넣어도 여기서 멈춘다.
        assertFalse(CaptureSession.accepts(hard - 7, 8, init = true))
        assertFalse(CaptureSession.accepts(hard, 8, init = true))
        // 버퍼의 수 — 아는 버퍼는 늘 받고 새 버퍼는 상한까지.
        assertTrue(CaptureSession.admits(CaptureSession.MAX_BUFFERS - 1, known = false))
        assertFalse(CaptureSession.admits(CaptureSession.MAX_BUFFERS, known = false))
        assertTrue(CaptureSession.admits(CaptureSession.MAX_BUFFERS, known = true))
        val sessions = source("browser/CaptureSessions.kt")
        val append = body(sessions, "fun append(sb: Int")
        assertTrue(append.contains("if (!accepts(waiting, length, init)) {"))
        assertFalse(append.contains("if (!init) {"), "초기 조각이면 무조건 받던 길")
        val add = body(sessions, "fun addBuffer(")
        assertTrue(add.indexOf("if (!admits(buffers.size, buffers.containsKey(sb))) return") in 0 until add.indexOf("clips.putIfAbsent("))
        assertTrue(add.contains("title.take(MAX_TITLE)") && add.contains("mime.take(MAX_MIME)"))
        assertTrue(body(sessions, "fun changeType(").contains("b.mime = mime.take(MAX_MIME)"))
    }

    @Test
    fun 녹화하던_틀의_문서가_떠나면_녹화를_끝낸다() {
        // 하위 틀만 바뀌거나 빠지면 주 틀의 인사가 오지 않는다 — 떠나는 문서가 제 녹화마다 알린다.
        val script = BridgeScripts.BRIDGE
        val hide = script.substring(script.indexOf("addEventListener('pagehide'"), script.indexOf("addEventListener('pageshow'"))
        assertTrue(hide.contains("recs.forEach(function (rec, id) { send({ op: 'rec-error', id: id, why: 'pagehide' }); });"))
        // 앱은 그 알림에 받은 데까지 저장한다 — 버리기로 하고 멈추던 중이면 버린다.
        val bridge = source("browser/PageBridge.kt")
        assertTrue(bridge.contains("\"rec-error\" -> onRecordingError(o)"))
        assertTrue(body(bridge, "private fun onRecordingError(").contains("finishRecording(it, save = !it.closed)"))
        // 스크립트에 역슬래시·달러를 쓰지 않는다(코틀린의 날 글자열·셸이 먹는다).
        for (s in listOf(BridgeScripts.BRIDGE, BridgeScripts.MSE_HOOK, BridgeScripts.BLOB_HOOK)) {
            assertFalse(s.contains(Char(92)))
            assertFalse(s.contains(Char(36)))
        }
    }

    @Test
    fun 담긴_것이_없는_가로채기는_알림의_저장을_듣지_않고_닫을_때_저장한다고_알리지_않는다() {
        val host = activity.substring(activity.indexOf("private val captureHost"), activity.indexOf("override fun onCreate("))
        assertTrue(host.contains("save -> if (bridge.capture?.canSave == true) bridge.endCapture()"))
        val sessions = source("browser/CaptureSessions.kt")
        assertTrue(sessions.contains("val canSave: Boolean get() = !drm && savables().isNotEmpty()"))
        // 알림에도 저장할 것이 있을 때만 '저장' 을 둔다.
        val notice = body(source("browser/CaptureService.kt"), "private fun notice(")
        assertTrue(notice.indexOf("if (CaptureRegistry.anySavable(active)) {") in 0 until notice.indexOf("action(ACTION_SAVE)"))
        assertTrue(source("browser/CaptureRegistry.kt").contains("list.any { it.recording != null || it.capture?.canSave == true }"))
        // 쪽이 스스로 닫은 탭 — 담긴 것이 있을 때만 '받은 데까지 저장합니다'.
        val settle = body(activity, "private fun settleCaptures(")
        assertTrue(settle.indexOf("if (busy.any { it.bridge?.hasSavable == true }) {") in 0 until settle.indexOf("R.string.capture_saved_on_close"))
    }

    // ── 그 밖의 화면 ──────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun 화면의_작은_고침들이_제자리에_있다() {
        // 닫힌 탭은 뒤늦은 '다시 열기' 로 되살아나지 않는다(메뉴·묻는 창이 떠 있는 동안 쪽이 닫았다).
        val reload = body(activity, "private fun reloadTab(")
        assertTrue(reload.indexOf("if (tab !in tabs) return") in 0 until reload.indexOf("select(tab)"))
        // 다른 탭으로 가거나 지금 탭을 닫으면 전체 화면 영상을 걷는다 — 닫을 때는 WebView 를 없애기 전에.
        val select = body(activity, "private fun select(")
        assertTrue(select.indexOf("if (tab != current) hideCustomView()") in 0 until select.indexOf("val leaving = current"))
        val close = body(activity, "private fun closeTabs(")
        assertTrue(close.indexOf("if (was != null && was in closing) hideCustomView()") in 0 until close.indexOf("it.destroy()"))
        // 찾기 줄 — 하드웨어 자판의 Enter 는 누를 때와 뗄 때 두 번 온다.
        val find = body(activity, "private fun buildFindBar(")
        assertTrue(find.contains("if (event == null || event.action == KeyEvent.ACTION_DOWN) current?.webView?.findNext(true)"))
        // 파일 고르기의 결과는 content: 만 쪽에 넘긴다.
        val result = body(activity, "override fun onActivityResult(")
        assertTrue(result.contains("uris.filter { it.scheme.equals(\"content\", ignoreCase = true) }"))
        assertFalse(result.contains("onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))"))
        // 화면을 다시 지을 때 빌려 둔 이웃 탭의 WebView 를 돌려주고, 치던 자리를 되돌린다.
        val rebuild = body(activity, "private fun rebuildUi(")
        assertTrue(rebuild.indexOf("releasePeek()") in 0 until rebuild.indexOf("\n        buildUi()"))
        assertTrue(rebuild.contains("address.setSelection(selection.first.coerceIn(0, end), selection.second.coerceIn(0, end))"))
        // blob 갈고리 — 거둔 주소의 Blob 은 앱이 청하지 않아도 치운다.
        val hook = BridgeScripts.BLOB_HOOK
        val revoke = hook.substring(hook.indexOf("URL.revokeObjectURL = function"), hook.indexOf("function prune()"))
        assertTrue(revoke.contains("if (Date.now() - pruned > 60000) prune();"))
    }
}
