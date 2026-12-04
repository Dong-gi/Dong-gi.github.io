package io.github.donggi.iroirobrowser.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProxySettingsTest {

    @Test
    fun 비밀번호는_문자열에_나오지_않는다() {
        val s = ProxySettings.DEFAULT.copy(host = "proxy.example", user = "user-zz9", password = "s3cret-pw")
        assertFalse("s3cret-pw" in s.toString())
        assertFalse("user-zz9" in s.toString())
    }

    @Test
    fun 기본값은_켜져_있고_설정이_비어_있다() {
        assertTrue(ProxySettings.DEFAULT.enabled)
        assertFalse(ProxySettings.DEFAULT.isComplete)
        assertEquals(10443, ProxySettings.DEFAULT.port)
        assertTrue(ProxySettings.DEFAULT.copy(host = "p.example").isComplete)
    }

    @Test
    fun 호스트_칸() {
        assertNull(ProxySettings.checkHost("proxy.example.com"))
        assertNull(ProxySettings.checkHost("10.0.0.5"))
        assertNull(ProxySettings.checkHost("::1"))
        assertNotNull(ProxySettings.checkHost(""))
        assertNotNull(ProxySettings.checkHost("https://proxy.example.com"))
        assertNotNull(ProxySettings.checkHost("proxy.example.com:10443"))
        assertNotNull(ProxySettings.checkHost("proxy .example.com"))
    }

    @Test
    fun 포트_칸() {
        assertNull(ProxySettings.checkPort("10443"))
        assertNotNull(ProxySettings.checkPort("0"))
        assertNotNull(ProxySettings.checkPort("70000"))
        assertNotNull(ProxySettings.checkPort("abc"))
    }

    @Test
    fun 기본_예외는_정해_둔_목록이다() {
        val rules = Bypass.DEFAULT.rules()
        assertEquals(
            listOf("*.local", "*.internal", "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "fc00::/7"),
            rules,
        )
        assertTrue(Bypass.DEFAULT.simpleHostnames)
        // 이 기기 안의 주소와 링크 로컬은 넘기지 않는다 — 옛 기본값(localhost·127.0.0.0/8·169.254.0.0/16)이 저장된 설정에서도.
        val old = Bypass(listOf("localhost", "nas.lan", "a.localhost"), listOf("127.0.0.0/8", "10.0.0.0/8", "169.254.0.0/16", "::1/128", "fe80::/10"), false, false)
        assertEquals(listOf("nas.lan", "10.0.0.0/8"), old.rules())
    }

    @Test
    fun 사설망을_끄면_빠지고_겹치는_것은_한_번() {
        val b = Bypass(listOf("a.test", "a.test"), listOf("10.0.0.0/8"), privateNetworks = true, simpleHostnames = false)
        assertEquals(listOf("a.test", "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "fc00::/7"), b.rules())
        assertEquals(listOf("a.test", "10.0.0.0/8"), b.copy(privateNetworks = false).rules())
    }

    @Test
    fun 호스트_무늬를_고른다() {
        assertEquals("*.example.com", Bypass.normalizeHost(".Example.com"))
        assertEquals("*.local", Bypass.normalizeHost("*.local"))
        assertEquals("xn--3e0b707e.kr", Bypass.normalizeHost("한국.kr"))
        assertFailsWith<Bypass.Invalid> { Bypass.normalizeHost("*") }
        assertFailsWith<Bypass.Invalid> { Bypass.normalizeHost("http://x.test") }
        assertFailsWith<Bypass.Invalid> { Bypass.normalizeHost("x.test:80") }
        assertFailsWith<Bypass.Invalid> { Bypass.normalizeHost("a b") }
    }

    @Test
    fun 숫자로_끝나는_호스트는_점_네_개의_십진_IPv4_만() {
        // 크로미움은 이것들을 IP 규칙으로 읽는다 — `010.0.0.1` 은 8진수라 8.0.0.1(공인 주소), `10.1` 은 10.0.0.1, `0x0a.0.0.1` 은 10.0.0.1.
        assertEquals("192.168.1.10", Bypass.normalizeHost("192.168.1.10"))
        assertEquals("0.0.0.0", Bypass.normalizeHost("0.0.0.0"))
        for (raw in listOf("010.0.0.1", "10.1", "0x0a.0.0.1", "192.168.001.1", "2130706433", "1.2.3.4.5", "foo.123", "256.0.0.1", "v1.2")) {
            assertFailsWith<Bypass.Invalid>(raw) { Bypass.normalizeHost(raw) }
        }
        // 무늬(`*.`)는 IP 로 읽히지 않는다 — 크로미움도 글자로 견준다.
        assertEquals("*.0.0.1", Bypass.normalizeHost("*.0.0.1"))
        assertEquals("box.123abc", Bypass.normalizeHost("box.123abc"))
    }

    @Test
    fun IP_대역의_앞의_0_은_받지_않는다() {
        // 크로미움은 `010.0.0.0/8` 을 8.0.0.0/8(공인)로 읽고 `08.…` 은 받지 않는다(WebView 에 길을 거는 순간 던진다).
        for (raw in listOf("010.0.0.0/8", "08.0.0.0/8", "192.168.01.0/24", "::ffff:010.0.0.0/104")) {
            val e = assertFailsWith<Bypass.Invalid>(raw) { Bypass.normalizeCidr(raw) }
            assertTrue("8진수" in e.message.orEmpty(), raw)
        }
        assertEquals("0.0.0.0/8", Bypass.normalizeCidr("0.0.0.0/8"))
        assertEquals("::ffff:10.0.0.0/104", Bypass.normalizeCidr("::ffff:10.0.0.0/104"))
        assertEquals("2001:0db8::/32", Bypass.normalizeCidr("2001:0DB8::/32"))
        // 유니코드 숫자는 IP 가 아니다(코틀린의 isDigit 은 받는다).
        assertFailsWith<Bypass.Invalid> { Bypass.normalizeCidr("١٠.0.0.0/8") }
    }

    @Test
    fun IP_대역을_고른다() {
        assertEquals("10.0.0.0/8", Bypass.normalizeCidr("10.0.0.0/8"))
        assertEquals("192.168.0.1/32", Bypass.normalizeCidr("192.168.0.1"))
        assertEquals("fc00::/7", Bypass.normalizeCidr("[FC00::]/7"))
        assertEquals("fd00::1/128", Bypass.normalizeCidr("fd00::1"))
        assertFailsWith<Bypass.Invalid> { Bypass.normalizeCidr("0.0.0.0/0") }
        assertFailsWith<Bypass.Invalid> { Bypass.normalizeCidr("10.0.0.0/33") }
        assertFailsWith<Bypass.Invalid> { Bypass.normalizeCidr("example.com/8") }
        assertFailsWith<Bypass.Invalid> { Bypass.normalizeCidr("::/0") }
    }

    @Test
    fun 이_기기_안의_주소는_예외로_받지_않는다() {
        // 넣어도 듣지 않는 규칙이다(WebView 의 길은 암묵 예외를 빼고, 앱의 HTTP 도 바로 보내지 않는다) — 설정이 받지 않고 까닭을 말한다.
        for (raw in listOf("localhost", "LOCALHOST", "a.localhost", "*.localhost", "127.0.0.1")) {
            val e = assertFailsWith<Bypass.Invalid>(raw) { Bypass.normalizeHost(raw) }
            assertTrue("이 기기 안의 주소" in e.message.orEmpty(), raw)
        }
        for (raw in listOf("127.0.0.0/8", "127.0.0.1", "::1", "[::1]/128", "0:0:0:0:0:0:0:1", "::ffff:127.0.0.0/104")) {
            val e = assertFailsWith<Bypass.Invalid>(raw) { Bypass.normalizeCidr(raw) }
            assertTrue("이 기기 안의 주소" in e.message.orEmpty(), raw)
        }
        // 링크 로컬도 받지 않는다(바로 열지 않는다) — 글은 따로.
        for (raw in listOf("169.254.0.0/16", "169.254.1.1", "fe80::/10", "fe80::1", "febf::1")) {
            val e = assertFailsWith<Bypass.Invalid>(raw) { Bypass.normalizeCidr(raw) }
            assertTrue("링크 로컬" in e.message.orEmpty(), raw)
        }
        assertTrue(Bypass.isLocalRule("169.254.0.0/16") && Bypass.isLocalRule("*.localhost") && Bypass.isLocalRule("[::1]/128"))
        // 이름만 닮은 것은 그대로 받는다.
        assertEquals("localhost.example.com", Bypass.normalizeHost("localhost.example.com"))
        assertEquals("mylocalhost", Bypass.normalizeHost("mylocalhost"))
        assertEquals("127.example.com", Bypass.normalizeHost("127.example.com"))
        assertEquals("169.254.example.org", Bypass.normalizeHost("169.254.example.org"))
        assertEquals("*.127.0.0.1.nip.io", Bypass.normalizeHost("*.127.0.0.1.nip.io"))
        assertFalse(Bypass.isLocalRule("127.example.com") || Bypass.isLocalRule("fd00::/8") || Bypass.isLocalRule("10.0.0.0/8"))
        assertEquals("fec0::/10", Bypass.normalizeCidr("fec0::/10"))
        assertEquals("12.7.0.0/16", Bypass.normalizeCidr("12.7.0.0/16"))
    }

    @Test
    fun 공인_대역은_가린다() {
        assertTrue(Bypass.isPublicCidr("8.8.8.0/24"))
        assertTrue(Bypass.isPublicCidr("2001:db8::/32"))
        assertFalse(Bypass.isPublicCidr("10.1.0.0/16"))
        assertFalse(Bypass.isPublicCidr("172.20.0.0/16"))
        assertFalse(Bypass.isPublicCidr("192.168.49.0/24"))
        assertFalse(Bypass.isPublicCidr("169.254.0.0/16"))
        assertFalse(Bypass.isPublicCidr("fd12::/16"))
        assertTrue(Bypass.isPublicCidr("172.32.0.0/16"))
    }

    @Test
    fun 목록_글을_가른다() {
        assertEquals(listOf("a.test", "b.test", "10.0.0.0/8"), Bypass.split("a.test, b.test\n# 주석\n10.0.0.0/8 # 사내\n\n"))
    }

    @Test
    fun 출구_확인의_답() {
        val exit = ExitTrace.parse("fl=1\nh=cloudflare.com\nip=203.0.113.7\nts=1\nloc=us\n")
        assertEquals(ExitInfo("203.0.113.7", "US"), exit)
        assertFalse(exit!!.looksDirect)
        assertTrue(ExitTrace.parse("ip=1.2.3.4\nloc=KR")!!.looksDirect)
        assertNull(ExitTrace.parse("<html>blocked</html>"))
        assertEquals(ExitInfo("1.2.3.4", null), ExitTrace.parse("ip=1.2.3.4\nloc=XYZ"))
    }

    @Test
    fun 길이_같은지() {
        // 길이 같으면 중계를 다시 세우지 않는다 — 설정에서 '저장' 만 눌러도 받던 HLS·DASH 가 끊기지 않게.
        val on = ProxySettings.DEFAULT.copy(host = "proxy.example", user = "u", password = "p")
        assertTrue(on.sameRoute(on.copy()))
        assertTrue(on.sameRoute(on.copy(host = " proxy.example ")))
        // 출구 확인 주소는 길이 아니다.
        assertTrue(on.sameRoute(on.copy(exitCheckUrl = "https://other.example/trace")))
        assertFalse(on.sameRoute(on.copy(host = "proxy2.example")))
        assertFalse(on.sameRoute(on.copy(port = 443)))
        assertFalse(on.sameRoute(on.copy(user = "v")))
        assertFalse(on.sameRoute(on.copy(password = "q")))
        assertFalse(on.sameRoute(on.copy(bypass = on.bypass.copy(simpleHostnames = false))))
        assertFalse(on.sameRoute(on.copy(enabled = false)))
        // 꺼져 있으면 주소·계정·예외는 길에 쓰이지 않는다 — 켜기만 본다.
        val off = on.copy(enabled = false)
        assertTrue(off.sameRoute(off.copy(host = "proxy2.example", password = "q", bypass = off.bypass.copy(cidrs = emptyList()))))
    }

    @Test
    fun 호스트_이름은_TLS_의_SNI_로_쓸_수_있는_꼴만() {
        // 중계는 원격에 붙을 때 이 이름으로 SNI 를 짓는다 — SNIHostName 이 받지 않는 꼴(밑줄·앞뒤 하이픈·빈 마디·63자 넘는 마디)을 통과시키면
        // 연결마다 IllegalArgumentException 이 났다(뜰 때마다 앱이 죽었다).
        for (bad in listOf("my_proxy.example.com", "-bad.example.com", "bad-.example.com", "proxy..example.com", "a".repeat(64) + ".com", "proxy.example.com?x", ".")) {
            assertNotNull(ProxySettings.checkHost(bad), bad)
            // 끝의 점을 뗀 이름을 SNIHostName 이 정말 받지 않는가 — 판정이 그것과 어긋나지 않게.
            if (bad != ".") assertFailsWith<IllegalArgumentException>(bad) { javax.net.ssl.SNIHostName(ProxySettings.connectHost(bad)) }
        }
        for (good in listOf("proxy.example.com", "proxy.example.com.", "a-b.example.com", "프록시.example.com", "proxy", "p1.example.com")) {
            assertNull(ProxySettings.checkHost(good), good)
            javax.net.ssl.SNIHostName(ProxySettings.connectHost(good)) // 던지지 않는다
        }
        // IP 글자는 SNI 를 쓰지 않는다 — 그대로 통과.
        assertNull(ProxySettings.checkHost("10.0.0.5"))
        assertNull(ProxySettings.checkHost("::1"))
        // 붙을 때는 끝의 점 하나를 뗀다.
        assertEquals("proxy.example.com", ProxySettings.connectHost(" proxy.example.com. "))
        assertEquals("proxy.example.com", ProxySettings.connectHost("proxy.example.com"))
    }

    @Test
    fun 끝_점_둘과_유니코드_점은_SNI_에_닿기_전에_거른다() {
        // 끝 점 하나를 떼고도 점이 남는 이름은 SNIHostName 이 던진다(요청마다 502) — `IDN.toASCII` 는 끝 점을 그대로 두므로 따로 거른다.
        for (bad in listOf("proxy.example.com..", "proxy.example.com.。", "proxy.example.com。.", "10.0.0.5..")) {
            assertNotNull(ProxySettings.checkHost(bad), bad)
        }
        // 유니코드의 점(。．｡)은 `.` 으로 읽는다 — 끝에 하나 있으면 FQDN 꼴의 끝 점처럼 뗀다.
        for (dotted in listOf("proxy。example．com", "proxy.example.com。", "proxy｡example｡com｡")) {
            assertNull(ProxySettings.checkHost(dotted), dotted)
            assertEquals("proxy.example.com", ProxySettings.connectHost(dotted), dotted)
            javax.net.ssl.SNIHostName(ProxySettings.connectHost(dotted)) // 던지지 않는다
        }
    }

    @Test
    fun 국제화_이름은_붙을_때_퓨니코드로_바꾼다() {
        // 이름 풀이와 인증서의 이름 견주기는 ASCII 이름을 본다 — 유니코드 그대로 넘기면 설정은 받는데 붙지 못한다.
        val ace = ProxySettings.connectHost(" 프록시.example.com. ")
        assertEquals(java.net.IDN.toASCII("프록시") + ".example.com", ace)
        assertTrue(ace.startsWith("xn--") && ace.all { it.code < 0x80 }, ace)
        // ASCII 이름·IP 글자는 건드리지 않는다(대소문자도).
        assertEquals("Proxy.Example.com", ProxySettings.connectHost("Proxy.Example.com"))
        assertEquals("10.0.0.5", ProxySettings.connectHost("10.0.0.5"))
        assertEquals("::1", ProxySettings.connectHost("::1"))
        // 바꿀 수 없는 이름은 그대로 돌려주고(던지지 않는다) 설정이 받지 않는다.
        assertEquals("프록_시.example.com", ProxySettings.connectHost("프록_시.example.com"))
        assertNotNull(ProxySettings.checkHost("프록_시.example.com"))
    }
}
