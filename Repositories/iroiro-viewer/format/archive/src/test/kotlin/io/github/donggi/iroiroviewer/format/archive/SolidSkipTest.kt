package io.github.donggi.iroiroviewer.format.archive

import io.github.donggi.iroiroviewer.format.FileDocumentSource
import io.github.donggi.iroiroviewer.safety.EntryBudget
import io.github.donggi.iroiroviewer.safety.ParseLimitExceededException
import io.github.donggi.iroiroviewer.safety.ParseLimits
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Random
import java.util.zip.CRC32
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * solid 아카이브의 **건너뛰는 항목**([SolidSkip]).
 *
 * 건너뛰며 풀어서 버리는 양은 총량과 따로 합으로 센다(`maxSkippedOutput`) — 항목 하나의 크기로는 끝내지 않는다. 7z 는 **폴더
 * 하나에 항목 둘을 담은 solid 표본을 손으로 지어**(`SevenZOutputFile` 은 항목마다 폴더를 따로 만들어 solid 가 아니다 — 아래
 * 시험이 확인한다) 실제 길을 태우고, RAR 은 표본을 만들 도구가 없어 junrar 의 건너뛰기 범위를 옮긴 순수 판정([SolidSkipPlan])과
 * 합 셈만 시험한다.
 */
class SolidSkipTest {

    private val dir: File = Files.createTempDirectory("iroiro-solidskip").toFile()

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private val big = ByteArray(64 * 1024).also { Random(7).nextBytes(it) }
    private val small = "작은 항목".toByteArray()

