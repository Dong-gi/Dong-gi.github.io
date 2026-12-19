package io.github.donggi.iroiroviewer.io

import android.os.CancellationSignal
import android.os.FileUtils
import android.os.OperationCanceledException
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.exifinterface.media.ExifInterface
import io.github.donggi.iroiroviewer.model.ExifContainerGuard
import io.github.donggi.iroiroviewer.model.ExifOrientation
import io.github.donggi.iroiroviewer.model.ExifPrivacy
import io.github.donggi.iroiroviewer.model.IroDispatchers
import io.github.donggi.iroiroviewer.model.JpegLayout
import io.github.donggi.iroiroviewer.model.MetadataLocation
import io.github.donggi.iroiroviewer.model.PathNames
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext

/**
 * 복사·이동·삭제의 실체.
 *
 * ## 이 파일이 지키는 네 가지
 *
 * **1. 원본을 파괴하지 않는다.** 덮어쓰기는 임시 이름으로 쓰고 `fsync` 한 뒤 **원자적
 * `rename` 으로** 제자리에 놓는다. 대상을 먼저 지우지 않는다 — `rename(2)` 는 기존
 * 파일을 원자적으로 대체하므로 `delete` 는 필요 없고, 그 사이에 전원이 나가면 원본도
 * 복사본도 없는 창만 만든다. 이동에서 원본을 지우는 것은 **복사 성공을 확인한 뒤**다.
 *
 * **2. 볼륨을 넘는 이동을 제대로 한다.** 내부 저장소와 SD 카드는 다른 파일시스템이라
 * `rename` 이 `EXDEV` 로 실패한다. `Files.move` 를 쓰지 않는 것은 비어 있지 않은 디렉터리를
 * 볼륨 너머로 옮길 때 `DirectoryNotEmptyException` 을 던지기 때문이다 — 우리가 직접
 * 재귀 복사 후 삭제로 내려간다.
 *
 * **3. 순환을 밟지 않는다.** 심볼릭 링크와 하드링크로 디렉터리 고리를 만들 수 있다.
 * 방문한 (장치, inode) 를 기억하고 깊이 상한을 함께 건다.
 *
 * **4. 한 파일의 실패가 배치를 끝내지 않는다.** 1,000개를 복사하다 3번째가 권한 오류면
 * 나머지 997개를 그대로 옮기고 '3개 실패' 로 센다. **전체를 멈추는
 * 것은 저장공간 부족 하나뿐이다** — 그때는 계속해 봐야 전부 실패한다.
 */
class FileOpEngine(private val media: MediaIndex) {

    /** 같은 이름이 이미 있을 때 무엇을 할 것인가. */
    enum class Conflict { SKIP, OVERWRITE, KEEP_BOTH }

    data class Progress(
        val bytesDone: Long,
        val bytesTotal: Long,
        val filesDone: Int,
        val filesTotal: Int,
        val currentName: String,
    )

    sealed interface Outcome {
        /** [skipped] 는 충돌로 건너뛴 것, [failed] 는 실패한 것. 둘 다 있어도 작업은 끝났다. */
        data class Done(val moved: Int, val skipped: Int, val failed: Int) : Outcome
        data object Cancelled : Outcome

        /**
         * 작업 전체가 끝났다. **여기까지 한 것을 함께 싣는다** — 이 수를 버리면 화면이
         * '실패했습니다' 한 줄만 보이고, 사용자는 절반이 이미 옮겨진 것을 모른다.
         */
        data class Failed(
            val reason: Reason,
            val name: String,
            val done: Int = 0,
            val skipped: Int = 0,
            val failed: Int = 0,
        ) : Outcome
    }

    enum class Reason {
        NO_SPACE, NOT_FOUND, PERMISSION, IO, INVALID_NAME, TARGET_INSIDE_SOURCE,

        /** 항목이 너무 많다(ZIP 만들기의 상한 — [ZipMaker.MAX_ENTRIES], 이 앱이 다시 열 수 있는 수). */
        TOO_MANY_ITEMS,

        /** 담을 것이 너무 크다(묶어 보내기의 상한 — [ShareZips.MAX_INPUT_BYTES]). */
        TOO_LARGE,

        /** 이 형식은 별도로 저장할 수 없다(그림 잘라 저장·구간 저장·소리만 뽑기 — 플랫폼이 쓰지 못하는 코덱·컨테이너, 잠긴 미디어). */
        UNSUPPORTED,

        /** 고른 뒤에 파일이 바뀌었다 — 고른 자리가 지금 파일의 자리가 아니다(그림 잘라 저장). */
        CHANGED,

        /** 고른 구간에 담을 것이 없다(구간 저장 — 미디어의 끝 너머를 골랐다). */
        EMPTY_RANGE,

        /**
         * 고른 구간에 소리가 없다(구간 저장 — 영상은 있는데 첫 소리 트랙이 그 구간 전에 끝났거나 뒤에 시작한다). 소리 없는 영상을 말없이
         * 만들지 않는다. [EMPTY_RANGE] 와 가른다 — 무엇이 빈 것인지 말하려고.
         */
        NO_AUDIO_IN_RANGE,

        /** 고른 구간이 너무 길다(구간 저장 — 우리가 자르는 소리의 프레임 수 상한, 또는 그것을 셈하다 메모리가 모자랐다). */
        RANGE_TOO_LONG,

        /** 소리 트랙이 없다(소리만 뽑기 — 소리 없는 화면 녹화 등). */
        NO_AUDIO,

        /**
         * 그 이름이 이미 있다(이름 바꾸기·새 폴더). [INVALID_NAME] 과 가른다 — '쓸 수 없는 이름' 은 글자가 틀린 것으로
         * 읽힌다. 이름 칸은 이것이면 닫지 않고 칸 안에서 말한다(`feature:browser` 의 `NameAttempt`).
         */
        EXISTS,

        /**
         * 글을 연 뒤에 파일이 **다른 곳에서** 바뀌었거나 사라졌다(글 편집의 저장). 덮어쓰지 않고 멈춘다 — 편집 화면이
         * '덮어쓰기 / 취소' 를 묻는다([CHANGED] 는 잘라 저장의 '고른 자리가 어긋났다' 라 문장이 다르다).
         */
        CHANGED_ELSEWHERE,

        /** 사용자 암호로 잠긴 PDF 인데 세션 암호가 없거나 맞지 않다(쪽 뽑기·합치기 — 암호를 넣어 연 뒤에 다시 한다). */
        PDF_LOCKED,

        /** 암호로는 열 수 없는 방식(인증서·전용 처리기)으로 잠긴 PDF(쪽 뽑기·합치기). */
        PDF_LOCK_UNSUPPORTED,

        /** PDF 로 읽히지 않거나 쪽 나무를 화면과 같게 세지 못했다(쪽 뽑기·합치기). */
        PDF_UNREADABLE,

        /** 쪽·객체·결과 크기가 상한을 넘었다(쪽 뽑기·합치기). */
        PDF_TOO_BIG,

        /** 고치기 전 판을 휴지통에 남기지 못해 저장하지 않았다(공간·권한 — 글 편집의 첫 저장). 편집 화면이 '그래도 저장' 을 묻는다. */
        PREVIOUS_NOT_KEPT,

        /**
         * 이 문서는 이 앱에서 고칠 수 없다 — 쓰지 않았다. 지금은 새 문서에서만 난다 — 그 종류의 서식이 없어
         * '그 종류를 만들 줄 모른다' 다(`NewDocuments`).
         */
        NOT_EDITABLE,

        /**
         * 쓴 것이 형식과 맞지 않아 놓지 않았다 — **원본은 그대로다**(새 문서는 다시 읽어 보고, 편집기의 저장은 받은 바이트의 앞머리를 본다 —
         * `NewDocuments`·`EditorSaver`). 우리 쓰기의 결함이다 — 사용자의 파일이 아니다.
         */
        VERIFY_FAILED,
    }

