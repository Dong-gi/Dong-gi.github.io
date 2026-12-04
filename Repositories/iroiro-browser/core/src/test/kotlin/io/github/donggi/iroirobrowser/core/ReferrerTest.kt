package io.github.donggi.iroirobrowser.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ReferrerTest {

    private fun ref(page: String?, target: String) = Referrer.strictOriginWhenCrossOrigin(page, target)

    @Test
    fun 같은_출처는_주소_전체_조각은_뺀다() {
        assertEquals("https://a.test/p/q?x=1", ref("https://a.test/p/q?x=1#frag", "https://a.test/file.zip"))
        assertEquals("http://a.test:8080/p", ref("http://a.test:8080/p", "http://A.test:8080/f"))
        assertEquals("https://a.test/p", ref("https://a.test/p", "https://a.test:443/f"))
    }

    @Test
    fun 다른_출처는_출처만() {
        assertEquals("https://a.test/", ref("https://a.test/secret/path?token=1", "https://cdn.test/f"))
        assertEquals("https://a.test/", ref("https://a.test/p", "https://a.test:8443/f"))
        assertEquals("http://a.test/", ref("http://a.test/p", "https://a.test/f"))
    }

    @Test
    fun https_에서_http_로는_보내지_않는다() {
        assertNull(ref("https://a.test/p", "http://a.test/f"))
    }

    @Test
    fun 넘겨주기의_홉마다_쪽에서_다시_고른다() {
        // 같은 출처의 처음 홉 → 다른 출처로 넘겨줌 → 다시 쪽의 출처로(처음 홉의 값을 모든 홉에 싣지 않는다).
        val page = "https://a.test/watch?v=1&token=secret#t"
        val hops = listOf("https://a.test/dl/file.mp4", "https://cdn.test/x/file.mp4?sig=1", "https://a.test/again", "http://plain.test/f")
        assertEquals(listOf("https://a.test/watch?v=1&token=secret", "https://a.test/", "https://a.test/watch?v=1&token=secret", null), hops.map { ref(page, it) })
        // HLS — 재생목록은 쪽과 같은 출처, 조각·열쇠는 다른 출처.
        val hls = listOf("https://a.test/hls/index.m3u8", "https://seg.test/s1.ts", "https://keys.test/k.bin")
        assertEquals(listOf("https://a.test/watch?v=1&token=secret", "https://a.test/", "https://a.test/"), hls.map { ref(page, it) })
    }

    @Test
    fun 사이트가_정한_Referer_는_처음_홉에만_그대로() {
        val chosen = "https://hitomi.test/reader/1.html"
        val first = "https://img.test/1/a.webp"
        assertEquals(chosen, Referrer.pinnedFirstHop(chosen, first, first), "처음 홉은 사이트의 규약 그대로(다른 출처여도)")
        assertEquals("https://hitomi.test/", Referrer.pinnedFirstHop(chosen, first, "https://other.test/a.webp"), "넘겨주기 뒤 다른 출처는 출처만")
        assertEquals(chosen, Referrer.pinnedFirstHop(chosen, first, "https://hitomi.test/b"))
        assertNull(Referrer.pinnedFirstHop(chosen, first, "http://img.test/1/a.webp"))
        assertNull(Referrer.pinnedFirstHop(null, first, "https://other.test/a"))
        assertNull(Referrer.pinnedFirstHop(null, first, first))
    }

    @Test
    fun URI_가_못_읽는_글자가_있어도_Referer_를_싣는다() {
        // java.net.URI 는 이 글자들(질의의 대괄호·세로 막대·중괄호·`^`, 풀리지 않는 `%zz`, 호스트의 밑줄)에 던지거나 호스트를 읽지 못한다 —
        // 그런 쪽·대상에서는 Referer 가 통째로 빠져 Referer 를 보는 CDN 이 403 을 냈다. 브라우저는 그대로 싣는다.
        assertEquals("https://a.test/search?tags[]=x&q=a|b", ref("https://a.test/search?tags[]=x&q=a|b#top", "https://a.test/f.zip"))
        assertEquals("https://a.test/p?x=%zz", ref("https://a.test/p?x=%zz", "https://a.test/f"))
        assertEquals("https://a.test/", ref("https://a.test/p?x={1}^2", "https://cdn.test/f"))
        assertEquals("https://my_site.test/p", ref("https://my_site.test/p", "https://my_site.test/f"))
        // 대상(홉)의 주소에 있어도.
        assertEquals("https://a.test/p", ref("https://a.test/p", "https://a.test/f?sig=a|b&k[]=1"))
        assertEquals("https://a.test/", ref("https://a.test/p", "https://my_cdn.test/seg{1}.ts"))
        // 정책은 그대로 — https 에서 http 로는 보내지 않는다.
        assertNull(ref("https://a.test/p?q=a|b", "http://a.test/f"))
        assertNull(ref("https://a.test/p?q=a|b", "http://cdn.test/f?k[]=1"))
    }

    @Test
    fun 사용자_정보는_싣지_않는다() {
        // 브라우저는 Referer 에서 사용자 정보와 조각을 뺀다.
        assertEquals("https://a.test/p?q=1", ref("https://user:pw@a.test/p?q=1#f", "https://a.test/f"))
        assertEquals("https://a.test/", ref("https://user:pw@a.test/p", "https://cdn.test/f"))
        assertEquals("https://a.test", ref("https://user@a.test", "https://a.test/f"))
        // 길·질의의 `@` 는 사용자 정보가 아니다.
        assertEquals("https://a.test/@me?mail=a@b.test", ref("https://a.test/@me?mail=a@b.test", "https://a.test/f"))
        assertEquals("https://a.test?mail=a@b.test", ref("https://a.test?mail=a@b.test", "https://a.test/f"))
    }

    @Test
    fun 읽는_곳마다_갈리는_주소와_머리에_못_싣는_글자() {
        val backslash = 92.toChar()
        // 브라우저는 역슬래시를 빗금으로 읽는다(쪽의 호스트는 a.test) — evil.test 와 같은 출처로 읽어 쪽의 주소를 거기 싣지 않는다.
        assertNull(ref("https://a.test$backslash@evil.test/secret?token=1", "https://evil.test/f"))
        assertNull(ref("https://a.test/secret?token=1", "https://evil.test$backslash@a.test/f"))
        // 머리의 값으로 실을 수 없는 글자(빈칸·제어 글자·ASCII 밖)가 길·질의에 있으면 출처만, 호스트에 있으면 없다(HTTP 가 그런 값에 던진다).
        assertEquals("https://a.test/", ref("https://a.test/a b", "https://a.test/f"))
        assertEquals("https://a.test/", ref("https://a.test/p?q=한글", "https://a.test/f"))
        assertEquals("https://a.test/", ref("https://a.test/p" + 10.toChar() + "X-Injected: 1", "https://a.test/f"))
        assertNull(ref("https://한글.test/p", "https://한글.test/f"))
    }

    @Test
    fun 웹이_아니면_없다() {
        assertNull(ref(null, "https://a.test/f"))
        assertNull(ref("about:blank", "https://a.test/f"))
        assertNull(ref("data:text/html,x", "https://a.test/f"))
        assertNull(ref("https://a.test/p", "data:text/plain,x"))
        assertNull(ref("not a url", "https://a.test/f"))
    }
}
