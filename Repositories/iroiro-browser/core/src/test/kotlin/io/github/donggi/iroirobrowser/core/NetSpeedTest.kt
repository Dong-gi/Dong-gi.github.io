package io.github.donggi.iroirobrowser.core

import io.github.donggi.iroirobrowser.core.NetSpeed.Counter
import io.github.donggi.iroirobrowser.core.NetSpeed.Rate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NetSpeedTest {

    private fun f(bps: Long) = NetSpeed.format(bps).toString()

    @Test
    fun 가장_작은_단위는_KB_이고_10_밑은_소수_한_자리() {
        assertEquals("0 KB/s", f(0))
        assertEquals("0 KB/s", f(-5))
        assertEquals("0 KB/s", f(40))
        assertEquals("0.1 KB/s", f(60))
        assertEquals("0.5 KB/s", f(500))
        assertEquals("4.2 KB/s", f(4_200))
        assertEquals("9.9 KB/s", f(9_940))
        assertEquals("10 KB/s", f(9_950))
        assertEquals("123 KB/s", f(123_456))
    }

    @Test
    fun 반올림해_1000_이_되면_다음_단위로() {
        assertEquals("999 KB/s", f(999_499))
        assertEquals("1.0 MB/s", f(999_500))
        assertEquals("2.4 MB/s", f(2_400_000))
        assertEquals("45 MB/s", f(45_000_000))
        assertEquals("1.0 GB/s", f(999_600_000))
        // GB/s 위의 단위는 없다 — 그대로 GB/s 로 센다.
        assertEquals("1500 GB/s", f(1_500_000_000_000))
    }

    @Test
    fun 두_줄로_그릴_수와_단위() {
        val r = NetSpeed.format(2_400_000)
        assertEquals("2.4", r.number)
        assertEquals("MB/s", r.unit)
    }

    @Test
    fun 처음_표본은_기준만_잡고_다음부터_초당_바이트() {
        val m = NetSpeed.Meter()
        assertNull(m.sample(1_000, mapOf("a" to Counter(1_000, 100))))
        val r = m.sample(2_000, mapOf("a" to Counter(3_000, 600)))!!
        assertEquals(Rate(2_000, 500), r["a"])
        // 둘째부터는 두 표본 앞과 — 1초 전(2_000)이 아니라 3초 전(1_000)과 견준다.
        val r2 = m.sample(4_000, mapOf("a" to Counter(7_000, 600)))!!
        assertEquals(Rate(2_000, 166), r2["a"])
    }

    @Test
    fun 묵은_누적이_끼어도_고르다() {
        // 시스템이 같은 누적을 두 번 주면 1초 사이로는 0 과 두 배가 번갈아 나온다 — 두 사이로 견주면 고르다.
        val m = NetSpeed.Meter()
        val seen = listOf(0L, 0L, 2_000L, 2_000L, 4_000L, 4_000L, 6_000L)
        val rates = seen.mapIndexedNotNull { i, rx -> m.sample(i * 1_000L, mapOf("a" to Counter(rx, 0)))?.get("a")?.rx }
        assertEquals(listOf(0L, 1_000L, 1_000L, 1_000L, 1_000L, 1_000L), rates)
    }

    @Test
    fun 새로_본_열쇠는_기준만_잡고_사라진_열쇠는_빠진다() {
        val m = NetSpeed.Meter()
        m.sample(0, mapOf("a" to Counter(0, 0)))
        val r = m.sample(1_000, mapOf("a" to Counter(10, 10), "b" to Counter(1_000_000_000, 5)))!!
        assertEquals(setOf("a"), r.keys)
        // b 는 처음 본 1_000 과 견준다(그보다 앞 표본에는 없다).
        val r2 = m.sample(2_000, mapOf("b" to Counter(1_000_000_100, 5)))!!
        assertEquals(mapOf("b" to Rate(100, 0)), r2)
    }

    @Test
    fun 누적이_줄면_0_으로_친다() {
        val m = NetSpeed.Meter()
        m.sample(0, mapOf("a" to Counter(5_000, 5_000)))
        assertEquals(Rate(0, 1_000), m.sample(1_000, mapOf("a" to Counter(10, 6_000)))!!["a"])
        // 2초 앞(0)과 견주면 받은 것은 줄었다 — 0. 그다음은 다시 선 뒤의 둘과 견준다.
        assertEquals(Rate(0, 500), m.sample(2_000, mapOf("a" to Counter(1_010, 6_000)))!!["a"])
        assertEquals(Rate(1_000, 0), m.sample(3_000, mapOf("a" to Counter(2_010, 6_000)))!!["a"])
    }

    @Test
    fun 짧은_사이는_건너뛰고_reset_뒤에는_다시_기준부터() {
        val m = NetSpeed.Meter()
        m.sample(0, mapOf("a" to Counter(0, 0)))
        // 0.1초 뒤의 표본은 버린다 — 기준도 옮기지 않는다.
        assertNull(m.sample(100, mapOf("a" to Counter(50_000, 0))))
        assertEquals(Rate(60_000, 0), m.sample(1_000, mapOf("a" to Counter(60_000, 0)))!!["a"])
        // 시각이 거꾸로 간 표본도 버린다.
        assertNull(m.sample(500, mapOf("a" to Counter(70_000, 0))))
        m.reset()
        assertNull(m.sample(10_000, mapOf("a" to Counter(9_000_000, 0))))
        assertEquals(Rate(1_000, 0), m.sample(11_000, mapOf("a" to Counter(9_001_000, 0)))!!["a"])
    }

    @Test
    fun 합치기() {
        assertEquals(Rate(3, 7), Rate(1, 2) + Rate(2, 5))
        assertEquals(10, Rate(3, 7).total)
    }
}
