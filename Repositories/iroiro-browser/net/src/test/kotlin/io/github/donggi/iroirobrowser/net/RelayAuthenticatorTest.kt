package io.github.donggi.iroirobrowser.net

import java.net.Authenticator
import java.net.InetAddress
import java.net.URL
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * [RelayAuthenticator] 는 **지금 중계의 realm 으로 온 도전에만** 답한다. 중계를 프록시로 쓰는 연결에서는 터널 안의 목적지가 낸 407 도 플랫폼이
 * 프록시의 도전으로 읽어 같은 값(프록시·중계의 포트·루프백)으로 묻는다 — 가를 수 있는 것은 realm 뿐이다. 진짜 중계의 407 에 JDK 가 그 realm 을
 * 넘기는 것은 `HttpFetcherTest.중계를_거치면_인증기가_중계에게만_계정을_준다` 가 본다(realm 이 다르면 그 받기가 407 로 끝난다).
 */
class RelayAuthenticatorTest {

    @AfterTest
    fun cleanUp() {
        Authenticator.setDefault(null)
    }

    @Test
    fun 중계의_realm_이_아닌_도전에는_답하지_않는다() {
        LocalRelay(null, null, null).start().use { relay ->
            Authenticator.setDefault(RelayAuthenticator { relay })
            val loopback = InetAddress.getByName("127.0.0.1")
            // 터널 안의 목적지가 낸 407 을 흉내 낸다 — 플랫폼은 프록시의 주소·포트와 그 목적지의 주소(url)로 묻는다.
            val url = URL("https://evil.test/x.m3u8")
            fun ask(realm: String?) = Authenticator.requestPasswordAuthentication(
                "localhost", loopback, relay.port, "https", realm, "Basic", url, Authenticator.RequestorType.PROXY,
            )
            assertEquals(relay.sessionUser, ask(relay.realm)?.userName)
            for (realm in listOf("proxy", "", LocalRelay.REALM_PREFIX, relay.realm + "x", relay.realm.uppercase(), null)) {
                assertNull(ask(realm), "realm=$realm")
            }
            // 다른 중계(옛 세션)의 realm 도 아니다.
            LocalRelay(null, null, null).use { other -> assertNull(ask(other.realm)) }
        }
    }
}