    /** 무엇을 얼마나 옮길 것인가. 진행률의 분모를 얻는다. */
    data class Plan(val files: Int, val bytes: Long)

    /** 여기서 멈춰야 하는 오류. 저장공간 부족처럼 계속해도 전부 실패할 것들만 이걸 던진다. */
    private class FatalOp(val reason: Reason, val name: String) : Exception()

    /**
     * 재귀 깊이 상한. 정상 폴더 구조가 이보다 깊은 경우는 없고, 여기 걸린다는 것은
     * 링크 고리이거나 악의적으로 만든 구조라는 뜻이다.
     */
    private val maxDepth = 64

    // ---- 계획 -------------------------------------------------------------

    suspend fun plan(sources: List<String>): Plan = withContext(IroDispatchers.io) {
        var files = 0
        var bytes = 0L
        val visited = HashSet<Long>()
        for (s in sources) {
            walk(File(s), visited, 0) { _, size ->
                files++
                bytes += size
            }
        }
        Plan(files, bytes)
    }

    /**
     * 실체가 있는 파일만 방문한다. 링크는 따라가지 않는다.
     *
     * inode 를 기억하는 것은 하드링크로 만든 고리를 막기 위해서다 — 링크를 따라가지
     * 않아도 디렉터리 하드링크가 있는 파일시스템에서는 고리가 생길 수 있다.
     */
    private suspend fun walk(
        file: File,
        visited: MutableSet<Long>,
        depth: Int,
        onFile: (File, Long) -> Unit,
    ) {
        currentCoroutineContext().ensureActive()
        if (depth > maxDepth) return
        val st = try {
            Os.lstat(file.absolutePath)
        } catch (e: ErrnoException) {
            return
        }
        if (OsConstants.S_ISLNK(st.st_mode)) return
        // 장치 번호와 inode 를 한 값으로 섞는다. 둘 다 봐야 서로 다른 볼륨의 같은
        // inode 를 같은 것으로 착각하지 않는다.
        val key = st.st_dev * 1_000_003L + st.st_ino
        if (!visited.add(key)) return
        if (OsConstants.S_ISDIR(st.st_mode)) {
            file.listFiles()?.forEach { walk(it, visited, depth + 1, onFile) }
        } else {
            onFile(file, st.st_size)
        }
    }

    // ---- 복사 -------------------------------------------------------------

    suspend fun copy(
        sources: List<String>,
        destDir: String,
        conflict: Conflict,
        onProgress: (Progress) -> Unit,
    ): Outcome = run(sources, destDir, move = false, conflict, onProgress)

    suspend fun move(
        sources: List<String>,
        destDir: String,
        conflict: Conflict,
        onProgress: (Progress) -> Unit,
    ): Outcome = run(sources, destDir, move = true, conflict, onProgress)

    /**
     * 하나를 **정한 이름으로** 옮긴다. 휴지통 항목을 사용자가 고른 폴더로 되돌릴 때 쓴다.
     *
     * 휴지통 안의 이름은 uuid 라 [move] 에 그대로 넘기면 uuid 이름으로 나온다. 그렇다고 휴지통
     * 안에서 먼저 원래 이름으로 바꾸면 **그 사이에 죽었을 때** 정합성 검사가 '기록은 있는데 파일이
     * 없다' 로 보고 기록을 지운다 — 파일은 숨김 폴더 안에 남고 앱에서는 되살릴 길이 없어진다.
     * 그래서 이름만 바꿔 끼우고 나머지(같은 볼륨이면 원자적 `rename`, 볼륨을 넘으면 임시본 →
     * fsync → `rename` 복사 뒤 삭제, 충돌 규칙, 종류가 다른 충돌의 거절)는 [move] 와 **같은 길**을 탄다.
     *
     * @param targetName 이미 쓸 수 있는지 확인한 이름이다. 여기서 다시 다듬지 않는다 — 다듬으면
     *   화면이 충돌을 검사한 이름과 엔진이 쓰는 이름이 갈린다.
     */
    suspend fun moveAs(
        source: String,
        targetName: String,
        destDir: String,
        conflict: Conflict,
        onProgress: (Progress) -> Unit,
    ): Outcome = run(listOf(source), destDir, move = true, conflict, onProgress, mapOf(source to targetName))

    /**
     * @param names 소스마다 쓸 이름. 없으면 소스 이름을 다듬어 쓴다(`PathRules.sanitize`).
     */
    private suspend fun run(
        sources: List<String>,
        destDir: String,
        move: Boolean,
        conflict: Conflict,
        onProgress: (Progress) -> Unit,
        names: Map<String, String>? = null,
    ): Outcome = withContext(IroDispatchers.io) {
        val dest = File(destDir)
        if (!dest.isDirectory) return@withContext Outcome.Failed(Reason.NOT_FOUND, dest.name)

        // 자기 안으로 옮기는 것을 막는다. 막지 않으면 무한히 복사하다 저장소를 채운다.
        // canonicalPath 는 IOException 을 던진다 — try 밖에 두면 그것이 그대로 샌다.
        val inPlace = HashSet<String>()
        try {
            val destPath = dest.canonicalPath
            for (s in sources) {
                val src = File(s)
                val srcPath = src.canonicalPath
                if (destPath == srcPath || destPath.startsWith(srcPath + File.separator)) {
                    return@withContext Outcome.Failed(Reason.TARGET_INSIDE_SOURCE, src.name)
                }
                // 대상이 **소스의 부모**이면 target 이 소스 자신이 된다. 덮어쓰기로 오면
                // 자기를 지우고 자기를 복사하는 꼴이라 파일이 사라진다. 제자리 복제는
                // 쓸모 있는 조작이므로 막지 말고 언제나 '둘 다 보관' 으로 돌린다.
                if (destPath == File(srcPath).parent) inPlace += s
            }
        } catch (e: IOException) {
            return@withContext Outcome.Failed(Reason.IO, dest.name)
        }

        // 앞선 작업이 프로세스 사망으로 남긴 임시 파일을 여기서 걷는다. 숨김 이름이라
        // 목록에도 안 뜨고, 2GB 복사가 죽으면 2GB 가 보이지 않는 채 남는다.
        sweepPartials(dest)

        val plan = plan(sources)
        val touched = ArrayList<String>(64)
        var filesDone = 0
        var bytesDone = 0L
        var skipped = 0
        var failed = 0
        var lastReport = 0L

        fun report(name: String, extra: Long = 0L) {
            val now = System.nanoTime()
            // 100ms 보다 자주 알리지 않는다. 파일마다 UI 를 깨우면 그것이 병목이 된다.
            if (now - lastReport < 100_000_000L && extra == 0L) return
            lastReport = now
            onProgress(Progress(bytesDone + extra, plan.bytes, filesDone, plan.files, name))
        }

        val onUnit: (String, Long, Boolean) -> Unit = { name, delta, whole ->
            if (whole) {
                filesDone++
                bytesDone += delta
                touched += name
                report(File(name).name)
            } else {
                report(File(name).name, delta)
            }
        }

        try {
            // 배치 안에서 **다듬은 이름이 겹치는** 소스를 본다. `a?.txt` 와 `a*.txt` 는
            // 둘 다 `a_.txt` 가 되므로, 덮어쓰기로 오면 두 번째가 첫 번째를 지운다.
            // 사용자는 대상 폴더의 파일 하나를 덮어쓴다고 답했지 **자기가 고른 파일끼리**
            // 덮어쓰라고 한 적이 없다. 겹침은 [PathNames.collisionKey] 로 잰다 — 공유 저장소(FUSE)와 SD 카드는 대소문자를
            // 가리지 않아 `IMG_1.JPG` 와 `img_1.jpg` 가 한 자리다(이동이면 첫째가 영영 사라진다). 둘째는 '둘 다 보관' 으로 간다.
            // '둘 다 보관' 이 지은 새 이름(`a (2).txt`)도 [BatchNames] 에 든다 — 뒤에 오는 같은 이름의 원본이 그것을 덮지 않게.
            val batch = BatchNames()
            for (s in sources) {
                currentCoroutineContext().ensureActive()
                val src = File(s)
                val name = names?.get(s)
                val c = when {
                    s in inPlace -> Conflict.KEEP_BOTH
                    else -> batch.conflictFor(name ?: PathRules.sanitize(src.name), conflict)
                }
                val result = transfer(src, dest, move, c, maxDepth, onUnit, batch, name)
                skipped += result.first
                failed += result.second
            }
        } catch (e: OperationCanceledException) {
            media.scanAll(touched)
            return@withContext Outcome.Cancelled
        } catch (e: FatalOp) {
            media.scanAll(touched)
            return@withContext Outcome.Failed(e.reason, e.name, filesDone, skipped, failed)
        }

        // 미디어 색인 갱신은 **마지막에 한 번**. 파일마다 부르면 1만 개 작업에서
        // 바인더 호출이 1만 번이 되어 그것만으로 몇 분이 걸린다.
        media.scanAll(touched + sources.takeIf { move }.orEmpty())
        Outcome.Done(filesDone, skipped, failed)
    }

