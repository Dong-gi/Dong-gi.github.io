package io.github.donggi.iroiroviewer.format.archive

import io.github.donggi.iroiroviewer.format.FileDocumentSource
import io.github.donggi.iroiroviewer.safety.EntryBudget
import io.github.donggi.iroiroviewer.safety.ParseLimitExceededException
import io.github.donggi.iroiroviewer.safety.ParseLimits
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import java.io.File
import java.nio.file.Files
import java.util.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * **엔트리 수를 세는 자리가 옳은가.**
 *
 * `파일크기 / 46` 이라는 **상계**를 실제 개수처럼 상한과 견주면, 460,000바이트를 넘는
 * ZIP 은 엔트리가 셋이어도 거절된다 — **실사용 크기의 zip 을 거의 다 못 연다.** 표본이 수백
 * 바이트면 자가시험도 통과한다(CLAUDE.md 함정 표 '상계를 개수 상한과 견주지 마라').
 *
 * 그래서 여기서 두 가지를 못 박는다 — **큰 아카이브가 열리는가**(회귀), 그리고
 * **진짜로 많은 엔트리는 여전히 막히는가**(원래 지키려던 것).
 */
class ZipEntryCountTest {

    private val dir: File = Files.createTempDirectory("iroiro-count").toFile()

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    /** 압축되지 않는 내용으로 채운다 — 잘 압축되면 파일이 커지지 않아 시험이 성립하지 않는다. */
    private fun bigZip(name: String, totalBytes: Int, entries: Int): File {
        val f = File(dir, name)
        ZipArchiveOutputStream(f).use { out ->
            val rnd = Random(1)
            repeat(entries) { i ->
                out.putArchiveEntry(ZipArchiveEntry("f$i.bin"))
                out.write(ByteArray(totalBytes / entries).also { rnd.nextBytes(it) })
                out.closeArchiveEntry()
            }
        }
        return f
    }

    private fun open(f: File, limits: ParseLimits = ParseLimits.DEFAULT) =
        ZipArchiveReader(FileDocumentSource(f), EntryBudget(limits))

    /**
     * **엔트리 셋짜리 30 MB zip 이 열려야 한다.**
     *
     * 상계 방식이 거절하는 바로 그 경우다. 크기를 여럿 두는 것은 상계 방식이 되살아나면
     * 어느 지점에서 깨지는지 바로 보이게 하려는 것이다.
     */
    @Test
    fun `큰 아카이브도 엔트리가 적으면 열린다`() {
        for (bytes in listOf(400 shl 10, 512 shl 10, 2 shl 20, 30 shl 20)) {
            val f = bigZip("z$bytes.zip", bytes, entries = 3)
            open(f).use { assertEquals(3, it.entries.size, "${f.length()}바이트 아카이브") }
        }
    }

    /** 원래 지키려던 것. 진짜로 상한을 넘는 개수는 **열기 전에** 막힌다. */
    @Test
    fun `엔트리가 정말 많으면 열기 전에 막힌다`() {
        val f = ArchiveSamples.zip(File(dir, "many.zip"), count = 1_200, bytesEach = 8)
        val limits = ParseLimits.PROBE // maxEntries = 1,000
        val thrown = assertFailsWith<ParseLimitExceededException> { open(f, limits).use { } }
        assertEquals("maxEntries", thrown.limitName)
        // 적힌 수를 읽었으므로 메시지에 **정확한 개수**가 실린다(상계가 아니다).
        assert(thrown.message!!.contains("1200")) { "메시지에 실제 개수가 없다: ${thrown.message}" }
    }

    @Test
    fun `EOCD 에 적힌 수를 그대로 읽는다`() {
        val f = ArchiveSamples.zip(File(dir, "n.zip"), count = 37, bytesEach = 16)
        assertEquals(37L, ZipEntryCount.read(FileDocumentSource(f)))
    }

    private fun zipWithComment(name: String, comment: String): File {
        val f = File(dir, name)
        ZipArchiveOutputStream(f).use { out ->
            out.setComment(comment)
            repeat(5) { i ->
                out.putArchiveEntry(ZipArchiveEntry("c$i.txt"))
                out.write("내용 $i\n".toByteArray())
                out.closeArchiveEntry()
            }
        }
        return f
    }

