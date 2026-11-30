package io.github.donggi.iroirobrowser.download

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** 내려받기의 순수한 판정 — 기기 없이 볼 수 있는 것만(받기 자체는 MediaStore·WebView 의 쿠키를 쓴다). */
class DownloadCenterTest {

    @Test
    fun 기록_없는_감춘_항목만_지운다() {
        // 앞 프로세스가 합치기·blob 받기 도중에 죽어 남긴 감춘 항목은 목록에 기록이 없다 — 그것만 지운다.
        val started = 1_800_000_000_000L
        val before = started / 1000 - 60
        val entries = listOf(
            MediaStoreWriter.PendingEntry(1, before), // 멈춘 받기가 이어 쓸 곳 — 목록에 있다
            MediaStoreWriter.PendingEntry(2, before), // 고아
            MediaStoreWriter.PendingEntry(3, started / 1000), // 이 프로세스가 막 만든 것(지금 받는 것)
            MediaStoreWriter.PendingEntry(4, started / 1000 + 5),
        )
        assertEquals(listOf(2L), DownloadCenter.orphansOf(entries, known = setOf(1L), startedAtMs = started).map { it.id })
    }

    @Test
    fun 원래_페이지는_한_번만_가져간다() {
        // 내려받기 목록의 '원래 페이지 열기' 는 주소를 프로세스 안에서만 넘긴다 — 브라우저 화면이 한 번 가져가면 비운다.
        assertNull(DownloadCenter.takePageToOpen())
        DownloadCenter.openPageLater("https://site.test/watch?v=1")
        DownloadCenter.openPageLater("https://site.test/watch?v=2")
        assertEquals("https://site.test/watch?v=2", DownloadCenter.takePageToOpen())
        assertNull(DownloadCenter.takePageToOpen())
    }

    @Test
    fun 이어받기의_206_은_자리를_알_때만_잇는다() {
        // 물은 자리에서 왔다 — 잇는다.
        assertEquals(DownloadCenter.Partial.APPEND, DownloadCenter.partialStep(resumeAt = 60_000_000, rangeStart = 60_000_000))
        // 물은 자리에서 왔어도 전체 길이가 앞서 안 것과 다르면 다른 파일이다(링크 갱신으로 바뀐 주소 등) — 잇지 않는다. 모르면 잇는다.
        assertEquals(DownloadCenter.Partial.MISMATCH, DownloadCenter.partialStep(60_000_000, 60_000_000, knownTotal = 100_000_000, rangeTotal = 90_000_000))
        assertEquals(DownloadCenter.Partial.APPEND, DownloadCenter.partialStep(60_000_000, 60_000_000, knownTotal = 100_000_000, rangeTotal = 100_000_000))
        assertEquals(DownloadCenter.Partial.APPEND, DownloadCenter.partialStep(60_000_000, 60_000_000, knownTotal = -1, rangeTotal = 90_000_000))
        assertEquals(DownloadCenter.Partial.APPEND, DownloadCenter.partialStep(60_000_000, 60_000_000, knownTotal = 100_000_000, rangeTotal = null))
        // 묻지 않은 자리에서 왔다 — 다음 시도는 처음부터.
        assertEquals(DownloadCenter.Partial.MISMATCH, DownloadCenter.partialStep(resumeAt = 60_000_000, rangeStart = 1_000))
        assertEquals(DownloadCenter.Partial.MISMATCH, DownloadCenter.partialStep(resumeAt = 0, rangeStart = 1_000))
        // **이어받으려는데 자리를 모른다**(Content-Range 가 없거나 틀린 꼴) — 통째로 온 것으로 읽으면 뒷부분만 든 파일을 '다 받음' 으로 저장한다.
        assertEquals(DownloadCenter.Partial.MISMATCH, DownloadCenter.partialStep(resumeAt = 60_000_000, rangeStart = null))
        // 0 에서 왔거나, 묻지 않았는데 자리를 모른다 — 통째로 온 것.
        assertEquals(DownloadCenter.Partial.WHOLE, DownloadCenter.partialStep(resumeAt = 60_000_000, rangeStart = 0))
        assertEquals(DownloadCenter.Partial.WHOLE, DownloadCenter.partialStep(resumeAt = 0, rangeStart = 0))
        assertEquals(DownloadCenter.Partial.WHOLE, DownloadCenter.partialStep(resumeAt = 0, rangeStart = null))
    }
}