    /**
     * 하나를 옮긴다. 돌려주는 것은 (건너뛴 수, 실패한 수).
     *
     * 파일 하나의 실패는 여기서 잡아 세고 넘어간다. 위로 던지는 것은 취소와 [FatalOp] 뿐이다.
     *
     * @param onUnit (경로, 바이트, 파일하나가통째로끝났는가)
     * @param names [destDir] 에 이 작업이 쓰는 이름들 — 실제로 쓸 이름을 여기 더한다([BatchNames.placed]).
     * @param targetNameOverride 맨 위 항목에만 쓰는 이름([moveAs]). 안쪽 항목은 언제나 자기 이름이다.
     */
    private suspend fun transfer(
        src: File,
        destDir: File,
        move: Boolean,
        conflict: Conflict,
        depth: Int,
        onUnit: (String, Long, Boolean) -> Unit,
        names: BatchNames,
        targetNameOverride: String? = null,
    ): Pair<Int, Int> {
        currentCoroutineContext().ensureActive()
        if (depth <= 0) return 0 to 1

        val st = try {
            Os.lstat(src.absolutePath)
        } catch (e: ErrnoException) {
            return 0 to 1
        }
        // 링크는 옮기지 않는다. 따라가면 볼륨 밖으로 나가고, 복제하면 대상이 달라진다.
        if (OsConstants.S_ISLNK(st.st_mode)) return 1 to 0

        val srcIsDir = OsConstants.S_ISDIR(st.st_mode)
        val targetName = targetNameOverride ?: PathRules.sanitize(src.name)
        var target = File(destDir, targetName)

        if (target.exists()) {
            // **종류가 다른 충돌은 덮어쓰기를 하지 않는다.** '파일을 덮어쓴다' 는 답이
            // '폴더를 지운다' 로 번역되면 안 된다. 그 항목만 실패로 세고 나머지는 간다.
            if (target.isDirectory != srcIsDir) return 0 to 1
            when (conflict) {
                Conflict.SKIP -> return 1 to 0
                Conflict.KEEP_BOTH -> target = try {
                    File(destDir, PathRules.nextAvailable(destDir, targetName))
                } catch (e: IOException) {
                    return 0 to 1
                }
                Conflict.OVERWRITE -> Unit
            }
        }
        // 이 이름은 이제 이 작업의 것이다 — '둘 다 보관' 이 지은 `(2)` 를 같은 작업의 다음 항목이 덮지 않는다.
        names.placed(target.name)

        if (srcIsDir) {
            // 폴더 이동은 rename 한 번으로 끝날 수 있다. 같은 볼륨이면 O(1) 이다.
            if (move && !target.exists()) {
                val moved = try {
                    rename(src, target)
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.ENOSPC) throw FatalOp(Reason.NO_SPACE, src.name)
                    return 0 to 1
                }
                if (moved) {
                    onUnit(target.absolutePath, 0L, true)
                    return 0 to 0
                }
            }
            if (!target.isDirectory && !target.mkdirs()) return 0 to 1
            var skipped = 0
            var failed = 0
            val children = src.listFiles()
            if (children == null) {
                // 읽을 수 없는 폴더. 빈 대상만 만들어 놓고 '완료' 라고 하면 안 된다.
                return 0 to 1
            }
            // 폴더 안의 자식끼리도 같다 — 대소문자를 가리는 원본(앱 폴더·ext4)에서 대소문자를 가리지 않는 대상(공유 저장소·SD)으로
            // 가면 `a.jpg` 와 `A.jpg` 가 한 자리가 된다. 겹친 둘째는 덮어쓰기를 골랐어도 '둘 다 보관' 이다.
            val childNames = BatchNames()
            for (child in children) {
                val childConflict = childNames.conflictFor(PathRules.sanitize(child.name), conflict)
                val r = transfer(child, target, move, childConflict, depth - 1, onUnit, childNames)
                skipped += r.first
                failed += r.second
            }
            // 폴더의 수정시각도 되살린다. 복사한 폴더가 전부 '지금' 이 되면 날짜 정렬이 무너진다.
            runCatching { target.setLastModified(src.lastModified()) }
            // 옮긴 뒤 빈 껍데기를 지운다. 건너뛴 것이 남아 있으면 지워지지 않는다.
            if (move && skipped == 0 && failed == 0 && !src.delete()) failed++
            return skipped to failed
        }

        // 파일 이동: 같은 볼륨이면 rename 한 번. EXDEV 면 복사+삭제로 내려간다.
        try {
            if (move && rename(src, target)) {
                onUnit(target.absolutePath, st.st_size, true)
                return 0 to 0
            }
            copyFile(src, target, st.st_size, onUnit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: OperationCanceledException) {
            throw e
        } catch (e: FatalOp) {
            throw e
        } catch (t: Throwable) {
            val reason = reasonOf(t)
            if (reason == Reason.NO_SPACE) throw FatalOp(Reason.NO_SPACE, src.name)
            return 0 to 1
        }

        if (move) {
            // 볼륨을 넘는 이동(복사 + 지우기). **복사하는 동안 원본이 바뀌었으면 지우지 않는다** — 다른 앱이 그사이 이어 쓴 것은 사본에
            // 없으므로 지우면 그만큼 영영 사라진다. 처음에 읽은 정체(장치·inode·크기·수정 시각)와 지금 것을 견주고, 다르거나 읽지 못하면
            // 원본을 두고 그 항목을 실패로 센다. 사본은 남긴다 — 그 순간까지의 내용이 온전히 들어 있고, 지우면 원본과 사본 모두 잃을 길이 생긴다.
            val after = try {
                SourceStamp.of(Os.lstat(src.absolutePath))
            } catch (e: ErrnoException) {
                null
            }
            if (!sourceUnchanged(SourceStamp.of(st), after)) return 0 to 1
            if (!src.delete()) {
                // 복사는 됐는데 원본이 안 지워졌다. 데이터는 안전하므로 실패로만 센다.
                return 0 to 1
            }
        }
        return 0 to 0
    }

    /**
     * `rename(2)`. 볼륨을 넘으면 `EXDEV` 로 실패하고, 그때만 false 를 돌려준다.
     *
     * 다른 오류(권한·없음)는 그대로 던져 위에서 항목 실패로 센다 — 조용히 복사로
     * 내려가면 실패의 진짜 이유가 가려진다.
     */
    private fun rename(src: File, target: File): Boolean = try {
        Os.rename(src.absolutePath, target.absolutePath)
        true
    } catch (e: ErrnoException) {
        when (e.errno) {
            OsConstants.EXDEV -> false
            // 비어 있지 않은 디렉터리를 덮어쓰려 한 경우도 복사 경로로 내려간다.
            OsConstants.ENOTEMPTY, OsConstants.EEXIST, OsConstants.EISDIR, OsConstants.ENOTDIR -> false
            else -> throw e
        }
    }

