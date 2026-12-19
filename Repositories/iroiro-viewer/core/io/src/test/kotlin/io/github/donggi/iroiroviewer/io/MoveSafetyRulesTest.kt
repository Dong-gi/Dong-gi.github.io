package io.github.donggi.iroiroviewer.io

import io.github.donggi.iroiroviewer.io.FileOpEngine.Conflict
import io.github.donggi.iroiroviewer.model.PathNames
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 파일 작업이 사용자 파일을 잃지 않게 하는 판단 셋 — 같은 작업 안의 이름 겹침, 볼륨을 넘는 이동에서 원본을 지워도 되는가, 휴지통 경로.
 * 실제 파일시스템을 타는 길(EXDEV·대소문자를 가리지 않는 볼륨)은 계측 시험(`FileOpEngineTest`)의 몫이고, 여기는 그 길이 묻는 판단과
 * 엔진이 그 판단을 제자리에서 부르는지(소스를 읽는 배선 — `Os.lstat` 은 JVM 에서 돌지 않는다)를 본다.
 */
class MoveSafetyRulesTest {

    /** 대소문자만 다른 두 사진을 '덮어쓰기' 로 옮기면 공유 저장소·SD 에서는 둘째가 첫째를 지운다 — 둘째는 '둘 다 보관' 이다. */
    @Test
    fun 대소문자만_다른_이름은_같은_작업에서_서로를_덮지_않는다() {
        val names = FileOpEngine.BatchNames()
        assertEquals(Conflict.OVERWRITE, names.conflictFor("IMG_1.JPG", Conflict.OVERWRITE))
        assertEquals(Conflict.KEEP_BOTH, names.conflictFor("img_1.jpg", Conflict.OVERWRITE))
        assertEquals(Conflict.KEEP_BOTH, names.conflictFor("Img_1.Jpg", Conflict.SKIP))
        // 조합형·완성형만 다른 이름도.
        assertEquals(Conflict.OVERWRITE, names.conflictFor("caf" + Char(0x00E9) + ".txt", Conflict.OVERWRITE))
        assertEquals(Conflict.KEEP_BOTH, names.conflictFor("cafe" + Char(0x0301) + ".txt", Conflict.OVERWRITE))
        // 다른 이름은 사용자가 고른 그대로.
        assertEquals(Conflict.SKIP, names.conflictFor("IMG_2.JPG", Conflict.SKIP))
        assertEquals(Conflict.OVERWRITE, names.conflictFor("IMG_3.JPG", Conflict.OVERWRITE))
    }

    /**
     * '둘 다 보관' 이 지은 이름도 이 작업의 것이다 — `/x/a.txt`·`/y/A.txt`·`/z/a (2).txt` 를 대소문자를 가리지 않는 볼륨에 덮어쓰기로 옮기면
     * 둘째가 `A (2).txt` 가 되고, 셋째(`a (2).txt`)는 그것을 덮지 말고 새 이름으로 가야 한다. 엔진의 차례(청한 이름 → 있으면 규칙대로 → 쓸 이름을
     * [FileOpEngine.BatchNames.placed])를 대소문자를 가리지 않는 가짜 폴더에서 돈다 — 그 차례가 엔진에 있는지는 아래 배선 시험이 본다.
     */
    @Test
    fun 둘_다_보관이_지은_이름을_같은_작업의_다음_항목이_덮지_않는다() {
        val disk = LinkedHashMap<String, String>() // 겹침 열쇠 → (적힌 이름, 내용)
        val contents = LinkedHashMap<String, String>()
        fun exists(n: String) = PathNames.collisionKey(n) in disk
        // `PathRules.nextAvailable` 과 같은 꼴 — 확장자 앞에 ` (n)`.
        fun nextAvailable(n: String): String {
            if (!exists(n)) return n
            val dot = n.lastIndexOf('.')
            for (i in 2 until 100) {
                val c = n.substring(0, dot) + " ($i)" + n.substring(dot)
                if (!exists(c)) return c
            }
            error(n)
        }
        val names = FileOpEngine.BatchNames()
        for ((name, content) in listOf("a.txt" to "x", "A.txt" to "y", "a (2).txt" to "z")) {
            val c = names.conflictFor(name, Conflict.OVERWRITE)
            val target = if (exists(name) && c == Conflict.KEEP_BOTH) nextAvailable(name) else name
            names.placed(target)
            val key = PathNames.collisionKey(target)
            disk[key] = target
            contents[key] = content
        }
        assertEquals(listOf("x", "y", "z"), contents.values.toList(), "셋 다 남는다: $disk")
        assertEquals(listOf("a.txt", "A (2).txt", "a (2) (2).txt"), disk.values.toList())
    }

    private val engine = File("src/main/kotlin/io/github/donggi/iroiroviewer/io/FileOpEngine.kt").readText()

