package io.github.donggi.iroiroviewer.format.html

import io.github.donggi.iroiroviewer.format.UnsupportedFeatures
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * **주소 속성의 문자 참조.** 브라우저는 속성 값의 참조를 푼 뒤에 주소로 읽는다 — 우리도 푼 값을 판정하고([Urls.rewriteAttribute]),
 * 푼 값을 다시 이스케이프해 적는다. 그래야 우리가 판정한 글과 브라우저가 읽을 글이 같다.
 */
class HtmlSanitizerUrlRefsTest {

    /** 스킴을 보지 않는 순진한 리졸버 — 위생기가 스스로 막는지를 본다. */
    private val local = HtmlSanitizer.Resolver { url -> "iro://book/$url" }

    private fun clean(html: String) = HtmlSanitizer.sanitize(html, local)

    @Test
    fun `참조로_가린_data_스킴을_막는다`() {
        val r = clean("""<img src="data&colon;text/css,a{}"><a href="data&#58;text/html,&lt;b&gt;x">l</a>""")
        // 옛 판은 `:` 를 보지 못해 상대경로로 리졸버에 넘겼고, 리졸버가 내준 주소에 원문이 그대로 실렸다.
        assertFalse("data" in r.html, r.html)
        assertFalse("iro://book" in r.html, r.html)
        assertTrue((r.dropped.snapshot()[UnsupportedFeatures.REMOTE_REFERENCE] ?: 0) >= 2, r.dropped.snapshot().toString())
    }

    @Test
    fun `참조로_가린_자바스크립트를_스크립트로_센다`() {
        val r = clean("""<a href="javascript&colon;alert(1)">a</a><a href="java&#x09;script&#58;x()">b</a><a href="&#106;avascript:y()">c</a>""")
        assertFalse("alert" in r.html || "x()" in r.html || "y()" in r.html, r.html)
        assertEquals(3, r.dropped.snapshot()[UnsupportedFeatures.SCRIPT], r.dropped.snapshot().toString())
    }

    @Test
    fun `참조로_가린_바깥_주소를_막는다`() {
        val r = clean("""<img src="https&colon;&sol;&sol;tracker.example/p.gif"><img src="&sol;&sol;cdn/x.png">""")
        assertFalse("tracker" in r.html || "cdn" in r.html, r.html)
    }

    @Test
    fun `모르는_이름_참조가_남으면_주소째_버리고_바깥_주소로_세지_않는다`() {
        val r = clean("""<img src="a&zzunknown;b.png"><img src="ok.png"><p style="color:red&zzunknown;">x</p>""")
        assertFalse("zzunknown" in r.html, r.html)
        assertTrue("iro://book/ok.png" in r.html, r.html)
        // 첫판은 이것을 '바깥을 가리키는 참조' 로 셌다 — 책 안의 이름이었을 수도 있는데 바깥 주소라고 말했다.
        assertEquals(mapOf(UnsupportedFeatures.UNKNOWN_CHAR_REFERENCE to 2), r.dropped.snapshot())
    }

    @Test
    fun `라틴_문자_이름_참조는_풀어_리졸버에_넘긴다`() {
        val seen = ArrayList<String>()
        val r = HtmlSanitizer.sanitize("""<img src="caf&eacute;.png"><img src="&Uuml;ber.png">""", HtmlSanitizer.Resolver { seen += it; "iro://book/$it" })
        assertEquals(listOf("café.png", "Über.png"), seen)
        assertTrue(r.dropped.isEmpty, r.dropped.snapshot().toString())
    }

    @Test
    fun `푼_값을_다시_이스케이프해_적는다`() {
        // 리졸버는 푼 이름(`a&b.png`)을 받고, 결과는 `&` 를 다시 적는다 — 브라우저가 읽으면 같은 글이다.
        val seen = ArrayList<String>()
        val r = HtmlSanitizer.sanitize("""<img src="a&amp;b.png"><a href="&#35;note">n</a>""", HtmlSanitizer.Resolver { seen += it; "iro://book/$it" })
        assertEquals(listOf("a&b.png"), seen)
        assertTrue("src=\"iro://book/a&amp;b.png\"" in r.html, r.html)
        assertTrue("href=\"#note\"" in r.html, r.html)
        assertFalse("&amp;amp;" in r.html, r.html)
    }

    @Test
    fun `그림_data_주소는_그대로_남는다`() {
        val r = clean("""<img src="data&colon;image/png;base64,AAAA">""")
        assertTrue("src=\"data:image/png;base64,AAAA\"" in r.html, r.html)
    }

    @Test
    fun `CSS_안의_주소에는_HTML_참조를_풀지_않는다`() {
        // CSS 의 문법이 아니다 — `&colon;` 은 CSS 에게 글자 그대로라 상대경로다.
        val dropped = UnsupportedFeatures()
        assertEquals("iro://book/a&colon;b.png", Urls.rewrite("a&colon;b.png", local, dropped))
        assertEquals(null, Urls.rewriteAttribute("a&colon;b.png", local, dropped))
    }
}
