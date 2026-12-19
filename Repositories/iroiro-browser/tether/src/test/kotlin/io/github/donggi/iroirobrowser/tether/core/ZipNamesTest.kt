package io.github.donggi.iroirobrowser.tether.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * zip 항목 이름 — SAF 의 표시 이름을 그대로 쓰지 않고 성분마다 다듬고(역슬래시·`:`·제어·방향 제어·`.`·`..`·빈 이름), 다듬어 겹친 이름은
 * ` (1)` 꼴로 가른다. 윈도의 파일 시스템에는 그런 이름을 만들 수 없어 메모리 안의 합성 폴더로 본다.
 */
class ZipNamesTest {

    @Test
    fun 성분_하나를_다듬는다() {
        val cases = mapOf(
            "보통 이름.txt" to "보통 이름.txt",
            "a\\..\\..\\evil.txt" to "a_.._.._evil.txt",
            "C:x" to "C_x",
            "a*b?c\"d<e>f|g" to "a_b_c_d_e_f_g",
            "a/b" to "a_b",
            "탭\t줄\n끝\u0000" to "탭_줄_끝_",
            "del\u007F c1\u0085" to "del_ c1_",
            "사진\u202Egpj.exe" to "사진_gpj.exe",
            "\u2066a\u2069\u200E\u200F\u061C" to "_a____",
            "줄\u2028문단\u2029" to "줄_문단_",
            "." to "_",
            ".." to "__",
            "..." to "___",
            "  " to "__",
            ". ." to "___",
            "a." to "a_",
            "a " to "a_",
            "a. ." to "a___",
            " a" to " a",
            // 윈도 예약 이름 — 대소문자 무시, 확장자가 붙어도, 첫 점 앞의 끝 빈칸은 떼고 본다.
            "CON" to "_CON",
            "aux.txt" to "_aux.txt",
            "Nul .tar.gz" to "_Nul .tar.gz",
            "com1" to "_com1",
            "LPT9.log" to "_LPT9.log",
            "LPT0" to "_LPT0",
            "COM\u00B9.txt" to "_COM\u00B9.txt",
            "conin$" to "_conin$",
            "con." to "con_",
            "COM10" to "COM10",
            "CONSOLE.txt" to "CONSOLE.txt",
            "a.con" to "a.con",
            "" to "_",
            "...txt" to "...txt",
            "짝 없는 \uD800 반쪽" to "짝 없는 _ 반쪽",
            // 폭 없는 결합 글자(이모지 가족)와 보충 평면 글자는 그대로.
            "\uD83D\uDC68\u200D\uD83D\uDC69.png" to "\uD83D\uDC68\u200D\uD83D\uDC69.png",
        )
        for ((raw, expected) in cases) assertEquals(expected, SharedPaths.zipEntryName(raw), raw)
    }

    @Test
    fun 겹친_이름은_대소문자_NFC_끝의_점을_무시하고_가른다() {
        val used = HashSet<String>()
        assertEquals("a.txt", SharedPaths.uniqueZipName("a.txt", false, used))
        assertEquals("A (1).TXT", SharedPaths.uniqueZipName("A.TXT", false, used))
        assertEquals("a (2).txt", SharedPaths.uniqueZipName("a.txt", false, used))
        // 끝의 점을 뗀 것도 같은 자리(윈도는 끝의 점을 떼고 푼다) — 견줌은 그렇게 본다. 꼬리는 마지막 점 앞에 붙는다.
        assertEquals("a.txt (1).", SharedPaths.uniqueZipName("a.txt.", false, used))
        // zipEntryName 이 끝의 점을 '_' 로 바꾸므로 실제 이름은 겹치지 않는다.
        assertEquals("a.txt_", SharedPaths.uniqueZipName(SharedPaths.zipEntryName("a.txt."), false, used))
        // 예약 이름은 앞에 '_' — 원래 그 이름인 것과 겹치면 꼬리로 가른다.
        assertEquals("_CON", SharedPaths.uniqueZipName(SharedPaths.zipEntryName("CON"), true, used))
        assertEquals("_con (1)", SharedPaths.uniqueZipName(SharedPaths.zipEntryName("_con"), true, used))
        // NFD 와 NFC 는 같은 자리(맥에서 온 이름).
        val nfc = "\u00E9"
        val nfd = "e\u0301"
        assertEquals(nfc, SharedPaths.uniqueZipName(nfc, true, used))
        assertEquals("$nfd (1)", SharedPaths.uniqueZipName(nfd, true, used))
    }

