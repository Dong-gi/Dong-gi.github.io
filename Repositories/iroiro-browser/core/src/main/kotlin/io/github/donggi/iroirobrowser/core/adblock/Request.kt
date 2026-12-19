package io.github.donggi.iroirobrowser.core.adblock

import java.util.Locale

/**
 * 막을지 볼 요청 하나 — 주소, 그 요청을 낸 쪽(문서)의 호스트, 요청의 종류([RequestType] 마스크). 주소를 한 번만 소문자로 바꾸고 호스트의 자리와
 * 제1자/제3자를 미리 정한다(규칙 수십 개와 견주는 동안 다시 하지 않게). [onRegexDisabled] 는 이 요청을 맞추다 걸음 예산을 넘어 꺼진 정규식
 * 규칙을 받는다(그 엔진의 알림 — [AdBlocker]).
 */
class Request(
    val url: String,
    documentHost: String,
    val types: Int,
    internal val onRegexDisabled: ((NetworkRule) -> Unit)? = null,
) {

    val urlLower: String = url.lowercase(Locale.ROOT)
    val hostStart: Int
    val hostEnd: Int
    val host: String
    val documentHost: String = documentHost.lowercase(Locale.ROOT)
    val thirdParty: Boolean

    /**
     * 이 요청에서 목록마다 그 목록의 정규식 규칙들이 더 쓸 수 있는 걸음([ListRegex.requestBudgetFor] — 엔진이 목록마다 그 목록의 정규식 규칙 수로
     * 정한다. 칸은 [regexSlots] 가 정한다) — 규칙마다 쓴 만큼 줄고, 0 이하면 그 목록의 남은 정규식 규칙을 보지 않는다. 요청 하나는 한 스레드가
     * 맞춘다(쓰는 자리는 이 요청의 것이다).
     */
    internal var regexLeft: LongArray = longArrayOf(ListRegex.requestBudgetFor(url.length))

    /** 정규식 규칙 → [regexLeft] 의 칸(그 규칙의 목록) — 엔진이 준다. 없으면 모두 칸 0. 만든 뒤 바뀌지 않는다. */
    internal var regexSlots: Map<NetworkRule, Int>? = null

    /**
     * 남은 걸음이 모자라 멈춘 적이 있는 규칙을 건너뛰어도 되는가 — 막는 규칙을 볼 때만 true. 예외(풀어 주기·쪽 단위)는 건너뛰지 않는다(빠지면
     * 풀어 줄 요청을 막는다).
     */
    internal var skipStarved = false

    /** 이 요청에서 걸음 합의 상한 탓에 보지 못한(또는 다 보지 못한) 정규식 규칙이 있었다 — 엔진이 센다([AdBlocker]). */
    internal var regexCapped = false

    /** 정규식 하나가 쓴 걸음을 받는 칸 — 규칙마다 배열을 새로 잡지 않게. */
    internal val regexSteps = LongArray(1)

    init {
        val range = hostRange(urlLower)
        hostStart = range.first
        hostEnd = range.last + 1
        host = if (hostEnd > hostStart) urlLower.substring(hostStart, hostEnd) else ""
        thirdParty = Domains.isThirdParty(host, this.documentHost)
    }

    /**
     * 주소의 낱말들(글자·숫자·`%` 의 묶음) — 낱말 색인을 찾는다. **같은 낱말은 한 번만** — 나오는 대로 모두 담으면 한 낱말을 수만 번 되풀이한
     * 주소(쪽이 지을 수 있다)에서 그 낱말의 규칙들을 되풀이한 수만큼 다시 맞춰 시간이 주소 길이의 제곱으로 는다.
     */
    val tokens: List<String> by lazy(LazyThreadSafetyMode.NONE) {
        val out = ArrayList<String>(16)
        val seen = HashSet<String>()
        var i = 0
        val s = urlLower
        while (i < s.length) {
            if (!FilterParser.isTokenChar(s[i])) {
                i++
                continue
            }
            val start = i
            while (i < s.length && FilterParser.isTokenChar(s[i])) i++
            if (i - start >= 2) {
                val token = s.substring(start, i)
                if (seen.add(token)) out += token
            }
        }
        out
    }

    companion object {
        /** [url](소문자) 안의 호스트 자리 — 사용자 정보(`user@`)와 포트는 뺀다. 없으면 빈 범위. */
        fun hostRange(url: String): IntRange {
            val scheme = url.indexOf("://")
            if (scheme < 0) return IntRange.EMPTY
            val start = scheme + 3
            var end = url.length
            for (i in start until url.length) {
                val c = url[i]
                if (c == '/' || c == '?' || c == '#') {
                    end = i
                    break
                }
            }
            var hostStart = start
            val at = url.lastIndexOf('@', end - 1)
            if (at >= start) hostStart = at + 1
            var hostEnd = end
            if (hostStart < end && url[hostStart] == '[') {
                val close = url.indexOf(']', hostStart)
                if (close in hostStart until end) hostEnd = close + 1
            } else {
                val colon = url.indexOf(':', hostStart)
                if (colon in hostStart until end) hostEnd = colon
            }
            return if (hostEnd > hostStart) hostStart until hostEnd else IntRange.EMPTY
        }

        /** 주소의 호스트(소문자). */
        fun hostOf(url: String): String {
            val lower = url.lowercase(Locale.ROOT)
            val r = hostRange(lower)
            return if (r.isEmpty()) "" else lower.substring(r.first, r.last + 1)
        }
    }
}
