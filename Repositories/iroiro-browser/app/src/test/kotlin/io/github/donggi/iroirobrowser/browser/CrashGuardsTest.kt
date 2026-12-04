package io.github.donggi.iroirobrowser.browser

import io.github.donggi.iroirobrowser.adblock.AdBlockService
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 2026-11-29 검토의 고침 — 뜻밖의 예외가 일꾼·메인 스레드 밖으로 나가 앱을 죽이던 자리들과, 쪽이 고른 주소로 저절로 나가는 요청의 쿠키.
 * 판단은 순수 함수로 떼어 여기서 보고(틀 목록 줄이기·쿠키를 실을지·머리 값), 안드로이드에 묶여 JVM 에서 돌릴 수 없는 이음새(SQLite·키 저장소·
 * 인텐트·MediaStore)는 **소스로** 박는다.
 */
class CrashGuardsTest {

    private val main = File("src/main/kotlin/io/github/donggi/iroirobrowser")

    /** 소스의 글 — 줄 끝의 CR 은 뗀다(이 저장소에는 CRLF 파일이 섞여 있다). */
    private fun source(path: String): String = File(main, path).readText().replace(Char(13).toString(), "")

    /** [head] 로 시작하는 함수의 몸 — 다음 함수의 머리(네 칸·여덟 칸 들여 쓴 `fun`) 앞까지. */
    private fun body(text: String, head: String): String {
        val start = text.indexOf(head)
        assertTrue(start >= 0, "$head 를 찾지 못했다")
        val next = Regex("(?m)^ {4}( {4})?(private |internal |override )?fun ").find(text, start + head.length)?.range?.first ?: text.length
        return text.substring(start, next)
    }

