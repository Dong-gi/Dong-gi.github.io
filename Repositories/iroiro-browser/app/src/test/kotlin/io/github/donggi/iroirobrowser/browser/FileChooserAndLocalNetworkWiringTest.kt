package io.github.donggi.iroirobrowser.browser

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** targetSdk 37 과 함께 온 화면의 배선 — 쪽의 파일 고르기([BrowserActivityFileModes])와 로컬 망 권한을 스스로 묻는 자리. */
class FileChooserAndLocalNetworkWiringTest {

    private val source = File("src/main/kotlin/io/github/donggi/iroirobrowser/browser/BrowserActivity.kt").readText().replace("\r\n", "\n")

    private fun body(head: String): String {
        val start = source.indexOf(head)
        assertTrue(start >= 0, head)
        return source.substring(start, source.indexOf("\n    }\n", start))
    }

    @Test
    fun 폴더와_저장_요청은_받지_않는다() {
        assertTrue(BrowserActivityFileModes.isPlainOpen(0))
        assertTrue(BrowserActivityFileModes.isPlainOpen(1))
        for (mode in listOf(2, 3, 4, -1)) assertFalse(BrowserActivityFileModes.isPlainOpen(mode), "mode $mode")
        assertFalse(BrowserActivityFileModes.isMultiple(0))
        assertTrue(BrowserActivityFileModes.isMultiple(1))
        // 고르는 창을 띄우기 전에 거른다.
        val pick = body("override fun pickFiles(")
        val guard = pick.indexOf("isPlainOpen(params.mode)")
        assertTrue(guard >= 0)
        assertTrue(guard < pick.indexOf("startActivityForResult("))
    }

    @Test
    fun 고르는_창은_읽기만_주는_꼴로_앱이_짓는다() {
        // WebView 가 지은 인텐트는 플랫폼의 판에 따라 ACTION_OPEN_DOCUMENT(쓰기 허가까지)다 — 쓰지 않는다.
        val pick = body("override fun pickFiles(")
        assertTrue("Intent(Intent.ACTION_GET_CONTENT)" in pick)
        assertFalse(".createIntent()" in pick)
        assertFalse("Intent(Intent.ACTION_OPEN_DOCUMENT" in source)
        assertFalse("FileChooserParams.parseResult" in source)
    }

    @Test
    fun accept_는_읽을_수_있을_때만_거른다() {
        val ext = mapOf("pdf" to "application/pdf", "jpg" to "image/jpeg")
        fun types(vararg accept: String) = BrowserActivityFileModes.mimeTypes(accept.toList()) { ext[it] }
        assertEquals(emptyList(), types())
        assertEquals(emptyList(), types("", "  "))
        assertEquals(listOf("image/*"), types("image/*"))
        assertEquals(listOf("image/png", "application/pdf"), types("Image/PNG", ".PDF"))
        assertEquals(listOf("image/jpeg", "video/*"), types(".jpg, video/*", "image/jpeg"))
        // 하나라도 읽지 못하면 거르지 않는다(모든 파일).
        assertEquals(emptyList(), types("image/png", ".xyz"))
        assertEquals(emptyList(), types("image/png", "not a type"))
        assertEquals(emptyList(), types("image/png", "a/b/c"))
        assertEquals(emptyList(), types("image/png", "*/*"))
        assertEquals(emptyList(), types(*Array(40) { "x/t$it" }))
    }

    @Test
    fun 로컬_망_권한은_쪽이_일으키지_않은_탐색이_시작될_때_한_번_묻는다() {
        val ask = body("private fun askLocalNetworkOnce(")
        // 16 에서는 권한이 없는지부터 보고 돌아간다 — 탐색의 것을 읽기 전에.
        val missing = ask.indexOf("LocalNetworkPermission.missing(this)")
        val byPage = ask.indexOf("navigation.wasInitiatedByPage()")
        val asked = ask.indexOf("localNetworkAsked = true")
        val request = ask.indexOf("requestLocalNetwork(")
        assertTrue(missing in 0 until byPage)
        assertTrue(byPage < asked)
        // 다른 권한을 묻는 중이면 답(빈 배열)이 요청 안에서 곧바로 온다 — '물었다' 를 먼저 적어야 그 답이 되돌린다.
        assertTrue(asked < request)
        assertTrue("localNetworkAsked || tab != current || !foreground" in ask)
        // 쪽을 열기 시작함(커밋 때)이 아니라 탐색 알림에서.
        assertFalse("askLocalNetworkOnce(" in body("override fun onStarted("))
        assertEquals(3, Regex("askLocalNetworkOnce[(]").findAll(source).count())
    }

    @Test
    fun 묻는_사이에_열렸거나_다른_곳으로_갔으면_다시_열지_않는다() {
        assertTrue("if (sameDocument != true && tab == localNetworkTab) localNetworkUrl = null" in body("private fun onNavigationCommitted("))
        // 탐색이 시작되면 먼저 비우고 그 뒤에 묻는다 — 거꾸로면 방금 쥔 주소를 지운다.
        val clear = source.indexOf("if (tab == localNetworkTab) localNetworkUrl = null")
        assertTrue(clear in 0 until source.indexOf("askLocalNetworkOnce(tab, navigation)"))
        assertEquals(clear, source.lastIndexOf("if (tab == localNetworkTab) localNetworkUrl = null"))
        val request = body("private fun requestLocalNetwork(")
        assertTrue(request.indexOf("localNetworkUrl = reopenUrl") in 0 until request.indexOf("requestPermissions("))
        val reopen = body("private fun reopenAfterLocalNetworkGrant(")
        assertTrue(reopen.indexOf("tab.error != null") in 0 until reopen.indexOf("if (url == null) return"))
    }
}
