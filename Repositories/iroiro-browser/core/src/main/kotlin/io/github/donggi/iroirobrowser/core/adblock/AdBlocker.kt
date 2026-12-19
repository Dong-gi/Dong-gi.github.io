package io.github.donggi.iroirobrowser.core.adblock

import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 광고 차단 엔진 — 목록들을 읽어 만든다. 만든 뒤에는 바뀌지 않으므로 여러 스레드가 함께 쓴다(WebView 는 요청마다 다른 스레드에서 묻는다).
 *
 * - 네트워크: 막는 규칙 가운데 `$important` 를 먼저, 그다음 보통 규칙을 찾고, 예외(`@@`)가 맞으면 막지 않는다. 쪽(문서) 단위의 예외
 *   (`$document`·`$elemhide`·`$generichide`)는 [page] 가 정한다.
 * - 찾기: `||호스트^` 꼴은 **호스트 표**(요청 호스트와 그 상위 이름만 본다), 나머지는 **낱말 색인**(주소의 낱말이 든 칸만 본다), 낱말이 없는 것은
 *   늘 본다. `$badfilter` 가 가리킨 규칙은 만들 때 뺀다.
 * - 요소 숨김: 쪽을 열 때 [startCss](그 사이트의 것 + 클래스·id 가 없는 일반 규칙), 쪽을 다 연 뒤 [genericCss](쪽이 가진 클래스·id 에
 *   맞는 일반 규칙) — [CosmeticEngine] 의 머리말.
 * - 시간: 요청 하나를 맞추는 시간이 주소 길이에 비례한다(쪽이 지은 아주 긴 주소가 WebView 의 요청 스레드를 세우지 못하게). 정규식은 되짚지
 *   않는 엔진([ListRegex])에 걸음 예산을 두고, 예산을 넘은 정규식 규칙은 그 자리에서 꺼서 [onRegexDisabled] 에
 *   알린다(그 요청의 스레드에서 — 앱은 디버그 기록에 규칙의 앞부분만 남긴다). 정규식 규칙은 색인 밖이라 요청마다 모두 돌므로 **요청 하나에서
 *   목록 하나의 정규식들이 쓰는 걸음의 합**에도 상한을 둔다([ListRegex.shares] — 목록마다 따로, 그 목록의 정규식 규칙 수에 비례하되
 *   [ListRegex.MAX_REQUEST_FACTOR] 배까지, 모든 목록을 합해 [ListRegex.MAX_TOTAL_FACTOR] 배까지(넘으면 고르게 깎는다). 한 목록이 다른 목록을
 *   굶기지 못한다. 넘으면 그 요청에서 그 목록의 남은 정규식 규칙을 보지 않고, 끄지는
 *   않는다. 막는 규칙들과 예외가 따로 받는다 — 막는 쪽이 다 써 버려 예외를 보지 못하면 풀어 줄 요청을 막는다). 상한에 닿은 요청의 수는
 *   [onRegexCapHit] 에 알린다(1·2·4·8… 번째에만 — 요청마다 부르지 않게).
 */