    @Test
    fun zip_차례는_다듬은_이름으로_겹치지_않게_담는다() {
        val tree = MemoryTree(
            Dir(
                "",
                Dir(
                    "모음",
                    File("a:b"),
                    File("a_b"),
                    File("x\\..\\..\\y"),
                    File(".."),
                    Dir("..", File("in")),
                    File("\u202Etxt.exe"),
                    File("same\u0001"),
                    File("same\u0002"),
                ),
                File("top|name.txt"),
            ),
        )
        val plan = SharedOps(tree).zipPlan(emptyList(), listOf("모음", "top|name.txt"))
        val paths = plan.map { it.path }
        assertEquals(
            listOf(
                "모음/",
                "모음/_txt.exe",
                "모음/__ (1)/",
                "모음/__ (1)/in",
                "모음/__",
                "모음/a_b",
                "모음/a_b (1)",
                "모음/same_",
                "모음/same_ (1)",
                "모음/x_.._.._y",
                "top_name.txt",
            ).sorted(),
            paths.sorted(),
            paths.joinToString("\n"),
        )
        // 멀쩡한 이름(`a_b`)은 제 이름을 지킨다 — 이름 차례로 앞서는 `a:b` 를 다듬은 `a_b` 가 밀어내지 않는다. 폴더 `..` 는 파일 `..` 뒤라 꼬리를 받는다.
        assertEquals("모음/a_b (1)", paths[plan.indexOfFirst { it.entry.name == "a:b" }])
        for (path in paths) {
            val parts = path.removeSuffix("/").split('/')
            assertTrue(parts.none { it == "." || it == ".." || it.isEmpty() || it.contains('\\') }, path)
        }
        // 실제로 ZipOutputStream 에 담겨야 한다 — 겹치면 duplicate entry 로 던진다.
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            for (item in plan) {
                zip.putNextEntry(ZipEntry(item.path))
                zip.closeEntry()
            }
        }
        val names = ArrayList<String>()
        ZipInputStream(ByteArrayInputStream(bytes.toByteArray())).use { zip ->
            while (true) names += (zip.nextEntry ?: break).name
        }
        assertEquals(paths, names)
    }

    private sealed class Node(val name: String)

    private class File(name: String) : Node(name)

    private class Dir(name: String, vararg val children: Node) : Node(name)

    /** 읽기만 하는 메모리 안의 폴더 — zip 차례(찾기·목록)만 쓴다. */
    private class MemoryTree(private val root: Dir) : SharedTree {
        private val byRef = HashMap<String, Node>()

        private fun entryOf(node: Node): SharedEntry {
            val ref = "n${byRef.size}"
            byRef[ref] = node
            return SharedEntry(ref, node.name, node is Dir, 0, 0)
        }

        override fun isAvailable(): Boolean = true

        override fun rootName(): String = "root"

        override fun find(path: List<String>): SharedEntry? {
            var node: Node = root
            for (segment in path) node = (node as? Dir)?.children?.firstOrNull { it.name == segment } ?: return null
            return entryOf(node)
        }

        override fun list(directory: SharedEntry): List<SharedEntry> =
            (byRef[directory.ref] as? Dir)?.children?.map { entryOf(it) } ?: emptyList()

        override fun openRead(file: SharedEntry): InputStream? = null

        override fun createUploadTemp(path: List<String>): SharedEntry? = unsupported()

        override fun openWrite(file: SharedEntry): OutputStream? = unsupported()

        override fun commitUpload(temp: SharedEntry, path: List<String>): SharedEntry? = unsupported()

        override fun delete(entry: SharedEntry): Boolean = unsupported()

        override fun createDirectory(parent: SharedEntry, name: String): SharedEntry = unsupported()

        override fun createFile(parent: SharedEntry, name: String): SharedEntry = unsupported()

        override fun rename(entry: SharedEntry, newName: String): SharedEntry = unsupported()

        override fun move(entry: SharedEntry, fromParent: SharedEntry, toParent: SharedEntry): SharedEntry? = unsupported()

        override fun copy(entry: SharedEntry, toParent: SharedEntry): SharedEntry? = unsupported()

        private fun unsupported(): Nothing = throw UnsupportedOperationException("zip 차례 시험은 읽기만 한다")
    }
}
