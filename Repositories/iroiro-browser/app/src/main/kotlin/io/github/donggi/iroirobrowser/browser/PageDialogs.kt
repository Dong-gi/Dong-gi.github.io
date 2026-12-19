package io.github.donggi.iroirobrowser.browser

import io.github.donggi.iroirobrowser.core.adblock.Domains
import io.github.donggi.iroirobrowser.core.adblock.Request
import java.util.Locale

/**
 * 쪽이 띄우게 하는 창(HTTP 인증·JS 대화상자)의 판단 — 순수 함수(JVM 시험 `PageDialogsTest`). 창 자체는 [BrowserActivity] 가 플랫폼
 * `AlertDialog` 로 짓는다. 공통 규칙: **지금 탭의 것만** 띄운다(뒤의 탭이 지금 보는 쪽 위에 창을 띄우지 못하게), 제목에 요청한 호스트를 적는다.
 */
object PageDialogs {

    /** JS 대화상자를 세는 창(ms)과 그 안에서 보이는 수 — 넘으면 그 쪽(주 문서의 사이트)의 대화상자를 모두 저절로 닫는다. */
    const val JS_WINDOW_MS = 10_000L
    const val JS_MAX_IN_WINDOW = 3

    /** 인증 창에 보일 영역 이름(realm)의 길이(코드 포인트). */
    const val REALM_MAX = 60

    /** JS 대화상자의 글 길이(UTF-16 단위) — 쪽이 화면을 글로 덮지 못하게. */
    const val MESSAGE_MAX = 1_000

    /** JS 대화상자의 종류. */
    enum class JsKind { ALERT, CONFIRM, PROMPT, BEFORE_UNLOAD }

    /** [JsGate.decide] 의 답. */
    enum class JsDecision {
        /** 띄운다(셈에 넣었다). */
        SHOW,

        /** 이번에 막기 시작했다 — 저절로 닫고 한 번 알린다. */
        BLOCKED_NOW,

        /** 막는 중이다 — 저절로 닫는다. */
        BLOCKED,
    }

    /**
     * 탭 하나의 JS 대화상자 셈. 열쇠는 그 탭의 **주 문서의 사이트**(등록 도메인 어림 — [Domains])다 — 같은 사이트에 머무는 동안(다시 불러도, 그 아래
     * 이름들로 옮겨 다녀도) 셈과 저절로 막기가 이어진다. 그래서 쪽이 대화상자를 띄우고 스스로 다시 부르는 고리, 세션으로 되살아나 곧바로 띄우는 쪽,
     * 와일드카드 이름(`a1.example.com` → `a2.example.com` …)으로 옮겨 다니며 셈을 처음부터 하려는 쪽에 갇히지 않는다. 다른 사이트로 가면 셈은
     * 처음부터지만, **사용자가 고른 막기**([block])는 사이트와 상관없이 그 탭에서 사용자가 시작한 다음 이동([userNavigated])까지 간다.
     */
    class JsGate {
        private var site: String? = null
        private val shown = ArrayDeque<Long>()
        private var blocked = false
        private var userBlocked = false

        /** 주 문서의 호스트가 [host] 인 쪽이 [now] 에 대화상자를 청했다. */
        fun decide(host: String, now: Long): JsDecision {
            reset(siteOf(host))
            if (userBlocked || blocked) return JsDecision.BLOCKED
            while (shown.isNotEmpty() && (now - shown.first() >= JS_WINDOW_MS || now < shown.first())) shown.removeFirst()
            if (shown.size >= JS_MAX_IN_WINDOW) {
                blocked = true
                return JsDecision.BLOCKED_NOW
            }
            shown.addLast(now)
            return JsDecision.SHOW
        }

        /** 사용자가 '이 쪽의 창 막기' 를 골랐다 — 그 탭에서 사용자가 시작한 다음 이동까지(사이트를 옮겨도) 막는다. */
        fun block() {
            userBlocked = true
        }

        /** 사용자가 알림 줄의 '다시 허용' 을 골랐다 — 막기와 셈을 지운다(그새 다른 사이트로 갔으면 그 사이트의 것은 이미 처음부터다). */
        fun unblock() {
            userBlocked = false
            blocked = false
            shown.clear()
        }

