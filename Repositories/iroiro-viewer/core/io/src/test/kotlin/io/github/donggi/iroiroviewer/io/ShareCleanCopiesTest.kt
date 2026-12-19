package io.github.donggi.iroiroviewer.io

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * '메타데이터 제거하고 공유' 의 사본 자리(`share/clean/<무작위>`)를 치우는 규칙 — 만든 지 한 시간 지난 자리만, 그리고 옛 판이 `share/` 바로
 * 아래 남긴 파일(다른 기능의 폴더는 그대로).
 */
class ShareCleanCopiesTest {

    private val hour = ShareZips.KEEP_MS

    private fun slot(root: File, name: String, modified: Long): File =
        File(root, name).apply {
            mkdirs()
            File(this, "IMG_0001.jpg").writeText("x")
            setLastModified(modified)
        }

    @Test
    fun 한_시간_지난_자리만_지운다() {
        val root = Files.createTempDirectory("clean").toFile()
        try {
            val now = 1_766_000_000_000L
            val old = slot(root, "a", now - hour - 1_000)
            val fresh = slot(root, "b", now - 60_000)
            // 시계가 크게 뒤로 간 기기에서 영영 남지 않게(묶어 보내기와 같은 판단).
            val future = slot(root, "c", now + hour + 1_000)
            ShareCleanCopies.purgeIn(root, now)
            assertFalse(old.exists())
            assertTrue(File(fresh, "IMG_0001.jpg").exists(), "아직 받는 앱이 읽고 있을 수 있다")
            assertFalse(future.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun 옛_판이_share_바로_아래_남긴_파일만_지운다() {
        val share = Files.createTempDirectory("share").toFile()
        try {
            val now = 1_766_000_000_000L
            val legacy = File(share, "IMG_0001.jpg").apply { writeText("x"); setLastModified(now - hour - 1_000) }
            val recent = File(share, "IMG_0002.jpg").apply { writeText("x"); setLastModified(now - 60_000) }
            // 다른 기능의 폴더(받은 사본·묶어 보내기·크래시 기록 공유)는 오래되어도 이 정리가 건드리지 않는다.
            val inbox = File(share, "inbox").apply { mkdirs(); setLastModified(now - 10 * hour) }
            ShareCleanCopies.purgeLegacyIn(share, now)
            assertFalse(legacy.exists())
            assertTrue(recent.exists())
            assertTrue(inbox.isDirectory)
        } finally {
            share.deleteRecursively()
        }
    }
}