    /** 평범한 주석이 붙은 아카이브. 개수도 맞히고 열리기도 해야 한다. */
    @Test
    fun `주석이 붙어 있어도 열린다`() {
        val f = zipWithComment("comment.zip", "이 아카이브에 붙은 주석입니다")
        assertEquals(5L, ZipEntryCount.read(FileDocumentSource(f)))
        open(f).use { assertEquals(5, it.entries.size) }
    }

    /**
     * **주석 안에 EOCD 서명과 같은 바이트가 들어 있어도 우리는 속지 않는다.**
     *
     * 끝에서부터 찾되 **주석 길이 칸이 남은 바이트와 맞는 자리**만 진짜로 보기 때문이다.
     *
     * 여기서 commons-compress 의 한계도 함께 드러난다 — 그쪽의 EOCD 탐색은 길이를
     * 검증하지 않아 가짜 서명에 걸려 넘어진다(`Too many disks for zip archive`).
     * 그래서 이런 아카이브는 **개수는 맞히지만 열리지 않을 수 있다.** 고칠 자리가
     * 라이브러리 안쪽이라 우리가 할 수 있는 것은 실패를 정확히 옮기는 것뿐이고,
     * 그 사실을 시험으로 남겨 다음 사람이 '우리 코드가 틀렸나' 를 다시 파지 않게 한다.
     */
    @Test
    fun `주석 속 가짜 EOCD 서명에 속지 않는다`() {
        val fakeSignature = "PK" + 5.toChar() + 6.toChar()
        val f = zipWithComment("fake-eocd.zip", "주석 $fakeSignature 가짜 서명")
        assertEquals(5L, ZipEntryCount.read(FileDocumentSource(f)), "적힌 개수를 맞혀야 한다")

        val opened = runCatching { open(f).use { it.entries.size } }
        if (opened.isFailure) {
            // 못 열더라도 **입출력 실패**로 끝나야 한다. 화면은 이것을 '깨진 파일' 로 옮긴다.
            assertIs<java.io.IOException>(opened.exceptionOrNull())
        } else {
            assertEquals(5, opened.getOrThrow())
        }
    }

    /** ZIP 이 아니면 null 이다. **추측하지 않는다.** */
    @Test
    fun `ZIP 이 아니면 개수를 모른다고 답한다`() {
        val f = File(dir, "notzip.bin")
        f.writeBytes(ByteArray(1024) { it.toByte() })
        assertNull(ZipEntryCount.read(FileDocumentSource(f)))
    }

    /** 너무 짧은 파일에서 배열 밖을 읽지 않는다. */
    @Test
    fun `아주 짧은 파일에서도 터지지 않는다`() {
        for (n in 0..24) {
            val f = File(dir, "tiny$n.bin")
            f.writeBytes(ByteArray(n) { 0x50 })
            assertNull(ZipEntryCount.read(FileDocumentSource(f)), "$n 바이트")
        }
    }

    // ---- 적힌 수만 속인 ZIP — 라이브러리는 서명이 이어지는 동안 읽는다 --------------------------------

