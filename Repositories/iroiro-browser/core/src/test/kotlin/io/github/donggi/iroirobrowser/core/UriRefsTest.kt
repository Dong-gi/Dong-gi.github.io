package io.github.donggi.iroirobrowser.core

import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/** 상대 주소 풀기(RFC 3986 5.2) — 브라우저·hls.js 와 같은 꼴인가. 시험 주소는 RFC 의 보기와 합성한 것만. */
class UriRefsTest {

    private val base = "http://a/b/c/d;p?q"

    @Test
    fun RFC3986_보통의_보기() {
        // RFC 3986 5.4.1 그대로.
        val cases = listOf(
            "g:h" to "g:h",
            "g" to "http://a/b/c/g",
            "./g" to "http://a/b/c/g",
            "g/" to "http://a/b/c/g/",
            "/g" to "http://a/g",
            "//g" to "http://g",
            "?y" to "http://a/b/c/d;p?y",
            "g?y" to "http://a/b/c/g?y",
            "#s" to "http://a/b/c/d;p?q#s",
            "g#s" to "http://a/b/c/g#s",
            "g?y#s" to "http://a/b/c/g?y#s",
            ";x" to "http://a/b/c/;x",
            "g;x" to "http://a/b/c/g;x",
            "g;x?y#s" to "http://a/b/c/g;x?y#s",
            "" to "http://a/b/c/d;p?q",
            "." to "http://a/b/c/",
            "./" to "http://a/b/c/",
            ".." to "http://a/b/",
            "../" to "http://a/b/",
            "../g" to "http://a/b/g",
            "../.." to "http://a/",
            "../../" to "http://a/",
            "../../g" to "http://a/g",
        )
        for ((ref, want) in cases) assertEquals(want, UriRefs.resolve(base, ref), "참조 '$ref'")
    }

    @Test
    fun RFC3986_어긋난_보기() {
        // RFC 3986 5.4.2 그대로(엄격한 해석기 — `http:g` 는 스킴이 있는 주소다).
        val cases = listOf(
            "../../../g" to "http://a/g",
            "../../../../g" to "http://a/g",
            "/./g" to "http://a/g",
            "/../g" to "http://a/g",
            "g." to "http://a/b/c/g.",
            ".g" to "http://a/b/c/.g",
            "g.." to "http://a/b/c/g..",
            "..g" to "http://a/b/c/..g",
            "./../g" to "http://a/b/g",
            "./g/." to "http://a/b/c/g/",
            "g/./h" to "http://a/b/c/g/h",
            "g/../h" to "http://a/b/c/h",
            "g;x=1/./y" to "http://a/b/c/g;x=1/y",
            "g;x=1/../y" to "http://a/b/c/y",
            "g?y/./x" to "http://a/b/c/g?y/./x",
            "g?y/../x" to "http://a/b/c/g?y/../x",
            "g#s/./x" to "http://a/b/c/g#s/./x",
            "g#s/../x" to "http://a/b/c/g#s/../x",
            "http:g" to "http:g",
        )
        for ((ref, want) in cases) assertEquals(want, UriRefs.resolve(base, ref), "참조 '$ref'")
    }

    @Test
    fun 질의만_있는_참조는_재생목록_이름을_지킨다() {
        // 열쇠 주소가 `URI="?k=1"` 꼴이면 브라우저는 재생목록의 이름에 질의만 바꾼다. java.net.URI(RFC 2396)는 이름을 뗀다.
        val playlist = "https://cdn.test/v/x7/index.m3u8?sig=1"
        assertEquals("https://cdn.test/v/x7/index.m3u8?k=1", UriRefs.resolve(playlist, "?k=1"))
        assertNotEquals(URI(playlist).resolve(URI("?k=1")).toString(), UriRefs.resolve(playlist, "?k=1"))
    }

    @Test
    fun 길이_빈_바탕과_URI_가_받지_않는_글자() {
        // 바탕의 길이 비면 빗금을 넣는다(java.net.URI 는 `http://cdn.testkey.bin` 을 만든다).
        assertEquals("http://cdn.test/key.bin", UriRefs.resolve("http://cdn.test", "key.bin"))
        // java.net.URI 가 받지 않는 글자가 든 상대 주소도 푼다.
        assertEquals("https://cdn.test/v/key|1.bin", UriRefs.resolve("https://cdn.test/v/index.m3u8", "key|1.bin"))
        assertEquals("https://cdn.test/v/a%20b/seg{1}.ts", UriRefs.resolve("https://cdn.test/v/index.m3u8", "a%20b/seg{1}.ts"))
        // 스킴처럼 생겼으나 스킴의 글자가 아닌 앞머리는 길이다.
        assertEquals("https://cdn.test/v/1080p:seg.ts", UriRefs.resolve("https://cdn.test/v/index.m3u8", "1080p:seg.ts"))
        // 스킴이 다른 절대 주소는 그대로(점 마디만 걷는다).
        assertEquals("data:application/octet-stream;base64,AAAA", UriRefs.resolve("https://cdn.test/v/i.m3u8", "data:application/octet-stream;base64,AAAA"))
        assertEquals("skd://key-id", UriRefs.resolve("https://cdn.test/v/i.m3u8", "skd://key-id"))
        // 바탕에 스킴이 없으면 풀 바탕이 없다.
        assertEquals("key.bin", UriRefs.resolve("index.m3u8", "key.bin"))
    }

