package io.github.donggi.iroirobrowser.core.media

import io.github.donggi.iroirobrowser.core.UriRefs
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.StringReader
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/**
 * DASH 목록(MPD — ISO/IEC 23009-1) — 받기에 쓰는 만큼만 읽는다. **첫 기간(Period) 하나만** 본다.
 *
 * - 화질(`Representation` — 대역폭·크기·코덱·형식)과 그 조각 주소. `SegmentTemplate`(`$Number$`·`$Time$`·`$RepresentationID$`·
 *   `$Bandwidth$`, `%0Nd` 꼴, `SegmentTimeline` 의 `S@t·d·r`), `SegmentList`(`SegmentURL`·`Initialization`), `SegmentBase`·`BaseURL` 만
 *   (파일 하나 통째로). 위(`AdaptationSet`·`Period`)에 적힌 것을 물려받는다. `BaseURL` 은 목록 주소부터 차례로 대어 푼다.
 * - `type="dynamic"` 은 실시간 방송, `ContentProtection` 이 붙은 것은 DRM — 둘 다 표시만 하고(받지 않는 것은 부르는 쪽이 정한다).
 *
 * **DOCTYPE 이 든 문서는 읽지 않는다**(외부 엔티티·엔티티 폭탄 — MPD 에는 DOCTYPE 이 없다).
 *
 * **목록은 서버가 고른 글이다 — 상한을 넘으면 [Invalid]**: 태그 수·한 태그의 속성 수·겹친 깊이([screen] — DOM 을 짓기 전에), 화질 수·지은 주소의
 * 수와 글자 수·요소를 훑은 수([Budget]). 상한 없이는 목록 하나가 앱의 메모리를 다 쓰거나 일꾼을 붙잡는다.
 */
