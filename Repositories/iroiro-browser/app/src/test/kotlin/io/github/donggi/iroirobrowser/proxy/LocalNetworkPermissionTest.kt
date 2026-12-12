package io.github.donggi.iroirobrowser.proxy

import io.github.donggi.iroirobrowser.core.ProxySettings
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 로컬 망 권한(Android 17 부터)을 물을 자리의 판단 — 사설망으로 **바로** 가는 주소만. 권한의 상태 자체는 기기의 것이라 여기서 보지 않는다. */
class LocalNetworkPermissionTest {

    private fun settings(enabled: Boolean) = ProxySettings.DEFAULT.copy(enabled = enabled, host = "proxy.example", user = "u", password = "p")

    @Test
    fun 프록시를_껐으면_사설망의_주소는_모두_바로_간다() {
        val route = AppRoute.of(settings(enabled = false), relayPort = null)
        for (url in listOf("http://192.168.0.1/", "https://10.1.2.3:8443/a", "http://nas.local/", "http://router/x", "http://[fd00::1]/")) {
            assertTrue(LocalNetworkPermission.goesToLocalNetwork(url, route), url)
        }
        for (url in listOf("https://example.com/", "http://8.8.8.8/", "http://127.0.0.1:8080/", "http://localhost/")) {
            assertFalse(LocalNetworkPermission.goesToLocalNetwork(url, route), url)
        }
    }

    @Test
    fun 프록시를_켰으면_예외_규칙에_든_사설망만_바로_간다() {
        val on = AppRoute.of(settings(enabled = true), relayPort = 40000)
        // 기본 예외 — 사설망·`*.local`·점 없는 이름.
        assertTrue(LocalNetworkPermission.goesToLocalNetwork("http://192.168.0.1/", on))
        assertTrue(LocalNetworkPermission.goesToLocalNetwork("http://nas.local/", on))
        assertTrue(LocalNetworkPermission.goesToLocalNetwork("http://router/", on))
        // 통신사 공유 주소는 기본 예외에 없다 — 프록시로 간다(이 기기에서는 프록시 서버로만 나간다).
        assertFalse(LocalNetworkPermission.goesToLocalNetwork("http://100.64.0.1/", on))
        // 링크 로컬은 바로 가지 않는다(11-30 — 중계로).
        assertFalse(LocalNetworkPermission.goesToLocalNetwork("http://169.254.1.1/", on))
        assertFalse(LocalNetworkPermission.goesToLocalNetwork("https://example.com/", on))
    }

    @Test
    fun 켰는데_중계가_없으면_아무것도_바로_가지_않는다() {
        val noRelay = AppRoute.of(settings(enabled = true), relayPort = null)
        assertFalse(LocalNetworkPermission.goesToLocalNetwork("http://192.168.0.1/", noRelay))
    }

    @Test
    fun 읽지_못하는_주소와_다른_스킴은_아니다() {
        val route = AppRoute.of(settings(enabled = false), relayPort = null)
        for (url in listOf("", "about:blank", "ftp://192.168.0.1/", "file:///sdcard/x", "data:text/plain,192.168.0.1", "http://", "192.168.0.1")) {
            assertFalse(LocalNetworkPermission.goesToLocalNetwork(url, route), url)
        }
    }

    @Test
    fun 권한의_이름은_플랫폼의_것이고_테더의_것과_같다() {
        assertEquals("android.permission.ACCESS_LOCAL_NETWORK", LocalNetworkPermission.NAME)
        val tether = File("src/main/kotlin/io/github/donggi/iroirobrowser/tether/TetherPermissions.kt").readText()
        assertTrue("\"" + LocalNetworkPermission.NAME + "\"" in tether)
    }

    @Test
    fun 권한은_17_부터만_본다() {
        // 16 에는 없는 권한이다 — 거기서 '없다' 로 치면 사설망의 주소를 열 때마다 묻고(곧바로 거절로 돌아온다) 덮개가 없는 권한을 탓한다.
        assertFalse(LocalNetworkPermission.enforced(36))
        assertTrue(LocalNetworkPermission.enforced(37))
        assertTrue(LocalNetworkPermission.enforced(38))
    }
}
