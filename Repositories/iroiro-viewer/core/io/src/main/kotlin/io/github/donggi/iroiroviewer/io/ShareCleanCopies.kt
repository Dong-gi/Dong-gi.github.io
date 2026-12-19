package io.github.donggi.iroiroviewer.io

import android.content.Context
import io.github.donggi.iroiroviewer.model.IroDispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

/**
 * 뷰어의 '메타데이터 제거하고 공유'(`ExifReader.sanitizedCopy`)가 사본을 두는 자리 — 앱 캐시의 `share/clean/<무작위>/<원래 이름>`.
 *
 * 예전에는 `share/` 바로 아래에 원래 이름으로 썼다. 그래서 다른 폴더의 같은 이름(`IMG_0001.jpg` 둘)을 잇달아 공유하면 뒤의 사본이 앞의 것을
 * 덮어(받는 앱이 아직 읽지 않았으면 엉뚱한 사진이 간다), 정제에 실패하면 그 이름의 **앞 사본을 지웠고**, 아무도 치우지 않아 남았다.
 * 이제 공유마다 무작위 폴더 하나다 — 받는 쪽은 원래 이름을 보고, 둘이 겹치지 않는다. `share/` 는 FileProvider 가 내보내는 캐시 자리
 * (`iro_file_paths.xml` 의 `cache-path` — 그 아래 폴더 전부)이고 [ShareHelper] 의 허용 루트라 새 자리를 열지 않는다.
 *
 * **언제 지우는가** — 묶어 보내기([ShareZips])와 같다. 받는 앱이 언제 다 읽는지 알 길이 없어 만든 지 [ShareZips.KEEP_MS](한 시간) 지난 것을
 * 지운다 — 다음 사본을 만들 때, 앱 프로세스가 설 때, 그리고 만든 뒤 그 시간이 지나 한 번. 정제에 실패한 자리는 부른 쪽이 곧바로 지운다.
 * 옛 판이 `share/` 바로 아래 남긴 사본(폴더가 아닌 파일)도 같은 시간이 지나면 지운다 — 그 자리에 파일을 두는 길은 이제 없다.
 */
object ShareCleanCopies {

    /** `share/` 아래 정제 사본의 자리. */
    const val DIR = "clean"

    fun rootOf(context: Context): File = File(ShareHelper.shareDir(context), DIR)

    /**
     * 사본 하나를 둘 새 자리(`share/clean/<무작위>`)를 만든다. 그 전에 오래된 것을 치운다. 만들지 못하면 null. 입출력 스레드에서 부른다.
     * 정제가 실패하면 부른 쪽이 이 폴더째 지운다.
     */
    fun newSlot(context: Context): File? {
        val app = context.applicationContext
        purgeStale(app)
        val slot = File(rootOf(app), UUID.randomUUID().toString())
        val made = slot.mkdirs()
        sweepLater(app)
        return slot.takeIf { made }
    }

    /** 만든 지 [ShareZips.KEEP_MS] 지난 사본과, 옛 판이 `share/` 바로 아래 남긴 같은 나이의 파일을 지운다. */
    fun purgeStale(context: Context, now: Long = System.currentTimeMillis()) {
        purgeIn(rootOf(context), now)
        purgeLegacyIn(ShareHelper.shareDir(context), now)
    }

    /** [root] 아래의 자리(폴더) 가운데 오래된 것을 지운다. */
    internal fun purgeIn(root: File, now: Long) {
        val slots = root.listFiles() ?: return
        for (d in slots) {
            if (ShareZips.isStale(d.lastModified(), now)) d.deleteRecursively()
        }
    }

    /**
     * 옛 판의 사본 — [shareRoot] 바로 아래의 **파일**만(폴더는 다른 기능의 자리다 — 받은 사본·묶어 보내기·크래시 기록 공유·이 자리). 오래된
     * 것만 지운다(옛 판에서 방금 만든 것을 받는 앱이 아직 읽고 있을 수 있다 — 판을 올린 직후 한 시간).
     */
    internal fun purgeLegacyIn(shareRoot: File, now: Long) {
        val entries = shareRoot.listFiles() ?: return
        for (f in entries) {
            if (f.isFile && ShareZips.isStale(f.lastModified(), now)) f.delete()
        }
    }

    /** [purgeStale] 을 다른 스레드에서, 기다리지 않고. 앱이 설 때 부른다. */
    fun purgeStaleLater(context: Context) {
        val app = context.applicationContext
        cleanup.launch { purgeStale(app) }
    }

    /** 방금 만든 것이 [ShareZips.KEEP_MS] 를 넘긴 뒤에 한 번 더 치운다 — 앱이 그동안 살아 있으면 다음 공유를 기다리지 않는다. */
    private fun sweepLater(app: Context) {
        cleanup.launch {
            delay(ShareZips.KEEP_MS + SWEEP_SLACK_MS)
            purgeStale(app)
        }
    }

    private const val SWEEP_SLACK_MS = 60_000L

    /** 지우기는 화면을 기다리게 하지 않는다. 프로세스와 함께 산다. */
    private val cleanup = CoroutineScope(SupervisorJob() + IroDispatchers.io)
}