    /**
     * 파일 하나를 복사한다.
     *
     * **임시 이름으로 쓰고 fsync 한 뒤 원자적으로 제자리에 놓는다.** 대상을 먼저 지우지
     * 않는 것이 중요하다 — `rename(2)` 가 이미 원자적 대체이고, 지우고 옮기는 사이는
     * 원본도 복사본도 없는 창이다.
     *
     * 임시 파일 이름은 **대상 이름과 무관한 고정 길이**다. `.<대상이름>.iroiro-part` 로
     * 만들면 원본 이름이 242바이트를 넘는 순간 임시 이름이 상한을 넘어 `ENAMETOOLONG`
     * 으로 죽는다.
     */
    private suspend fun copyFile(src: File, target: File, size: Long, onUnit: (String, Long, Boolean) -> Unit) {
        val signal = CancellationSignal()
        val handle = currentCoroutineContext().job.invokeOnCompletion { if (it != null) signal.cancel() }
        try {
            // 다섯 걸음(임시본 → fsync → 수정시각 → rename → 부모 fsync)은 [AtomicFileWriter]
            // 하나에 있다. 아카이브 풀기도 같은 것을 쓴다 — 원본을 파괴할 수 있는 경로가
            // 각자 구현하면 다섯 번 중 한 번은 어딘가를 빠뜨린다.
            //
            // 수정시각을 되살리지 않으면 SD↔내부 이동 한 번에 사진 수천 장의 시각이
            // 전부 '지금' 이 되어 날짜 정렬이 무너지고, 이어보기 키도 함께 끊긴다.
            AtomicFileWriter.write(target, src.lastModified()) { output ->
                FileInputStream(src).use { input ->
                    // 512KiB 마다 콜백이 온다. 그것을 그대로 UI 로 올리지 않고 위에서
                    // 100ms 로 묶는다. **executor 를 반드시 넘긴다** — null 이면 리스너가
                    // 한 번도 불리지 않아 큰 파일 하나를 복사하는 내내 진행이 멈춰 보인다.
                    FileUtils.copy(input.fd, output.fd, signal, DIRECT_EXECUTOR) { copied ->
                        onUnit(target.absolutePath, copied, false)
                    }
                }
            }
            onUnit(target.absolutePath, size, true)
        } finally {
            handle.dispose()
        }
    }

    /** 프로세스가 죽어 남은 임시 파일을 걷는다. 구현은 [AtomicFileWriter] 에 있다. */
    private fun sweepPartials(dir: File) = AtomicFileWriter.sweepPartials(dir)

    // ---- 삭제·이름·폴더 ---------------------------------------------------

    /** 되돌릴 수 없는 삭제. 휴지통을 거치는 삭제는 [TrashStore] 가 한다. */
    suspend fun deletePermanently(
        paths: List<String>,
        onProgress: (Progress) -> Unit,
    ): Outcome = withContext(IroDispatchers.io) {
        val plan = plan(paths)
        var done = 0
        var failed = 0
        val touched = ArrayList<String>(paths.size)
        try {
            for (p in paths) {
                currentCoroutineContext().ensureActive()
                val f = File(p)
                touched += p
                if (deleteRecursively(f, maxDepth)) done++ else failed++
                onProgress(Progress(0, plan.bytes, done, plan.files, f.name))
            }
        } finally {
            withContext(NonCancellable) { media.scanAll(touched) }
        }
        Outcome.Done(done, 0, failed)
    }

    private suspend fun deleteRecursively(file: File, depth: Int): Boolean {
        currentCoroutineContext().ensureActive()
        if (depth <= 0) return false
        val st = try {
            Os.lstat(file.absolutePath)
        } catch (e: ErrnoException) {
            return false
        }
        // 링크는 대상이 아니라 링크 자체만 지운다.
        if (!OsConstants.S_ISLNK(st.st_mode) && OsConstants.S_ISDIR(st.st_mode)) {
            file.listFiles()?.forEach { deleteRecursively(it, depth - 1) }
        }
        return file.delete()
    }

    /**
     * 이름을 바꾼다.
     *
     * **이름을 먼저 맡고 옮긴다.** `exists()` 로 보고 `rename` 하면 그 사이에 다른 앱이
     * 같은 이름을 만들 수 있고, `rename(2)` 는 기존 파일을 말없이 대체한다 — 확인
     * 대화상자도 휴지통도 없이 남의 파일이 사라지는 자리다. 빈 파일(또는 빈 폴더)을
     * `O_EXCL`·`mkdir` 로 먼저 만들어 이름을 선점하면 그 창이 닫힌다.
     */
    fun rename(path: String, newName: String): Outcome {
        val verdict = PathRules.validate(newName)
        if (verdict is PathRules.Verdict.Rejected) return Outcome.Failed(Reason.INVALID_NAME, newName)
        val name = (verdict as PathRules.Verdict.Ok).name
        val src = File(path)
        val target = File(src.parentFile, name)
        if (src.absolutePath == target.absolutePath) return Outcome.Done(1, 0, 0)
        // 맡지 못한 까닭을 가른다 — 이미 있으면 [Reason.EXISTS], 그 밖(권한·공간·입출력)은 그 까닭 그대로.
        reserveName(target, src.isDirectory)?.let { return Outcome.Failed(it, name) }
        return try {
            Os.rename(src.absolutePath, target.absolutePath)
            media.scanAll(listOf(path, target.absolutePath))
            Outcome.Done(1, 0, 0)
        } catch (e: ErrnoException) {
            // 맡아 둔 빈 자리를 되돌려 놓는다. 그대로 두면 0바이트 파일이 남는다.
            target.delete()
            Outcome.Failed(reasonOf(e), name)
        }
    }