class AdBlocker(
    lists: List<ParsedList>,
    private val onRegexDisabled: ((NetworkRule) -> Unit)? = null,
    private val onRegexCapHit: ((Long) -> Unit)? = null,
) {

    /** 쪽 하나에 대한 결정 — 그 쪽에서 아무것도 막지 않는가, 요소를 숨기지 않는가, 일반 숨김을 쓰지 않는가. */
    class Page(val url: String, val host: String, val allowAll: Boolean, val noCosmetic: Boolean, val noGenericCosmetic: Boolean)

    private val importantBlock = Index()
    private val block = Index()
    private val allow = Index()
    private val pageRules = ArrayList<NetworkRule>()
    private val cosmetic: CosmeticEngine

    val networkRuleCount: Int
    val cosmeticRuleCount: Int

    /** 엔진에 든 정규식 규칙의 수. */
    val regexRuleCount: Int

    /** 정규식 규칙 → 그 목록의 칸([Request.regexLeft]). 만든 뒤 바뀌지 않는다(여러 요청 스레드가 읽기만). */
    private val regexSlots = IdentityHashMap<NetworkRule, Int>()

    /** 목록마다 요청 하나의 걸음 몫 — 규칙 하나의 예산의 몇 배인가([ListRegex.shares]). 목록의 차례대로. */
    internal val regexShares: DoubleArray

    /** 걸음 합의 상한에 닿은 요청의 수. */
    private val capHits = AtomicLong()

    init {
        val bad = HashSet<String>()
        lists.forEach { l -> l.network.forEach { if (it.badfilterOf != null) bad += it.badfilterOf } }
        var count = 0
        var regexes = 0
        val perList = IntArray(lists.size)
        for ((i, l) in lists.withIndex()) {
            for (r in l.network) {
                if (r.badfilterOf != null || r.text in bad) continue
                count++
                if (r.regex != null) {
                    regexes++
                    perList[i]++
                    regexSlots[r] = i
                }
                when {
                    r.exception && (r.document || r.elemhide || r.generichide) -> {
                        pageRules += r
                        if (r.types != 0) allow.add(r)
                    }
                    r.exception -> allow.add(r)
                    r.important -> importantBlock.add(r)
                    else -> block.add(r)
                }
            }
        }
        networkRuleCount = count
        regexRuleCount = regexes
        regexShares = ListRegex.shares(perList)
        cosmetic = CosmeticEngine(lists.flatMap { it.cosmetic })
        cosmeticRuleCount = cosmetic.size
    }

    /** 쪽(주 문서)의 결정. 주 문서를 열 때 한 번. */
    fun page(documentUrl: String): Page {
        val host = Request.hostOf(documentUrl)
        val req = Request(documentUrl, host, RequestType.DOCUMENT, onRegexDisabled)
        startRegex(req, blocking = false)
        var allowAll = false
        var noCosmetic = false
        var noGeneric = false
        for (r in pageRules) {
            if (!r.matchesIgnoringType(req)) continue
            if (r.document) allowAll = true
            if (r.elemhide) noCosmetic = true
            if (r.generichide) noGeneric = true
        }
        if (req.regexCapped) capHit()
        return Page(documentUrl, host, allowAll, noCosmetic || allowAll, noGeneric)
    }

    /** 이 요청을 막는가 — 막으면 막은 규칙, 아니면 null. */
    fun shouldBlock(url: String, page: Page?, types: Int): NetworkRule? {
        if (page?.allowAll == true) return null
        val req = Request(url, page?.host.orEmpty(), types, onRegexDisabled)
        val rule = decide(req)
        if (req.regexCapped) capHit()
        return rule
    }

    private fun decide(req: Request): NetworkRule? {
        startRegex(req, blocking = true)
        importantBlock.find(req)?.let { return it }
        val rule = block.find(req) ?: return null
        // 예외는 따로 된 걸음 몫을 받는다 — 막는 규칙들이 다 써 버리면 예외의 정규식을 보지 못해, 풀어 줄 요청을 막는다.
        startRegex(req, blocking = false)
        return if (allow.find(req) != null) null else rule
    }

    /**
     * 정규식 걸음의 몫을 목록마다 새로 채운다. [blocking] 은 막는 규칙을 볼 차례인가 — 그때만 남은 걸음이 모자라 멈춘 적이 있는 규칙을 건너뛴다
     * ([Request.skipStarved] — 예외는 건너뛰지 않는다).
     */
    private fun startRegex(req: Request, blocking: Boolean) {
        req.skipStarved = blocking
        if (regexShares.isEmpty()) return
        val own = ListRegex.budgetFor(req.url.length)
        if (req.regexLeft.size != regexShares.size) req.regexLeft = LongArray(regexShares.size)
        for (i in regexShares.indices) req.regexLeft[i] = (regexShares[i] * own).toLong()
        req.regexSlots = regexSlots
    }

    private fun capHit() {
        val n = capHits.incrementAndGet()
        if (n and (n - 1) == 0L) onRegexCapHit?.invoke(n)
    }

    /** 쪽을 열 때 넣을 CSS — 그 사이트의 숨김 규칙과 열쇠(클래스·id) 없는 일반 규칙. 숨길 것이 없으면 빈 글. */
    fun startCss(page: Page): String =
        if (page.noCosmetic) "" else rules(cosmetic.startSelectors(page.host, generic = !page.noGenericCosmetic))

    /** 쪽이 가진 클래스·id([classes]·[ids] — 점·샵 없는 이름)에 맞는 일반 숨김 규칙의 CSS. */
    fun genericCss(page: Page, classes: Collection<String>, ids: Collection<String>): String =
        if (page.noCosmetic || page.noGenericCosmetic) "" else rules(cosmetic.genericFor(page.host, classes, ids))

    /** 열쇠 없는 일반 규칙의 수·열쇠 있는 일반 규칙의 수(재기에). */
    val genericAlwaysCount: Int get() = cosmetic.alwaysCount
    val genericKeyedCount: Int get() = cosmetic.keyedCount

    /** 선택자마다 한 줄 — 잘못된 선택자 하나가 나머지를 망치지 않게([CosmeticEngine.css] — 사용자가 숨긴 요소와 같은 꼴). */
    private fun rules(selectors: List<String>): String = CosmeticEngine.css(selectors)

    /** 규칙을 찾는 색인 하나 — 호스트 표·낱말 칸·늘 볼 것. */
    private class Index {
        val byHost = HashMap<String, ArrayList<NetworkRule>>()
        val byToken = HashMap<String, ArrayList<NetworkRule>>()
        val others = ArrayList<NetworkRule>()

        fun add(r: NetworkRule) {
            when {
                r.host != null -> byHost.getOrPut(r.host) { ArrayList(1) } += r
                r.token != null -> byToken.getOrPut(r.token) { ArrayList(1) } += r
                else -> others += r
            }
        }

        fun find(req: Request): NetworkRule? {
            if (byHost.isNotEmpty() && req.host.isNotEmpty()) {
                for (h in Domains.suffixes(req.host)) {
                    byHost[h]?.let { list -> for (r in list) if (r.matches(req)) return r }
                }
            }
            if (byToken.isNotEmpty()) {
                for (t in req.tokens) {
                    byToken[t]?.let { list -> for (r in list) if (r.matches(req)) return r }
                }
            }
            for (r in others) if (r.matches(req)) return r
            return null
        }
    }
}
