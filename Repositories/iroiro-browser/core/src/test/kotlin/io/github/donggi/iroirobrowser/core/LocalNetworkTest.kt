package io.github.donggi.iroirobrowser.core

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalNetworkTest {

    @Test
    fun `사설망과 링크 로컬의 IPv4 는 후보다`() {
        for (host in listOf("10.0.0.1", "10.255.255.254", "172.16.0.1", "172.31.255.1", "192.168.0.1", "192.168.49.1", "169.254.1.1", "100.64.0.1", "100.127.255.1")) {
            assertTrue(LocalNetwork.isCandidate(host), host)
        }
    }

    @Test
    fun `멀티캐스트와 한정 브로드캐스트도 후보다`() {
        for (host in listOf("224.0.0.251", "239.255.255.250", "255.255.255.255")) assertTrue(LocalNetwork.isCandidate(host), host)
    }

    @Test
    fun `공인 주소와 범위의 바로 밖은 후보가 아니다`() {
        for (host in listOf("8.8.8.8", "11.0.0.1", "172.15.255.1", "172.32.0.1", "192.167.1.1", "192.169.1.1", "100.63.255.1", "100.128.0.1", "169.253.1.1", "240.0.0.1")) {
            assertFalse(LocalNetwork.isCandidate(host), host)
        }
    }

    @Test
    fun `루프백은 후보가 아니다`() {
        for (host in listOf("127.0.0.1", "127.1.2.3", "[::1]", "::1", "[::ffff:127.0.0.1]", "localhost", "a.localhost", "LOCALHOST.")) {
            assertFalse(LocalNetwork.isCandidate(host), host)
        }
    }

    @Test
    fun `IPv6 는 링크 로컬과 고유 로컬과 멀티캐스트가 후보다`() {
        for (host in listOf("[fe80::1]", "fe80::1", "[fd12:3456::1]", "[fc00::1]", "[ff02::fb]", "[::ffff:192.168.0.1]", "[::ffff:10.1.2.3]")) {
            assertTrue(LocalNetwork.isCandidate(host), host)
        }
        for (host in listOf("[2001:db8::1]", "[2606:4700::1111]", "[::ffff:8.8.8.8]", "[fe00::1]", "[::]")) {
            assertFalse(LocalNetwork.isCandidate(host), host)
        }
    }

    @Test
    fun `local 로 끝나는 이름과 점 없는 이름은 후보다`() {
        for (host in listOf("nas.local", "NAS.Local.", "printer.office.local", "router", "nas", "local", "lan",
            "wiki.internal", "nas.lan", "printer.home.arpa", "Router.Home.Arpa.")) assertTrue(LocalNetwork.isCandidate(host), host)
    }

    @Test
    fun `보통의 이름은 후보가 아니다`() {
        for (host in listOf("example.com", "local.example.com", "notlocal.com", "www.local-news.com", "internal.example.com",
            "evil-lan.com", "xlan.net", "arpa.example", "home.arpa.example.com")) assertFalse(LocalNetwork.isCandidate(host), host)
    }

    @Test
    fun `읽지 못하는 꼴과 빈 것은 후보가 아니다`() {
        // 숫자로 끝나는 다른 꼴은 크로미움이 IP 로 읽는다 — 어느 주소인지 풀지 않으므로 후보로 치지 않는다.
        for (host in listOf("", ".", "0x0a000001", "167772161", "10.1", "010.0.0.1", "[zz::1]", "[fe80::1%eth0]")) {
            assertFalse(LocalNetwork.isCandidate(host), host)
        }
        assertFalse(LocalNetwork.isCandidate(null))
    }
}
