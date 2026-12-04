package io.github.donggi.iroirobrowser.proxy

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 안드로이드에 묶여 JVM 에서 돌릴 수 없는 이음새를 **소스로** 박는다(판정 자체는 `PageErrorsTest`·`NetErrorsTest`·`:net` 의 `LocalRelayTest` 가
 * 돌려서 본다) — 탭의 오류 콜백이 응답의 머리를 그대로 믿지 않는지, 광고 차단의 엔진 짓기가 던져도 화면에 알리는지.
 */
class RelayAnswerWiringTest {

    private val main = File("src/main/kotlin/io/github/donggi/iroirobrowser")

    /** 소스의 글 — 줄 끝의 CR 은 뗀다(이 저장소에는 CRLF 파일이 섞여 있다). */
    private fun source(path: String): String = File(main, path).readText().replace(Char(13).toString(), "")

    /** [head] 로 시작하는 함수의 몸 — 다음 함수의 머리(네 칸·여덟 칸 들여 쓴 `fun`) 앞까지. */
    private fun body(text: String, head: String): String {
        val start = text.indexOf(head)
        assertTrue(start >= 0, "$head 를 찾지 못했다")
        val next = Regex("(?m)^ {4}( {4})?(private |internal |override )?fun ").find(text, start + head.length)?.range?.first ?: text.length
        return text.substring(start, next)
    }

    @Test
    fun 탭의_오류_콜백은_프록시의_머리를_그대로_믿지_않는다() {
        // 사이트도 `X-Iroiro-Relay`·`X-Squid-Error` 를 달 수 있다 — 콜백은 머리를 읽기만 하고, 믿을지는 PageErrors.proxyAnswer 가 중계에 물어 정한다.
        val error = body(source("browser/PageClients.kt"), "override fun onReceivedHttpError(")
        assertTrue(error.contains("PageErrors.proxyAnswer("))
        assertTrue(error.contains("relayAnswered = { marker -> relay?.answeredRecently(marker) == true }"))
        assertTrue(error.contains("proxyConfigured = relay?.isConfigured == true"))
        assertFalse(error.contains("Source.Relay("), "콜백이 머리만 보고 중계의 오류로 친다")
        assertFalse(error.contains("Source.Proxy("), "콜백이 머리만 보고 프록시 서버의 오류로 친다")
    }

    @Test
    fun 엔진_짓기가_던져도_화면에_알린다() {
        // `rebuild` 가 던지면 '짓는 중' 은 풀리는데 알림이 빠져 화면이 '짓는 중' 을 본 채로 남았다 — 알림도 finally 안에서.
        val rebuild = body(source("adblock/AdBlockService.kt"), "private fun rebuild(")
        val finallyBlock = rebuild.substringAfter("} finally {", "").substringBefore("\n        }")
        assertTrue(finallyBlock.contains("busy = false"))
        assertTrue(finallyBlock.contains("notifyChanged()"), "알림이 finally 밖에 있다")
        assertEquals(1, rebuild.split("notifyChanged()").size - 1)
    }
}
