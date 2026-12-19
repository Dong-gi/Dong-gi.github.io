package io.github.donggi.iroiroviewer.format.epub

import io.github.donggi.iroiroviewer.format.FileDocumentSource
import io.github.donggi.iroiroviewer.format.OpenOutcome
import io.github.donggi.iroiroviewer.format.OpenedDocument
import io.github.donggi.iroiroviewer.safety.ParseLimitExceededException
import io.github.donggi.iroiroviewer.safety.ParseLimits
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 책 하나에 거는 상한 — 총량은 책이 사는 동안 쌓이지 않고, 글 하나·목록 하나는 읽는 도중에 끊는다.
 */
class EpubLimitsTest {

    private val temp = ArrayList<File>()

    @AfterTest
    fun cleanUp() {
        temp.forEach { it.delete() }
    }

    private suspend fun open(bytes: ByteArray, limits: ParseLimits): EpubBook {
        val f = File.createTempFile("iroiro-epub-limits", ".epub").also { temp.add(it) }
        f.writeBytes(bytes)
        var orphan: OpenedDocument? = null
        val outcome = EpubOpener(limits).open(FileDocumentSource(f)) { orphan = it }
        assertIs<OpenOutcome.Success>(outcome, "열지 못했다: $outcome")
        return outcome.document as EpubBook
    }

    @Test
    fun 그림을_여러_번_청해도_총량에_걸려_장이_비지_않는다() = runTest {
        // 총량 상한을 작게 잡고 그 몫을 넘도록 같은 그림을 여러 번 청한다 — 예산 하나를 책이 사는 동안 쓰던 판은
        // 둘째·셋째 요청에서 `maxTotalOutput` 이 터져, 그 뒤의 장과 그림이 빈 쪽이 됐다.
        val picture = Random(7).nextBytes(40 * 1024) // 무작위라 압축되지 않는다 — 압축비 상한에 걸리지 않는다
        val limits = ParseLimits.DEFAULT.copy(maxTotalOutput = 64L * 1024)
        val book = open(
            TinyEpub.bytes(
                listOf(TinyEpub.Chapter("c1.xhtml", "첫 장", "<p>본문 하나</p><img src=\"p.png\"/>")),
                extras = mapOf("p.png" to picture),
            ),
            limits,
        )
        book.use {
            repeat(5) { i ->
                val read = assertNotNull(it.openResource("OEBPS/p.png")).use { s -> s.readBytes() }
                assertEquals(picture.size, read.size, "${i + 1}번째 요청")
            }
            val html = assertNotNull(it.chapterHtml(0))
            assertTrue("본문 하나" in html, html)
        }
    }

    @Test
    fun 그림_하나의_상한은_그대로다() = runTest {
        // 총량을 걷어도 항목 하나의 상한(`maxSingleOutput`)은 남는다.
        val picture = Random(8).nextBytes(40 * 1024)
        val limits = ParseLimits.DEFAULT.copy(maxSingleOutput = 16L * 1024)
        val book = open(
            TinyEpub.bytes(listOf(TinyEpub.Chapter("c1.xhtml", "첫 장", "<p>하나</p>")), extras = mapOf("p.png" to picture)),
            limits,
        )
        book.use {
            val e = assertFailsWith<ParseLimitExceededException> {
                assertNotNull(it.openResource("OEBPS/p.png")).use { s -> s.readBytes() }
            }
            assertEquals("maxSingleOutput", e.limitName)
        }
    }

    @Test
    fun 큰_장은_읽는_도중에_끊는다() = runTest {
        // OPF·nav 는 상한 안이고 장 하나만 넘는다. 위생기도 길이를 보지만 그쪽은 다 읽은 **글자** 수로 말한다 —
        // 바이트로 말하는 것은 읽는 도중에 끊은 스트림뿐이다.
        val limits = ParseLimits.DEFAULT.copy(maxXmlBytes = 8L * 1024)
        val body = "<p>" + "가".repeat(20_000) + "</p>"
        val book = open(TinyEpub.bytes(listOf(TinyEpub.Chapter("c1.xhtml", "첫 장", body))), limits)
        book.use {
            val e = assertFailsWith<ParseLimitExceededException> { it.chapterHtml(0) }
            assertEquals("maxXmlBytes", e.limitName)
            assertTrue("바이트" in e.message.orEmpty(), e.message)
        }
    }

    @Test
    fun 큰_스타일시트도_읽는_도중에_끊는다() = runTest {
        val limits = ParseLimits.DEFAULT.copy(maxXmlBytes = 8L * 1024)
        val css = ("p { color: red; }\n").repeat(2_000).toByteArray()
        val book = open(
            TinyEpub.bytes(listOf(TinyEpub.Chapter("c1.xhtml", "첫 장", "<p>하나</p>")), extras = mapOf("s.css" to css)),
            limits,
        )
        book.use {
            val e = assertFailsWith<ParseLimitExceededException> { it.styleSheet("OEBPS/s.css") }
            assertTrue("바이트" in e.message.orEmpty(), e.message)
        }
    }

    private fun opf(items: Int, itemrefs: Int): String {
        val manifest = StringBuilder()
        val spine = StringBuilder()
        repeat(items) { manifest.append("""<item id="i$it" href="c$it.xhtml" media-type="application/xhtml+xml"/>""") }
        repeat(itemrefs) { spine.append("""<itemref idref="i${it % maxOf(items, 1)}"/>""") }
        return """<?xml version="1.0" encoding="UTF-8"?>
            |<package xmlns="http://www.idpf.org/2007/opf" version="3.0">
            |<metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>t</dc:title></metadata>
            |<manifest>$manifest</manifest><spine>$spine</spine></package>
        """.trimMargin()
    }

    private fun parse(xml: String, limits: ParseLimits) =
        EpubPackage.parse(xml.byteInputStream(), "OEBPS/content.opf", limits)

    @Test
    fun 매니페스트와_차례는_항목_상한까지만() {
        val limits = ParseLimits.DEFAULT.copy(maxEntries = 20)
        val ok = parse(opf(items = 20, itemrefs = 20), limits)
        assertEquals(20, ok.items.size)
        assertEquals(20, ok.spine.size)

        val tooManyItems = assertFailsWith<ParseLimitExceededException> { parse(opf(items = 21, itemrefs = 1), limits) }
        assertEquals("maxEntries", tooManyItems.limitName)
        // 같은 항목을 되풀이해 가리키는 짧은 `<itemref>` 로 차례만 부풀린 OPF.
        val tooLongSpine = assertFailsWith<ParseLimitExceededException> { parse(opf(items = 1, itemrefs = 21), limits) }
        assertEquals("maxEntries", tooLongSpine.limitName)
    }

    @Test
    fun 차례_밖_항목은_세지_않는다() {
        // `linear="no"` 는 목록에 들지 않으니 상한에도 들지 않는다.
        val limits = ParseLimits.DEFAULT.copy(maxEntries = 5)
        val xml = opf(items = 1, itemrefs = 0).replace(
            "<spine></spine>",
            "<spine>" + "<itemref idref=\"i0\" linear=\"no\"/>".repeat(50) + "<itemref idref=\"i0\"/></spine>",
        )
        assertEquals(1, parse(xml, limits).spine.size)
    }
}