        /**
         * 사용자가 그 탭에서 이동을 시작했다(주소창·북마크·새 탭에서 열기·새로 고침·다시 시도 — [BrowserActivity] 의 `userLoad`·`userReload`) —
         * 사용자가 고른 막기도, 저절로 건 막기와 셈도 푼다(저절로 건 막기를 푸는 길이 5초 알림 하나뿐이지 않게 — 쪽이 다시 거듭 띄우면 다시 막는다).
         */
        fun userNavigated() {
            userBlocked = false
            blocked = false
            shown.clear()
        }

        /**
         * 쪽 안에서 고리를 눌러 주 틀 이동을 시작했다([fromHost] 의 쪽에서 [toHost] 로) — 다른 사이트로 가면 사용자가 고른 막기를 푼다(눌러 간 다른
         * 사이트의 confirm 이 말없이 '취소' 가 되지 않게). 같은 사이트 안이거나 누르지 않은 이동(쪽의 스크립트)이면 그대로 막는다.
         */
        fun pressedTo(fromHost: String, toHost: String) {
            if (toHost.isEmpty()) return
            if (siteOf(fromHost) != siteOf(toHost)) userBlocked = false
        }

        private fun reset(site: String) {
            if (site == this.site) return
            this.site = site
            shown.clear()
            blocked = false
        }
    }

    /** 막는 중이면 결과를 어떻게 끝내나 — 떠나기 확인은 **떠나게** 둔다(쪽이 사용자를 붙잡지 못하게), 나머지는 취소. */
    fun skipConfirms(kind: JsKind): Boolean = kind == JsKind.BEFORE_UNLOAD

    /**
     * 사이트의 HTTP 인증을 물어도 되는가 — 묻는 호스트 [authHost] 의 사이트(등록 도메인 어림 — [Domains])가 그 탭의 주 문서 주소들
     * [mainDocuments](커밋된 주소·여는 중인 주소·처음 청한 주소·넘겨받은 주소) 가운데 하나의 사이트와 같을 때만. 다른 사이트의 하위 자원(그림·틀)이
     * 지금 쪽 위에 로그인 창을 띄우지 못하게.
     */
    fun siteLoginAllowed(authHost: String, mainDocuments: List<String?>): Boolean {
        val site = siteOf(authHost)
        if (site.isEmpty()) return false
        return mainDocuments.any { url -> !url.isNullOrEmpty() && siteOf(Request.hostOf(url)) == site }
    }

    /** 호스트의 사이트(등록 도메인 어림) — 대소문자·IPv6 의 괄호·끝의 점을 떼고 본다. */
    fun siteOf(host: String): String =
        Domains.registrable(host.lowercase(Locale.ROOT).removePrefix("[").removeSuffix("]").trimEnd('.'))

    /** 인증 창에 보일 영역 이름 — 제어 문자와 빈칸은 빈칸 하나로 줄이고 방향 제어 문자는 빼고([BackgroundPlay.cleanText]) 줄여 따옴표로 싼다. 비면 빈 글. */
    fun quotedRealm(realm: String): String {
        val full = BackgroundPlay.cleanText(realm, REALM_MAX + 1).trim()
        if (full.isEmpty()) return ""
        val shown = if (full.codePointCount(0, full.length) > REALM_MAX) {
            full.substring(0, full.offsetByCodePoints(0, REALM_MAX)).trimEnd() + "…"
        } else {
            full
        }
        return "‘$shown’"
    }

    /**
     * JS 대화상자의 글 — 줄바꿈·탭은 두고 그 밖의 제어 문자와 방향 제어 문자(U+202A–202E·U+2066–2069·U+200E·200F·061C)는 빼고 [MESSAGE_MAX] 로
     * 줄인다(쪽이 뒤의 글을 뒤집거나 화면을 글로 덮지 못하게).
     */
    fun cleanMessage(text: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < text.length && out.length < MESSAGE_MAX) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            when {
                cp == '\n'.code || cp == '\t'.code -> out.append(cp.toChar())
                Character.isISOControl(cp) || isBidiControl(cp) -> Unit
                else -> out.appendCodePoint(cp)
            }
        }
        if (i < text.length) out.append('…')
        return out.toString()
    }

    private fun isBidiControl(cp: Int): Boolean =
        cp in 0x202A..0x202E || cp in 0x2066..0x2069 || cp == 0x200E || cp == 0x200F || cp == 0x061C

    /** 창 제목에 적을 호스트 — 없으면(`data:`·`about:`) 빈 글. */
    fun hostOf(url: String): String = Request.hostOf(url)
}