    /**
     * 사진을 **EXIF 방향 태그만 고쳐** 돌리거나 뒤집는다. 픽셀을 다시 인코딩하지 않는다.
     *
     * ## 왜 재인코딩하지 않는가
     *
     * 다시 인코딩하면 JPEG 은 화질이 한 번 더 깎이고, HEIC 를 돌리면 JPEG 이 되어
     * **사용자의 파일이 다른 형식으로 바뀐다.** 회전은 '어느 쪽이 위인가' 를 적는 일이지
     * 그림을 다시 그리는 일이 아니다. 태그를 못 읽는 형식(PNG 등)은 **이 함수를 부르지
     * 않는다** — 부르면 파일은 바뀌는데 어느 뷰어에서도 아무 일이 일어나지 않는다.
     *
     * ## 원본을 파괴하지 않는 다섯 걸음
     *
     * `ExifInterface.saveAttributes()` 는 **제자리에서 파일을 다시 쓴다.** 그 도중에
     * 전원이 나가면 반쪽짜리 사진이 남는다. 그래서 복사와 똑같은 절차를 밟는다 —
     * 임시본에 복사 → 임시본의 태그를 고침 → `fsync` → 수정시각 복원 → 원자적 `rename`
     * → **부모 디렉터리 `fsync`**. 마지막 것을 빠뜨리면 저널이 없는 FAT(SD)에서
     * 이름만 사라진 상태가 가능하다.
     *
     * 임시 이름은 반드시 [PART_PREFIX]·[PART_SUFFIX] 규약을 따른다. 다른 이름을 쓰면
     * [sweepPartials] 가 걷어 가지 못해 **사진 원본 크기의 사본이 사용자 폴더에 영영 남는다.**
     *
     * @param transform 지금 보이는 모양에 더할 변환을 EXIF 방향 값으로(오른쪽 회전 6, 왼쪽 회전 8, 좌우 뒤집기 2, 상하 뒤집기 4 —
     *   [ExifOrientation.of]). 새 방향은 `transform∘지금 방향` 이다([ExifOrientation.compose]). 1(정방향)이면 파일을 열지 않는다.
     */
    suspend fun reorientExif(path: String, transform: Int): Outcome = withContext(IroDispatchers.io) {
        val src = File(path)
        if (!src.isFile) return@withContext Outcome.Failed(Reason.NOT_FOUND, src.name)
        if (ExifOrientation.normalize(transform) == ExifOrientation.NORMAL) return@withContext Outcome.Done(1, 0, 0)
        // **마지막 관문이다.** 화면이 판정을 빠뜨려도 여기서 막는다 — 이 함수 뒤에는
        // 사용자 파일을 다시 쓰는 코드밖에 없다.
        // 형식 거절은 '이 형식은 저장할 수 없다'(UNSUPPORTED)다. 화면(`ExifReader.canRotate`)이 같은 판정으로 메뉴 앞에서 먼저 막는다.
        if (!canRotateFile(src)) return@withContext Outcome.Failed(Reason.UNSUPPORTED, src.name)
        // 덩이·IFD 칸의 길이가 터무니없는 파일은 ExifInterface 에 넘기지 않는다 — 할당이 성공해도 다른 스레드가 죽는다(`ExifContainerGuard`).
        // 원본은 손대지 않은 채 같은 형식 거절로 끝낸다.
        val containerOk = try {
            ExifContainerGuard.allows(src)
        } catch (e: IOException) {
            return@withContext Outcome.Failed(reasonOf(e), src.name)
        }
        if (!containerOk) return@withContext Outcome.Failed(Reason.UNSUPPORTED, src.name)
        // SOS 를 찾지 못한 JPEG 은 다시 쓴 것이 잘렸는지 견줄 끝이 없다([jpegTailOf]) — 같은 형식 거절로 끝낸다.
        if (hasNoJpegTail(src)) return@withContext Outcome.Failed(Reason.UNSUPPORTED, src.name)

        rewriteExif(src) { exif ->
            val current = exif.getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
            // 태그가 없거나 0(정의 안 됨)·깨진 값이면 정방향으로 친다 — 디코더도 그렇게 그렸다(화면이 본 것).
            val next = ExifOrientation.compose(transform, current)
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, next.toString())
        }?.let { return@withContext it }

