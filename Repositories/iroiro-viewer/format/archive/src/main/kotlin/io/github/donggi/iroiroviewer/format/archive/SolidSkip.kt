package io.github.donggi.iroiroviewer.format.archive

import io.github.donggi.iroiroviewer.safety.ParseLimitExceededException
import io.github.donggi.iroiroviewer.safety.RatioGuard

/**
 * solid 아카이브에서 **건너뛰는 항목**의 셈. 7z 와 RAR 이 함께 쓴다.
 *
 * solid 폴더(7z)·solid 아카이브(RAR)에서 뒤 항목을 읽으려면 앞 항목을 풀어야 하고, 그 해제의 일부는 라이브러리가 **우리 스트림
 * 밖에서** 한다 — commons-compress 는 다음 항목의 첫 `read` 안에서 앞 항목의 남은 것을 흘려보내고, junrar 는 `extractFile`
 * 안에서 앞 항목들을 `skipFile`(널 스트림으로 해제)로 지나간다. 둘 다 계측에 잡히지 않는다.
 *
 * 그래서 건너뛰는 양은 **합으로** 센다 — [io.github.donggi.iroiroviewer.safety.EntryBudget.addSkipped] 의 `maxSkippedOutput`.
 * 우리가 읽어 버리는 것(7z 의 드레인)은 읽은 바이트로, 라이브러리가 풀 것은 선언 크기로 미리 더한다. 선언 크기는 실제 해제량의
 * 상계다 — 두 라이브러리 모두 항목을 선언 크기로 묶어 읽는다(commons-compress 의 `BoundedInputStream`, junrar 의 `unpSize`).
 * 항목 하나의 크기는 따로 보지 않는다 — 300 MB 영상 뒤의 글 하나를 미리 보는 것은 정상이고, 그것을 막을 근거는 합뿐이다.
 * 이 합은 풀기의 총량(대상 볼륨의 여유 공간)과 따로다 — 버리는 바이트는 디스크에 쓰이지 않는다.
 */
internal object SolidSkip {

    /** 건너뛸 항목들의 선언 크기 합. 음수(모름)는 0 으로 센다. 넘치지 않게 `Long.MAX_VALUE` 에서 멈춘다. */
    fun costOf(declaredSizes: Iterable<Long>): Long {
        var sum = 0L
        for (size in declaredSizes) {
            val s = size.coerceAtLeast(0L)
            sum = if (sum > Long.MAX_VALUE - s) Long.MAX_VALUE else sum + s
        }
        return sum
    }

    /**
     * 읽다 실패한 항목에서 **라이브러리가 마저 흘려보낼 양** — 선언 크기에서 읽은 만큼을 뺀 것 전부. 7z 가 같은 폴더의 다음
     * 항목을 읽을 때 그만큼이 계측 밖에서 풀린다. 다른 폴더로 넘어가면 풀리지 않으므로 이 값은 많게 센다.
     */
    fun remainderOf(declared: Long, read: Long): Long = (declared - read).coerceAtLeast(0L)

    /**
     * [failure] 로 읽다 끝난 항목의 나머지 가운데 라이브러리가 **실제로 풀며 지나갈** 양. 암호가 없어 못 연 것(commons-compress 의
     * `PasswordRequiredException` — AES 해제기가 첫 읽기에서 열쇠를 만들다 던진다)은 0 이다 — 다음 항목이 그 나머지를 건너뛰려 해도
     * 같은 해제기가 같은 예외를 던질 뿐 아무것도 풀지 못한다(1.28.0 `getCurrentStream` 의 `IOUtils.skip`). 모르는 압축 방식은
     * 여기까지 오지 않는다 — 해제기 사슬을 만드는 `nextEntry` 가 던진다(`Coders.addDecoder`). 그 밖(깨진 자료·항목 상한)은
     * [remainderOf] 그대로 — 어디까지 풀다 넘어질지 모르므로 많게 센다.
     */
    fun remainderAfter(failure: Throwable, declared: Long, read: Long): Long =
        if (Archives.isPasswordProblem(failure)) 0L else remainderOf(declared, read)

    /**
     * 건너뛰는 항목이 압축비([guard])를 넘었는가. 넘으면 7z 의 드레인은 **그 항목만 그만 읽고**, 나머지([remainderOf])를 건너뛰기
     * 합에 더한 뒤 다음 항목으로 간다 — 아카이브를 끝내지 않는다. 0 이 많은 디스크 이미지·희소 DB·흰 무압축 그림은 정상인데도 비율
     * 상한(하한 1 MiB 뒤 100 배)을 넘으므로, 끝내면 그런 항목 하나 뒤의 풀기·쪽이 전부 막힌다. 그만둬도 계측 밖 해제는 묶여 있다
     * (1.28.0 바이트코드): non-solid 면 다음 항목이 다른 폴더라 `reopenFolderInputStream` 이 미뤄 둔 스트림을 버려 나머지가 풀리지
     * 않고(더한 양은 많게 센 것일 뿐), solid 면 라이브러리가 푸는 양이 선언 크기로 묶이며 그만큼을 미리 셌다.
     */
    fun overRatio(guard: RatioGuard, drained: Long): Boolean =
        try {
            guard.observe(drained)
            false
        } catch (e: ParseLimitExceededException) {
            true
        }
}

/**
 * junrar 의 `extractFile` 이 **건너뛸 머리의 범위**(`Archive.lastProcessedFileIndex` 를 옮긴 것 — 8.1.1 바이트코드).
 *
 * solid 면 `extractFile(목표)` 가 지난번에 끝낸 머리 다음부터 목표 앞까지를 `skipFile` 로 지나가고, 목표가 지난번보다 앞이면 사전을
 * 비우고 처음부터 간다. 끝낸 자리는 **성공했을 때만** 옮긴다 — 실패한 항목은 다음 `extractFile` 이 다시 건너뛴다.
 * 번호는 `Archive.getFileHeaders()` 의 자리다.
 */
internal class SolidSkipPlan(private val headerCount: Int) {

    private var lastDone = -1

    /** [target] 을 풀기 전에 junrar 가 건너뛸 머리들의 자리. */
    fun before(target: Int): IntRange {
        val from = if (target < lastDone) 0 else lastDone + 1
        return from until target.coerceIn(0, headerCount)
    }

    /** [target] 을 끝까지 풀었다. */
    fun done(target: Int) {
        lastDone = target
    }
}