    /** 레코드 [n] 개짜리 ZIP 을 쓰고, 적힌 개수 칸을 모두 [declared] 로 고친다(ZIP64 면 그 레코드의 칸까지). */
    private fun lyingZip(name: String, n: Int, declared: Int, zip64: Boolean = false, prefix: Int = 0, suffix: Int = 0): File {
        val plain = File(dir, "$name.src")
        ZipArchiveOutputStream(plain).use { out ->
            if (zip64) out.setUseZip64(org.apache.commons.compress.archivers.zip.Zip64Mode.Always)
            repeat(n) { i ->
                out.putArchiveEntry(ZipArchiveEntry("e$i.txt"))
                out.write(byteArrayOf(i.toByte()))
                out.closeArchiveEntry()
            }
        }
        val b = plain.readBytes()
        val eocd = b.size - 22
        check(b[eocd] == 0x50.toByte() && b[eocd + 3] == 0x06.toByte()) { "주석 없는 EOCD 여야 한다" }
        fun put16(at: Int, v: Int) { b[at] = v.toByte(); b[at + 1] = (v shr 8).toByte() }
        fun put64(at: Int, v: Long) { for (i in 0 until 8) b[at + i] = (v shr (8 * i)).toByte() }
        fun u16(at: Int) = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)
        if (u16(eocd + 8) != 0xFFFF) put16(eocd + 8, declared)
        if (u16(eocd + 10) != 0xFFFF) put16(eocd + 10, declared)
        if (zip64) {
            val locator = eocd - 20
            check(b[locator + 2] == 0x06.toByte() && b[locator + 3] == 0x07.toByte()) { "ZIP64 로케이터가 없다" }
            var z = 0L
            for (i in 7 downTo 0) z = (z shl 8) or (b[locator + 8 + i].toLong() and 0xFF)
            put64(z.toInt() + 24, declared.toLong())
            put64(z.toInt() + 32, declared.toLong())
        }
        val f = File(dir, name)
        f.writeBytes(ByteArray(prefix) { 0x20 } + b + ByteArray(suffix) { 0x20 })
        return f
    }

    private val twenty = ParseLimits.DEFAULT.copy(maxEntries = 20)

    /**
     * 우리 검사(`checkDeclaredEntryCount`)가 **라이브러리가 목록을 만들기 전에** 막는다. 예외만 보면 약하다 — 검사가 없어도
     * 라이브러리가 레코드를 다 만든 뒤 엔트리마다 세는 `beginEntry` 가 같은 `maxEntries` 로 막는다. 그 길이면 센 수가 21 이다.
     */
    private fun assertRejectedBeforeLibrary(f: File) {
        val budget = EntryBudget(twenty)
        val e = assertFailsWith<ParseLimitExceededException> { ZipArchiveReader(FileDocumentSource(f), budget) }
        assertEquals("maxEntries", e.limitName)
        assertEquals(0, budget.entryCount, "라이브러리가 목록을 만든 뒤에야 막혔다")
    }

    @Test
    fun `적힌 수만 줄인 ZIP 은 실제 레코드로 센다`() {
        val f = lyingZip("lying.zip", n = 50, declared = 3)
        // 적힌 수(3)만 보던 판은 3 을 답해 라이브러리가 50개를 모두 객체로 만든 뒤에야 막혔다.
        assertEquals(21L, ZipEntryCount.read(FileDocumentSource(f), 20), "상한 + 1 에서 멈춘다")
        assertEquals(50L, ZipEntryCount.read(FileDocumentSource(f)))
        assertRejectedBeforeLibrary(f)
    }

    @Test
    fun `ZIP64 의 적힌 수만 줄여도 센다`() {
        val f = lyingZip("lying64.zip", n = 50, declared = 3, zip64 = true)
        assertEquals(21L, ZipEntryCount.read(FileDocumentSource(f), 20))
        assertRejectedBeforeLibrary(f)
    }

    @Test
    fun `앞에 다른 것이 붙은 ZIP 도 라이브러리가 읽는 자리부터 센다`() {
        // 자기 풀림 실행 파일처럼 앞에 바이트가 붙으면 라이브러리는 중앙 목록 위치에 그 길이를 더해 읽는다.
        val f = lyingZip("prefixed.zip", n = 50, declared = 3, prefix = 1_000)
        assertEquals(21L, ZipEntryCount.read(FileDocumentSource(f), 20))
        assertRejectedBeforeLibrary(f)
    }

    @Test
    fun `끝에 바이트가 붙어 주석 길이가 어긋난 ZIP 도 센다`() {
        // 주석 길이가 맞는 EOCD 는 없지만 라이브러리는 끝에서 가장 가까운 서명을 EOCD 로 쓰고 레코드를 전부 만든다.
        // null(검사하지 않음)을 답하던 판은 적힌 수도 센 수도 보지 않았다.
        val f = lyingZip("tail.zip", n = 50, declared = 3, suffix = 1)
        assertEquals(21L, ZipEntryCount.read(FileDocumentSource(f), 20), "적힌 수는 0 으로 치고 센 레코드로")
        assertRejectedBeforeLibrary(f)
        val honest = lyingZip("tail-honest.zip", n = 20, declared = 20, suffix = 1)
        assertEquals(20L, ZipEntryCount.read(FileDocumentSource(honest), 20))
        open(honest, twenty).use { assertEquals(20, it.entries.size) }
    }

    @Test
    fun `정직한 ZIP 은 상한 안이면 열린다`() {
        val f = lyingZip("honest.zip", n = 20, declared = 20)
        assertEquals(20L, ZipEntryCount.read(FileDocumentSource(f), 20))
        open(f, twenty).use { assertEquals(20, it.entries.size) }
        val f64 = lyingZip("honest64.zip", n = 20, declared = 20, zip64 = true)
        assertEquals(20L, ZipEntryCount.read(FileDocumentSource(f64), 20))
        open(f64, twenty).use { assertEquals(20, it.entries.size) }
    }
}
