package io.github.donggi.iroirobrowser.core

import java.util.Locale

/**
 * 네트워크 속도 표시의 셈 — 누적 바이트(받은·보낸)를 잇달아 받아 초당 바이트로 바꾸고, 상태 표시줄·알림에 쓸 글로 줄인다. 망에 손대지 않는다
 * (읽는 것은 앱의 `TrafficStats`).
 */
object NetSpeed {

    /** 한 열쇠(인터페이스 등)의 누적 바이트 — 받은 것·보낸 것. */
    data class Counter(val rx: Long, val tx: Long)

    /** 초당 바이트 — 받은 것(내려받기)·보낸 것(올리기). */
    data class Rate(val rx: Long, val tx: Long) {
        operator fun plus(other: Rate) = Rate(rx + other.rx, tx + other.tx)
        val total: Long get() = rx + tx

        companion object {
            val ZERO = Rate(0, 0)
        }
    }

    /** 수와 단위로 나눈 속도 — 상태 표시줄 아이콘은 두 줄(수 위, 단위 아래)로 그린다. */
    data class Reading(val number: String, val unit: String) {
        override fun toString() = "$number $unit"
    }

    /**
     * 초당 바이트를 사람이 읽는 꼴로 — 가장 작은 단위는 KB/s(1000 바이트), 10 밑은 소수 한 자리(`4.2`), 그 위는 정수(`123`), 1000 이 되기 전에
     * 다음 단위로(`999.6 KB/s` 는 `1.0 MB/s`). 0.05 KB/s 밑과 음수는 `0`.
     */
    fun format(bytesPerSecond: Long): Reading {
        var value = bytesPerSecond.coerceAtLeast(0) / 1000.0
        var unit = 0
        while (value >= ROLL_OVER && unit < UNITS.lastIndex) {
            value /= 1000.0
            unit++
        }
        val number = when {
            value < 0.05 -> "0"
            value < 9.95 -> String.format(Locale.ROOT, "%.1f", value)
            else -> String.format(Locale.ROOT, "%.0f", value)
        }
        return Reading(number, UNITS[unit])
    }

    /** 반올림하면 1000 이 되는 값 — 그때부터 다음 단위로 쓴다. */
    private const val ROLL_OVER = 999.5

    private val UNITS = listOf("KB/s", "MB/s", "GB/s")

    /**
     * 열쇠마다의 누적 바이트를 잇달아 받아 초당 바이트를 낸다 — 앞 표본 둘([WINDOW]개)까지 거슬러 가장 오래된 것과 견준다(1초마다 받으면 약 2초의
     * 평균). 시스템이 누적을 잠깐 묵혀 주면(같은 값을 두 번) 1초 사이로는 0 과 두 배가 번갈아 나오는데, 두 사이로 견주면 고르게 된다. 처음 본
     * 열쇠는 기준만 잡는다(그 열쇠의 지난 누적을 한꺼번에 세지 않게 — 새로 붙은 망). 누적이 줄었으면(인터페이스가 다시 섰다) 0 으로 친다.
     */
    class Meter {
        private val history = ArrayDeque<Pair<Long, Map<String, Counter>>>()

        /** 기준을 버린다 — 다음 [sample] 은 기준만 잡는다(화면이 꺼졌다 켜진 뒤처럼 사이가 끊겼을 때). */
        fun reset() {
            history.clear()
        }

        /**
         * [atMs] 때의 누적([now])을 받아 속도를 낸다 — 앞 표본이 없으면(처음·[reset] 뒤) null 이고 기준만 잡는다. 바로 앞 표본과의 사이가
         * [MIN_GAP_MS] 보다 짧거나 시각이 거꾸로면 null 이고 이 표본을 버린다(짧은 사이로 나누면 값이 튄다). 결과의 열쇠는 앞 표본에도 있던 것뿐이다.
         */
        fun sample(atMs: Long, now: Map<String, Counter>): Map<String, Rate>? {
            val newest = history.lastOrNull()
            if (newest != null && atMs - newest.first < MIN_GAP_MS) return null
            val out = if (newest == null) null else HashMap<String, Rate>().also { out ->
                for ((key, c) in now) {
                    val (at, base) = history.firstOrNull { key in it.second } ?: continue
                    val b = base.getValue(key)
                    val gap = atMs - at
                    out[key] = Rate(perSecond(c.rx - b.rx, gap), perSecond(c.tx - b.tx, gap))
                }
            }
            history.addLast(atMs to now)
            while (history.size > WINDOW) history.removeFirst()
            return out
        }

        private fun perSecond(delta: Long, gapMs: Long): Long = if (delta <= 0) 0 else delta * 1000 / gapMs

        companion object {
            const val MIN_GAP_MS = 200L

            /** 견주려고 쥐는 앞 표본의 수. */
            const val WINDOW = 2
        }
    }
}
