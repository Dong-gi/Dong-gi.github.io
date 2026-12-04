package io.github.donggi.iroirobrowser.core

import java.util.Locale

/**
 * 주소 참조 풀기 — RFC 3986 5.2 의 꼴(브라우저와 hls.js 가 푸는 꼴). 재생목록·DASH 목록의 상대 주소를 이것으로 푼다.
 *
 * `java.net.URI.resolve` 는 RFC 2396 이라 브라우저와 갈린다 — 질의만 있는 참조(`?k=1`)에서 마지막 이름을 떼고(`/a/b/?k=1` — 브라우저는
 * `/a/b/c.m3u8?k=1`), 뿌리 위로 가는 `..` 를 남기고(`http://a/../g`), 길이 빈 바탕(`http://a` 와 `b`)에서 사이 빗금을 빠뜨린다. 그리고 그것이
 * 받지 않는 글자(`|`·`{`·`^` 따위)가 든 참조는 아예 풀지 못한다.
 * 여기서는 RFC 3986 부록 B 의 꼴로만 나누므로 글자를 따지지 않는다 — 그런 글자는 붙는 HTTP 가 다룬다.
 */
object UriRefs {

    /** [ref] 를 [base] 에 대어 푼다. [base] 에 스킴이 없으면(풀 바탕이 없다) [ref] 그대로. */
    fun resolve(base: String, ref: String): String {
        val r = split(ref)
        if (r.scheme != null) return compose(r.scheme, r.authority, removeDots(r.path), r.query, r.fragment)
        return against(split(base), r, ref)
    }

    /**
     * 한 바탕에 참조 여럿을 댈 때 — 바탕을 **한 번만** 나눈다([resolve] 와 같은 답). 참조마다 바탕을 다시 나누면 참조 하나의 값이 바탕의
     * 길이(질의까지)에 비례한다 — 지은 주소에 실리지 않는 긴 질의가 붙은 바탕(쪽이 고른 주소·넘겨주기의 `Location`)과 줄이 많은 재생목록이
     * 만나면 줄 수 × 바탕 길이다(1 MB 의 바탕과 10만 줄 — 뒤에서 저절로 읽는 일꾼이 몇 분씩 묶인다).
     */
    class Base internal constructor(val url: String) {
        private val parts = split(url)

        /** [ref] 를 이 바탕에 대어 푼다. 바탕에 스킴이 없으면 [ref] 그대로. */
        fun resolve(ref: String): String {
            val r = split(ref)
            if (r.scheme != null) return compose(r.scheme, r.authority, removeDots(r.path), r.query, r.fragment)
            return against(parts, r, ref)
        }
    }

    /** [url] 을 바탕으로 — 참조 여럿을 댈 때([Base]). */
    fun base(url: String): Base = Base(url)

    /** 스킴 없는 참조 [r](원래 글 [ref])를 바탕 [b] 에 댄다(RFC 3986 5.2.2). */
    private fun against(b: Parts, r: Parts, ref: String): String {
        val scheme = b.scheme ?: return ref
        val authority: String?
        val path: String
        val query: String?
        if (r.authority != null) {
            authority = r.authority
            path = removeDots(r.path)
            query = r.query
        } else {
            authority = b.authority
            if (r.path.isEmpty()) {
                path = b.path
                query = r.query ?: b.query
            } else {
                path = removeDots(if (r.path.startsWith("/")) r.path else merge(b, r.path))
                query = r.query
            }
        }
        return compose(scheme, authority, path, query, r.fragment)
    }

