package io.github.donggi.iroirobrowser.proxy

import java.io.IOException
import java.security.KeyStoreException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * 기기 키가 망가졌을 때의 복구 판단([SecretBox.sealWithRecovery]) — 키 저장소는 JVM 에서 돌릴 수 없어 가짜로 본다. 지킬 것: 멀쩡한 키를 버리지
 * 않는다(버리면 저장된 비밀번호를 다시 열 수 없다), 무엇도 밖으로 던지지 않는다(설정 저장은 메인 스레드다).
 */
class SecretBoxTest {

    /** 부른 차례를 적는 가짜 — [seals] 는 잠그기가 차례로 낼 것(null 이면 던진다). */
    private class Fake(private val seals: List<String?>, private val opens: () -> Boolean, private val resetFails: Boolean = false) {
        val calls = ArrayList<String>()
        private var next = 0

        fun run(): String? = SecretBox.sealWithRecovery(
            seal = {
                calls += "seal"
                seals[next++] ?: throw KeyStoreException("seal")
            },
            storedOpens = {
                calls += "open"
                opens()
            },
            reset = {
                calls += "reset"
                if (resetFails) throw IllegalStateException("reset")
            },
        )
    }

    @Test
    fun 잠그면_그것이고_키를_건드리지_않는다() {
        val f = Fake(listOf("sealed"), { true })
        assertEquals("sealed", f.run())
        assertEquals(listOf("seal"), f.calls)
    }

    @Test
    fun 못_잠갔어도_저장된_값이_열리면_키를_버리지_않는다() {
        val f = Fake(listOf(null), { true })
        assertNull(f.run())
        assertEquals(listOf("seal", "open"), f.calls)
    }

    @Test
    fun 못_잠갔고_저장된_값도_안_열리면_키를_버리고_한_번_더() {
        val f = Fake(listOf(null, "fresh"), { false })
        assertEquals("fresh", f.run())
        assertEquals(listOf("seal", "open", "reset", "seal"), f.calls)
    }

    @Test
    fun 버리기나_다시_잠그기가_던져도_밖으로_나가지_않는다() {
        val reset = Fake(listOf(null, "never"), { false }, resetFails = true)
        assertNull(reset.run())
        assertEquals(listOf("seal", "open", "reset"), reset.calls)
        val again = Fake(listOf(null, null), { false })
        assertNull(again.run())
        assertEquals(listOf("seal", "open", "reset", "seal"), again.calls)
    }

    @Test
    fun 열리는지_묻다가_던지면_알_수_없는_것이라_버리지_않는다() {
        val f = Fake(listOf(null), { throw IOException("keystore") })
        assertNull(f.run())
        assertEquals(listOf("seal", "open"), f.calls)
    }
}
