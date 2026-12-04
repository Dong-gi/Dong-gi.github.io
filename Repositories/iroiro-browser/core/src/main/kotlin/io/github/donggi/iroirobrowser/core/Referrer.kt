package io.github.donggi.iroirobrowser.core

/**
 * 앱이 직접 내는 요청(내려받기)의 `Referer` — 크롬의 기본 정책 `strict-origin-when-cross-origin` 과 같게: 같은 출처면 쪽의 주소 전체
 * (사용자 정보와 조각 `#…` 은 뺀다), 다른 출처면 쪽의 출처만(`https://host/`), https 쪽에서 http 로 가면 보내지 않는다. 쪽이 http(s) 가 아니면 없다.
 *
 * **홉마다 짓는다** — 넘겨주기를 따를 때 브라우저는 홉마다 쪽에서 그 홉으로 다시 고른다. 처음 홉에 맞춰 지은 값을 모든
 * 홉에 들고 가면, 처음 주소가 쪽과 같은 출처일 때 쪽의 전체 주소(질의 포함)가 다른 출처로 넘겨준 곳·다른 출처의 조각·열쇠 서버에 간다.
 *
 * 출처는 [UriRefs.origin] 으로 읽는다. `java.net.URI` 는 브라우저가 그대로 두는 글자(질의의 `|`·`{`·`}`·`^`·`[`·`]`, 풀리지 않는 `%zz`)가
 * 있거나 호스트에 밑줄이 있으면 주소를 통째로 읽지 못해, 그런 쪽·대상에서는 Referer 가 아예 빠졌다(Referer 를 보는 CDN 이 403).
 */
object Referrer {

    /** 쪽 [pageUrl] 에서 낸 요청이 [targetUrl](넘겨주기면 그 홉)에 실을 Referer. */
    fun strictOriginWhenCrossOrigin(pageUrl: String?, targetUrl: String): String? {
        val page = pageUrl ?: return null
        val pageOrigin = UriRefs.origin(page)?.takeIf { headerSafe(it) } ?: return null
        val targetOrigin = UriRefs.origin(targetUrl) ?: return null
        if (pageOrigin.startsWith("https:") && targetOrigin.startsWith("http:")) return null
        if (pageOrigin != targetOrigin) return "$pageOrigin/"
        // 머리에 실을 수 없는 글자가 길·질의에 있으면(WebView 가 준 주소에는 없다) 출처만.
        return withoutUserInfoAndFragment(page).takeIf { headerSafe(it) } ?: "$pageOrigin/"
    }

    /**
     * 처음 홉의 Referer 를 사이트의 규약이 정한 요청(갤러리 받기 — pixiv·hitomi 가 바라는 값)의 홉 [hop] 에 실을 것. 처음 주소([first])에는 정한
     * 값([chosen]) 그대로, 넘겨주기 뒤의 홉은 그 값을 쪽의 주소로 보고 [strictOriginWhenCrossOrigin] — 다른 출처로 넘겨주면 출처만 간다.
     */
    fun pinnedFirstHop(chosen: String?, first: String, hop: String): String? =
        if (hop == first) chosen else strictOriginWhenCrossOrigin(chosen, hop)

    /**
     * 쪽의 주소에서 사용자 정보(`user:pw@`)와 조각을 뺀 것 — 브라우저는 둘 다 Referer 에 싣지 않는다. [UriRefs.origin] 이 읽은 주소만 준다
     * (`http(s)://권한부…` 꼴이고 권한부에 역슬래시가 없다).
     */
    private fun withoutUserInfoAndFragment(url: String): String {
        val plain = url.substringBefore('#')
        val start = plain.indexOf("://") + 3
        val end = plain.indexOfAny(charArrayOf('/', '?'), start).let { if (it < 0) plain.length else it }
        val at = plain.lastIndexOf('@', end - 1)
        return if (at < start) plain else plain.substring(0, start) + plain.substring(at + 1)
    }

    /** 머리의 값으로 실을 수 있는가 — 빈칸·제어 글자·ASCII 밖의 글자가 없다(그런 값은 HTTP 가 던진다 — 일꾼 스레드에서). */
    private fun headerSafe(value: String): Boolean = value.all { it.code in 0x21..0x7E }
}