    private fun transferBody(): String {
        val start = engine.indexOf("private suspend fun transfer(")
        assertTrue(start >= 0, "transfer 가 없다")
        return engine.substring(start, engine.indexOf("\n    fun createFolder(", start).takeIf { it > 0 } ?: engine.length)
    }

    /** 배선 — 맨 위 고리와 폴더 안 자식이 같은 이름 장부를 쓰고, `transfer` 가 쓸 이름을 정한 뒤 그 장부에 더한다. */
    @Test
    fun 엔진이_이름_장부를_맨_위와_폴더_안에서_쓴다() {
        assertTrue("val batch = BatchNames()" in engine)
        assertTrue("batch.conflictFor(name ?: PathRules.sanitize(src.name), conflict)" in engine)
        assertTrue("transfer(src, dest, move, c, maxDepth, onUnit, batch, name)" in engine)
        val body = transferBody()
        val keepBoth = body.indexOf("Conflict.KEEP_BOTH -> target =")
        val placed = body.indexOf("names.placed(target.name)")
        val branch = body.indexOf("if (srcIsDir) {")
        assertTrue(keepBoth in 0 until placed && placed < branch, "쓸 이름이 정해진 뒤, 쓰기 전에 장부에 더한다")
        assertTrue("val childNames = BatchNames()" in body)
        assertTrue("childNames.conflictFor(PathRules.sanitize(child.name), conflict)" in body)
        assertTrue("transfer(child, target, move, childConflict, depth - 1, onUnit, childNames)" in body)
    }

    /** 배선 — 볼륨을 넘는 이동(복사 뒤)은 원본을 다시 읽어 견준 **뒤에만** 지운다. */
    @Test
    fun 엔진이_원본을_견준_뒤에만_지운다() {
        val body = transferBody()
        val copied = body.indexOf("copyFile(src, target, st.st_size, onUnit)")
        val reread = body.indexOf("SourceStamp.of(Os.lstat(src.absolutePath))", copied)
        val check = body.indexOf("if (!sourceUnchanged(SourceStamp.of(st), after)) return 0 to 1", copied)
        val delete = body.indexOf("if (!src.delete())", copied)
        assertTrue(copied >= 0 && reread > copied && check > reread && delete > check, "복사 → 다시 읽기 → 견주기 → 지우기 차례")
        assertEquals(1, Regex("src\\.delete\\(\\)").findAll(body.substring(copied)).count(), "복사 뒤 지우는 자리는 하나")
    }

    private val stamp = FileOpEngine.SourceStamp(dev = 64_773, ino = 1_234_567, size = 4_096, mtimeSec = 1_766_000_000, mtimeNsec = 123_456_789)

    /** 복사하는 동안 원본이 바뀌었으면 지우지 않는다 — 그사이 이어 쓴 것은 사본에 없다. */
    @Test
    fun 원본은_복사_전과_같을_때만_지운다() {
        assertTrue(FileOpEngine.sourceUnchanged(stamp, stamp.copy()))
        assertFalse(FileOpEngine.sourceUnchanged(stamp, stamp.copy(size = 8_192)), "이어 쓰였다")
        assertFalse(FileOpEngine.sourceUnchanged(stamp, stamp.copy(mtimeNsec = 123_456_790)), "크기는 같고 고친 시각만 다르다")
        assertFalse(FileOpEngine.sourceUnchanged(stamp, stamp.copy(mtimeSec = 1_766_000_001)))
        assertFalse(FileOpEngine.sourceUnchanged(stamp, stamp.copy(ino = 7_654_321)), "그 이름에 다른 파일이 들어섰다")
        assertFalse(FileOpEngine.sourceUnchanged(stamp, stamp.copy(dev = 64_774)))
        assertFalse(FileOpEngine.sourceUnchanged(stamp, null), "지우기 직전에 읽지 못했다")
    }

    /** 휴지통 경로는 대소문자를 가리지 않는다 — 대소문자를 가리지 않는 볼륨에서 `.IROIRO-TRASH` 로도 같은 폴더가 열린다. */
    @Test
    fun 휴지통_경로는_대소문자를_가리지_않는다() {
        val upper = TrashStore.DIR_NAME.uppercase()
        assertTrue(TrashStore.isTrashPath("/storage/emulated/0/$upper"))
        assertTrue(TrashStore.isTrashPath("/storage/emulated/0/$upper/3f2a9c1e"))
        assertTrue(TrashStore.isTrashPath("/storage/1A2B-3C4D/.Iroiro-Trash/a"))
        assertTrue(PathRules.isNoMediaOrTrash("/storage/emulated/0/$upper/3f2a9c1e"))
        assertTrue(ExternalOpen.refuses("/storage/emulated/0/$upper/3f2a9c1e"))
        // 이름에 그 글자가 든 다른 것은 아니다.
        assertFalse(TrashStore.isTrashPath("/storage/emulated/0/Download/IROIRO-TRASH.txt"))
        assertFalse(TrashStore.isTrashPath("/storage/emulated/0/${upper}-old/a"))
    }
}
