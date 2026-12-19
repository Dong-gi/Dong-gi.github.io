package io.github.donggi.iroiroviewer.editor

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 편집기의 웹 저장소를 **새 문서를 열 때마다** 비운다(사용자 결정) — 판단은 [EditorRules.clearsStorageOnOpen], 배선은 화면의 글을 읽어 본다
 * ([EditorScreenFilesTest] 와 같은 방식 — WebView 는 JVM 에서 돌지 않는다).
 */
class EditorStorageTest {

    private val activity = File("src/main/kotlin/io/github/donggi/iroiroviewer/editor/EditorActivity.kt").readText()

    private fun body(name: String): String {
        val start = activity.indexOf("private fun $name(")
        assertTrue(start >= 0, "$name 이 없다")
        val next = activity.indexOf("\n    private fun ", start + 1).takeIf { it > 0 } ?: activity.length
        return activity.substring(start, next)
    }

    @Test
    fun 다른_편집기가_떠_있지_않을_때만_비운다() {
        assertTrue(EditorRules.clearsStorageOnOpen(0))
        assertFalse(EditorRules.clearsStorageOnOpen(1))
        assertFalse(EditorRules.clearsStorageOnOpen(2))
    }

    /** 새 문서를 여는 길(onCreate)은 비운 **뒤에** 떠 오고 연다 — 떠 오기·열기가 비우기의 콜백 안에 있다. */
    @Test
    fun 새_문서는_저장소를_비운_뒤에_연다() {
        val onCreate = activity.substringAfter("override fun onCreate(").substringBefore("\n    }\n")
        val call = onCreate.lines().map(String::trim).filter { "recopy(null)" in it }
        assertEquals(listOf("clearStorageThen { recopy(null) { copied, _ -> openCopied(copied, null) } }"), call, "onCreate 의 첫 열기")

        val clear = body("clearStorageThen")
        val getCookies = clear.indexOf("val cookies = CookieManager.getInstance()")
        val getStorage = clear.indexOf("val storage = WebStorage.getInstance()")
        val delete = clear.indexOf("storage.deleteAllData()")
        val since = clear.indexOf("val since = SystemClock.uptimeMillis()")
        val safety = clear.indexOf("main.postDelayed(")
        val cookies = clear.indexOf("cookies.removeAllCookies {")
        val await = clear.indexOf("awaitStorageEmpty(storage, since, { proceeded }) { proceed() }")
        // WebView 를 세우는 getInstance 가 먼저, 비우기는 곧바로, 시간·안전판은 그 뒤, 끝 기다리기는 쿠키 콜백 안.
        assertTrue(getCookies in 0 until getStorage && getStorage < delete && delete < since && since < safety && safety < cookies && cookies < await, clear)
        assertEquals(1, Regex("deleteAllData\\(\\)").findAll(clear).count())
        // 늦게 온 콜백은 이미 열었으면 아무것도 하지 않는다(열린 문서 밑에서 다시 비우지 않는다).
        assertEquals("if (proceeded) return@removeAllCookies", clear.substring(cookies).lines()[1].trim())
        assertTrue("clearsStorageOnOpen(" in clear)
        // 비우기를 건너뛰는 길에서도 연다.
        assertTrue(clear.substringBefore("val cookies").contains("next()"))

        val await2 = body("awaitStorageEmpty")
        assertTrue("getOrigins" in await2 && "STORAGE_CLEAR_WAIT_MS" in await2)
        assertTrue("if (done()) return@getOrigins" in await2, "열린 뒤 온 답은 버린다")
    }

    /** 같은 문서를 다시 여는 길(보기 → 편집, '다시 열기')은 비우지 않는다 — 비우는 자리는 onCreate 하나다. */
    @Test
    fun 비우기는_첫_열기에만_있다() {
        assertEquals(2, Regex("clearStorageThen\\s*[({]").findAll(activity).count(), "정의 하나와 onCreate 의 부름 하나")
        assertEquals(1, Regex("deleteAllData\\(\\)").findAll(activity).count())
        // 살아 있는 편집기의 수를 화면이 생기고 끝날 때 센다 — 오류로 끝나는 길(showError 로 돌아가는 것)을 다 지난 뒤에만 센다.
        val onCreate = activity.substringAfter("override fun onCreate(").substringBefore("\n    }\n")
        val counted = onCreate.indexOf("liveEditors += this")
        assertTrue(counted > onCreate.lastIndexOf("return showError("), "오류 화면은 세지 않는다")
        assertTrue(counted < onCreate.indexOf("clearStorageThen {"))
        assertTrue("liveEditors -= this" in activity.substringAfter("override fun onDestroy("))
    }
}