class DashManifest(
    val dynamic: Boolean,
    /** 길이(초). 모르면 0. */
    val duration: Double,
    val videos: List<Representation>,
    val audios: List<Representation>,
) {
    class Representation(
        val id: String,
        val bandwidth: Long,
        val width: Int?,
        val height: Int?,
        val codecs: String?,
        val mimeType: String?,
        val lang: String?,
        /** DRM(`ContentProtection`) 이 붙었다. */
        val protected: Boolean,
        val init: Part?,
        val segments: List<Part>,
    ) {
        val label: String
            get() = listOfNotNull(
                if (width != null && height != null) "${width}x$height" else lang,
                if (bandwidth > 0) String.format(Locale.ROOT, if (bandwidth >= 1_000_000) "%.1f Mbps" else "%.0f kbps", if (bandwidth >= 1_000_000) bandwidth / 1_000_000.0 else bandwidth / 1000.0) else null,
            ).joinToString(" · ").ifEmpty { id }
    }

    /** 조각 하나 — 주소와(있으면) 그 파일의 바이트 범위. */
    class Part(val url: String, val offset: Long?, val length: Long?)

    /** 읽지 못한 목록. [tooLarge] 면 꼴은 맞는데 지은 주소의 수·글자 상한을 넘었다 — '목록이 아니다' 와 갈라 알린다. */
    class Invalid(message: String, val tooLarge: Boolean = false) : Exception(message)

    companion object {

        fun parse(text: String, manifestUrl: String): DashManifest {
            if (text.contains("<!DOCTYPE", ignoreCase = true)) throw Invalid("DOCTYPE 이 든 목록은 읽지 않는다")
            // 맨 앞의 BOM 은 뗀다 — 글로 넘기면(아래) 읽개가 떼어 주지 않는다.
            val body = if (text.isNotEmpty() && text[0].code == BOM) text.substring(1) else text
            screen(body)
            val doc = try {
                val factory = DocumentBuilderFactory.newInstance().apply {
                    isNamespaceAware = false
                    isExpandEntityReferences = false
                    runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                }
                // 바이트가 아니라 **글**로 넘긴다 — 바이트로 넘기면 읽개가 XML 선언의 `encoding` 대로 다시 풀어(UTF-16 따위), 위에서 훑은 글과
                // 다른 것을 읽는다(훑기와 DOCTYPE 검사를 비켜 간다).
                factory.newDocumentBuilder().parse(InputSource(StringReader(body)))
            } catch (e: Exception) {
                throw Invalid("MPD 를 읽지 못했다: ${e.javaClass.simpleName}")
            }
            val mpd = doc.documentElement
            if (mpd == null || local(mpd) != "MPD") throw Invalid("MPD 가 아니다")
            val budget = Budget()
            val dynamic = mpd.getAttribute("type") == "dynamic"
            var base = baseUrl(mpd, UriRefs.base(manifestUrl), budget)
            val period = children(mpd, "Period", budget).firstOrNull() ?: throw Invalid("Period 가 없다")
            base = baseUrl(period, base, budget)
            val exact = exactDuration(period.getAttribute("duration")) ?: exactDuration(mpd.getAttribute("mediaPresentationDuration"))
            val duration = exact?.toDouble() ?: 0.0
            val videos = ArrayList<Representation>()
            val audios = ArrayList<Representation>()
            for (set in children(period, "AdaptationSet", budget)) {
                val setBase = baseUrl(set, base, budget)
                val setProtected = children(set, "ContentProtection", budget).isNotEmpty()
                val setMime = set.getAttribute("mimeType").ifEmpty { null }
                val contentType = set.getAttribute("contentType").ifEmpty { null }
                for (rep in children(set, "Representation", budget)) {
                    val mime = rep.getAttribute("mimeType").ifEmpty { setMime }
                    val kind = (contentType ?: mime?.substringBefore('/'))?.lowercase(Locale.ROOT)
                    if (kind != "video" && kind != "audio") continue
                    budget.representation()
                    val repBase = baseUrl(rep, setBase, budget)
                    val (init, segments) = addressing(rep, set, period, repBase, duration, exact, budget)
                    val r = Representation(
                        id = rep.getAttribute("id"),
                        bandwidth = rep.getAttribute("bandwidth").toLongOrNull() ?: 0,
                        width = (rep.getAttribute("width").ifEmpty { set.getAttribute("width") }).toIntOrNull(),
                        height = (rep.getAttribute("height").ifEmpty { set.getAttribute("height") }).toIntOrNull(),
                        codecs = rep.getAttribute("codecs").ifEmpty { set.getAttribute("codecs") }.ifEmpty { null },
                        mimeType = mime,
                        lang = set.getAttribute("lang").ifEmpty { null },
                        protected = setProtected || children(rep, "ContentProtection", budget).isNotEmpty(),
                        init = init,
                        segments = segments,
                    )
                    if (kind == "video") videos += r else audios += r
                }
            }
            if (videos.isEmpty() && audios.isEmpty()) throw Invalid("영상·소리가 없다")
            return DashManifest(dynamic, duration, videos.sortedByDescending { it.bandwidth }, audios.sortedByDescending { it.bandwidth })
        }

        /** 한 목록의 화질(영상·소리) 수. */
        const val MAX_REPRESENTATIONS = 1_000

        /**
         * 한 목록에서 지을 주소의 수(모든 화질의 조각과 `BaseURL`) — 화질 스물에 2초 조각으로 16시간. 화질마다가 아니라 **목록 전체의 합**이라
         * 넉넉히 둔다(화질이 많고 주소에 긴 표가 붙은 실제 목록이 걸리지 않게 — 30만·3,200만 글자로는 두 시간짜리 화질 스물이 걸렸다).
         */
        const val MAX_URIS = 600_000

        /** 한 목록에서 지을 주소의 글자 수 합 — 화질 스물에 두 시간·주소 400자가 들어간다. */
        const val MAX_URI_CHARS = 64L * 1024 * 1024

        /** 목록의 태그 수(`<` 로 여는 것 — 닫는 태그·주석도 센다). */
        const val MAX_TAGS = 300_000

        /** 한 태그의 속성 수. */
        const val MAX_ATTRIBUTES = 100

        /** 요소가 겹친 깊이 — MPD 는 일곱 겹쯤이다(`MPD › Period › AdaptationSet › Representation › SegmentTemplate › SegmentTimeline › S`). */
        const val MAX_DEPTH = 64

        /** 요소를 훑은 수([children]) — 화질마다 위(AdaptationSet·Period)의 자식을 다시 훑으므로 화질 수 × 자식 수다. */
        private const val MAX_NODE_VISITS = 10_000_000L

        /** 기간 글(`PT1H2M3.5S`)의 길이 — 넘으면 모르는 것으로(긴 숫자 글을 십진수로 바꾸는 값은 자릿수의 제곱이다). */
        private const val MAX_DURATION_CHARS = 64

        /** `%0Nd` 의 숫자 글자 수(`0` 까지) — `%0999999999d` 한 줄이 조각마다 그만한 글을 짓지 못하게. */
        private const val MAX_FORMAT_DIGITS = 3

        private const val MAX_SEGMENTS = 50_000

        /** 바이트 순서 표시 — 글자로 적지 않는다(소스에 보이지 않는 글자를 두지 않는다). */
        private const val BOM = 0xFEFF

        /**
         * DOM 을 짓기 전에 글을 한 번 훑는다 — 태그 수([MAX_TAGS])·한 태그의 속성 수([MAX_ATTRIBUTES])·겹친 깊이([MAX_DEPTH]). 넘으면 [Invalid].
         *
         * 안드로이드의 DOM 읽개(`DocumentBuilderImpl` — SDK 소스로 읽었다)는 요소가 겹친 깊이만큼 제 자신을 다시 부르고(깊이 수천이면
         * `StackOverflowError` — 예외가 아니라 일꾼 스레드 밖으로 나가 앱이 죽는다), 속성을 넣을 때마다 그 요소의 속성을 처음부터 찾고(속성 수의
         * 제곱 시간), 요소마다 객체 여럿을 만든다(8 MB 의 빈 요소 2백만 개). JVM 의 읽개도 `textContent` 는 깊이만큼 되부른다.
         *
         * 주석·CDATA·처리 지시는 건너뛴다(그 안의 `<`·따옴표를 세지 않게). 태그 안에서는 따옴표 밖의 `=` 를 속성으로, 따옴표 밖의 `>` 를 끝으로
         * 본다. 꼴이 틀린 글은 여기서 따지지 않는다 — 닫히지 않은 것을 만나면 그만 훑는다(읽개가 그 자리에서 거절한다).
         */
        private fun screen(text: String) {
            val n = text.length
            var tags = 0
            var depth = 0
            var i = text.indexOf('<')
            while (i >= 0) {
                if (++tags > MAX_TAGS) throw Invalid("요소가 너무 많다")
                val opener = SKIPPED.firstOrNull { text.startsWith(it.first, i) }
                if (opener != null) {
                    val end = text.indexOf(opener.second, i + opener.first.length)
                    if (end < 0) return
                    i = text.indexOf('<', end + opener.second.length)
                    continue
                }
                var quote = 0
                var attributes = 0
                var j = i + 1
                while (j < n) {
                    val c = text[j]
                    if (quote != 0) {
                        if (c.code == quote) quote = 0
                    } else if (c == '"' || c == '\'') {
                        quote = c.code
                    } else if (c == '=') {
                        if (++attributes > MAX_ATTRIBUTES) throw Invalid("속성이 너무 많다")
                    } else if (c == '>') {
                        break
                    }
                    j++
                }
                if (j >= n) return
                if (text.startsWith("</", i)) depth-- else if (text[j - 1] != '/' && ++depth > MAX_DEPTH) throw Invalid("요소가 너무 깊이 겹쳤다")
                i = text.indexOf('<', j + 1)
            }
        }

        /** 건너뛰는 것 — 여는 글과 닫는 글(주석·CDATA·처리 지시). */
        private val SKIPPED = listOf("<!--" to "-->", "<![CDATA[" to "]]>", "<?" to "?>")

        /**
         * 지은 것을 센다 — 넘으면 [Invalid]. 조각 주소마다 바탕 주소가 통째로 붙고 화질마다 조각이 5만 개까지라, 목록은 작아도 지은 글은
         * 메모리보다 클 수 있다(화질 수천 × 조각 5만, 긴 `BaseURL` × 조각 수). HLS 의 것과 같은 까닭이다([HlsPlaylist.MAX_URI_CHARS]).
         */
        private class Budget {
            private var representations = 0
            private var uris = 0
            private var chars = 0L
            private var visits = 0L

            fun representation() {
                if (++representations > MAX_REPRESENTATIONS) throw Invalid("화질이 너무 많다")
            }

            /**
             * [ref] 를 [base] 에 대어 풀고 센다(빈칸은 `%20` — HLS 와 같다). 글자 수는 지은 주소와 참조 가운데 긴 쪽 — 점 마디(`./` 따위)만
             * 가득한 긴 틀은 지은 주소가 짧아도 풀 때마다 그 길이만큼 일한다.
             */
            fun resolve(base: UriRefs.Base, ref: String): String {
                val url = HlsPlaylist.resolve(base, ref)
                // ASCII 밖의 글자가 든 주소는 두 배로 센다 — 그런 글은 메모리에서 글자마다 2바이트다(ASCII 만이면 1바이트).
                val wide = if (url.any { it.code > 0x7f }) 2 else 1
                count(maxOf(url.length, ref.length).toLong() * wide)
                return url
            }

            /** 새로 짓지 않은 주소(바탕 그대로)를 조각으로 쓴다 — 수만 센다. */
            fun reuse(url: String): String {
                count(0)
                return url
            }

            private fun count(length: Long) {
                if (++uris > MAX_URIS) throw Invalid("주소가 너무 많다", tooLarge = true)
                chars += length
                if (chars > MAX_URI_CHARS) throw Invalid("주소가 너무 길다", tooLarge = true)
            }

            fun visit(nodes: Int) {
                visits += nodes
                if (visits > MAX_NODE_VISITS) throw Invalid("목록이 너무 복잡하다")
            }
        }

        /** 조각 주소 — 화질에 없으면 위(AdaptationSet·Period)의 것을 물려받는다. */
        private fun addressing(
            rep: Element,
            set: Element,
            period: Element,
            base: UriRefs.Base,
            duration: Double,
            exact: BigDecimal?,
            budget: Budget,
        ): Pair<Part?, List<Part>> {
            val template = listOf(rep, set, period).firstNotNullOfOrNull { children(it, "SegmentTemplate", budget).firstOrNull() }
            if (template != null) return fromTemplate(template, rep, base, duration, exact, budget)
            val list = listOf(rep, set, period).firstNotNullOfOrNull { children(it, "SegmentList", budget).firstOrNull() }
            if (list != null) {
                val init = children(list, "Initialization", budget).firstOrNull()?.let { i ->
                    part(budget.resolve(base, i.getAttribute("sourceURL").ifEmpty { base.url }), i.getAttribute("range"))
                }
                val segs = children(list, "SegmentURL", budget).map { s ->
                    val media = s.getAttribute("media")
                    part(if (media.isEmpty()) budget.reuse(base.url) else budget.resolve(base, media), s.getAttribute("mediaRange"))
                }
                return init to segs
            }
            // SegmentBase 이거나 BaseURL 만 — 파일 하나(fMP4 통째로).
            return null to listOf(Part(budget.reuse(base.url), null, null))
        }

        private fun fromTemplate(
            t: Element,
            rep: Element,
            base: UriRefs.Base,
            duration: Double,
            exact: BigDecimal?,
            budget: Budget,
        ): Pair<Part?, List<Part>> {
            val id = rep.getAttribute("id")
            val bandwidth = rep.getAttribute("bandwidth")
            val timescale = t.getAttribute("timescale").toLongOrNull()?.takeIf { it > 0 } ?: 1L
            val startNumber = t.getAttribute("startNumber").toLongOrNull() ?: 1L
            val media = t.getAttribute("media")
            if (media.isEmpty()) throw Invalid("SegmentTemplate 에 media 가 없다")
            val init = t.getAttribute("initialization").ifEmpty { null }?.let { Part(budget.resolve(base, fill(it, id, bandwidth, null, null)), null, null) }
            val timeline = children(t, "SegmentTimeline", budget).firstOrNull()
            val segments = ArrayList<Part>()
            if (timeline != null) {
                var time = 0L
                var number = startNumber
                // 기간의 끝(tick) — 십진수로 센다(부동소수는 `PT1051.61S`·100 에서 한 tick 모자란다).
                val end = exact?.multiply(BigDecimal.valueOf(timescale))?.toBigInteger()?.takeIf { it.bitLength() < 63 }?.toLong()
                    ?: (duration * timescale).toLong()
                for (s in children(timeline, "S", budget)) {
                    s.getAttribute("t").toLongOrNull()?.let { time = it }
                    val d = s.getAttribute("d").toLongOrNull() ?: throw Invalid("S 에 d 가 없다")
                    var r = s.getAttribute("r").toLongOrNull() ?: 0L
                    // r = -1: 기간이 끝날 때까지(다음 S 의 시작이나 길이로).
                    if (r < 0) r = if (end > time && d > 0) (end - time + d - 1) / d - 1 else 0
                    repeat((r + 1).coerceAtMost(MAX_SEGMENTS.toLong()).toInt()) {
                        segments += Part(budget.resolve(base, fill(media, id, bandwidth, number, time)), null, null)
                        time += d
                        number++
                    }
                    if (segments.size >= MAX_SEGMENTS) break
                }
            } else {
                val segDuration = t.getAttribute("duration").toLongOrNull()?.takeIf { it > 0 } ?: throw Invalid("SegmentTemplate 의 길이를 모른다")
                val count = segmentCount(exact, timescale, segDuration)
                if (count <= 0) throw Invalid("조각 수를 모른다(길이가 없다)")
                for (k in 0 until count) {
                    segments += Part(budget.resolve(base, fill(media, id, bandwidth, startNumber + k, k * segDuration)), null, null)
                }
            }
            return init to segments
        }

        /**
         * 길이 꼴 `SegmentTemplate` 의 조각 수 — 기간 길이 ÷ 조각 길이를 올림([MAX_SEGMENTS] 까지). **십진수 그대로 센다.** 부동소수로 세면
         * 딱 떨어지는 길이에서 끝자리가 조각 하나를 더한다(`PT2M26.146S`·조각 2002/1000 은 73 개인데 146.14600000000002 × 1000 ÷ 2002 를
         * 올려 74) — 없는 조각을 청해 404 가 난다. 길이를 모르면 0.
         */
        private fun segmentCount(duration: BigDecimal?, timescale: Long, segDuration: Long): Long {
            if (duration == null || duration.signum() <= 0) return 0
            val count = duration.multiply(BigDecimal.valueOf(timescale)).divide(BigDecimal.valueOf(segDuration), 0, RoundingMode.CEILING)
            return count.min(BigDecimal.valueOf(MAX_SEGMENTS.toLong())).toLong()
        }

        /** `$RepresentationID$`·`$Number$`·`$Time$`·`$Bandwidth$`(`%05d` 꼴 포함)·`$$`. */
        internal fun fill(template: String, id: String, bandwidth: String, number: Long?, time: Long?): String {
            val out = StringBuilder()
            var i = 0
            while (i < template.length) {
                val c = template[i]
                if (c != '$') {
                    out.append(c)
                    i++
                    continue
                }
                val close = template.indexOf('$', i + 1)
                if (close < 0) {
                    out.append(template.substring(i))
                    break
                }
                val token = template.substring(i + 1, close)
                if (token.isEmpty()) {
                    out.append('$')
                } else {
                    val name = token.substringBefore('%')
                    val format = if ('%' in token) "%" + token.substringAfter('%') else null
                    val value: Any? = when (name) {
                        "RepresentationID" -> id
                        "Number" -> number
                        "Time" -> time
                        "Bandwidth" -> bandwidth.toLongOrNull()
                        else -> null
                    }
                    out.append(
                        when {
                            value == null -> "$$token$"
                            format != null && value is Long && plainFormat(format) -> try {
                                String.format(Locale.ROOT, format, value)
                            } catch (e: java.util.IllegalFormatException) {
                                value.toString()
                            }
                            else -> value.toString()
                        },
                    )
                }
                i = close + 1
            }
            return out.toString()
        }

        /**
         * 틀의 꼴 표시가 `%[0][폭]d` 인가(규격은 `%0[width]d` — `x`·`X`·`o` 도 받는다). 숫자는 [MAX_FORMAT_DIGITS] 글자까지. 서버가 적은 글을
         * 그대로 `String.format` 에 넘기면 폭 하나(`%0999999999d`)로 조각마다 그만한 글을 지어 메모리가 바닥난다 — 그 밖의 꼴은 수 그대로 적는다.
         */
        private fun plainFormat(format: String): Boolean {
            val digits = format.length - 2
            if (digits < 0 || digits > MAX_FORMAT_DIGITS || format[format.length - 1] !in "dxXo") return false
            return (1..digits).all { format[it] in '0'..'9' }
        }

        /** `range="a-b"` 를 [Part] 로. 끝이 시작보다 앞이거나 길이(b − a + 1)가 Long 을 넘으면 범위 없이. */
        private fun part(url: String, range: String): Part {
            if (range.isEmpty()) return Part(url, null, null)
            val a = range.substringBefore('-').trim().toLongOrNull()
            val b = range.substringAfter('-', "").trim().toLongOrNull()
            return if (a != null && b != null && a >= 0 && b >= a && b - a < Long.MAX_VALUE) Part(url, a, b - a + 1) else Part(url, null, null)
        }

        /** ISO 8601 기간(`PT1H2M3.5S`, `P1DT2H`)을 초로. */
        internal fun isoDuration(text: String?): Double? = exactDuration(text)?.toDouble()

        /** ISO 8601 기간을 초로 — 십진수 그대로([segmentCount] 가 부동소수의 끝자리 없이 센다). 꼴이 아니거나 너무 길면 null. */
        private fun exactDuration(text: String?): BigDecimal? {
            if (text.isNullOrBlank() || text.length > MAX_DURATION_CHARS) return null
            val m = ISO_DURATION.matchEntire(text.trim()) ?: return null
            val (d, h, min, s) = m.destructured
            fun seconds(value: String, unit: Long): BigDecimal = if (value.isEmpty()) BigDecimal.ZERO else BigDecimal(value).multiply(BigDecimal.valueOf(unit))
            return seconds(d, 86400).add(seconds(h, 3600)).add(seconds(min, 60)).add(seconds(s, 1))
        }

        /** 숫자는 ASCII 만(`\d` 는 안드로이드에서 유니코드의 숫자까지 받는다). */
        private val ISO_DURATION =
            Regex("""^P(?:([0-9]+(?:\.[0-9]+)?)D)?(?:T(?:([0-9]+(?:\.[0-9]+)?)H)?(?:([0-9]+(?:\.[0-9]+)?)M)?(?:([0-9]+(?:\.[0-9]+)?)S)?)?$""")

        private fun baseUrl(e: Element, parent: UriRefs.Base, budget: Budget): UriRefs.Base {
            val b = children(e, "BaseURL", budget).firstOrNull()?.textContent?.trim().orEmpty()
            return if (b.isEmpty()) parent else UriRefs.base(budget.resolve(parent, b))
        }

        private fun local(n: Node): String = (n.localName ?: n.nodeName).substringAfter(':')

        private fun children(e: Element, name: String, budget: Budget): List<Element> {
            val out = ArrayList<Element>()
            val nodes = e.childNodes
            val count = nodes.length
            budget.visit(count)
            for (k in 0 until count) {
                val n = nodes.item(k)
                if (n is Element && local(n) == name) out += n
            }
            return out
        }
    }
}
