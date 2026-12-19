package io.github.donggi.iroiroviewer.docview.pdf.crypt

import io.github.donggi.iroiroviewer.docview.DocViewModel
import io.github.donggi.iroiroviewer.docview.lockButtonFrom
import java.io.ByteArrayOutputStream
import java.util.concurrent.CancellationException
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * xref 번호표의 항목 수는 파일 크기에 묶인다(`PdfFile.XrefBudget`) — 작게 압축한 xref 스트림이 항목 수십만·수백만 개를
 * 적은 파일, 짧게 쓴 표 레코드, 폭이 0 인 레코드.
 */
class PdfXrefCapTest {

    /**
     * 객체 둘(뿌리·쪽 나무)과 xref 스트림 하나인 PDF. 스트림은 `/W [1 1 0]` 이고 0번은 해제, 1·2번은 제자리, 그 뒤로
     * [frees] 개의 해제된 번호가 이어진다 — 같은 두 바이트의 되풀이라 몇 KB 로 압축된다. 앞의 세 번호가 옳은 자리를
     * 가리키므로 머리 대조(`headersMatch`)는 통과한다 — 다시 세우기로 가는 것은 상한 때문이어야 한다.
     */
    private fun pdf(frees: Int, padding: Int = 0, widths: String = "1 1 0"): ByteArray {
        val out = ByteArrayOutputStream()
        fun w(s: String) = out.write(s.toByteArray(Charsets.ISO_8859_1))
        w("%PDF-1.7\n")
        val o1 = out.size()
        w("1 0 obj <</Type/Catalog/Pages 2 0 R>> endobj\n")
        val o2 = out.size()
        w("2 0 obj <</Type/Pages/Kids[]/Count 0>> endobj\n")
        require(o1 < 256 && o2 < 256)
        // 파일만 키우는 주석 한 줄 — 상한이 파일 크기를 따르므로 이것으로 상한을 끌어올리려 든다.
        if (padding > 0) {
            w("%")
            out.write(ByteArray(padding) { 'x'.code.toByte() })
            w("\n")
        }
        val raw = ByteArray(2 * (3 + frees))
        raw[2] = 1; raw[3] = o1.toByte()
        raw[4] = 1; raw[5] = o2.toByte()
        val packed = Deflater().run {
            setInput(raw); finish()
            val buf = ByteArray(raw.size + 64)
            val n = deflate(buf)
            end()
            buf.copyOf(n)
        }
        val count = 3 + frees
        val o3 = out.size()
        w("3 0 obj <</Type/XRef/W[$widths]/Index[0 $count]/Size $count/Root 1 0 R/Filter/FlateDecode/Length ${packed.size}>>stream\n")
        out.write(packed)
        w("\nendstream endobj\nstartxref\n$o3\n%%EOF\n")
        return out.toByteArray()
    }

    @Test
    fun 작은_xref_스트림은_그대로_읽는다() {
        val bytes = pdf(frees = 5)
        val file = PdfFile.open(ByteArraySource(bytes))
        assertFalse(file.rebuilt, "다시 세울 까닭이 없다")
        assertEquals(8, file.entries.size)
    }

    @Test
    fun 파일보다_많은_항목을_적은_xref_스트림은_다시_세운다() {
        val bytes = pdf(frees = 200_000)
        assertTrue(bytes.size < 4_000, "표본이 작아야 한다: ${bytes.size}")
        val file = PdfFile.open(ByteArraySource(bytes))
        // 번호표를 믿었으면 항목 20만 개를 들고 다시 세우지 않았을 것이다.
        assertTrue(file.rebuilt, "상한을 넘으면 다시 세우기로 간다")
        assertTrue(file.entries.size <= bytes.size, "항목 ${file.entries.size}개")
        assertEquals(PdfDecryptor.Inspection.NotEncrypted, PdfDecryptor.inspect(ByteArraySource(bytes)))
    }

    @Test
    fun 파일을_부풀려도_스트림_항목은_파일_크기의_8분의_1까지() {
        // 1 MB 를 덧붙이면 옛 상한(파일 바이트 수)은 항목 40만 개를 받았다.
        val bytes = pdf(frees = 400_000, padding = 1_000_000)
        assertTrue(bytes.size < 1_010_000, "표본 ${bytes.size}")
        val file = PdfFile.open(ByteArraySource(bytes))
        assertTrue(file.rebuilt, "40만 > ${PdfFile.streamCap(bytes.size.toLong())}")
        // 상한 안이면 그대로 읽는다.
        val fits = pdf(frees = 100_000, padding = 1_000_000)
        assertFalse(PdfFile.open(ByteArraySource(fits)).rebuilt)
    }

