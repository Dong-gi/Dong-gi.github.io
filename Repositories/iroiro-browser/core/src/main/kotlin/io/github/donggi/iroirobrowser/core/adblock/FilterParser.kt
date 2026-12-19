package io.github.donggi.iroirobrowser.core.adblock

import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** 네트워크 규칙 하나 — 막기 또는 예외(`@@`). [FilterParser] 가 만든다. */
class NetworkRule(
    /** 목록의 한 줄 그대로 — `$badfilter` 가 이것으로 짝을 찾는다. */
    val text: String,
    val exception: Boolean,
    /** 주소 무늬. 정규식 규칙이면 null. */
    val pattern: UrlPattern?,
    /** 정규식 규칙(`/…/`)의 정규식 — 주소 길이에 비례하는 시간으로 맞춘다([ListRegex]). */
    val regex: ListRegex?,
    /** `||호스트^` 꼴(호스트 표에 넣는다). 아니면 null. */
    val host: String?,
    /** 걸리는 요청 종류([RequestType] 마스크). */
    val types: Int,
    val party: Int,
    /** `$domain=` — 이 쪽(문서)에서만 / 이 쪽에서는 빼고. */
    val includeDomains: List<String>?,
    val excludeDomains: List<String>?,
    val important: Boolean,
    /** 낱말 색인의 낱말(호스트 규칙·정규식은 null). */
    val token: String?,
    /** 예외의 `$document` — 그 쪽 전체에서 아무것도 막지 않는다. */
    val document: Boolean,
    /** 예외의 `$elemhide` — 그 쪽에서 요소를 숨기지 않는다. */
    val elemhide: Boolean,
    /** 예외의 `$generichide` — 그 쪽에서 일반 숨김 규칙을 쓰지 않는다. */
    val generichide: Boolean,
    /** `$badfilter` 규칙이면 그것이 끄는 규칙의 글(이 규칙 자신은 아무것도 맞추지 않는다). */
    val badfilterOf: String? = null,
) {
    private val regexOff = AtomicBoolean(false)

    /** 남은 걸음 합이 모자라 제 예산을 다 쓰지 못하고 멈춘 적이 있다([matchesRegex]) — 여러 요청 스레드가 본다. 어림이라 경합해도 된다. */
    @Volatile
    private var starved = false

    /**
     * 정규식이 걸음 예산([ListRegex.budgetFor])을 넘어 꺼졌는가 — 그 뒤로 이 규칙은 아무것도 맞추지 않는다(목록을 다시 받거나 켜고 끄면 엔진을
     * 새로 지으며 되살아난다). 예산을 넘은 요청에도 맞지 않은 것으로 친다 — 막는 규칙이면 막지 않고, 예외면 풀어 주지 않는다.
     */
    val regexDisabled: Boolean get() = regexOff.get()

    /**
     * 이 요청에 걸리는가(무늬·종류·제1자/제3자·쪽의 도메인).
     *
     * 요청의 종류는 어림이라([RequestType.guess]) 여럿일 수 있다. **막는 규칙은 그 모두가 자기 종류일 때만** 걸리고(확실할 때만 막는다),
     * **예외는 하나라도 겹치면** 걸린다(의심스러우면 통과시킨다). 종류를 좁힌 막는 규칙(`$ping`·`$script` …)은 목록이 그 종류만 막으려고
     * 좁힌 것이다 — 겹치기만 해도 막으면 EasyPrivacy 의 `*$ping,third-party` 가 종류를 모르는 **모든 제3자 요청**을 막는다(측정 서버·영상
     * CDN·남의 API).
     */
    fun matches(req: Request): Boolean {
        val typeOk = if (exception) types and req.types != 0 else req.types != 0 && req.types and types.inv() == 0
        return typeOk && matchesIgnoringType(req)
    }

    /** 종류는 보지 않고 — 쪽 단위 예외(`$document` 등)를 쪽의 주소와 견줄 때. */
    fun matchesIgnoringType(req: Request): Boolean {
        when (party) {
            FIRST_PARTY -> if (req.thirdParty) return false
            THIRD_PARTY -> if (!req.thirdParty) return false
        }
        if (includeDomains != null && includeDomains.none { Domains.isSameOrSubdomain(req.documentHost, it) }) return false
        if (excludeDomains != null && excludeDomains.any { Domains.isSameOrSubdomain(req.documentHost, it) }) return false
        if (host != null) return Domains.isSameOrSubdomain(req.host, host)
        if (regex != null) return matchesRegex(regex, req)
        val p = pattern ?: return true
        return p.matches(if (p.matchCase) req.url else req.urlLower, req.hostStart, req.hostEnd)
    }

    /**
     * 정규식 규칙 — 제 예산([ListRegex.budgetFor])을 넘으면 이 요청에는 맞지 않은 것으로 치고 규칙을 끈다(처음 끈 부름만 [Request.onRegexDisabled] 에
     * 알린다). 요청 하나에서 목록 하나의 정규식들이 쓰는 걸음 합에도 상한이 있다([Request.regexLeft] — 목록마다 따로) — 남은 걸음이 모자라 멈춘 것은
     * 이 요청에서만 맞지 않은 것으로 치고 **규칙을 끄지 않는다**(규칙의 탓이 아니다). 막는 규칙이면([Request.skipStarved]) [starved] 를 세워, 다음부터
     * 남은 걸음이 제 예산보다 적을 때는 **돌리지 않고 건너뛴다** — 무거운 규칙 하나가 요청마다 남은 합을 다 먹어 뒤의 규칙이 늘 밀리지 않게. 제
     * 예산만큼 남았을 때 다시 돌려, 그 안에 끝나면 [starved] 를 내리고 넘으면 끈다. 예외는 건너뛰지 않는다(빠지면 풀어 줄 요청을 막는다).
     */
    private fun matchesRegex(regex: ListRegex, req: Request): Boolean {
        if (regexOff.get()) return false
        val slot = req.regexSlots?.get(this) ?: 0
        val left = req.regexLeft[slot]
        val input = if (regex.ignoreCase) req.urlLower else req.url
        val own = ListRegex.budgetFor(input.length)
        if (left <= 0 || (req.skipStarved && starved && left < own)) {
            req.regexCapped = true
            return false
        }
        val result = regex.find(input, minOf(own, left), req.regexSteps)
        req.regexLeft[slot] = left - req.regexSteps[0]
        return when (result) {
            ListRegex.Result.MATCH, ListRegex.Result.NO_MATCH -> {
                if (req.skipStarved && starved) starved = false
                result == ListRegex.Result.MATCH
            }
            ListRegex.Result.OVER_BUDGET -> {
                if (own <= left) {
                    if (regexOff.compareAndSet(false, true)) req.onRegexDisabled?.invoke(this)
                } else {
                    if (req.skipStarved) starved = true
                    req.regexCapped = true
                }
                false
            }
        }
    }

    override fun toString(): String = text

    companion object {
        const val ANY_PARTY = 0
        const val FIRST_PARTY = 1
        const val THIRD_PARTY = 2
    }
}

