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

    @Test
    fun 이어받기의_416_은_처음부터로_돌린다() {
        // 받은 자리가 서버의 파일 밖이다(파일이 짧아졌다·자리가 어긋났다) — 같은 범위로 다시 물으면 영영 416 이다. 처음부터.
        assertEquals(DownloadCenter.Unsatisfied.RESTART, DownloadCenter.unsatisfiedStep(resumeAt = 60_000_000, knownTotal = 100_000_000, serverTotal = 50_000_000))
        assertEquals(DownloadCenter.Unsatisfied.RESTART, DownloadCenter.unsatisfiedStep(60_000_000, knownTotal = -1, serverTotal = null))
        assertEquals(DownloadCenter.Unsatisfied.RESTART, DownloadCenter.unsatisfiedStep(60_000_000, knownTotal = 100_000_000, serverTotal = null))
        // 받은 만큼이 전체다 — 다 받은 것(앞서 안 길이로, 몰랐으면 그 416 이 말한 길이로).
        assertEquals(DownloadCenter.Unsatisfied.DONE, DownloadCenter.unsatisfiedStep(60_000_000, knownTotal = 60_000_000, serverTotal = null))
        assertEquals(DownloadCenter.Unsatisfied.DONE, DownloadCenter.unsatisfiedStep(60_000_000, knownTotal = -1, serverTotal = 60_000_000))
        // 앞서 안 길이가 따로 있으면 그 416 의 길이만으로 '다 받음' 이라 하지 않는다(파일이 바뀌었다).
        assertEquals(DownloadCenter.Unsatisfied.RESTART, DownloadCenter.unsatisfiedStep(60_000_000, knownTotal = 100_000_000, serverTotal = 60_000_000))
        // 범위를 묻지 않았는데 온 416 은 그 답대로 실패 — 처음부터로 돌리면 끝없이 되풀이한다.
        assertEquals(DownloadCenter.Unsatisfied.FAIL, DownloadCenter.unsatisfiedStep(0, knownTotal = -1, serverTotal = 10))
        assertEquals(60_000_000L, DownloadCenter.ContentRange.unsatisfiedTotal("bytes */60000000"))
        assertNull(DownloadCenter.ContentRange.unsatisfiedTotal("bytes 0-9/60000000"))
        assertNull(DownloadCenter.ContentRange.unsatisfiedTotal("bytes */99999999999999999999"))
        assertNull(DownloadCenter.ContentRange.unsatisfiedTotal(null))
    }

    @Test
    fun 서버가_고른_수가_Long_을_넘어도_던지지_않는다() {
        // 스무 자리 — toLong 이면 NumberFormatException 이 받던 것을 지우는 실패로 간다.
        assertNull(DownloadCenter.ContentRange.parse("bytes 99999999999999999999-100000000000000000000/100000000000000000001"))
        val range = DownloadCenter.ContentRange.parse("bytes 100-199/99999999999999999999")
        assertEquals(100L, range?.start)
        assertNull(range?.total)
        assertEquals(1000L, DownloadCenter.ContentRange.parse("bytes 100-199/1000")?.total)
        assertNull(DownloadCenter.ContentRange.parse("bytes=100-199/1000"))
    }

    @Test
    fun 이어받는_요청은_압축하지_말라고_청하고_서버가_준_값을_걸러_싣는다() {
        // 처음 받는 요청에는 아무것도 더하지 않는다(재생목록·JSON 처럼 플랫폼이 gzip 을 청하고 푼다).
        assertEquals(emptyMap<String, String>(), DownloadCenter.resumeHeaders(0, "\"abc\"", "Wed, 21 Oct 2026 07:28:00 GMT"))
        val headers = DownloadCenter.resumeHeaders(1234, "\"abc\"", "Wed, 21 Oct 2026 07:28:00 GMT")
        assertEquals("bytes=1234-", headers["Range"])
        // 받은 바이트는 푼 바이트다 — 서버의 범위도 푼 꼴의 자리여야 한다.
        assertEquals("identity", headers["Accept-Encoding"])
        assertEquals("\"abc\"", headers["If-Range"])
        // 약한 ETag 는 If-Range 에 쓸 수 없다 — Last-Modified 로.
        assertEquals("Wed, 21 Oct 2026 07:28:00 GMT", DownloadCenter.resumeHeaders(1, "W/\"abc\"", "Wed, 21 Oct 2026 07:28:00 GMT")["If-Range"])
        // 제어 글자가 든 값은 싣지 않는다(플랫폼이 머리 값으로 받지 않고 던진다) — 그 요청 자체는 낸다.
        val bad = "\"a" + Char(1) + "b\""
        assertEquals("Wed, 21 Oct 2026 07:28:00 GMT", DownloadCenter.resumeHeaders(1, bad, "Wed, 21 Oct 2026 07:28:00 GMT")["If-Range"])
        val none = DownloadCenter.resumeHeaders(1, bad, "x" + Char(13) + Char(10) + "Evil: 1")
        assertEquals(setOf("Range", "Accept-Encoding"), none.keys)
        for (c in listOf(Char(0), Char(9), Char(10), Char(13), Char(31), Char(127))) assertNull(DownloadCenter.headerSafe("a" + c + "b"), c.code.toString())
        assertEquals("\"한글\"", DownloadCenter.headerSafe("\"한글\""))
        assertNull(DownloadCenter.headerSafe(null))
    }

    @Test
    fun 압축해_온_답은_이어_쓰지_않는다() {
        assertEquals(true, DownloadCenter.coded("gzip"))
        assertEquals(true, DownloadCenter.coded(" br "))
        assertEquals(false, DownloadCenter.coded(null))
        assertEquals(false, DownloadCenter.coded(""))
        assertEquals(false, DownloadCenter.coded("Identity"))
    }

    @Test
    fun 링크_갱신은_화질이_다르면_잇지_않는다() {
        val p720 = DownloadCenter.dashVariant(2_500_000, 1280, 720, "avc1.64001f")
        val p1080 = DownloadCenter.dashVariant(5_000_000, 1920, 1080, "avc1.640028")
        assertEquals(true, DownloadCenter.sameVariant(p720, DownloadCenter.dashVariant(2_500_000, 1280, 720, "avc1.64001f")))
        assertEquals(false, DownloadCenter.sameVariant(p1080, p720), "질의로 화질을 가르는 주소 — 경로와 조각 수는 같다")
        // 대역폭만 달라도(같은 크기의 두 화질) 다르다. 소리 줄기는 크기가 없다.
        assertEquals(false, DownloadCenter.sameVariant(p720, DownloadCenter.dashVariant(1_200_000, 1280, 720, "avc1.64001f")))
        assertEquals(false, DownloadCenter.sameVariant(DownloadCenter.dashVariant(128_000, null, null, "mp4a.40.2"), DownloadCenter.dashVariant(64_000, null, null, "mp4a.40.2")))
        // 하나라도 모르면(옛 항목·마스터 없이 고른 HLS) 주소만 본다 — 앞 판에서 멈춘 것을 이을 수 있게.
        assertEquals(true, DownloadCenter.sameVariant(null, p720))
        assertEquals(true, DownloadCenter.sameVariant(p720, null))
    }

    @Test
    fun 다_받은_data_주소는_몸을_쥐지_않는다() {
        val body = "A".repeat(3_000_000)
        assertEquals("data:image/png;base64", DownloadCenter.doneUrl("data:image/png;base64,$body"))
        assertEquals(80, DownloadCenter.doneUrl("DATA:" + "x".repeat(500) + ",abc").length)
        assertEquals("https://site.test/a.zip?token=1,2", DownloadCenter.doneUrl("https://site.test/a.zip?token=1,2"))
    }
}