    // ── 통로의 틀 목록 ────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun 틀_목록은_상한을_넘으면_오래된_것부터_놓되_주_틀과_쓰는_틀은_남긴다() {
        val frames = listOf("top" to true, "a" to false, "b" to false, "c" to false, "d" to false)
        assertEquals(emptyList(), PageBridge.framesToDrop(frames, emptySet(), max = 5), "상한 안")
        assertEquals(listOf("a", "b"), PageBridge.framesToDrop(frames, emptySet(), max = 3), "오래된 것부터, 주 틀은 건너뛴다")
        assertEquals(listOf("b", "c"), PageBridge.framesToDrop(frames, setOf("a"), max = 3), "쓰는 틀(녹화·blob)은 건너뛴다")
        // 놓을 수 있는 것이 모자라면 놓을 수 있는 만큼만.
        assertEquals(listOf("d"), PageBridge.framesToDrop(frames, setOf("a", "b", "c"), max = 1))
        // 인사할 때마다 줄인다.
        val bridge = source("browser/PageBridge.kt")
        assertTrue(body(bridge, "private fun onHello(").contains("trimFrames()"))
        assertTrue(body(bridge, "private fun trimFrames(").contains("framesToDrop("))
    }

    // ── 찾은 재생목록을 뒤에서 읽기 ───────────────────────────────────────────────────────────────────────────

    @Test
    fun 저절로_도는_미리_읽기는_쪽과_같은_사이트에만_쿠키를_싣는다() {
        assertTrue(MediaProbe.cookiesFor("https://site.test/watch", "https://cdn.site.test/a/index.m3u8"), "하위 이름")
        assertTrue(MediaProbe.cookiesFor("https://www.site.test/watch", "https://site.test/v.m3u8"), "상위 이름")
        // 등록 도메인 어림은 쓰지 않는다 — 목록에 없는 접미사에서는 남의 사이트가 같은 사이트가 된다.
        assertFalse(MediaProbe.cookiesFor("https://www.site.test/watch", "https://cdn.site.test/a/index.m3u8"), "형제 이름")
        assertFalse(MediaProbe.cookiesFor("https://evil.co.il/", "https://bank.co.il/x.m3u8"), "목록에 없는 접미사")
        assertFalse(MediaProbe.cookiesFor("about:blank#://victim.test/", "https://victim.test/x.m3u8"), "쪽이 http(s) 가 아니다")
        assertFalse(MediaProbe.cookiesFor("https://10.0.0.4/", "https://0.0.4/x.m3u8"), "IP 글자는 같을 때만")
        assertTrue(MediaProbe.cookiesFor("https://10.0.0.4/", "https://10.0.0.4:8443/x.m3u8"))
        assertTrue(MediaProbe.cookiesFor("https://site.test/", "https://site.test/v.m3u8"))
        assertFalse(MediaProbe.cookiesFor("https://evil.test/", "https://victim.test/index.php/x.m3u8?action=delete"), "다른 사이트")
        assertFalse(MediaProbe.cookiesFor(null, "https://victim.test/x.m3u8"), "쪽을 모른다")
        assertFalse(MediaProbe.cookiesFor("https://site.test/", "notaurl"))
        // 읽을 때 홉마다 그 판단으로 싣고 받는다 — 쿠키를 그대로 저장하는 길(storeCookies 를 통째로 넘기기)로 돌아가지 않는다.
        val playlist = body(source("browser/MediaProbe.kt"), "fun playlist(")
        assertTrue(playlist.contains("cookies = cookiesFor(page, u)"))
        assertTrue(playlist.contains("if (cookiesFor(page, u)) HopHeaders.storeCookies(u, values)"))
        assertFalse(playlist.contains("onSetCookie = HopHeaders.storeCookies"))
        // 머리 짓기는 그 깃발이 거짓이면 쿠키를 읽지 않는다.
        assertTrue(source("download/HopHeaders.kt").contains("if (cookies) CookieManager.getInstance().getCookie(url)"))
    }

    // ── 광고 목록 ─────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun 서버가_준_머리_값에_제어_글자가_있으면_되돌려_보내지_않는다() {
        assertEquals("\"abc\"", AdBlockService.headerSafe("\"abc\""))
        assertEquals("Wed, 21 Oct 2026 07:28:00 GMT", AdBlockService.headerSafe("Wed, 21 Oct 2026 07:28:00 GMT"))
        assertEquals("\"한글\"", AdBlockService.headerSafe("\"한글\""), "ASCII 밖은 플랫폼이 받는다")
        for (bad in listOf("a" + Char(1) + "b", "a" + Char(13) + "b", "a" + Char(10), "a" + Char(9) + "b", "a" + Char(127))) {
            assertNull(AdBlockService.headerSafe(bad), bad.map { it.code }.toString())
        }
        assertNull(AdBlockService.headerSafe(null))
        val service = source("adblock/AdBlockService.kt")
        val fetch = body(service, "private fun fetch(")
        assertTrue(fetch.contains("headerSafe(list.etag)?.let { put(\"If-None-Match\", it) }"))
        assertTrue(fetch.contains("headerSafe(list.lastModified)?.let { put(\"If-Modified-Since\", it) }"))
        assertTrue(fetch.contains("list.etag = headerSafe(r.header(\"ETag\"))"))
        assertTrue(fetch.contains("catch (e: RuntimeException)"), "플랫폼의 HTTP 가 던진 런타임 예외도 그 목록의 실패로")
        // 일꾼의 일은 모두 그물을 지난다 — 날것의 worker.execute 는 그물 하나뿐이다.
        assertEquals(1, Regex("worker\\.execute").findAll(service).count(), "worker.execute 는 task 안에만")
        assertTrue(body(service, "private fun task(").contains("catch (e: RuntimeException)"))
        // 무엇이 던져도 '받는 중' 으로 남지 않는다.
        assertTrue(body(service, "private fun update(").contains("} finally {"))
        assertTrue(body(service, "private fun rebuild(").contains("} finally {"))
    }

    // ── 방문 기록 ─────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun 방문_기록의_일꾼은_SQLite_의_예외에_죽지_않고_긴_주소는_적지_않는다() {
        val library = source("library/Library.kt")
        // 날것의 worker.execute 는 그물 둘(task·read)뿐이다.
        assertEquals(2, Regex("worker\\.execute").findAll(library).count(), "worker.execute 는 task·read 안에만")
        assertTrue(body(library, "private fun task(").contains("catch (e: RuntimeException)"))
        val read = body(library, "private fun <T> read(")
        assertTrue(read.contains("catch (e: RuntimeException)") && read.contains("empty()"), "읽기는 빈 결과로")
        assertTrue(body(library, "private fun write(").contains("= task {"))
        // 8 KB 넘는 주소는 적지 않는다(세션 저장과 같은 상한).
        assertTrue(library.contains("const val MAX_URL = 8 * 1024"))
        assertTrue(body(library, "fun visit(").contains("if (url.length > MAX_URL) return@task"))
        assertTrue(body(library, "fun retitle(").contains("url.length > MAX_URL"))
    }

    // ── 다른 앱 띄우기 ────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun 다른_앱에는_이_기기의_자료를_가리키는_인텐트를_주지_않고_띄우다_난_예외는_모두_잡는다() {
        val links = source("browser/ExternalLinks.kt")
        val intentFor = body(links, "fun intentFor(")
        assertTrue(intentFor.contains("return intent.takeUnless { isLocalData(it.data) }"), "intent: 고리의 데이터")
        assertTrue(intentFor.contains("if (isLocalData(data)) return null"), "그 밖의 스킴")
        assertTrue(body(links, "private fun isLocalData(").contains("it == \"file\" || it == \"content\""))
        // `Intent.parseUri` 가 던지는 런타임 예외(수가 아닌 값의 NumberFormatException)도 잡는다 — intentFor·fallbackUrl 둘 다.
        assertEquals(2, links.split("catch (e: RuntimeException)").size - 1)
        val open = body(source("browser/BrowserActivity.kt"), "private fun openExternalApp(")
        assertTrue(open.contains("catch (e: RuntimeException)"))
        assertFalse(open.contains("catch (e: ActivityNotFoundException)"), "그것만 잡으면 FileUriExposedException·SecurityException 이 앱을 죽인다")
    }

    // ── 기기 키 ───────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun 기기_키의_실패는_런타임_예외까지_잡고_켜기만_바꿀_때는_비밀번호를_다시_잠그지_않는다() {
        val box = source("proxy/SecretBox.kt")
        assertTrue(body(box, "fun open(").contains("catch (e: RuntimeException)"))
        assertTrue(body(box, "private fun attempt(").contains("catch (e: RuntimeException)"))
        // 기기 키를 버리는 곳은 프록시 비밀번호의 복구 하나뿐이다(판단은 SecretBoxTest) — 저장된 값을 늘 밝혀 넘기고(기본값 없음), 테더의
        // 패스프레이즈에는 넣지 않았다(그쪽은 열지 못해도 덮어쓰지 않는 약속이다).
        assertTrue(box.contains("fun sealOrNull(plain: String, stored: String?): String? ="))
        assertTrue(box.contains("storedOpens = { stored != null && open(stored) != null }, reset = { cipher.reset() })"))
        assertEquals(1, box.split("cipher.reset()").size - 1, "키를 버리는 곳은 하나")
        assertFalse(source("tether/TetherSettings.kt").contains("reset()"))
        val save = body(source("proxy/SettingsStore.kt"), "fun save(s: ProxySettings")
        assertTrue(save.contains("if (!keepSecret) {"))
        assertTrue(save.contains("SecretBox.sealOrNull(s.password, prefs.getString(K_SECRET, null)) ?: return false"), "잠그지 못하면 아무것도 쓰지 않는다")
        assertFalse(save.contains("SecretBox.seal(s.password)"))
        val update = body(source("proxy/NetworkPath.kt"), "fun update(")
        assertTrue(update.contains("if (!store.save(newSettings, keepSecret = newSettings.password == old.password)) return false"))
        assertTrue(body(source("settings/SettingsActivity.kt"), "private fun apply(").contains("if (!saved) Toast.makeText(this, R.string.settings_not_saved"))
    }

    // ── 2026-11-30 검토 ───────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun 화면과_받기의_고침들이_제자리에_있다() {
        val activity = source("browser/BrowserActivity.kt")
        // 커밋 없이 끝난 탐색의 '다 열었다' 는 주소창·기록·세션에 적지 않는다.
        val finished = body(activity, "override fun onFinished(")
        assertTrue(finished.contains("val aborted = tab.abortedUrl == url && url != tab.committedUrl"))
        assertTrue(finished.indexOf("if (aborted) {") in 0 until finished.indexOf("app.library.visit("))
        assertTrue(body(activity, "private fun watchNavigation(").contains("tab.abortedUrl = if (committed) null else navigation.url"))
        // 렌더러가 죽은 지금 탭에서 주소를 열면 WebView 를 새로 만든다.
        assertTrue(body(activity, "private fun load(").contains("if (tab == current && tab.webView == null) {"))
        // 뒤에서 재생을 닫을 때 영상 숨김을 뷰를 떼기 전에 걷는다.
        val end = body(activity, "private fun endBackgroundPlay(")
        assertTrue(end.indexOf("hideVideos(tab, view, false)") in 0 until end.indexOf("detach(view)"))
        // 탭 목록 창은 탭이 바뀌면 다시 그린다.
        assertTrue(body(activity, "private fun renderTabCount(").contains("tabsDialogChanged?.invoke()"))
        // 찾은 미디어는 아주 긴 주소를 치지 않는다.
        assertTrue(body(activity, "private fun sniffMedia(").contains("if (url.length > MAX_SAVED_URL) return"))
        // 북마크에도 주소 길이 상한 — 이미 든 긴 줄은 열 때 지운다.
        val library = source("library/Library.kt")
        assertTrue(body(library, "fun addBookmark(").contains("check(canBookmark(url))"))
        assertTrue(library.contains("DELETE FROM bookmarks WHERE length(url) > "))
        assertTrue(body(activity, "private fun toggleBookmark(").contains("!app.library.canBookmark(url)"))
        // 링크 갱신은 보통 파일이면 이름도 같아야 한다. 마무리가 실패하면 원본 폴더를 남긴다.
        val center = source("download/DownloadCenter.kt")
        assertTrue(body(center, "private fun renewable(").contains("old.fileName == fileName"))
        assertTrue(body(center, "private fun runRemux(").contains("if (settled || item.cancelled) job.cleanup?.deleteRecursively()"))
        // 통로의 틀은 소식이 오면 차례의 맨 뒤로(줄일 때 소식이 끊긴 틀부터 놓인다).
        assertTrue(body(source("browser/PageBridge.kt"), "private fun onMessage(").contains("frames.remove(frame)?.let { frames[frame] = it }"))
        // 가로채기·녹화는 쓰기가 실패하면 장부를 되돌리고 더 받지 않는다.
        val sessions = source("browser/CaptureSessions.kt")
        assertEquals(2, sessions.split("writeFailed = true").size - 1, "가로채기·녹화 둘 다")
        assertTrue(sessions.contains("runCatching { out.channel.truncate(b.bytes) }"))
    }

    // ── blob 받기 ─────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun blob_받기의_저장_실패는_런타임_예외도_실패로_끝내고_뜻밖의_예외_글은_그대로_보이지_않는다() {
        val center = source("download/DownloadCenter.kt")
        val pushed = center.substring(center.indexOf("inner class Pushed"), center.indexOf("// ── 정리·저장"))
        assertEquals(2, Regex("catch \\(e: RuntimeException\\)").findAll(pushed).count(), "write·finish 둘 다")
        assertFalse(pushed.contains("catch (e: SecurityException)"))
        val fail = body(center, "private fun fail(")
        assertTrue(fail.contains("finish(item, Status.FAILED, NOT_RECEIVED)"))
        assertFalse(fail.contains("e.message ?: e.javaClass.simpleName"), "예외의 글(영어·경로)을 실패 까닭으로 쓰지 않는다")
    }
}