/** 요소 숨김 규칙 하나(`##`·`#@#`). [include] 가 비면 모든 쪽(일반 규칙). */
class CosmeticRule(val selector: String, val exception: Boolean, val include: List<String>, val exclude: List<String>)

/** 목록 하나를 읽은 것. [regexProgram] 은 받은 정규식 규칙들의 명령 수 합. */
class ParsedList(val network: List<NetworkRule>, val cosmetic: List<CosmeticRule>, val skipped: Int, val regexProgram: Long = 0) {

    /** 쥔 무게의 어림 — 규칙 수와 정규식 명령 수의 합(엔진을 짓다 메모리가 모자랄 때 끌 목록을 고르는 데). */
    val weight: Long get() = network.size.toLong() + cosmetic.size + regexProgram
}

/**
 * 광고 목록(ABP·uBO·AdGuard 의 공통 문법과 hosts 꼴)을 읽는다. **맞출 수 없는 규칙은 건너뛴다** — 응답을 고치는 것(`$csp`·`$replace`·
 * `$removeparam`·`$redirect-rule` 만 단 것), 스크립트를 끼우는 것(`##+js`·`#%#`·`#$#`), HTML 거르기(`##^`), uBO·ABP 의 절차 선택자(`:has-text`
 * 등), 팝업 막기, 모르는 선택지. 모르는 것을 넓게 막기보다 건너뛰는 쪽을 고른다(쪽이 깨지지 않게).
 */