    @Test
    fun 긴_길의_점_마디도_곧은_시간에_걷는다() {
        // 재생목록의 한 줄은 MB 단위일 수 있고 찾은 재생목록은 쪽이 고른 것을 뒤에서 저절로 읽는다. 남은 길을 마디마다 잘라 새로 만들면 제곱
        // 시간이다(1 MB 의 마디 50만 개 — 한참 걸린다). 따로 된 스레드에서 돌려 되돌린 판도 시험이 멈추지 않고 깨지게 한다.
        val ref = "a/".repeat(500_000) + "./b"
        var got: String? = null
        val worker = Thread { got = UriRefs.resolve("https://cdn.test/v/i.m3u8", ref) }.apply { isDaemon = true }
        worker.start()
        worker.join(5_000)
        assertFalse(worker.isAlive, "점 마디 걷기가 5초 안에 끝나지 않았다")
        assertEquals("https://cdn.test/v/" + "a/".repeat(500_000) + "b", got)
        // 끝의 `/.`·`/..` 는 빗금 하나로 끝난다(RFC 3986 5.2.4).
        assertEquals("https://cdn.test/v/a/", UriRefs.resolve("https://cdn.test/v/i.m3u8", "a/."))
        assertEquals("https://cdn.test/v/", UriRefs.resolve("https://cdn.test/v/i.m3u8", "a/.."))
    }

    @Test
    fun 바탕을_한_번만_나눠도_같은_답() {
        val refs = listOf(
            "g", "./g", "g/", "/g", "//g", "?y", "g?y", "#s", "", ".", "..", "../g", "../../../g", "g/./h", "g/../h", "g:h", "http:g",
            "a b", "key|1.bin", "1080p:seg.ts", "data:application/octet-stream;base64,AAAA",
        )
        for (b in listOf(base, "http://cdn.test", "https://cdn.test/v/x7/index.m3u8?sig=1#f", "index.m3u8", "http://a/b/c/../d")) {
            val split = UriRefs.base(b)
            assertEquals(b, split.url)
            // 같은 바탕에 거듭 대어도(마지막 빗금까지를 기억해 둔다) 답이 같다.
            for (ref in refs + refs) assertEquals(UriRefs.resolve(b, ref), split.resolve(ref), "바탕 '$b' 참조 '$ref'")
        }
    }

    @Test
    fun 긴_바탕도_참조마다_다시_훑지_않는다() {
        // 질의가 긴 바탕(지은 주소에는 실리지 않는다)과 마지막 이름이 긴 바탕 — 한 번 나눈 바탕에 대면 참조 하나의 값이 바탕 길이와 상관없다.
        // 참조마다 바탕을 다시 나누면 5만 × 1 MB 다. 따로 된 스레드에서 돌려 되돌린 판도 시험이 멈추지 않고 깨지게 한다.
        val bases = listOf("https://cdn.test/v/i.m3u8?" + "t".repeat(1024 * 1024), "https://cdn.test/v/" + "n".repeat(1024 * 1024))
        var got = emptyList<String>()
        val worker = Thread {
            got = bases.map { b ->
                val split = UriRefs.base(b)
                var last = ""
                repeat(50_000) { last = split.resolve("s$it.ts") }
                last
            }
        }.apply { isDaemon = true }
        worker.start()
        worker.join(3_000)
        assertFalse(worker.isAlive, "한 번 나눈 바탕에 대는 일이 10초 안에 끝나지 않았다")
        assertEquals(listOf("https://cdn.test/v/s49999.ts", "https://cdn.test/v/s49999.ts"), got)
    }

    @Test
    fun 출처() {
        // 권한부에 역슬래시·빈칸·제어 글자가 있으면 출처가 없다 — 브라우저는 역슬래시를 빗금으로 읽어 호스트가 a.test 인데, 여기서는 그 뒤의
        // `@` 앞을 사용자 정보로 떼어 evil.test 로 읽는다(그 출처로 '같은 출처' 를 정하면 쪽의 주소·머리가 다른 호스트에 실린다).
        val backslash = 92.toChar()
        assertNull(UriRefs.origin("https://a.test$backslash@evil.test/x"))
        assertNull(UriRefs.origin("https://a.test${backslash}evil.test/x"))
        assertNull(UriRefs.origin("https://user${backslash}name@a.test/x"))
        assertNull(UriRefs.origin("https://a.te st/x"))
        assertNull(UriRefs.origin("https://a.test" + 9.toChar() + "/x"))
        // 길·질의의 역슬래시는 출처와 상관없다.
        assertEquals("https://a.test", UriRefs.origin("https://a.test/p?x=$backslash@evil.test/"))
        assertEquals("https://cdn.test", UriRefs.origin("https://CDN.test:443/a/b?c#d"))
        assertEquals("http://cdn.test:8080", UriRefs.origin("http://user:pw@cdn.test:8080/x"))
        assertEquals("https://[::1]:8443", UriRefs.origin("https://[::1]:8443/k"))
        assertEquals("http://cdn.test", UriRefs.origin("HTTP://cdn.test"))
        assertNull(UriRefs.origin("ftp://cdn.test/x"))
        assertNull(UriRefs.origin("https:///x"))
        assertNull(UriRefs.origin("https://cdn.test:port/x"))
        assertNull(UriRefs.origin("/relative/only"))
    }
}
