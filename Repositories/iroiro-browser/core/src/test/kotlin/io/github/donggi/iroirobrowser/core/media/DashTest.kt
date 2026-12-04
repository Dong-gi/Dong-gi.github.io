package io.github.donggi.iroirobrowser.core.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DashTest {

    private val vod = """
        <?xml version="1.0" encoding="UTF-8"?>
        <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT0M12.0S" minBufferTime="PT2S">
          <BaseURL>media/</BaseURL>
          <Period>
            <AdaptationSet mimeType="video/mp4" contentType="video">
              <SegmentTemplate timescale="1000" duration="4000" startNumber="1" initialization="${'$'}RepresentationID${'$'}/init.mp4" media="${'$'}RepresentationID${'$'}/seg${'$'}Number%03d${'$'}.m4s"/>
              <Representation id="v1" bandwidth="800000" width="640" height="360" codecs="avc1.4d401e"/>
              <Representation id="v2" bandwidth="2500000" width="1280" height="720" codecs="avc1.4d401f"/>
            </AdaptationSet>
            <AdaptationSet mimeType="audio/mp4" lang="ko">
              <Representation id="a" bandwidth="128000" codecs="mp4a.40.2">
                <SegmentTemplate timescale="48000" initialization="a/init.mp4" media="a/${'$'}Time${'$'}.m4s">
                  <SegmentTimeline><S t="0" d="192000" r="2"/></SegmentTimeline>
                </SegmentTemplate>
              </Representation>
            </AdaptationSet>
            <AdaptationSet mimeType="text/vtt"><Representation id="sub" bandwidth="100"/></AdaptationSet>
          </Period>
        </MPD>
    """.trimIndent()

    @Test
    fun 화질과_조각_주소() {
        val m = DashManifest.parse(vod, "https://cdn.test/dash/vod.mpd")
        assertFalse(m.dynamic)
        assertEquals(12.0, m.duration)
        assertEquals(listOf("v2", "v1"), m.videos.map { it.id })
        val v2 = m.videos[0]
        assertEquals("1280x720 · 2.5 Mbps", v2.label)
        assertEquals("https://cdn.test/dash/media/v2/init.mp4", v2.init!!.url)
        assertEquals(
            listOf("https://cdn.test/dash/media/v2/seg001.m4s", "https://cdn.test/dash/media/v2/seg002.m4s", "https://cdn.test/dash/media/v2/seg003.m4s"),
            v2.segments.map { it.url },
        )
        val a = m.audios.single()
        assertEquals("ko · 128 kbps", a.label)
        assertEquals(listOf("0", "192000", "384000"), a.segments.map { it.url.substringAfterLast('/').substringBefore('.') })
        assertFalse(a.protected)
    }

    @Test
    fun 조각_목록과_파일_하나() {
        val text = """
            <MPD type="static" mediaPresentationDuration="PT8S">
              <Period>
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <Representation id="list" bandwidth="1000">
                    <BaseURL>https://other.test/all.mp4</BaseURL>
                    <SegmentList>
                      <Initialization range="0-799"/>
                      <SegmentURL mediaRange="800-1799"/>
                      <SegmentURL mediaRange="1800-2999"/>
                    </SegmentList>
                  </Representation>
                  <Representation id="whole" bandwidth="500">
                    <BaseURL>whole.mp4</BaseURL>
                    <SegmentBase indexRange="0-100"/>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        val m = DashManifest.parse(text, "https://cdn.test/d/x.mpd")
        val list = m.videos.first { it.id == "list" }
        assertEquals(0L, list.init!!.offset)
        assertEquals(800L, list.init!!.length)
        assertEquals(listOf(800L to 1000L, 1800L to 1200L), list.segments.map { it.offset to it.length })
        assertTrue(list.segments.all { it.url == "https://other.test/all.mp4" })
        val whole = m.videos.first { it.id == "whole" }
        assertNull(whole.init)
        assertEquals("https://cdn.test/d/whole.mp4", whole.segments.single().url)
        assertNull(whole.segments.single().offset)
    }

    @Test
    fun 실시간과_DRM_표시() {
        val live = DashManifest.parse(
            """<MPD type="dynamic"><Period><AdaptationSet contentType="video"><SegmentTemplate media="s${'$'}Number${'$'}.m4s" duration="2" timescale="1"/><Representation id="v" bandwidth="1"/></AdaptationSet></Period></MPD>""".let {
                it.replace("<MPD type=\"dynamic\">", "<MPD type=\"dynamic\" mediaPresentationDuration=\"PT4S\">")
            },
            "https://x.test/l.mpd",
        )
        assertTrue(live.dynamic)
        val drm = DashManifest.parse(
            """<MPD type="static" mediaPresentationDuration="PT2S"><Period><AdaptationSet contentType="video"><ContentProtection schemeIdUri="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"/><Representation id="v" bandwidth="1"><BaseURL>v.mp4</BaseURL></Representation></AdaptationSet></Period></MPD>""",
            "https://x.test/d.mpd",
        )
        assertTrue(drm.videos.single().protected)
    }

    @Test
    fun DOCTYPE_은_읽지_않는다() {
        assertFailsWith<DashManifest.Invalid> {
            DashManifest.parse("""<?xml version="1.0"?><!DOCTYPE MPD [<!ENTITY x SYSTEM "file:///etc/passwd">]><MPD>&x;</MPD>""", "https://x.test/a.mpd")
        }
        assertFailsWith<DashManifest.Invalid> { DashManifest.parse("<html>not dash</html>", "https://x.test/a.mpd") }
    }

    private val url = "https://x.test/d/a.mpd"

    /** 기간 하나짜리 MPD — [inner] 는 `Period` 의 안. */
    private fun mpd(inner: String, duration: String = "PT8S") =
        """<MPD type="static" mediaPresentationDuration="$duration"><Period>$inner</Period></MPD>"""

    private fun videoSet(inner: String) = """<AdaptationSet contentType="video">$inner</AdaptationSet>"""

    /** 길이 꼴 틀 — 조각 길이 [d]/[timescale] 초. */
    private fun template(d: Int = 1, timescale: Int = 1, media: String = "s${'$'}Number${'$'}.m4s") =
        """<SegmentTemplate media="$media" duration="$d" timescale="$timescale"/>"""

    private val file = """<Representation id="v" bandwidth="1"><BaseURL>v.mp4</BaseURL></Representation>"""

    @Test
    fun 길이_꼴의_조각_수는_십진수로_센다() {
        fun count(duration: String, timescale: Int, d: Int) =
            DashManifest.parse(mpd(videoSet(template(d, timescale) + """<Representation id="v" bandwidth="1"/>"""), duration), url).videos.single().segments.size
        // 146.146초 ÷ 2.002초 = 73 으로 딱 떨어진다. 부동소수로는 146.14600000000002 × 1000 ÷ 2002 = 73.00000000000001 — 올리면 74 라
        // 없는 조각을 청한다(404 — '링크 만료' 로 멈춘다).
        assertEquals(73, count("PT2M26.146S", 1000, 2002))
        // 조금이라도 넘으면 하나 더(마지막 조각은 짧다).
        assertEquals(74, count("PT2M26.147S", 1000, 2002))
        assertEquals(3, count("PT12S", 1, 4))
        assertEquals(4, count("PT12.5S", 1, 4))
        assertEquals(1, count("PT0.001S", 90000, 180000))
        assertEquals(1800, count("PT1H", 48000, 96000))
        // 길이가 0 이거나 없으면 조각 수를 모른다.
        assertFailsWith<DashManifest.Invalid> { count("PT0S", 1, 4) }
    }

    @Test
    fun 틀의_꼴_표시는_좁은_폭만() {
        fun fill(media: String, number: Long) = DashManifest.fill(media, "v", "1", number, 0)
        assertEquals("s00007.m4s", fill("s${'$'}Number%05d${'$'}.m4s", 7))
        assertEquals("s7.m4s", fill("s${'$'}Number%d${'$'}.m4s", 7))
        assertEquals("s1f.m4s", fill("s${'$'}Number%x${'$'}.m4s", 31))
        // 서버가 적은 폭을 그대로 String.format 에 넘기면 조각마다 그만한 글을 짓는다(폭 10억 — 메모리가 바닥난다). 그런 꼴은 수 그대로.
        assertEquals("s7.m4s", fill("s${'$'}Number%09999999d${'$'}.m4s", 7))
        assertEquals("s7.m4s", fill("s${'$'}Number%9999999d${'$'}.m4s", 7))
        // 규격 밖의 꼴(자릿수·여러 인자·줄바꿈)도 수 그대로.
        assertEquals("s7.m4s", fill("s${'$'}Number%.3d${'$'}.m4s", 7))
        assertEquals("s7.m4s", fill("s${'$'}Number%d%n${'$'}.m4s", 7))
        assertEquals("s7.m4s", fill("s${'$'}Number%${'$'}.m4s", 7))
    }

    @Test
    fun 끝까지_되풀이하는_조각의_수도_십진수로_센다() {
        // `r=-1` 은 기간의 끝까지 — 끝(tick)을 부동소수로 세면 `PT1051.61S`·100 이 105160 으로 한 tick 모자라 마지막 조각이 빠진다.
        val timeline = """<SegmentTemplate media="s${'$'}Number${'$'}.m4s" timescale="100"><SegmentTimeline><S t="0" d="4" r="-1"/></SegmentTimeline></SegmentTemplate>"""
        val rep = """<Representation id="v" bandwidth="1"/>"""
        assertEquals(26291, DashManifest.parse(mpd(videoSet(timeline + rep), "PT1051.61S"), url).videos.single().segments.size)
    }

    @Test
    fun 화질_수와_지은_주소에_상한() {
        // 목록은 서버가 고른 글이다 — 화질마다 조각이 5만 개까지고 주소마다 바탕이 통째로 붙어, 작은 목록이 메모리보다 큰 글을 짓는다.
        assertEquals(DashManifest.MAX_REPRESENTATIONS, DashManifest.parse(mpd(videoSet(file.repeat(DashManifest.MAX_REPRESENTATIONS))), url).videos.size)
        assertFailsWith<DashManifest.Invalid> { DashManifest.parse(mpd(videoSet(file.repeat(DashManifest.MAX_REPRESENTATIONS + 1))), url) }
        // 주소의 수 — 화질 열둘에 5만씩이면 상한 그대로, 열셋이면 넘는다(넘은 것은 '너무 크다' 로 가른다).
        fun reps(n: Int) = (1..n).joinToString("") { """<Representation id="v$it" bandwidth="$it"/>""" }
        val twelve = DashManifest.parse(mpd(videoSet(template() + reps(12)), "PT50000S"), url)
        assertEquals(DashManifest.MAX_URIS, twelve.videos.sumOf { it.segments.size })
        assertTrue(assertFailsWith<DashManifest.Invalid> { DashManifest.parse(mpd(videoSet(template() + reps(13)), "PT50000S"), url) }.tooLarge)
        assertFalse(assertFailsWith<DashManifest.Invalid> { DashManifest.parse("<MPD/>", url) }.tooLarge)
        // 글자 수 — 64 KB 의 BaseURL 이 조각 1,200개에 붙으면 78 MB.
        val longBase = "<BaseURL>https://cdn.test/" + "x".repeat(64 * 1024) + "/</BaseURL>"
        assertTrue(assertFailsWith<DashManifest.Invalid> { DashManifest.parse(mpd(videoSet(longBase + template() + reps(1)), "PT1200S"), url) }.tooLarge)
        assertEquals(400, DashManifest.parse(mpd(videoSet(longBase + template() + reps(1)), "PT400S"), url).videos.single().segments.size)
        // ASCII 밖의 글자가 든 주소는 두 배로 센다(메모리에서 글자마다 2바이트) — 같은 길이의 ASCII 주소는 들어가는데 이것은 넘는다.
        val wideBase = "<BaseURL>https://cdn.test/" + "가".repeat(64 * 1024) + "/</BaseURL>"
        assertTrue(assertFailsWith<DashManifest.Invalid> { DashManifest.parse(mpd(videoSet(wideBase + template() + reps(1)), "PT600S"), url) }.tooLarge)
        assertEquals(600, DashManifest.parse(mpd(videoSet(longBase + template() + reps(1)), "PT600S"), url).videos.single().segments.size)
        // 점 마디만 가득한 긴 틀 — 지은 주소는 짧아도 풀 때마다 그 길이만큼 일한다(조각 5만 × 100 KB). 참조의 길이로도 센다.
        val dots = template(media = "./".repeat(50_000) + "s${'$'}Number${'$'}.m4s")
        assertFailsWith<DashManifest.Invalid> { DashManifest.parse(mpd(videoSet(dots + reps(1)), "PT50000S"), url) }
        // 화질마다 위(AdaptationSet)의 자식을 다시 훑는다 — 쓸모없는 자식이 많으면 화질 수 × 자식 수.
        val junk = "<x/>".repeat(20_000)
        assertFailsWith<DashManifest.Invalid> { DashManifest.parse(mpd(videoSet(junk + file.repeat(DashManifest.MAX_REPRESENTATIONS))), url) }
    }

    @Test
    fun 태그_수와_속성_수와_깊이에_상한() {
        // DOM 을 짓기 전에 거른다 — 안드로이드의 DOM 읽개는 깊이만큼 제 자신을 다시 부르고(StackOverflowError), 속성을 넣을 때마다 처음부터
        // 찾고(제곱 시간), 요소마다 객체 여럿을 만든다.
        assertFailsWith<DashManifest.Invalid> { DashManifest.parse(mpd(videoSet(file) + "<x/>".repeat(DashManifest.MAX_TAGS)), url) }
        val attributes = (0..DashManifest.MAX_ATTRIBUTES).joinToString(" ") { "a$it=\"1\"" }
        assertFailsWith<DashManifest.Invalid> { DashManifest.parse(mpd(videoSet(file) + "<x $attributes/>"), url) }
        // 깊이 — JVM 의 읽개도 textContent 는 깊이만큼 되부른다(BaseURL 안에 겹쳤다).
        val deep = "<a>".repeat(100_000) + "</a>".repeat(100_000)
        assertFailsWith<DashManifest.Invalid> { DashManifest.parse(mpd(videoSet(file.replace("v.mp4", "v.mp4$deep"))), url) }
        assertFailsWith<DashManifest.Invalid> { DashManifest.parse(mpd(videoSet(file) + "<a>".repeat(DashManifest.MAX_DEPTH) + "</a>".repeat(DashManifest.MAX_DEPTH)), url) }
        // 상한 안의 것, 그리고 세지 않는 것 — 주석·CDATA 안의 `<` 와 따옴표, 따옴표 안의 `>`·`=`, 닫는 태그와 스스로 닫는 태그의 깊이.
        val shallow = "<a>".repeat(DashManifest.MAX_DEPTH - 2) + "</a>".repeat(DashManifest.MAX_DEPTH - 2)
        val fine = DashManifest.parse(
            mpd(
                "<!-- <a><a> \" ' = -->" + "<x/><x></x>".repeat(1_000) + shallow +
                    """<AdaptationSet contentType="video" lang="a=b>c"><Representation id="v" bandwidth="1"><BaseURL><![CDATA[v.mp4?a=<1>&b='"]]></BaseURL></Representation></AdaptationSet>""",
            ),
            url,
        )
        assertEquals("https://x.test/d/v.mp4?a=<1>&b='\"", fine.videos.single().segments.single().url)
        assertEquals("a=b>c", fine.videos.single().lang)
    }

    @Test
    fun 글로_읽는다_BOM_과_선언의_인코딩() {
        // 맨 앞의 BOM 은 뗀다.
        assertEquals(2, DashManifest.parse(0xFEFF.toChar() + vod, "https://cdn.test/dash/vod.mpd").videos.size)
        // XML 선언의 encoding 은 따르지 않는다 — 읽개가 그대로 다시 풀면 앞에서 훑은 글과 다른 것을 읽는다.
        val declared = """<?xml version="1.0" encoding="UTF-16"?>""" + mpd(videoSet(file))
        assertEquals("https://x.test/d/v.mp4", DashManifest.parse(declared, url).videos.single().segments.single().url)
    }

    @Test
    fun 조각_목록의_범위가_Long_을_넘으면_범위_없이() {
        fun list(range: String) = DashManifest.parse(
            mpd(videoSet("""<Representation id="v" bandwidth="1"><BaseURL>all.mp4</BaseURL><SegmentList><SegmentURL mediaRange="$range"/></SegmentList></Representation>""")),
            url,
        ).videos.single().segments.single()
        // 끝 − 시작 + 1 이 Long 을 넘으면 길이가 음수가 된다 — 받는 쪽의 범위 셈이 런타임 예외를 던진다.
        assertNull(list("0-9223372036854775807").length)
        assertNull(list("0-9223372036854775807").offset)
        assertEquals(9223372036854775807L, list("1-9223372036854775807").length)
        assertEquals(100L, list("800-899").length)
        assertNull(list("900-899").length)
    }

    @Test
    fun 기간과_틀_채우기() {
        assertEquals(3723.5, DashManifest.isoDuration("PT1H2M3.5S"))
        assertEquals(93600.0, DashManifest.isoDuration("P1DT2H"))
        assertNull(DashManifest.isoDuration("1:00"))
        assertEquals("v1/seg007-48000.m4s", DashManifest.fill("${'$'}RepresentationID${'$'}/seg${'$'}Number%03d${'$'}-${'$'}Time${'$'}.m4s", "v1", "1", 7, 48000))
        assertEquals("a${'$'}b-500", DashManifest.fill("a${'$'}${'$'}b-${'$'}Bandwidth${'$'}", "x", "500", null, null))
    }
}