    /**
     * 주소의 출처 — `https://host` 꼴(스킴·호스트는 소문자, 사용자 정보는 떼고, 기본 포트는 뺀다). http·https 가 아니거나 호스트가 없거나 포트가
     * 숫자가 아니면 null.
     *
     * **권한부에 역슬래시·빈칸·제어 글자가 있어도 null** — 브라우저(와 OkHttp)는 `http(s)` 주소의 역슬래시를 빗금으로 읽어 호스트가 그 앞에서
     * 끝나는데(`https://a.test\@b.test/` 의 호스트는 `a.test`), 여기서는 권한부가 다음 빗금까지라 그 뒤의 `@` 앞을 사용자 정보로 떼고 `b.test` 로
     * 읽는다. 그렇게 읽은 출처로 '같은 출처' 를 정하면 쪽의 주소·쪽이 단 머리가 다른 호스트에 실린다. 읽는 곳마다 갈리는 주소에는 출처가 없다.
     */
    fun origin(url: String): String? {
        val p = split(url)
        val scheme = p.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        val whole = p.authority ?: return null
        if (whole.any { it.code == BACKSLASH || it <= ' ' || it.code == 0x7F }) return null
        val authority = whole.substringAfterLast('@')
        val host: String
        val port: String?
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            if (close < 0) return null
            host = authority.substring(0, close + 1)
            val rest = authority.substring(close + 1)
            port = if (rest.startsWith(":")) rest.substring(1) else if (rest.isEmpty()) null else return null
        } else {
            val colon = authority.lastIndexOf(':')
            host = if (colon < 0) authority else authority.substring(0, colon)
            port = if (colon < 0) null else authority.substring(colon + 1)
        }
        if (host.isEmpty()) return null
        val number = when {
            port.isNullOrEmpty() -> null
            port.all { it in '0'..'9' } && port.length <= 5 -> port.toInt()
            else -> return null
        }
        val default = if (scheme == "https") 443 else 80
        val portPart = if (number == null || number == default) "" else ":$number"
        return "$scheme://${host.lowercase(Locale.ROOT)}$portPart"
    }

    private class Parts(val scheme: String?, val authority: String?, val path: String, val query: String?, val fragment: String?) {
        /** 길의 마지막 빗금까지([merge]) — 처음 쓸 때 한 번 짓는다(같은 값이라 스레드가 겹쳐도 된다). */
        @Volatile
        var directory: String? = null
    }

    /** 역슬래시의 코드 — 글자로 적지 않는다(도구·셸이 이스케이프를 먹는다). */
    private const val BACKSLASH = 92

    /** RFC 3986 부록 B 의 꼴. 질의 기호는 글자 묶음으로 적었다(빗금 앞 표시 없이). */
    private val SHAPE = Regex("(([^:/?#]+):)?(//([^/?#]*))?([^?#]*)([?]([^#]*))?(#(.*))?")

    /** 스킴이 없는 꼴 — 스킴처럼 생겼으나 스킴의 글자가 아닌 앞머리(`a b:c`)는 길로 다시 본다. */
    private val NO_SCHEME = Regex("(//([^/?#]*))?([^?#]*)([?]([^#]*))?(#(.*))?")

    /** 스킴 — 글자로 시작하고 글자·숫자·`+`·`-`·`.` 만(RFC 3986 3.1, 브라우저도 그렇다). */
    private val SCHEME = Regex("[A-Za-z][A-Za-z0-9+.-]*")

    private fun split(s: String): Parts {
        val m = SHAPE.matchEntire(s) ?: return Parts(null, null, s, null, null)
        val g = m.groups
        val scheme = g[2]?.value
        if (scheme == null || SCHEME.matches(scheme)) {
            return Parts(scheme, g[4]?.value, g[5]?.value.orEmpty(), g[7]?.value, g[9]?.value)
        }
        val n = NO_SCHEME.matchEntire(s)?.groups ?: return Parts(null, null, s, null, null)
        return Parts(null, n[2]?.value, n[3]?.value.orEmpty(), n[5]?.value, n[7]?.value)
    }

    /** RFC 3986 5.2.3 — 바탕에 권한부가 있고 길이 비었으면 빗금 하나, 아니면 바탕 길의 마지막 빗금까지에 잇는다. */
    private fun merge(base: Parts, path: String): String {
        if (base.authority != null && base.path.isEmpty()) return "/$path"
        // 마지막 빗금이 없으면 빈 글(-1 + 1 = 0)이라 길만 남는다.
        val directory = base.directory ?: base.path.substring(0, base.path.lastIndexOf('/') + 1).also { base.directory = it }
        return directory + path
    }

    /**
     * RFC 3986 5.2.4 — 점 마디를 걷는다. 나간 마디는 앞의 빗금과 함께 목록에 쌓고 `..` 는 마지막 하나를 뺀다(뿌리 위로는 가지 않는다).
     *
     * RFC 의 '입력 버퍼' 는 남은 글을 잘라 새로 만들지 않고 자리([i])로 센다 — 잘라 만들면 마디마다 남은 길을 통째로 베껴 제곱 시간이 된다
     * (재생목록의 한 줄은 MB 단위일 수 있고 찾은 재생목록은 쪽이 고른 것을 뒤에서 저절로 읽는다 — 그 쪽 하나로 앱의 일꾼이 몇 분씩 묶였다).
     * 끝에 남은 `/.`·`/..` 는 RFC 가 버퍼를 `/` 로 바꾸는 자리라 빗금 하나를 내놓고 끝낸다.
     */
    private fun removeDots(path: String): String {
        if (!path.contains('.')) return path
        val n = path.length
        var i = 0
        val out = ArrayList<String>()
        while (i < n) {
            val left = n - i
            when {
                path.startsWith("../", i) -> i += 3
                path.startsWith("./", i) -> i += 2
                path.startsWith("/./", i) -> i += 2
                left == 2 && path.startsWith("/.", i) -> {
                    out += "/"
                    i = n
                }
                path.startsWith("/../", i) -> {
                    i += 3
                    if (out.isNotEmpty()) out.removeLast()
                }
                left == 3 && path.startsWith("/..", i) -> {
                    if (out.isNotEmpty()) out.removeLast()
                    out += "/"
                    i = n
                }
                (left == 1 && path[i] == '.') || (left == 2 && path.startsWith("..", i)) -> i = n
                else -> {
                    val next = path.indexOf('/', if (path[i] == '/') i + 1 else i)
                    val end = if (next < 0) n else next
                    out += path.substring(i, end)
                    i = end
                }
            }
        }
        return out.joinToString("")
    }

    /** RFC 3986 5.3. */
    private fun compose(scheme: String?, authority: String?, path: String, query: String?, fragment: String?): String = buildString {
        if (scheme != null) append(scheme).append(':')
        if (authority != null) append("//").append(authority)
        append(path)
        if (query != null) append('?').append(query)
        if (fragment != null) append('#').append(fragment)
    }
}
