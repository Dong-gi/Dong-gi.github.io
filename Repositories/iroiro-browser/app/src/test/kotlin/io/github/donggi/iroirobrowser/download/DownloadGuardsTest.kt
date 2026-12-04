package io.github.donggi.iroirobrowser.download

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 2026-12 검토가 남긴 후보의 고침(내려받기 몸통) — 받은 것을 지우던 실패 갈래, 일꾼·서비스 밖으로 나가던 예외, 이어받을 자리. 판단은 순수 함수로
 * 떼어 [DownloadCenterTest] 가 보고, 안드로이드에 묶여 JVM 에서 돌릴 수 없는 이음새(MediaStore·서비스·일꾼)는 여기서 **소스로** 박는다 — 고침을
 * 되돌리면 깨진다.
 */
class DownloadGuardsTest {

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

    private val center by lazy { source("download/DownloadCenter.kt") }
    private val service by lazy { source("download/DownloadService.kt") }

    // ── 살피기 일꾼 ───────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun 살피기는_해석기와_플랫폼이_무엇을_던져도_일꾼_밖으로_내보내지_않는다() {
        // 재생목록·MPD 살피기는 받기 일꾼과 달리 그물이 없었다 — 런타임 예외·Error 하나에 앱이 죽는다(planGallery 는 이미 Throwable 을 잡는다).
        for (head in listOf("fun inspectDash(", "fun inspectHls(", "fun planGallery(")) {
            assertTrue(body(center, head).contains("catch (e: Throwable)"), head)
        }
        // 해석기의 런타임 예외는 '재생목록이 아님' 으로 — 받는 중에도(받은 조각을 남기는 갈래로 간다).
        val read = body(center, "private fun readPlaylist(")
        assertTrue(read.contains("catch (e: RuntimeException)") && read.contains("throw HlsPlaylist.Invalid(NOT_A_PLAYLIST)"))
        // 살피기·받기의 작은 덩이 읽기는 덩이마다 그만두기를 본다.
        assertTrue(body(center, "private fun getBody(").contains("Streams.readAll(r.body, limit) { if (stop()) throw Cancelled() }"))
    }

    // ── 받은 것을 지우던 실패 ─────────────────────────────────────────────────────────────────────────────────

    @Test
    fun 조각을_받은_뒤의_거절과_뜻밖의_예외는_받은_것을_지우지_않는다() {
        val fail = body(center, "private fun fail(")
        val keep = fail.indexOf("item.partsDone > 0 && (e is HlsPlaylist.Invalid || (e is Refused && e.keepParts)) -> {")
        assertTrue(keep >= 0, "받은 조각을 남기는 갈래")
        // 지우는 갈래들보다 앞이다.
        assertTrue(keep < fail.indexOf("e is Refused -> {"))
        assertTrue(keep < fail.indexOf("e is HlsPlaylist.Invalid -> {"))
        val kept = fail.substring(keep, fail.indexOf("e is Refused -> {"))
        assertTrue(kept.contains("item.expired = true") && kept.contains("finish(item, Status.PAUSED,"))
        assertFalse(kept.contains("cleanup(item)"))
        // 뜻밖의 예외 — 받은 것이 있으면 멈춤, 없으면 지우고 실패.
        val other = fail.substring(fail.lastIndexOf("else -> {"))
        assertTrue(other.contains("(item.received > 0 || item.partsDone > 0)"))
        assertTrue(other.indexOf("finish(item, Status.PAUSED, NOT_RECEIVED)") in 0 until other.indexOf("cleanup(item)"))
        // 남길 것을 표시하는 자리 — 다시 읽은 재생목록(planFor·readPlaylist), 열쇠(loadKey·pump), 풀기(pump).
        assertEquals(4, body(center, "private fun planFor(").split("keepParts = true").size - 1)
        assertEquals(1, body(center, "private fun readPlaylist(").split("keepParts = true").size - 1)
        assertEquals(2, body(center, "private fun loadKey(").split("keepParts = true").size - 1)
        // (pump 안에는 작은 함수가 있어 다음 함수의 머리까지를 손으로 자른다.)
        val pump = center.substring(center.indexOf("private fun pump("), center.indexOf("private fun rewind("))
        assertEquals(2, pump.split("keepParts = true").size - 1, "열쇠 고르기·채움")
        // 마무리에서 드러난 DRM 은 받은 것이 쓸모없다 — 남기지 않는다.
        assertTrue(body(center, "private fun merge(").contains("throw Refused(HLS_DRM)"))
        // 묶음 AAC 의 ID3 앞머리는 서버의 바이트다 — 읽다 던져도 받기를 끝내지 않는다.
        val parts = body(center, "private fun fetchParts(")
        assertTrue(parts.indexOf("Id3Timestamp.firstTimestampUs(") in 0 until parts.indexOf("catch (e: RuntimeException)"))
    }

    @Test
    fun 조각이_없는_DASH_화질은_빈_파일을_다_받음으로_두지_않는다() {
        val plan = body(center, "private fun planFor(")
        val dash = plan.substring(0, plan.indexOf("val url = track.playlistUrl"))
        assertTrue(dash.contains("if (parts.isEmpty()) throw Refused("))
    }

    // ── 이어받을 자리 ─────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun 이어받을_자리는_실제_파일과_견주고_416_과_압축된_답은_처음부터로_돌린다() {
        val once = body(center, "private fun fetchFileOnce(")
        assertTrue(once.contains("MediaStoreWriter.length(app, pending)"))
        assertTrue(once.contains("} else if (onDisk < item.received) {"), "적어 둔 자리보다 짧으면 실제 길이에서")
        assertTrue(once.contains("val extra = resumeHeaders(resumeAt, item.etag, item.lastModified)"))
        assertTrue(once.contains("if (resumeAt > 0 && r.code in 200..299 && coded(r.header(\"Content-Encoding\"))) {"))
        assertTrue(once.contains("r.code == 416 -> when (unsatisfiedStep(resumeAt, item.total, ContentRange.unsatisfiedTotal(r.header(\"Content-Range\")))) {"))
        // 서버가 준 ETag 를 거르지 않고 싣는 길이 없다.
        assertFalse(once.contains("put(\"If-Range\""))
        // HLS·DASH — 조각 크기의 합이 이어 쓸 자리이고, 파일이 그보다 짧으면 그 줄기는 처음부터.
        val media = body(center, "private fun runMedia(")
        assertTrue(media.contains("if (t.partSizes.size == t.partsDone) t.bytes = t.partSizes.sum()"))
        assertTrue(media.contains("var uri = pending?.takeIf { onDisk >= t.bytes }"))
        assertTrue(media.contains("if (!f.exists() || f.length() < t.bytes) {"))
        assertFalse(center.contains("MediaStoreWriter.exists("), "있는지만 보고 길이를 보지 않는 길")
    }

    @Test
    fun 다시_해도_같은_실패는_다시_해_보지_않고_data_주소의_저장_실패는_저장_실패다() {
        val retry = body(center, "private fun retryable(")
        assertTrue(retry.contains("is HttpFetcher.UnsupportedScheme, is HttpFetcher.TooManyRedirects -> false"))
        assertTrue(retry.contains("else -> e.cause !is java.net.MalformedURLException"))
        assertEquals(2, body(center, "private fun saveDataUrl(").split("throw StorageFailure()").size - 1, "만들기·쓰기 둘 다")
    }

    // ── 취소·목록 ─────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun 멈춘_것의_취소는_그_자리에서_끝_상태가_되고_줄_선_마무리의_원본을_지운다() {
        val cancel = body(center, "fun cancel(item: Item)")
        val settle = cancel.indexOf("if (item.status == Status.PAUSED) item.status = Status.CANCELLED")
        assertTrue(settle in 0 until cancel.indexOf("chores.execute {"), "뒷정리를 줄 세우기 전에 — 그 사이의 이어받기가 되살리지 못한다")
        assertTrue(cancel.contains("discardRemux(item)"))
        // 담을 것을 짓지 않고(그 함수는 쓰기를 기다리고 큰 파일을 복사한다) 원본 폴더만 지운다. 실패한 마무리의 폴더는 지우지 않는다.
        val discard = body(center, "private fun discardRemux(")
        assertTrue(discard.contains("source.deleteRecursively()") && !discard.contains("job()"))
        assertTrue(center.contains("if (status != Status.PAUSED && status != Status.CANCELLED) item.remuxSource = null"))
        assertTrue(source("browser/BrowserActivity.kt").contains("app.downloads.enqueueRemux(name, job, dir)"))
        // 화질의 표지는 멈춘 항목을 고르는 조건 안에서 본다(고른 뒤에 거르지 않는다).
        // 종류와 줄기를 본 뒤에만 묻는다 — 멈춘 보통 파일(줄기 없음)에 줄기를 읽는 조건을 물으면 메인 스레드에서 던진다.
        val renewable = body(center, "private fun renewable(")
        assertEquals(2, renewable.split(", urls) && also(old)").size - 1, "HLS·DASH 갈래의 끝에서")
        assertFalse(renewable.contains("pageUrl) && also(old)"))
        assertTrue(center.contains("sameVariant(old.tracks.firstOrNull()?.variant, variant)"))
        assertFalse(center.contains("?.takeIf { old -> sameVariant("))
        // 다시 해 보기의 수는 가장 멀리 받은 자리를 넘었을 때만 되돌린다.
        assertTrue(body(center, "private fun runFile(").contains("if (item.received > furthest) {"))
        // 이어받기는 멈춘 것만 받는다(위의 끝 상태가 막는다).
        assertTrue(body(center, "fun resume(item: Item)").contains("if (item.status != Status.PAUSED) return"))
    }

    @Test
    fun 다_받은_항목은_조각_차례와_data_주소의_몸을_버린다() {
        val finish = body(center, "private fun finish(item: Item, status: Status")
        assertTrue(finish.contains("if (status == Status.DONE) shed(item)"))
        val shed = body(center, "private fun shed(")
        assertTrue(shed.contains("it.plan = null") && shed.contains("it.partSizes.clear()") && shed.contains("item.url = doneUrl(item.url)"))
    }

    // ── 서비스와 알림 ─────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun 서비스는_포그라운드를_얻지_못해도_죽지_않고_시간_제한에는_멈춤_알림을_남긴다() {
        // 시작 요청이 곧바로 startForeground 를 부르지 않는다 — 그물(goForeground)을 지난다.
        val start = body(service, "override fun onStartCommand(")
        assertTrue(start.contains("goForeground()"))
        assertFalse(start.contains("startForeground("), "감싸지 않은 startForeground")
        val go = body(service, "private fun goForeground(")
        assertTrue(go.indexOf("startForeground(ONGOING_ID") in 0 until go.indexOf("catch (e: IllegalStateException)"))
        assertEquals(1, Regex("""[^a-zA-Z]startForeground\(""").findAll(service).count(), "startForeground 는 그물 안 하나뿐")
        // 시간 제한 — 까닭을 싣고 멈추고, 포그라운드에서 내려오되 서비스는 멈춤 알림을 띄울 때까지 남는다.
        val timeout = body(service, "override fun onTimeout(")
        assertTrue(timeout.contains("center.pause(it, DownloadCenter.PAUSED_BY_TIME_LIMIT)"))
        assertTrue(timeout.contains("stopForeground(STOP_FOREGROUND_REMOVE)"))
        assertFalse(timeout.contains("stopSelf()"), "곧바로 내리면 멈춤 알림을 띄울 이가 없다")
        // 포그라운드가 아니면 받는 중 알림을 띄우지 않는다(남는 진행 막대).
        assertTrue(body(service, "private fun refresh(").contains("if (foreground) getSystemService(NotificationManager::class.java).notify(ONGOING_ID, ongoing())"))
        // 멈춘 까닭은 사용자가 아니면 그 글로.
        assertEquals(2, center.split("item.pauseReason ?: PAUSED_BY_USER").size - 1, "run·fail 둘 다")
    }

    @Test
    fun 끝난_것의_알림은_서비스가_없어도_거두고_서비스보다_먼저_끝난_것도_알린다() {
        // 이어받기·목록에서 빼기·지우기·다시 받기·멈춘 것의 취소 — 그 알림을 띄운 서비스는 이미 내려갔을 수 있다.
        for (head in listOf("fun cancel(item: Item)", "fun resume(item: Item)", "fun remove(item: Item)", "fun deleteSetFiles(", "fun deleteFile(", "fun retry(item: Item)")) {
            assertTrue(body(center, head).contains("DownloadService.dismissFinished(app, item.id)"), head)
        }
        assertTrue(body(service, "fun dismissFinished(").contains("cancel(FINISHED_BASE + id.toInt())"))
        // 서비스가 뜨기 전에 끝난 것(곧바로 끝난 받기)은 뜰 때 알린다.
        assertTrue(body(center, "private fun finish(item: Item, status: Status").contains("item.unannounced = status != Status.CANCELLED"))
        assertTrue(body(service, "override fun onCreate(").contains("center.items().filter { !it.isActive && it.unannounced }.forEach { announce(it) }"))
        assertTrue(body(service, "private fun announce(").contains("item.unannounced = false"))
    }

    // ── MediaStore ────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun 뒷정리와_고아_정리는_제공자의_런타임_예외에_죽지_않는다() {
        val writer = source("download/MediaStoreWriter.kt")
        for (head in listOf("fun deleteCounted(", "fun pending(")) {
            val text = body(writer, head)
            assertTrue(text.contains("catch (e: RuntimeException)"), head)
            assertFalse(text.contains("catch (e: SecurityException)"), "$head — 둘만 잡으면 IllegalStateException·SQLite 의 예외가 일꾼을 죽인다")
        }
    }
}