    /**
     * 고칠 때마다 표 전체(`/Index [0 count]`)를 다시 적는 증분 PDF — xref 스트림 [updates] 개가 `/Prev` 로 이어지고 모두 같은
     * 번호 [count] 개를 적는다(0번 해제, 1·2번 제자리, 나머지 해제). 서로 다른 번호는 [count] 개뿐이다.
     */
    private fun incremental(updates: Int, count: Int, padding: Int): ByteArray {
        val out = ByteArrayOutputStream()
        fun w(s: String) = out.write(s.toByteArray(Charsets.ISO_8859_1))
        w("%PDF-1.7\n")
        val o1 = out.size()
        w("1 0 obj <</Type/Catalog/Pages 2 0 R>> endobj\n")
        val o2 = out.size()
        w("2 0 obj <</Type/Pages/Kids[]/Count 0>> endobj\n")
        require(o1 < 256 && o2 < 256)
        w("%")
        out.write(ByteArray(padding) { 'x'.code.toByte() })
        w("\n")
        val raw = ByteArray(2 * count)
        raw[2] = 1; raw[3] = o1.toByte()
        raw[4] = 1; raw[5] = o2.toByte()
        val packed = Deflater().run {
            setInput(raw); finish()
            val buf = ByteArray(raw.size + 64)
            val n = deflate(buf)
            end()
            buf.copyOf(n)
        }
        var prev = -1
        repeat(updates) { u ->
            val at = out.size()
            val prevKey = if (prev >= 0) "/Prev $prev" else ""
            w("${count + u} 0 obj <</Type/XRef/W[1 1 0]/Index[0 $count]/Size ${count + u + 1}$prevKey/Root 1 0 R/Filter/FlateDecode/Length ${packed.size}>>stream\n")
            out.write(packed)
            w("\nendstream endobj\n")
            prev = at
        }
        w("startxref\n$prev\n%%EOF\n")
        return out.toByteArray()
    }

    @Test
    fun 같은_번호를_거듭_적은_증분_xref_스트림은_상한에_걸리지_않는다() {
        // 레코드 총수 15만 > 파일 크기의 8분의 1(5만 남짓)이지만 서로 다른 번호는 3만 개다.
        val bytes = incremental(updates = 5, count = 30_000, padding = 400_000)
        val records = 5L * 30_000
        assertTrue(records > PdfFile.streamCap(bytes.size.toLong()), "레코드 총수로 셌다면 넘었을 것이다")
        val file = PdfFile.open(ByteArraySource(bytes))
        assertFalse(file.rebuilt, "같은 번호를 다시 적은 것은 메모리를 늘리지 않는다")
        assertEquals(30_000, file.entries.size)
        // 일의 양은 여전히 묶인다 — 레코드 총수가 파일 바이트 수를 넘으면 다시 세운다.
        val work = incremental(updates = 40, count = 30_000, padding = 400_000)
        assertTrue(40L * 30_000 > PdfFile.streamWorkCap(work.size.toLong()))
        assertTrue(PdfFile.open(ByteArraySource(work)).rebuilt)
    }

    @Test
    fun 폭이_모두_0인_xref_스트림은_다시_세운다() {
        val bytes = pdf(frees = 5, widths = "0 0 0")
        assertTrue(PdfFile.open(ByteArraySource(bytes)).rebuilt)
    }

    /** 고전 표 하나인 PDF. 해제된 번호 [frees] 개를 [entry] 꼴의 레코드로 적는다(명세는 20 바이트). */
    private fun tablePdf(frees: Int, entry: String): ByteArray {
        val out = ByteArrayOutputStream()
        fun w(s: String) = out.write(s.toByteArray(Charsets.ISO_8859_1))
        w("%PDF-1.7\n")
        val o1 = out.size()
        w("1 0 obj <</Type/Catalog/Pages 2 0 R>> endobj\n")
        val o2 = out.size()
        w("2 0 obj <</Type/Pages/Kids[]/Count 0>> endobj\n")
        val x = out.size()
        w("xref\n0 ${3 + frees}\n0000000000 65535 f \n")
        w("%010d 00000 n \n".format(o1))
        w("%010d 00000 n \n".format(o2))
        repeat(frees) { w(entry) }
        w("trailer\n<</Size ${3 + frees}/Root 1 0 R>>\nstartxref\n$x\n%%EOF\n")
        return out.toByteArray()
    }

    @Test
    fun 고전_표는_항목_20바이트로_센다() {
        val spec = tablePdf(frees = 5_000, entry = "0000000000 65535 f \n")
        assertFalse(PdfFile.open(ByteArraySource(spec)).rebuilt, "명세대로 쓴 표는 상한에 닿지 않는다")
        // 레코드를 6 바이트로 줄여 적으면 파일 바이트 수 안에는 들지만(옛 상한) 20 바이트 셈은 넘는다.
        val short = tablePdf(frees = 5_000, entry = "0 0 f\n")
        assertTrue(short.size > 5_000, "옛 상한 안: ${short.size}")
        assertTrue(PdfFile.open(ByteArraySource(short)).rebuilt)
    }

    @Test
    fun 상한은_파일_크기에_비례하고_번호_상한을_넘지_않는다() {
        assertEquals(0L, PdfFile.tableCap(0))
        assertEquals(61L, PdfFile.tableCap(1_234))
        assertEquals(154L, PdfFile.streamCap(1_234))
        assertEquals(0L, PdfFile.streamCap(-1))
        assertEquals(PdfFile.MAX_OBJECTS + 1L, PdfFile.tableCap(10L shl 30))
        assertEquals(PdfFile.MAX_OBJECTS + 1L, PdfFile.streamCap(10L shl 30))
    }

    @Test
    fun 자물쇠를_정하다_메모리나_스택을_다_써도_앱이_죽지_않는다() {
        assertNull(lockButtonFrom { throw OutOfMemoryError("시험") })
        assertNull(lockButtonFrom { throw StackOverflowError() })
        assertNull(lockButtonFrom { throw PdfSyntaxException("깨졌다") })
        assertNull(lockButtonFrom { throw java.io.IOException("못 읽었다") })
        assertEquals(DocViewModel.LockButton.UNLOCKED, lockButtonFrom { PdfDecryptor.Inspection.NotEncrypted })
        assertFailsWith<CancellationException> { lockButtonFrom { throw CancellationException("취소") } }
    }
}