object FilterParser {

    /**
     * 목록 하나가 쥐는 정규식 규칙 수의 상한. 명령 수 상한([ListRegex.MAX_PROGRAM])은 규칙마다라, 짧은 정규식 규칙을 백만 줄 넣은 목록 하나가
     * 메모리를 GB 단위로 쓰게 할 수 있었다(엔진을 지을 때마다 — 앱을 켤 때도 — 프로세스가 죽는다). 목록 넷을 모두 합쳐도 수십 개다.
     */
    const val MAX_REGEX_RULES = 1_000

    /** 목록 하나의 정규식 명령 수 합의 상한 — 명령 하나에 바이트 열 남짓과 글자 모둠 하나가 든다. 목록 넷을 모두 합쳐도 수천이다. */
    const val MAX_REGEX_PROGRAM = 500_000

    fun parse(text: String): ParsedList {
        val network = ArrayList<NetworkRule>()
        val cosmetic = ArrayList<CosmeticRule>()
        var skipped = 0
        var regexRules = 0
        var regexProgram = 0L
        text.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("!") || line.startsWith("[") || (line.startsWith("#") && !line.startsWith("##") && !line.startsWith("#@#"))) {
                return@forEach
            }
            val cosmeticRule = cosmetic(line)
            when {
                cosmeticRule != null -> cosmetic += cosmeticRule
                isCosmeticSyntax(line) -> skipped++
                else -> {
                    // 정규식 규칙은 상한([MAX_REGEX_RULES]·[MAX_REGEX_PROGRAM]) 안에서만 — 넘는 것은 건너뛴다(수 상한에 닿은 뒤로는 읽지도 않는다).
                    val rule = network(line, regexAllowed = regexRules < MAX_REGEX_RULES)
                    val regex = rule?.regex
                    when {
                        rule == null -> skipped++
                        regex != null && !regexFits(regexRules, regexProgram, regex.size) -> skipped++
                        else -> {
                            if (regex != null) {
                                regexRules++
                                regexProgram += regex.size
                            }
                            network += rule
                        }
                    }
                }
            }
        }
        return ParsedList(network, cosmetic, skipped, regexProgram)
    }

    /** 정규식 규칙 하나([size] 명령)를 더 받을까 — 이미 받은 것이 [rules] 개·[program] 명령일 때. */
    internal fun regexFits(rules: Int, program: Long, size: Int): Boolean = rules < MAX_REGEX_RULES && program + size <= MAX_REGEX_PROGRAM

    // ── 요소 숨김 ──────────────────────────────────────────────────────────────────────────────────────────────

    private val COSMETIC_MARKERS = listOf("#@#", "##", "#?#", "#@?#", "#$#", "#@$#", "#%#", "#@%#", "#^#")

    /** 도메인 부분 뒤에 요소 숨김의 표지가 있는가(지원하지 않는 꼴까지 — 그것들은 네트워크 규칙으로 읽지 않고 건너뛴다). */
    private fun isCosmeticSyntax(line: String): Boolean {
        val i = line.indexOf('#')
        if (i < 0) return false
        val domains = line.substring(0, i)
        return domains.none { it == '/' || it == '|' || it == '$' || it == '^' || it == '@' } &&
            COSMETIC_MARKERS.any { line.startsWith(it, i) }
    }

    private fun cosmetic(line: String): CosmeticRule? {
        val i = line.indexOf('#')
        if (i < 0) return null
        val exception = line.startsWith("#@#", i)
        if (!exception && !line.startsWith("##", i)) return null
        val domainsPart = line.substring(0, i)
        if (domainsPart.any { it == '/' || it == '|' || it == '$' || it == '^' || it == '@' }) return null
        val selector = line.substring(i + if (exception) 3 else 2).trim()
        if (selector.isEmpty() || !isPlainSelector(selector)) return null
        val include = ArrayList<String>()
        val exclude = ArrayList<String>()
        if (domainsPart.isNotEmpty()) {
            for (d in domainsPart.split(',')) {
                val name = d.trim().lowercase(Locale.ROOT)
                if (name.isEmpty()) continue
                // uBO 의 `example.*`(모든 최상위 도메인)는 어림할 수 없다 — 그 이름은 뺀다.
                if ('*' in name) continue
                if (name.startsWith("~")) exclude += name.substring(1) else include += name
            }
            if (include.isEmpty() && exclude.isEmpty()) return null
        }
        return CosmeticRule(selector, exception, include, exclude)
    }

    /**
     * 브라우저가 그대로 아는 CSS 선택자인가 — uBO·ABP·AdGuard 의 절차 선택자와 스크립트·HTML 규칙은 아니다. 그리고 **제 규칙 밖으로 넘치지
     * 않는가**([closedSelector]) — 숨김 규칙들은 한 `<style>` 에 이어 붙으므로([CosmeticEngine.css]) 한 줄이 뒤 규칙(사용자가 숨긴 요소 포함)을
     * 삼키거나 다른 규칙을 들여올 수 있다.
     */
    internal fun isPlainSelector(s: String): Boolean {
        if (s.startsWith("+") || s.startsWith("^")) return false
        if ('{' in s || '}' in s) return false
        if (!closedSelector(s)) return false
        return PROCEDURAL.none { s.contains(it, ignoreCase = true) }
    }

    /**
     * 선택자가 제 자리에서 닫히는가 — CSS 의 낱말 나누기(토큰화)를 흉내 낸다. 거르는 것: 맨 앞 `@`(`@import url(…);x` 는 규칙을 들여오고 `@media` 는
     * 뒤를 감싼다)와 맨 앞 `<!--`·`-->`(스타일 시트의 맨 윗자리에서는 버려지는 낱말이라 그 뒤의 `@` 가 맨 앞이 된다), 따옴표 밖의 주석 꼴(슬래시 뒤 별표, 별표 뒤 슬래시 — 닫히지 않은 주석은 뒤를 모두 먹는다), 따옴표 밖의 `;`, 탭 밖의 제어 글자,
     * 닫히지 않은 따옴표, 짝이 맞지 않는 `(`·`[`(열린 묶음은 그 뒤의 `{…}` 까지 삼킨다), 끝의 홀로 선 `\`(뒤에 붙는 `{` 를 글자로 만든다), `url(`
     * (이스케이프로 쓴 이름도 — 따옴표 없는 `url(` 은 따옴표·괄호를 다르게 읽어 짝 검사를 비켜 간다. 선택자에는 쓸 일이 없다). 따옴표 **안**의 `;`·
     * 주석 꼴·괄호는 글자일 뿐이라 받는다 — `[href^="…"]`·`[style*="a;b"]` 같은 목록의 규칙이 그대로 산다(그래서 사용자 숨김의
     * [HideSelectors.isSafeSelector] 를 쓰지 않는다 — 그것은 따옴표를 거부한다).
     */
    internal fun closedSelector(s: String): Boolean {
        val head = s.trimStart()
        if (head.startsWith("@") || head.startsWith("<!--") || head.startsWith("-->")) return false
        val open = CharArray(s.length)
        var depth = 0
        var quote = ' '
        // 지금 읽는 이름(낱말)의 길이와 그것이 여태 `url` 의 앞부분인가 — `(` 앞의 이름이 `url` 이면 거른다.
        var nameLength = 0
        var urlSoFar = true
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (isControl(c)) return false
            if (c == '\\') {
                // 다음 글자는 낱말의 일부다(구조가 아니다) — 끝에 홀로 서면 뒤에 붙는 글자를 먹는다.
                if (i + 1 >= s.length || isControl(s[i + 1])) return false
                if (quote != ' ') {
                    i += 2
                    continue
                }
                // 따옴표 밖의 이스케이프는 이름의 글자 하나다 — 16진(여섯 자리까지, 뒤의 빈칸 하나는 그 일부)이면 그 글자로 풀어 이름에 더한다.
                var j = i + 1
                var code = 0
                while (j < s.length && j - i <= 6 && Character.digit(s[j], 16) >= 0) {
                    code = code * 16 + Character.digit(s[j], 16)
                    j++
                }
                val decoded: Char
                if (j > i + 1) {
                    decoded = if (code in 1..0xFFFF) code.toChar() else '\uFFFD'
                    if (j < s.length && (s[j] == ' ' || s[j] == '\t')) j++
                } else {
                    decoded = s[j]
                    j++
                }
                urlSoFar = urlSoFar && nameLength < 3 && decoded.lowercaseChar() == "url"[nameLength]
                nameLength++
                i = j
                continue
            }
            if (quote != ' ') {
                if (c == quote) quote = ' '
                i++
                continue
            }
            if (c.isLetterOrDigit() || c == '-' || c == '_' || c.code >= 0x80) {
                urlSoFar = urlSoFar && nameLength < 3 && c.lowercaseChar() == "url"[nameLength]
                nameLength++
                i++
                continue
            }
            when (c) {
                '"', '\'' -> quote = c
                ';' -> return false
                '/' -> if (i + 1 < s.length && s[i + 1] == '*') return false
                '*' -> if (i + 1 < s.length && s[i + 1] == '/') return false
                '(', '[' -> {
                    if (c == '(' && nameLength == 3 && urlSoFar) return false
                    open[depth++] = c
                }
                ')', ']' -> {
                    val want = if (c == ')') '(' else '['
                    if (depth == 0 || open[depth - 1] != want) return false
                    depth--
                }
            }
            nameLength = 0
            urlSoFar = true
            i++
        }
        return quote == ' ' && depth == 0
    }

    /** 선택자에 둘 수 없는 제어 글자 — 탭만 받는다(CSS 의 빈칸이고 목록의 속성 값에 실제로 든다). 줄바꿈 꼴(LF·CR·FF)은 닫히지 않은 글을 끝내 뒤를 엉클어 놓는다. */
    private fun isControl(c: Char): Boolean = (c < ' ' && c != '\t') || c == '\u007f'

    internal val PROCEDURAL = listOf(
        ":has-text(", ":contains(", ":-abp-", ":xpath(", ":upward(", ":matches-css", ":matches-attr", ":matches-path", ":matches-prop",
        ":min-text-length(", ":watch-attr(", ":remove(", ":remove-attr(", ":remove-class(", ":style(", ":others(", ":if(", ":if-not(",
        ":nth-ancestor(", ":shadow", ":matches-media(", "+js(",
    )

    // ── 네트워크 ──────────────────────────────────────────────────────────────────────────────────────────────

    private val HOSTS_PREFIXES = listOf("0.0.0.0 ", "127.0.0.1 ", "0.0.0.0\t", "127.0.0.1\t")
    private val HOST_CHARS = Regex("[a-z0-9.-]+")
    private val HOST_RULE = Regex("\\|\\|([a-z0-9-]+(\\.[a-z0-9-]+)*)\\^")
    private val OPTION = Regex("~?[a-z0-9_-]+(=.*)?")

    /** 한 줄을 네트워크 규칙으로. 쓸 수 없으면 null. [regexAllowed] 가 false 면 정규식 규칙은 읽지 않고 null(목록의 상한 — [parse]). */
    fun network(line: String, regexAllowed: Boolean = true): NetworkRule? {
        HOSTS_PREFIXES.firstOrNull { line.startsWith(it) }?.let { prefix ->
            val host = line.substring(prefix.length).trim().substringBefore(' ').substringBefore('#').lowercase(Locale.ROOT)
            if (host.isEmpty() || host == "localhost" || host == "0.0.0.0" || !HOST_CHARS.matches(host)) return null
            return hostRule("||$host^", host, exception = false)
        }
        var rest = line
        val exception = rest.startsWith("@@")
        if (exception) rest = rest.substring(2)
        var options = emptyList<String>()
        val dollar = rest.lastIndexOf('$')
        if (dollar >= 0) {
            val parts = rest.substring(dollar + 1).split(',')
            if (parts.all { OPTION.matches(it.lowercase(Locale.ROOT)) }) {
                options = parts
                rest = rest.substring(0, dollar)
            }
        }
        if (options.any { it.trim().equals("badfilter", ignoreCase = true) }) {
            // 같은 글의 규칙을 끈다 — `$badfilter` 를 뺀 글이 그 규칙의 글이다.
            val kept = options.filterNot { it.trim().equals("badfilter", ignoreCase = true) }
            val target = (if (exception) "@@" else "") + rest + (if (kept.isEmpty()) "" else "$" + kept.joinToString(","))
            return NetworkRule(line, exception, null, null, null, 0, NetworkRule.ANY_PARTY, null, null, false, null, false, false, false, target)
        }
        val o = Options()
        for (opt in options) if (!o.read(opt, exception)) return null
        val pageLevel = o.document || o.elemhide || o.generichide
        // 쪽 단위 예외만 적었으면 쪽에만 걸린다(그 쪽의 요청 하나하나를 풀어 주는 규칙이 아니다).
        if (pageLevel && !o.typesGiven) o.types = 0
        // 주 문서만 막으라는 규칙은 쓰지 않는다(막은 쪽을 보일 화면이 없다).
        if (!pageLevel && (o.blocksDocumentOnly || o.types == 0)) return null
        if (rest.length > 2 && rest.startsWith("/") && rest.endsWith("/")) {
            if (!regexAllowed) return null
            // 우리 엔진이 받지 않는 꼴(앞뒤 보기 등)·틀린 꼴·너무 긴 것은 건너뛴다([ListRegex] — 되짚지 않아 주소 길이에 비례하는 시간).
            val regex = ListRegex.compile(rest.substring(1, rest.length - 1), ignoreCase = !o.matchCase) ?: return null
            return NetworkRule(line, exception, null, regex, null, o.types, o.party, o.include, o.exclude, o.important, null,
                o.document, o.elemhide, o.generichide)
        }
        val lower = rest.lowercase(Locale.ROOT)
        // `||호스트^` — 호스트 표(목록의 규칙 대부분이 이 꼴이다).
        if (!o.matchCase) {
            HOST_RULE.matchEntire(lower)?.let { m ->
                return NetworkRule(line, exception, null, null, m.groupValues[1], o.types, o.party, o.include, o.exclude, o.important, null,
                    o.document, o.elemhide, o.generichide)
            }
        }
        val pattern = UrlPattern.parse(rest, o.matchCase) ?: return null
        return NetworkRule(line, exception, pattern, null, null, o.types, o.party, o.include, o.exclude, o.important,
            token(if (o.matchCase) rest.lowercase(Locale.ROOT) else lower), o.document, o.elemhide, o.generichide)
    }

    private fun hostRule(text: String, host: String, exception: Boolean) = NetworkRule(
        text, exception, null, null, host, RequestType.DEFAULT, NetworkRule.ANY_PARTY, null, null, false, null, false, false, false,
    )

    /** 선택지를 읽는 동안의 상태. */
    private class Options {
        /** 걸리는 종류. 종류를 하나도 적지 않으면 기본(주 문서·팝업 빼고 다). */
        var types = RequestType.DEFAULT
        var typesGiven = false
            private set
        private var negatedTypes = 0
        var party = NetworkRule.ANY_PARTY
        var include: List<String>? = null
        var exclude: List<String>? = null
        var important = false
        var matchCase = false
        var document = false
        var elemhide = false
        var generichide = false
        private var sawDocumentBlock = false

        /** 막는 규칙이 종류로 `$document` 만 적었다 — 쓰지 않는다. */
        val blocksDocumentOnly: Boolean get() = sawDocumentBlock && !typesGiven

        /** 선택지 하나. 쓸 수 없는 것이면 false(규칙을 버린다). */
        fun read(rawOpt: String, exception: Boolean): Boolean {
            val opt = rawOpt.trim()
            val negated = opt.startsWith("~")
            val name = opt.removePrefix("~").substringBefore('=').lowercase(Locale.ROOT)
            val value = opt.substringAfter('=', "")
            val type = RequestType.byName(name)
            if (type != null) {
                when {
                    // 팝업만 막는 규칙은 쓰지 않는다(`~popup` 은 아무것도 바꾸지 않는다).
                    type == RequestType.POPUP -> return negated
                    type == RequestType.DOCUMENT && !negated -> if (exception) document = true else sawDocumentBlock = true
                    negated -> negatedTypes = negatedTypes or type
                    else -> {
                        if (!typesGiven) types = 0
                        typesGiven = true
                        types = types or type
                    }
                }
                if (negatedTypes != 0) types = (if (typesGiven) types else RequestType.DEFAULT) and negatedTypes.inv()
                return true
            }
            when (name) {
                "third-party", "3p", "strict3p" -> party = if (negated) NetworkRule.FIRST_PARTY else NetworkRule.THIRD_PARTY
                "first-party", "1p", "strict1p" -> party = if (negated) NetworkRule.THIRD_PARTY else NetworkRule.FIRST_PARTY
                "domain", "from" -> {
                    val inc = ArrayList<String>()
                    val exc = ArrayList<String>()
                    for (d in value.split('|')) {
                        val n = d.trim().lowercase(Locale.ROOT)
                        if (n.isEmpty() || '*' in n || n.startsWith("/")) continue
                        if (n.startsWith("~")) exc += n.substring(1) else inc += n
                    }
                    if (inc.isEmpty() && exc.isEmpty()) return false
                    include = inc.takeIf { it.isNotEmpty() }
                    exclude = exc.takeIf { it.isNotEmpty() }
                }
                "important" -> important = true
                "match-case" -> matchCase = true
                "all" -> {
                    types = RequestType.DEFAULT
                    typesGiven = true
                }
                "elemhide", "ehide" -> if (exception) elemhide = true else return false
                "generichide", "ghide" -> if (exception) generichide = true else return false
                // 막고 무해한 것으로 바꿔 주라는 규칙 — 막기만 한다(예외 쪽은 바꿔 주기만 끄는 것이라 쓰지 않는다).
                "redirect", "rewrite" -> if (exception) return false
                // 쓰지 않는 것 — 응답 고치기·주소 고치기·남의 쪽 띄우기·IP 거르기 등.
                else -> return false
            }
            return true
        }
    }

    /**
     * 낱말 색인의 낱말 — 무늬 안에서 앞뒤가 확실히 끊긴(앵커·구분 글자) 가장 긴 글자·숫자 묶음. 그 낱말은 맞는 주소에 **통째로** 들어 있다.
     * 너무 흔한 낱말은 피한다. 없으면 null(색인 밖 목록).
     */
    internal fun token(pattern: String): String? {
        var p = pattern
        val hostAnchor = p.startsWith("||")
        val startAnchor = !hostAnchor && p.startsWith("|")
        if (hostAnchor) p = p.substring(2) else if (startAnchor) p = p.substring(1)
        val endAnchor = p.endsWith("|")
        if (endAnchor) p = p.dropLast(1)
        var best: String? = null
        var i = 0
        while (i < p.length) {
            if (!isTokenChar(p[i])) {
                i++
                continue
            }
            val start = i
            while (i < p.length && isTokenChar(p[i])) i++
            val end = i
            val boundedLeft = if (start == 0) (hostAnchor || startAnchor) else p[start - 1] != '*'
            val boundedRight = if (end == p.length) endAnchor else p[end] != '*'
            val word = p.substring(start, end)
            if (boundedLeft && boundedRight && word.length >= 2 && word !in COMMON && (best == null || word.length > best.length)) best = word
        }
        return best
    }

    internal fun isTokenChar(c: Char): Boolean = c in 'a'..'z' || c in '0'..'9' || c == '%'

    private val COMMON = setOf("http", "https", "www", "com", "net", "org", "html", "php", "js", "css", "png", "jpg", "gif")
}
