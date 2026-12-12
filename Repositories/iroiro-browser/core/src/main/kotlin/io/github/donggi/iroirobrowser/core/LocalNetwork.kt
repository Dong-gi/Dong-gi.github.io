package io.github.donggi.iroirobrowser.core

import java.util.Locale

/**
 * Android 17 의 '로컬 망 보호' 가 막는 주소인가를 **글자만 보고** 어림한다 — 이름을 풀지 않는다. 시스템이 막는 것은 Wi-Fi·이더넷으로
 * 나가는 사설망·링크 로컬·멀티캐스트 주소와 `.local` 이름이고(셀룰러·VPN 은 아니다), 앱은 어느 망으로 나갈지 모른다. 그래서 이것은
 * **후보**다 — 권한이 없을 때 실패의 까닭을 고르고 권한을 물을 자리를 정하는 데만 쓰고, 이것으로 요청을 막지는 않는다.
 *
 * 루프백(127.x·`::1`)은 후보가 아니다(로컬 망 보호의 대상이 아니다 — 앱 안의 중계가 거기서 듣는다).
 */
object LocalNetwork {

    /** [host] 는 주소의 호스트(`URL.getHost`·`Uri.getHost` — IPv6 는 괄호가 있어도 없어도). */
    fun isCandidate(host: String?): Boolean {
        if (host.isNullOrEmpty()) return false
        val h = host.lowercase(Locale.ROOT).trimEnd('.')
        if (h.isEmpty()) return false
        if (h.startsWith('[') || ':' in h) {
            val address = IpLiterals.ipv6Bytes(h.removePrefix("[").removeSuffix("]")) ?: return false
            return isLocal(address)
        }
        IpLiterals.ipv4Bytes(h)?.let { return isLocal(it) }
        // 숫자로 끝나는 그 밖의 꼴(16진수·짧은 꼴)은 크로미움이 IP 로 읽는다 — 어느 주소인지 여기서 풀지 않는다.
        if (IpLiterals.endsInNumber(h)) return false
        if (h == "localhost" || h.endsWith(".localhost")) return false
        // 망 안에서만 풀리는 이름 — 점 없는 이름(공유기·NAS 를 그렇게 부른다)과 [LOCAL_SUFFIXES] 로 끝나는 이름.
        return '.' !in h || LOCAL_SUFFIXES.any { h.endsWith(".$it") }
    }

    /**
     * 사설망의 주소로 풀리곤 하는 이름의 끝 — mDNS 의 `local`, 이 앱의 기본 예외인 `internal`, 공유기가 나눠 주는 `lan`·`home.arpa`(RFC 8375).
     * 이름을 풀지 않으므로 어림이다 — 그 밖의 이름(사내 도메인 등)이 사설망으로 풀리는 것은 알지 못한다.
     */
    private val LOCAL_SUFFIXES = listOf("local", "internal", "lan", "home.arpa")

    private fun isLocal(a: ByteArray): Boolean {
        if (IpLiterals.isLoopback(a)) return false
        if (IpLiterals.isLinkLocal(a)) return true
        val v4 = when {
            a.size == 4 -> a
            isMapped(a) -> a.copyOfRange(12, 16)
            else -> null
        }
        if (v4 != null) {
            val b0 = v4[0].toInt() and 0xff
            val b1 = v4[1].toInt() and 0xff
            return when {
                b0 == 10 -> true
                b0 == 172 && b1 in 16..31 -> true
                b0 == 192 && b1 == 168 -> true
                // 통신사 공유 주소(100.64.0.0/10) — 문서의 범위에 들어 있다.
                b0 == 100 && b1 in 64..127 -> true
                // 멀티캐스트와 한정 브로드캐스트.
                b0 in 224..239 -> true
                else -> v4.all { (it.toInt() and 0xff) == 255 }
            }
        }
        if (a.size != 16) return false
        val first = a[0].toInt() and 0xff
        // 고유 로컬(fc00::/7 — 사설망의 IPv6)과 멀티캐스트(ff00::/8).
        return (first and 0xfe) == 0xfc || first == 0xff
    }

    private fun isMapped(a: ByteArray): Boolean =
        a.size == 16 && (0 until 10).all { a[it].toInt() == 0 } && (a[10].toInt() and 0xff) == 0xff && (a[11].toInt() and 0xff) == 0xff
}