    /**
     * **폴더 하나**(COPY 코더)에 [files] 를 차례로 담은 solid 7z 를 손으로 짓는다 — 7z 형식의 머리(서명 머리·PackInfo·
     * UnpackInfo·SubStreamsInfo·FilesInfo). COPY 라 뒤 항목을 읽으려면 라이브러리가 앞 항목의 바이트를 실제로 지나가야 한다.
     */
    private fun solid7z(name: String, files: List<Pair<String, ByteArray>>): File {
        val packed = ByteArrayOutputStream().apply { files.forEach { write(it.second) } }.toByteArray()
        val h = ByteArrayOutputStream()
        fun b(vararg v: Int) = v.forEach { h.write(it) }
        fun num(v: Long) {
            var n = 0
            while (n < 8 && v >= (1L shl (7 * (n + 1)))) n++
            if (n == 8) {
                h.write(0xFF)
                repeat(8) { h.write((v shr (8 * it)).toInt() and 0xFF) }
                return
            }
            h.write(((0xFF shl (8 - n)) and 0xFF) or (v shr (8 * n)).toInt())
            repeat(n) { h.write((v shr (8 * it)).toInt() and 0xFF) }
        }
        b(0x01, 0x04) // 머리, 주 스트림
        b(0x06); num(0); num(1); b(0x09); num(packed.size.toLong()); b(0x00) // 팩 스트림 하나
        b(0x07, 0x0B); num(1); b(0x00) // 폴더 하나
        num(1); b(0x01, 0x00) // 코더 하나 — COPY
        b(0x0C); num(packed.size.toLong()); b(0x00)
        b(0x08, 0x0D); num(files.size.toLong()) // 그 폴더 안의 항목 수
        b(0x09); files.dropLast(1).forEach { num(it.second.size.toLong()) }; b(0x00)
        b(0x00)
        val names = ByteArrayOutputStream().apply {
            files.forEach { (n, _) -> write(n.toByteArray(Charsets.UTF_16LE)); write(0); write(0) }
        }.toByteArray()
        b(0x05); num(files.size.toLong())
        b(0x11); num(names.size + 1L); b(0x00); h.write(names)
        b(0x00)
        b(0x00)
        val header = h.toByteArray()
        fun crc(x: ByteArray) = CRC32().apply { update(x) }.value.toInt()
        val start = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
            .putLong(packed.size.toLong()).putLong(header.size.toLong()).putInt(crc(header)).array()
        val sig = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
            .put(byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C, 0, 4))
            .putInt(crc(start)).put(start).array()
        return File(dir, name).apply { writeBytes(sig + packed + header) }
    }

    /** 0번은 큰 무작위 바이트, 1번은 작은 글 — 한 폴더. */
    private fun bigThenSmall(name: String) = solid7z(name, listOf("big.bin" to big, "small.txt" to small))

    private fun foldersOf(f: File): String =
        SevenZFile.builder().setFile(f).get().use { Regex(",\\s*(\\S+) folders,").find(it.toString())!!.groupValues[1] }

    @Test
    fun `손으로 지은 표본은 solid 이고 SevenZOutputFile 의 것은 아니다`() {
        assertEquals("1", foldersOf(bigThenSmall("solid.7z")))
        val plain = File(dir, "plain.7z")
        SevenZOutputFile(plain).use { out ->
            for ((n, bytes) in listOf("big.bin" to big, "small.txt" to small)) {
                out.putArchiveEntry(SevenZArchiveEntry().apply { this.name = n })
                out.write(bytes)
                out.closeArchiveEntry()
            }
        }
        assertEquals("2", foldersOf(plain), "항목마다 폴더 하나")
    }

    private class Collector(val select: (ArchiveEntry) -> Boolean) : EntrySink {
        val got = LinkedHashMap<Int, ByteArray>()
        val failures = LinkedHashMap<Int, Throwable>()
        val written = LinkedHashMap<Int, Long>()
        var consumedCalls = 0
        private val open = HashMap<Int, ByteArrayOutputStream>()

        override fun consumed(inputBytes: Long) {
            consumedCalls++
        }

        override fun begin(entry: ArchiveEntry): OutputStream? {
            if (!entry.isReadable || !select(entry)) return null
            return ByteArrayOutputStream().also { open[entry.index] = it }
        }

        override fun finish(entry: ArchiveEntry, written: Long, failure: Throwable?) {
            val buf = open.remove(entry.index) ?: return
            this.written[entry.index] = written
            if (failure != null) failures[entry.index] = failure else got[entry.index] = buf.toByteArray()
        }
    }

    private val small16k = ParseLimits.DEFAULT.copy(maxSingleOutput = 16L * 1024)

    private fun extract(f: File, limits: ParseLimits, c: Collector): EntryBudget {
        val budget = EntryBudget(limits)
        Archives.open(FileDocumentSource(f), limits, budget).use { it.extractSequentially(c) }
        return budget
    }

    @Test
    fun `7z 에서 항목 상한보다 큰 항목을 건너뛰어도 뒤 항목을 낸다`() {
        val c = Collector { it.name == "small.txt" }
        val budget = extract(bigThenSmall("skip-big.7z"), small16k, c)
        // 첫판은 큰 항목 하나가 항목 상한(16 KiB)을 넘는다고 아카이브를 끝냈다. 그 앞판은 16 KiB 에서 끊고 남은 48 KiB 를
        // 라이브러리가 계측 밖에서 흘려보냈다. 지금은 끝까지 읽어 버리고 그 양을 건너뛰기 합에 센다.
        assertContentEquals(small, c.got[1])
        assertEquals(big.size.toLong(), budget.skippedOutput, "건너뛴 양을 전부 센다")
        assertEquals(small.size.toLong(), budget.totalOutput, "총량에는 낸 것만")
    }

    @Test
    fun `건너뛰기 합이 상한을 넘으면 아카이브를 끝낸다`() {
        val c = Collector { it.name == "small.txt" }
        val e = assertFailsWith<ParseLimitExceededException> {
            extract(bigThenSmall("skip-cap.7z"), ParseLimits.DEFAULT.copy(maxSkippedOutput = 32L * 1024), c)
        }
        assertEquals(EntryBudget.SKIPPED_LIMIT, e.limitName)
        assertTrue(e.isFatalForArchive())
        assertTrue(c.got.isEmpty(), "끝낸 뒤에 다음 항목을 내지 않는다")
    }

    @Test
    fun `건너뛴 양은 풀기의 총량에 세지 않는다`() {
        // 풀기의 총량은 대상 볼륨의 여유 공간이다 — 앞의 64 KiB 를 지나 작은 항목 하나를 푸는 데 64 KiB 의 빈 자리는 필요 없다.
        val c = Collector { it.name == "small.txt" }
        extract(bigThenSmall("skip-space.7z"), ParseLimits.DEFAULT.copy(maxTotalOutput = 1024), c)
        assertContentEquals(small, c.got[1])
    }

    @Test
    fun `7z 에서 고른 큰 항목은 그 항목만 실패하고 남은 것은 건너뛰기에 센다`() {
        val c = Collector { true }
        val budget = extract(bigThenSmall("pick-big.7z"), small16k, c)
        val failure = c.failures[0]
        assertIs<ParseLimitExceededException>(failure)
        assertEquals("maxSingleOutput", failure.limitName)
        assertContentEquals(small, c.got[1])
        // 끊긴 나머지는 라이브러리가 다음 항목을 읽을 때 흘려보낸다 — 선언 크기로 미리 센다.
        assertEquals(big.size - c.written.getValue(0), budget.skippedOutput)
    }

    @Test
    fun `합은 모르는 크기를 0 으로 세고 넘치지 않는다`() {
        assertEquals(30L, SolidSkip.costOf(listOf(10L, -1L, 20L)))
        assertEquals(Long.MAX_VALUE, SolidSkip.costOf(listOf(Long.MAX_VALUE - 1, 5L)))
        assertTrue(!ParseLimitExceededException("maxSingleOutput", "").isFatalForArchive())
    }

    @Test
    fun `남은 양은 선언 크기에서 읽은 만큼을 뺀 것 전부다`() {
        assertEquals(60L, SolidSkip.remainderOf(100, 40))
        assertEquals(960L, SolidSkip.remainderOf(1000, 40), "항목 상한으로 누르지 않는다")
        assertEquals(0L, SolidSkip.remainderOf(10, 40))
    }

    @Test
    fun `암호가 없어 못 연 항목의 나머지는 세지 않는다`() {
        // 라이브러리도 같은 예외로 넘어질 뿐 풀지 못한다 — 세면 일부 잠긴 7z 를 암호 없이 열 때 패스가 건너뛰기 상한에 닿았다.
        val locked = org.apache.commons.compress.PasswordRequiredException("x")
        assertEquals(0L, SolidSkip.remainderAfter(locked, 1000, 0))
        assertEquals(0L, SolidSkip.remainderAfter(java.io.IOException("감쌈", locked), 1000, 0))
        assertEquals(960L, SolidSkip.remainderAfter(java.io.IOException("깨졌다"), 1000, 40), "그 밖은 그대로 센다")
    }

    /** 비-solid 7z(`SevenZOutputFile` 은 항목마다 폴더를 따로 만든다, LZMA2). */
    private fun plain7z(name: String, entries: List<Pair<String, ByteArray>>): File {
        val f = File(dir, name)
        SevenZOutputFile(f).use { out ->
            for ((n, bytes) in entries) {
                out.putArchiveEntry(SevenZArchiveEntry().apply { this.name = n })
                out.write(bytes)
                out.closeArchiveEntry()
            }
        }
        return f
    }

    @Test
    fun `건너뛰는 폭탄은 압축비에서 그 항목만 그만 읽고 고른 항목은 열린다`() {
        // 고르지 않은 0 바이트 16 MiB 가 몇 KB 로 압축되어 있다. 첫판은 이것을 건너뛰기 상한까지 다 풀었다.
        val f = plain7z("bomb.7z", listOf("zeros.bin" to ByteArray(16 shl 20), "small.txt" to small))
        assertTrue(f.length() < 64 * 1024, "표본 ${f.length()}")
        val c = Collector { it.name == "small.txt" }
        val budget = EntryBudget(ParseLimits.DEFAULT)
        Archives.open(FileDocumentSource(f), ParseLimits.DEFAULT, budget).use { it.extractSequentially(c) }
        assertContentEquals(small, c.got[1])
        assertTrue(c.failures.isEmpty(), "${c.failures}")
        // 드레인은 읽을 때마다 consumed 를 한 번 부른다(64 KiB 씩). 끝까지 읽으면 256 번이 넘는다 — 하한 1 MiB 뒤 곧 멈춘다.
        assertTrue(c.consumedCalls < 64, "드레인이 일찍 멈춘다: ${c.consumedCalls}")
        assertEquals(16L shl 20, budget.skippedOutput, "읽은 것 + 나머지(선언 크기 − 읽은 것)")
    }

    @Test
    fun `solid 폴더에서 압축비로 드레인을 멈추면 나머지는 라이브러리가 지나가고 뒤 항목이 열린다`() {
        // 무압축(COPY) 이라 비율은 1 — 상한을 0 으로 내려 첫 읽기(64 KiB)에서 멈추게 한다. 나머지는 small.txt 를 읽을 때
        // commons-compress 가 같은 폴더에서 흘려보낸다. 그 양을 미리 셌는지, 그러고도 small.txt 가 그대로 나오는지 본다.
        val large = ByteArray(1 shl 20).also { Random(11).nextBytes(it) }
        val f = solid7z("solid-ratio.7z", listOf("big.bin" to large, "small.txt" to small))
        assertEquals("1", foldersOf(f))
        val limits = ParseLimits.DEFAULT.copy(maxCompressionRatio = 0, ratioFloorBytes = 64L * 1024)
        val c = Collector { it.name == "small.txt" }
        val budget = EntryBudget(limits)
        Archives.open(FileDocumentSource(f), limits, budget).use { it.extractSequentially(c) }
        assertContentEquals(small, c.got[1])
        assertTrue(c.failures.isEmpty(), "${c.failures}")
        assertEquals(large.size.toLong(), budget.skippedOutput, "읽은 것 + 나머지(선언 크기 − 읽은 것)")
        // 끝까지 읽으면 드레인만 16 번 consumed 를 부른다.
        assertTrue(c.consumedCalls < 8, "드레인이 첫 읽기 뒤에 멈춘다: ${c.consumedCalls}")
    }

    @Test
    fun `0 이 많은 정상 큰 항목을 건너뛰어도 뒤 항목이 열린다`() {
        // 희소 디스크 이미지 — 0 사이에 내용이 조금. 압축비가 100 을 넘지만 정상 파일이다. 아카이브를 끝내면 뒤가 전부 막혔다.
        val image = ByteArray(8 shl 20)
        ByteArray(4096).also { Random(7).nextBytes(it) }.copyInto(image, 3 shl 20)
        val f = plain7z("disk.7z", listOf("head.txt" to small, "disk.img" to image, "small.txt" to small))
        val c = Collector { it.name != "disk.img" }
        val budget = EntryBudget(ParseLimits.DEFAULT)
        Archives.open(FileDocumentSource(f), ParseLimits.DEFAULT, budget).use { it.extractSequentially(c) }
        assertTrue(f.length() * 100 < image.size, "압축비가 100 을 넘는 표본: ${f.length()}")
        assertContentEquals(small, c.got[0])
        assertContentEquals(small, c.got[2])
        assertTrue(c.failures.isEmpty(), "${c.failures}")
        assertEquals(image.size.toLong(), budget.skippedOutput)
    }

    @Test
    fun `건너뛰기 합은 따로 세고 넘치지 않는다`() {
        val b = EntryBudget(ParseLimits.DEFAULT.copy(maxSkippedOutput = 100, maxTotalOutput = 10))
        b.addSkipped(100)
        assertEquals(0L, b.totalOutput)
        val e = assertFailsWith<ParseLimitExceededException> { b.addSkipped(Long.MAX_VALUE) }
        assertEquals(EntryBudget.SKIPPED_LIMIT, e.limitName)
        assertEquals(Long.MAX_VALUE, b.skippedOutput)
        b.resetOutput()
        assertEquals(0L, b.skippedOutput)
    }

    /** junrar 8.1.1 의 `extractFile` 이 건너뛰는 범위(`lastProcessedFileIndex`). */
    @Test
    fun `RAR 의 건너뛰기 범위를 옮긴다`() {
        val plan = SolidSkipPlan(headerCount = 10)
        assertEquals(0 until 3, plan.before(3), "처음에는 맨 앞부터")
        plan.done(3)
        assertEquals(4 until 7, plan.before(7), "끝낸 다음부터 목표 앞까지")
        // 7 이 실패하면 끝낸 자리가 옮겨지지 않는다 — 다음 목표가 7 을 다시 건너뛴다.
        assertEquals(4 until 9, plan.before(9))
        plan.done(9)
        assertEquals(IntRange.EMPTY.count(), plan.before(9).count(), "같은 항목을 다시 풀면 건너뛸 것이 없다")
        assertEquals(0 until 2, plan.before(2), "되감으면 사전을 비우고 처음부터")
    }
}