        // 죽은 작업이 남긴 임시본이 이 폴더에 있으면 함께 걷는다 — 회전은 복사·이동의 대상이
        // 아닌 폴더에서도 일어난다.
        src.parentFile?.let { sweepPartials(it) }
        media.scanAll(listOf(path))
        Outcome.Done(1, 0, 0)
    }

    /**
     * 원본 자리에서 **EXIF 만** 고친다 — 회전·뒤집기([reorientExif])와 위치 지우기([stripLocation])가 함께 지나는 다섯 걸음.
     *
     * `ExifInterface.saveAttributes()` 는 **제자리에서 파일을 다시 쓴다.** 그 도중에 전원이 나가면 반쪽짜리 사진이 남는다. 그래서 복사와
     * 똑같은 절차를 밟는다 — ① 임시본에 복사 → ② 임시본의 태그를 고침([edit]) → 다시 쓴 임시본이 잘리지 않았는지 봄([rewrittenWhole]) →
     * ③ `fsync` → ④ 수정시각 복원 → ⑤ 원자적 `rename` → **부모 디렉터리 `fsync`**. 마지막 것을 빠뜨리면 저널이 없는 FAT(SD)에서 이름만
     * 사라진 상태가 가능하다. 임시 이름은 [PART_PREFIX]·[PART_SUFFIX] 규약을 따른다 — 다른 이름이면 [sweepPartials] 가 걷지 못한다.
     *
     * 형식 관문(어느 그릇인가·덩이·IFD 칸의 길이)은 부르는 쪽이 먼저 지난다. 걸음이 시작되면 끝까지 간다(취소가 닿지 않는다) — 반쯤 된 것을 놓지 않는다.
     *
     * @return 실패면 그 결과(원본은 바이트 하나 바뀌지 않았다), 다 했으면 null.
     */
    private suspend fun rewriteExif(
        src: File,
        /** 다시 쓴 임시본을 놓기 전에 본다 — 거짓이면 놓지 않고 실패로 끝낸다(원본은 그대로). */
        verify: (File) -> Boolean = { true },
        edit: (ExifInterface) -> Unit,
    ): Outcome? {
        val parent = src.parentFile ?: return Outcome.Failed(Reason.IO, src.name)
        val tmp = File(parent, "$PART_PREFIX${UUID.randomUUID().toString().take(8)}$PART_SUFFIX")
        val modified = src.lastModified()

        try {
            withContext(NonCancellable) {
                // ① 임시본으로 복사. 여기서부터 원본은 더 이상 건드리지 않는다.
                FileInputStream(src).use { input ->
                    FileOutputStream(tmp).use { output ->
                        FileUtils.copy(input.fd, output.fd, null, DIRECT_EXECUTOR) { }
                        output.fd.sync()
                    }
                }

                // ② 임시본의 태그만 고친다. 우리 파일 위라 여기서 실패해도 잃을 것이 없다.
                val tailBefore = jpegTailOf(tmp)
                val exif = ExifInterface(tmp.absolutePath)
                edit(exif)
                exif.saveAttributes()
                // saveAttributes 는 디스크가 차면 **말없이 잘린 파일**을 남긴다(함정 표). 잘린 임시본을 원본 자리에 놓지 않는다.
                if (!rewrittenWhole(tmp, tailBefore)) throw IOException("EXIF 를 다시 쓴 파일이 잘렸다")
                if (!verify(tmp)) throw IOException("다시 쓴 파일이 바라던 모양이 아니다")

                // ③ 내용을 디스크에. saveAttributes 는 스스로 sync 하지 않는다.
                FileOutputStream(tmp, true).use { it.fd.sync() }

                // ④ 수정시각을 되살린다. 이것이 없으면 날짜 정렬이 무너지고
                //    이어보기 키(sha256(크기+이름+수정시각))도 끊긴다.
                tmp.setLastModified(modified)

                // ⑤ 원자적 대체 + 부모 디렉터리 fsync.
                Os.rename(tmp.absolutePath, src.absolutePath)
                runCatching {
                    val dirFd = Os.open(parent.absolutePath, OsConstants.O_RDONLY, 0)
                    try {
                        Os.fsync(dirFd)
                    } finally {
                        Os.close(dirFd)
                    }
                }
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { tmp.delete() }
            throw e
        } catch (t: Throwable) {
            withContext(NonCancellable) { tmp.delete() }
            return Outcome.Failed(reasonOf(t), src.name)
        }
        return null
    }

    /**
     * 사진 여럿의 **원본에서 위치(GPS) 태그만** 지운다(갤러리의 '원본에서 위치 지우기'). 수정 시각은 그대로다. 걸음은 회전과 같다([rewriteExif]) —
     * 원본을 바꾸는 길이라 CLAUDE.md '안전' 목록에 있고 화면이 먼저 묻는다.
     *
     * **'나머지는 그대로' 는 회전 저장과 같은 정도다** — ExifInterface 가 EXIF 블록을 통째로 다시 쓴다. 화소·찍은 날·방향·카메라 칸은 남지만,
     * 이 라이브러리가 모르는 칸은 다시 쓸 때 빠질 수 있고 `MakerNote` 는 안의 오프셋이 어긋날 수 있으며, 호환용 칸(`DateTime`·너비·높이·방향 0 따위)이
     * 더해진다(함정 표).
     *
     * **EXIF 밖에 위치가 있는 사진은 건너뛴다**([MetadataLocation.fileHasLocation] — XMP 의 `exif:GPSLatitude`·`photoshop:City`, IPTC 의 도시·나라,
     * 모션 포토의 덧붙은 MP4 `©xyz` — 사본의 검사와 같은 목록). ExifInterface 는 XMP 를 통째로 지울 수는 있어도 그 안의
     * 속성만 고치지 못하고, 통째로 지우면 모션 포토(`MicroVideo`)·편집 기록이 깨진다. 위치를 남긴 채 '지웠다' 고 말하지 않는다. 쓴 뒤에도 EXIF 의 GPS
     * 칸이나 글로 적힌 위치가 남았으면 놓지 않는다(실패로 센다).
     *
     * 파일마다 다섯으로 갈린다 — 지웠다 / 위치가 없었다 / 원본에서 지울 수 없는 형식(JPEG·정지 WebP 가 아니거나 덩이·IFD 칸의 길이가 터무니없거나 파서가
     * 무너졌다) / XMP 에 위치가 있다 / 실패. 한 파일의 실패가 나머지를 멈추지 않는다. 취소는 파일 사이에서만 듣는다(파일 하나는 끝까지 간다).
     *
     * @return [Outcome.Done] 의 `moved` 가 지운 수, `skipped` 가 건너뛴 셋의 합. 갈래는 [onTally] 가 받는다(파일마다 지금까지의 셈 — 중간에
     *   취소돼도 마지막 셈이 남고, [LocationTally.total] 과 견주면 남은 수가 나온다).
     */
    suspend fun stripLocation(
        paths: List<String>,
        onProgress: (Progress) -> Unit,
        onTally: (LocationTally) -> Unit = {},
    ): Outcome = withContext(IroDispatchers.io) {
        var tally = LocationTally(total = paths.size)
        var firstFailure: Reason? = null
        val written = ArrayList<String>()
        val parents = LinkedHashSet<File>()
        try {
            onTally(tally)
            for ((i, path) in paths.withIndex()) {
                currentCoroutineContext().ensureActive()
                val src = File(path)
                onProgress(Progress(0, 0, i, paths.size, src.name))
                // 한 장의 무엇이든(`OutOfMemoryError`·`StackOverflowError` 까지) 그 장의 실패다 — 묶음 전체를 끝내지 않는다. 취소만 그대로 던진다.
                val outcome = try {
                    stripOne(src)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    StripResult.Failed(reasonOf(t))
                }
                tally = when (val r = outcome) {
                    StripResult.Stripped -> {
                        written += path
                        src.parentFile?.let { parents += it }
                        tally.copy(stripped = tally.stripped + 1)
                    }
                    StripResult.NoLocation -> tally.copy(noLocation = tally.noLocation + 1)
                    StripResult.Unsupported -> tally.copy(unsupported = tally.unsupported + 1)
                    StripResult.XmpLocation -> tally.copy(xmpLocation = tally.xmpLocation + 1)
                    is StripResult.Failed -> {
                        if (firstFailure == null) firstFailure = r.reason
                        src.parentFile?.let { parents += it }
                        tally.copy(failed = tally.failed + 1)
                    }
                }
                onTally(tally)
            }
            onProgress(Progress(0, 0, paths.size, paths.size, ""))
        } finally {
            // 취소돼도 이미 바꾼 파일은 미디어 색인에 알리고, 죽은 임시본을 걷는다.
            withContext(NonCancellable) {
                for (dir in parents) sweepPartials(dir)
                if (written.isNotEmpty()) media.scanAll(written)
            }
        }
        // 하나도 못 했고 실패만 있었으면 그 까닭을 말한다(공간·권한 — 사용자가 고칠 수 있는 것).
        val reason = firstFailure
        if (tally.skipped == 0 && tally.stripped == 0 && reason != null) {
            Outcome.Failed(reason, "")
        } else {
            Outcome.Done(tally.stripped, tally.skipped, tally.failed)
        }
    }

    /**
     * 위치 지우기의 셈 — 지웠다·위치가 없었다·원본에서 지울 수 없는 형식·XMP 에 위치가 있어 건너뜀·실패, 그리고 고른 수([total]).
     * 다섯의 합이 [total] 보다 작으면 도중에 멈췄다(취소).
     */
    data class LocationTally(
        val stripped: Int = 0,
        val noLocation: Int = 0,
        val unsupported: Int = 0,
        val xmpLocation: Int = 0,
        val failed: Int = 0,
        val total: Int = 0,
    ) {
        /** 건너뛴 셋의 합. */
        val skipped: Int get() = noLocation + unsupported + xmpLocation

        /** 다루지 못하고 남은 수(취소). */
        val left: Int get() = (total - stripped - skipped - failed).coerceAtLeast(0)
    }

    private sealed interface StripResult {
        data object Stripped : StripResult
        data object NoLocation : StripResult
        data object Unsupported : StripResult
        data object XmpLocation : StripResult
        data class Failed(val reason: Reason) : StripResult
    }

    /** 한 장. 관문(형식·덩이·IFD 칸의 길이) → 글로 적힌 위치(XMP) → EXIF 의 위치(원본을 읽기만) → [rewriteExif] → 다시 쓴 것에 위치가 남지 않았는가. */
    private suspend fun stripOne(src: File): StripResult {
        if (!src.isFile) return StripResult.Failed(Reason.NOT_FOUND)
        // **마지막 관문이다** — 화면이 이름으로 골라도 여기서 내용으로 한 번 더 본다(움직이는 WebP 는 이름으로 모른다).
        if (!ExifPrivacy.canScrubInPlace(src.name) || !canRotateFile(src)) return StripResult.Unsupported
        val containerOk = try {
            ExifContainerGuard.allows(src)
        } catch (e: IOException) {
            return StripResult.Failed(reasonOf(e))
        }
        if (!containerOk) return StripResult.Unsupported
        if (hasNoJpegTail(src)) return StripResult.Unsupported
        // 짜임을 읽지 못한 JPEG — EXIF 밖의 위치를 볼 자리를 모른다. 손대지 않는다.
        val unreadable = try {
            JpegLayout.isUnreadableJpeg(src)
        } catch (e: IOException) {
            return StripResult.Failed(reasonOf(e))
        }
        if (unreadable) return StripResult.Unsupported
        // EXIF 밖의 위치(XMP·IPTC·모션 포토의 덧붙은 영상 — `MetadataLocation`)가 있으면 손대지 않는다. 사본과 같은 목록이다.
        val written = try {
            MetadataLocation.fileHasLocation(src)
        } catch (e: IOException) {
            return StripResult.Failed(reasonOf(e))
        }
        if (written) return StripResult.XmpLocation
        // 위치가 없으면 쓰지 않는다 — 고칠 것이 없는 파일을 다시 쓰면 바이트만 움직인다.
        val has = try {
            hasLocation(ExifInterface(src.absolutePath))
        } catch (e: IOException) {
            return StripResult.Failed(reasonOf(e))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            // 파서가 무너진 파일(`OutOfMemoryError`·`StackOverflowError` 까지) — 원본은 손대지 않고 '지울 수 없는 형식' 으로 둔다.
            return StripResult.Unsupported
        }
        if (!has) return StripResult.NoLocation
        val failed = rewriteExif(
            src,
            verify = { tmp -> !hasLocation(ExifInterface(tmp.absolutePath)) && !MetadataLocation.fileHasLocation(tmp) },
        ) { exif -> for (t in ExifPrivacy.LOCATION_TAGS) exif.setAttribute(t, null) }
        return if (failed is Outcome.Failed) StripResult.Failed(failed.reason) else StripResult.Stripped
    }

    /** 위치 태그가 하나라도 있는가. */
    private fun hasLocation(exif: ExifInterface): Boolean =
        ExifPrivacy.LOCATION_TAGS.any { exif.getAttribute(it) != null }

    /**
     * 이 파일에 회전을 저장할 수 있는가.
     *
     * 기준은 "라이브러리가 쓸 수 있는가" 가 아니라 **"쓰면 실제로 돌아 보이는가"** 다.
     * PNG 은 `saveAttributes` 가 되지만 안드로이드의 PNG 디코더가 EXIF 를 읽지 않아
     * **파일은 바뀌는데 아무 일도 일어나지 않는다.** 움직이는 WebP 는 컨테이너를 다시
     * 쓰는 과정에서 프레임이 보존되는지 확인하지 못했다 — 확인 못 한 것으로 사용자
     * 파일을 걸지 않는다.
     *
     * `core:ui` 의 같은 판정과 뜻이 같아야 한다. 화면은 메뉴를 끄는 데 쓰고, 여기는
     * 실제로 쓰기를 막는 데 쓴다.
     */
    private fun canRotateFile(file: File): Boolean =
        when (file.name.substringAfterLast('.', "").lowercase()) {
            // `jfif`·`jpe` 는 JPEG 의 다른 이름이다(목록이 그림으로 보는 이름과 맞춘다).
            "jpg", "jpeg", "jfif", "jpe" -> true
            "webp" -> !isAnimatedWebp(file)
            else -> false
        }

    /** 움직이는 WebP 인가. RIFF 청크 머리만 훑는다 — 픽셀은 읽지 않는다. */
    private fun isAnimatedWebp(file: File): Boolean = runCatching {
        java.io.RandomAccessFile(file, "r").use { raf ->
            if (raf.length() < 16) return@use false
            val header = ByteArray(12)
            raf.readFully(header)
            if (String(header, 0, 4, Charsets.US_ASCII) != "RIFF") return@use false
            if (String(header, 8, 4, Charsets.US_ASCII) != "WEBP") return@use false
            var pos = 12L
            var scanned = 0
            while (pos + 8 <= raf.length() && scanned < 64) {
                raf.seek(pos)
                val tag = ByteArray(4)
                raf.readFully(tag)
                val name = String(tag, Charsets.US_ASCII)
                val b = ByteArray(4)
                raf.readFully(b)
                val size = (b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8) or
                    ((b[2].toInt() and 0xFF) shl 16) or ((b[3].toInt() and 0xFF) shl 24)
                if (size < 0) return@use false
                when (name) {
                    "ANIM", "ANMF" -> return@use true
                    "VP8X" -> if (size >= 1) {
                        val flags = raf.read()
                        if (flags >= 0 && (flags and 0x02) != 0) return@use true
                    }
                }
                pos += 8 + size + (size and 1)
                scanned++
            }
            false
        }
    }.getOrDefault(false)

    /**
     * 새 폴더. 이름을 맡는 것과 만드는 것이 한 번의 `mkdir(2)` 다([reserveName]) — 그 답의 까닭을 그대로 말한다. 이미 있으면
     * [Reason.EXISTS], 못 만들면 권한·공간·입출력 가운데 실제 까닭이다.
     */
    fun createFolder(parent: String, name: String): Outcome {
        val verdict = PathRules.validate(name)
        if (verdict is PathRules.Verdict.Rejected) return Outcome.Failed(Reason.INVALID_NAME, name)
        val dir = File(parent, (verdict as PathRules.Verdict.Ok).name)
        return reserveName(dir, isDirectory = true)?.let { Outcome.Failed(it, name) } ?: Outcome.Done(1, 0, 0)
    }

    /**
     * 볼륨을 넘는 이동에서 원본의 정체 — 복사 전과 지우기 직전에 `lstat` 으로 읽어 견준다([sourceUnchanged]). 장치·inode 가 다르면 그
     * 이름에 다른 파일이 들어섰고, 크기·수정 시각(나노초까지)이 다르면 복사하는 동안 누가 고쳤다.
     */
    internal data class SourceStamp(val dev: Long, val ino: Long, val size: Long, val mtimeSec: Long, val mtimeNsec: Long) {
        companion object {
            fun of(st: android.system.StructStat): SourceStamp =
                SourceStamp(st.st_dev, st.st_ino, st.st_size, st.st_mtim.tv_sec, st.st_mtim.tv_nsec)
        }
    }

    /**
     * 한 작업이 한 폴더에 쓰는 이름들 — 겹침 열쇠([PathNames.collisionKey] — 대소문자·NFC)로 모은다. 청한 이름([conflictFor])과 실제로 쓴 이름
     * ([placed] — '둘 다 보관' 이 지은 `(2)` 따위)이 함께 든다. `/x/a.txt`·`/y/A.txt`·`/z/a (2).txt` 를 덮어쓰기로 옮기면 둘째가 `A (2).txt` 가
     * 되고, 셋째는 그것과 열쇠가 같아 '둘 다 보관' 이다(넣지 않으면 셋째가 둘째를 덮는다).
     */
    internal class BatchNames {
        private val used = HashSet<String>()

        /**
         * [name] 으로 쓸 항목의 충돌 규칙. 이 작업이 앞서 청했거나 쓴 이름과 열쇠가 같으면 사용자가 무엇을 골랐든 '둘 다 보관' 이다 — 같은 작업의
         * 두 항목이 서로를 덮지 않는다. 처음 보는 이름이면 [chosen] 그대로. 청한 이름의 열쇠를 더한다.
         */
        fun conflictFor(name: String, chosen: Conflict): Conflict =
            if (used.add(PathNames.collisionKey(name))) chosen else Conflict.KEEP_BOTH

        /** 실제로 쓸 이름의 열쇠를 더한다. */
        fun placed(name: String) {
            used.add(PathNames.collisionKey(name))
        }
    }

    internal companion object {

        /** 원본을 지워도 되는가 — 지우기 직전의 정체([after])를 읽었고 복사 전([before])과 같을 때만. 못 읽었으면(null) 지우지 않는다. */
        internal fun sourceUnchanged(before: SourceStamp, after: SourceStamp?): Boolean = after != null && before == after

        /**
         * 같은 스레드에서 바로 부르는 실행자.
         *
         * `FileUtils.copy` 에 `null` 을 넘기면 진행 리스너가 **한 번도 불리지 않는다.**
         * AOSP 자신도 같은 파일 안에서 이것을 쓴다.
         */
        val DIRECT_EXECUTOR: java.util.concurrent.Executor = java.util.concurrent.Executor { it.run() }

        /**
         * 임시 파일 이름. **정의는 [AtomicFileWriter] 에 하나만 있다.**
         *
         * 두 곳에 같은 문자열을 두면 한쪽만 고쳤을 때 `sweepPartials` 가 상대의 임시본을
         * 못 걷어 가고, 그러면 원본 크기의 사본이 사용자 폴더에 영영 남는다.
         */
        val PART_PREFIX = AtomicFileWriter.PART_PREFIX
        val PART_SUFFIX = AtomicFileWriter.PART_SUFFIX

        /** EXIF 를 다시 쓴 JPEG 이 잘리지 않았는지 견줄 끝의 길이(`ImageSaver.JpegTail` 과 같은 값). */
        private const val EXIF_TAIL_BYTES = 4096

        /** PNG 의 서명과 끝 덩이(`IEND` — 길이 0, 이름, CRC). */
        private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        private val PNG_IEND = byteArrayOf(0, 0, 0, 0, 0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte())

        /**
         * JPEG 의 끝 — 화소 자료(SOS 부터)의 마지막 [EXIF_TAIL_BYTES] 바이트. JPEG 이 아니거나 읽지 못하면 null.
         * JPEG 의 `saveAttributes` 는 SOI · 새 EXIF · 나머지를 글자 그대로 옮기므로 다시 쓴 뒤에도 끝이 같아야 한다(`ImageSaver.JpegTail` 과
         * 같은 셈 — 거기는 길이도 보지만, 여기는 방향 태그를 고치며 EXIF 가 줄 수도 있어 끝만 본다). **SOS 앞(EXIF 가 있는 머리)을 끝에 넣지
         * 않는다** — 4 KiB 보다 작은 JPEG 에서 파일 전체를 끝으로 뜨면 고친 EXIF 가 들어가 온전한 파일을 잘린 것으로 읽는다(계측 시험이 잡았다).
         * SOS 를 찾지 못하면(머리 세그먼트가 1,024 개를 넘거나 SOS 앞에서 끝난다) 빈 끝이다 — [rewrittenWhole] 은 그것을 **언제나 거짓**으로
         * 읽고, 원본 자리를 고치는 길은 그 앞에서 '저장할 수 없는 형식' 으로 거절한다([hasNoJpegTail]).
         */
        internal fun jpegTailOf(file: File): ByteArray? = try {
            java.io.RandomAccessFile(file, "r").use { raf ->
                val n = raf.length()
                if (n <= 4) return@use null
                if (raf.read() != 0xFF || raf.read() != 0xD8) return@use null
                // 머리 조각을 건너 SOS(FF DA)의 자리를 찾는다. 길이가 없는 표지(RSTn·TEM)와 채움 FF 는 두 바이트·한 바이트씩.
                var pos = 2L
                var sos = -1L
                var steps = 0
                while (pos + 4 <= n && steps++ < 1024) {
                    raf.seek(pos)
                    if (raf.read() != 0xFF) break
                    val marker = raf.read()
                    when {
                        marker == 0xFF -> pos += 1
                        marker == 0xDA -> { sos = pos; break }
                        marker == 0x01 || marker in 0xD0..0xD7 -> pos += 2
                        else -> pos += 2 + ((raf.read() shl 8) or raf.read())
                    }
                }
                if (sos < 0) return@use ByteArray(0)
                val k = minOf(n - sos, EXIF_TAIL_BYTES.toLong()).toInt()
                ByteArray(k).also {
                    raf.seek(n - k)
                    raf.readFully(it)
                }
            }
        } catch (e: IOException) {
            null
        }

        /** JPEG 인데 견줄 끝(SOS 뒤)을 찾지 못했다 — 다시 쓴 것이 온전한지 알 길이 없다. JPEG 이 아니거나 읽지 못하면 거짓(다른 관문이 본다). */
        internal fun hasNoJpegTail(file: File): Boolean = jpegTailOf(file)?.isEmpty() == true

        /**
         * `saveAttributes` 가 다시 쓴 [file] 이 온전한가. JPEG 은 끝이 [tailBefore] 와 같은가, WebP 는 RIFF 머리의 크기만큼 파일이
         * 있는가(EXIF 청크가 끝에 붙는 그릇이라 끝을 견줄 수 없다 — 잘리면 머리가 말한 길이보다 짧다), PNG 는 `IEND` 로 끝나는가(정제한 사본 —
         * `ShareZips.cleanCopies`. 원본 자리에서는 PNG 를 고치지 않는다). 그 밖의 그릇·읽지 못하면 false.
         */
        internal fun rewrittenWhole(file: File, tailBefore: ByteArray?): Boolean = try {
            java.io.RandomAccessFile(file, "r").use { raf ->
                val n = raf.length()
                if (tailBefore != null) {
                    // 빈 끝 — 견줄 것이 없으면 온전하다고 말하지 않는다(빈 배열끼리는 언제나 같다).
                    if (tailBefore.isEmpty()) return@use false
                    if (n < tailBefore.size + 2) return@use false
                    val now = ByteArray(tailBefore.size)
                    raf.seek(n - now.size)
                    raf.readFully(now)
                    return@use now.contentEquals(tailBefore)
                }
                if (n < 12) return@use false
                val head = ByteArray(12)
                raf.readFully(head)
                if (head.copyOfRange(0, 8).contentEquals(PNG_SIGNATURE)) {
                    // PNG 는 덩이를 차례로 다시 쓰고 `IEND`(길이 0 · 'IEND' · CRC)로 끝난다 — 잘렸으면 끝의 12바이트가 그것이 아니다.
                    if (n < PNG_SIGNATURE.size + PNG_IEND.size) return@use false
                    val end = ByteArray(PNG_IEND.size)
                    raf.seek(n - end.size)
                    raf.readFully(end)
                    return@use end.contentEquals(PNG_IEND)
                }
                if (String(head, 0, 4, Charsets.US_ASCII) != "RIFF" || String(head, 8, 4, Charsets.US_ASCII) != "WEBP") {
                    return@use false
                }
                val size = (head[4].toLong() and 0xFF) or ((head[5].toLong() and 0xFF) shl 8) or
                    ((head[6].toLong() and 0xFF) shl 16) or ((head[7].toLong() and 0xFF) shl 24)
                n >= size + 8
            }
        } catch (e: IOException) {
            false
        }

        /**
         * 예외를 이유로 옮긴다. ZIP 만들기([ZipMaker])도 같은 판단을 쓴다.
         *
         * `FileUtils.copy` 는 `ErrnoException` 을 `rethrowAsIOException()` 으로 바꿔 던지므로,
         * **원인을 한 겹 벗겨야** `ENOSPC` 가 보인다. 벗기지 않으면 저장공간 부족이 언제나
         * '입출력 오류' 가 되어, 사용자는 공간을 비우면 된다는 것을 알 수 없다.
         */
        internal fun reasonOf(t: Throwable): Reason {
            var e: Throwable? = t
            var hop = 0
            while (e != null && hop < 4) {
                if (e is ErrnoException) return reasonOf(e)
                e = e.cause
                hop++
            }
            return Reason.IO
        }

        internal fun reasonOf(e: ErrnoException): Reason = when (e.errno) {
            OsConstants.ENOSPC, OsConstants.EDQUOT -> Reason.NO_SPACE
            OsConstants.ENOENT -> Reason.NOT_FOUND
            OsConstants.EACCES, OsConstants.EPERM, OsConstants.EROFS -> Reason.PERMISSION
            else -> Reason.IO
        }

        /**
         * 이 이름을 우리 것으로 만든다. 맡았으면 null, 못 맡았으면 **그 까닭** — 이미 있으면 [Reason.EXISTS], 볼륨이 그 이름을
         * 받지 않으면 [Reason.INVALID_NAME], 그 밖은 [reasonOf] 의 갈래(권한·공간·없음·입출력).
         *
         * 폴더는 빈 폴더로, 파일은 빈 파일로 맡는다 — `rename(2)` 는 빈 폴더 위로 폴더를,
         * 파일 위로 파일을 원자적으로 덮어쓸 수 있다. 폴더를 `File.mkdir()` 로 만들지 않는 것은 그것이 까닭을 버리기 때문이다
         * (참·거짓뿐이다). FAT(SD 카드)처럼 대소문자를 가르지 않는 볼륨에서는 대소문자만 다른 이름도 '이미 있다' 다.
         */
        internal fun reserveName(target: File, isDirectory: Boolean): Reason? = try {
            if (isDirectory) {
                Os.mkdir(target.absolutePath, OsConstants.S_IRWXU or OsConstants.S_IRWXG or OsConstants.S_IRWXO)
            } else {
                val fd = Os.open(
                    target.absolutePath,
                    OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_WRONLY,
                    OsConstants.S_IRUSR or OsConstants.S_IWUSR or OsConstants.S_IRGRP or OsConstants.S_IROTH,
                )
                Os.close(fd)
            }
            null
        } catch (e: ErrnoException) {
            when (e.errno) {
                OsConstants.EEXIST -> Reason.EXISTS
                // 파일시스템이 그 이름을 받지 않는다(FAT 의 금지 글자·길이) — 이것은 정말 '쓸 수 없는 이름' 이다. 앞의 `PathRules` 가
                // 대개 먼저 거르지만, 볼륨마다 받는 이름이 달라 다 거르지는 못한다.
                OsConstants.EINVAL, OsConstants.ENAMETOOLONG -> Reason.INVALID_NAME
                else -> reasonOf(e)
            }
        }
    }
}
