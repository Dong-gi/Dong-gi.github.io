package io.github.donggi.iroirobrowser.core.media

import io.github.donggi.iroirobrowser.core.UriRefs
import java.util.Locale

/**
 * HLS 재생목록(RFC 8216) — 받기에 쓰는 만큼만 읽는다.
 *
 * - **마스터**: 화질(`#EXT-X-STREAM-INF` — 대역폭·해상도·코덱·소리 묶음)과 따로 된 소리(`#EXT-X-MEDIA:TYPE=AUDIO`).
 * - **미디어**: 조각(`#EXTINF` 와 주소 — `#EXT-X-BYTERANGE` 면 한 파일의 일부), 잠금(`#EXT-X-KEY`), 초기 조각(`#EXT-X-MAP` — fMP4),
 *   첫 조각의 번호(`#EXT-X-MEDIA-SEQUENCE` — 잠금의 기본 IV), 끝(`#EXT-X-ENDLIST` — 없으면 실시간 방송).
 *
 * 상대 주소는 재생목록의 주소에 대어 RFC 3986 대로 푼다([UriRefs] — 브라우저·hls.js 와 같은 꼴). 넘겨주기를 따라 받았으면 **넘겨주기 뒤의 주소**를
 * 주어야 한다(RFC 8216 4.1 '그것을 담은 재생목록의 주소' — hls.js·ExoPlayer 도 응답의 주소로 푼다).
 */
sealed class HlsPlaylist {

    class Master(
        val variants: List<Variant>,
        val audio: List<Rendition>,
        /** 자막 재생목록(`#EXT-X-MEDIA:TYPE=SUBTITLES`). 받지는 않는다 — 찾은 미디어에서 마스터 아래로 숨긴다. */
        val subtitles: List<Rendition> = emptyList(),
        /** 그 밖에 이 마스터가 가리키는 재생목록 — 다른 각도의 영상(`TYPE=VIDEO`)·빨리 감기용(`#EXT-X-I-FRAME-STREAM-INF`). */
        val related: List<String> = emptyList(),
    ) : HlsPlaylist() {
        /**
         * 이 마스터 아래의 재생목록 주소 모두 — 재생기는 마스터를 읽은 뒤 이것들을 따로 받으므로 찾은 미디어에 줄이 따로 뜬다. 그 줄을 고르면
         * 소리 없는 영상·소리만·자막 조각이 받아진다 — 찾은 미디어가 이 주소들을 마스터 아래로 숨긴다.
         */
        val childUris: Set<String>
            get() = buildSet {
                variants.forEach { add(it.uri) }
                (audio + subtitles).forEach { r -> r.uri?.let { add(it) } }
                addAll(related)
            }
    }

    class Media(
        val segments: List<Segment>,
        /** `#EXT-X-ENDLIST` 가 있다 — 다시 받아도 늘지 않는다(주문형). 없으면 실시간 방송. */
        val ended: Boolean,
        val targetDuration: Double,
    ) : HlsPlaylist() {
        val totalDuration: Double get() = segments.sumOf { it.duration }

        /** 조각이 fMP4 다(초기 조각이 있다). */
        val fragmentedMp4: Boolean get() = segments.any { it.map != null }

        /** 잠긴 조각의 방식들(`NONE` 은 빼고). */
        val encryption: Set<String> get() = segments.mapNotNull { it.key?.method?.takeIf { m -> m != "NONE" } }.toSet()
    }

    class Variant(
        val uri: String,
        val bandwidth: Long,
        val resolution: String?,
        val codecs: String?,
        val audioGroup: String?,
        /** `AVERAGE-BANDWIDTH` — 크기를 어림할 때 [bandwidth](가장 높은 순간)보다 가깝다. 없으면 0. */
        val averageBandwidth: Long = 0,
    ) {
        /** 고르는 화면에 보일 이름 — `1280x720 · 2.5 Mbps`. */
        val label: String
            get() = listOfNotNull(resolution, if (bandwidth > 0) String.format(Locale.ROOT, "%.1f Mbps", bandwidth / 1_000_000.0) else null)
                .joinToString(" · ").ifEmpty { uri.substringAfterLast('/') }
    }

    class Rendition(val groupId: String, val name: String, val language: String?, val uri: String?, val isDefault: Boolean)

    class Segment(
        val uri: String,
        val duration: Double,
        /** `#EXT-X-BYTERANGE` — 그 파일의 [offset] 부터 [length] 바이트. 없으면 파일 전체. */
        val byteRange: ByteRange?,
        val key: Key?,
        /** 이 조각의 번호(`#EXT-X-MEDIA-SEQUENCE` + 차례) — 잠금에 IV 가 없을 때 IV 다. */
        val sequence: Long,
        val map: InitSection?,
        val discontinuity: Boolean,
    )

    class ByteRange(val length: Long, val offset: Long)

    class Key(val method: String, val uri: String?, val iv: ByteArray?, val keyFormat: String?) {
        /** 표준 AES-128(전체 조각 CBC, 키 형식 identity). */
        val isAes128: Boolean get() = method == "AES-128" && (keyFormat == null || keyFormat == "identity")
    }

    /**
     * 초기 조각(`#EXT-X-MAP`). [key] 는 **그 태그가 나온 자리에서 걸려 있던 잠금**이다 — RFC 8216 4.3.2.4: `EXT-X-KEY` 는 그 뒤(다음 키까지)에
     * 선언된 조각과 초기 조각에 걸린다. 그래서 MAP 이 KEY 보다 앞이면(ffmpeg 의 fMP4) 초기 조각은 잠기지 않았다.
     */
    class InitSection(val uri: String, val byteRange: ByteRange?, val key: Key? = null)

    class Invalid(message: String) : Exception(message)

    companion object {

        /** [text] 를 읽는다. [baseUrl] 은 재생목록의 주소(상대 주소를 푼다). 재생목록이 아니면 [Invalid]. */
        fun parse(text: String, baseUrl: String): HlsPlaylist {
            // 맨 앞의 BOM(U+FEFF)은 뗀다 — RFC 8216 4.1 은 금하지만 그렇게 내는 서버가 있고, 쪽의 재생기는 그대로 튼다(브라우저가 응답을 글로
            // 풀 때 BOM 이 떨어진다). 앱은 바이트를 그대로 글로 바꿔 BOM 이 첫 줄에 붙어 온다.
            val body = if (text.isNotEmpty() && text[0].code == BOM) text.substring(1) else text
            val lines = body.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            if (lines.firstOrNull()?.startsWith("#EXTM3U") != true) throw Invalid("#EXTM3U 가 없다")
            val budget = Budget(baseUrl)
            return if (lines.any { it.startsWith("#EXT-X-STREAM-INF") }) master(lines, budget) else media(lines, budget)
        }

        /** 바이트 순서 표시 — 글자로 적지 않는다(소스에 보이지 않는 글자를 두지 않는다). */
        private const val BOM = 0xFEFF

        /** 한 재생목록에서 지을 주소의 수 — 2초 조각으로 55시간. */
        const val MAX_URIS = 100_000

        /** 한 재생목록에서 지을 주소의 글자 수 합. */
        const val MAX_URI_CHARS = 32L * 1024 * 1024

        /**
         * 지은 주소의 수와 글자 수를 센다 — 넘으면 [Invalid]. 주소마다 바탕 주소가 통째로 붙으므로 줄이 짧아도 지은 글은 클 수 있다: 바탕 길이가
         * 4 KB 인 2 MB 재생목록의 한 글자 줄 백만 개는 4 GB 다. 찾은 재생목록은 쪽이 고른 것을 뒤에서 저절로 읽으므로(MediaProbe) 그 쪽 하나가
         * 앱을 메모리 부족으로 죽였을 것이다.
         *
         * 바탕([baseUrl] — 재생목록의 주소)은 한 번만 나눈다([UriRefs.Base] — 줄마다 다시 나누면 줄 수 × 바탕 길이다).
         */
        private class Budget(baseUrl: String) {
            private val base = UriRefs.base(baseUrl)
            private var uris = 0
            private var chars = 0L

            fun resolve(ref: String): String {
                if (++uris > MAX_URIS) throw Invalid("주소가 너무 많다")
                val url = HlsPlaylist.resolve(base, ref)
                chars += url.length
                if (chars > MAX_URI_CHARS) throw Invalid("주소가 너무 길다")
                return url
            }
        }

        private fun master(lines: List<String>, budget: Budget): Master {
            val variants = ArrayList<Variant>()
            val audio = ArrayList<Rendition>()
            val subtitles = ArrayList<Rendition>()
            val related = ArrayList<String>()
            var pending: Map<String, String>? = null
            for (line in lines) {
                when {
                    line.startsWith("#EXT-X-STREAM-INF:") -> pending = attributes(line.substringAfter(':'))
                    line.startsWith("#EXT-X-I-FRAME-STREAM-INF:") -> attributes(line.substringAfter(':'))["URI"]?.let { related += budget.resolve(it) }
                    line.startsWith("#EXT-X-MEDIA:") -> {
                        val a = attributes(line.substringAfter(':'))
                        val rendition = Rendition(a["GROUP-ID"].orEmpty(), a["NAME"].orEmpty(), a["LANGUAGE"], a["URI"]?.let { budget.resolve(it) },
                            a["DEFAULT"] == "YES")
                        when (a["TYPE"]) {
                            "AUDIO" -> audio += rendition
                            "SUBTITLES" -> subtitles += rendition
                            "VIDEO" -> rendition.uri?.let { related += it }
                        }
                    }
                    line.startsWith("#") -> Unit
                    pending != null -> {
                        val a = pending
                        variants += Variant(budget.resolve(line), a["BANDWIDTH"]?.toLongOrNull() ?: 0, a["RESOLUTION"], a["CODECS"], a["AUDIO"],
                            a["AVERAGE-BANDWIDTH"]?.toLongOrNull() ?: 0)
                        pending = null
                    }
                }
            }
            if (variants.isEmpty()) throw Invalid("화질이 없다")
            return Master(variants.sortedByDescending { it.bandwidth }, audio, subtitles, related)
        }

        private fun media(lines: List<String>, budget: Budget): Media {
            val segments = ArrayList<Segment>()
            var sequence = 0L
            var targetDuration = 0.0
            var ended = false
            var key: Key? = null
            var map: InitSection? = null
            var duration: Double? = null
            var range: ByteRange? = null
            var discontinuity = false
            var nextOffset = 0L
            for (line in lines) {
                when {
                    line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> sequence = line.substringAfter(':').trim().toLongOrNull() ?: 0
                    line.startsWith("#EXT-X-TARGETDURATION:") -> targetDuration = line.substringAfter(':').trim().toDoubleOrNull() ?: 0.0
                    line.startsWith("#EXT-X-ENDLIST") -> ended = true
                    line.startsWith("#EXT-X-DISCONTINUITY") && !line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE") -> discontinuity = true
                    line.startsWith("#EXTINF:") -> duration = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                    line.startsWith("#EXT-X-BYTERANGE:") -> range = byteRange(line.substringAfter(':').trim(), nextOffset)
                    line.startsWith("#EXT-X-KEY:") -> {
                        val a = attributes(line.substringAfter(':'))
                        val method = a["METHOD"] ?: "NONE"
                        key = if (method == "NONE") null else Key(method, a["URI"]?.let { budget.resolve(it) }, a["IV"]?.let(::hex), a["KEYFORMAT"])
                    }
                    line.startsWith("#EXT-X-MAP:") -> {
                        val a = attributes(line.substringAfter(':'))
                        map = a["URI"]?.let { InitSection(budget.resolve(it), a["BYTERANGE"]?.let { r -> byteRange(r, 0) }, key) }
                    }
                    line.startsWith("#") -> Unit
                    else -> {
                        // `#EXT-X-BYTERANGE` 에 시작이 없으면 앞 조각(같은 파일 — RFC 8216 이 그렇게 정한다)의 끝에서 잇는다(위의 byteRange).
                        segments += Segment(budget.resolve(line), duration ?: 0.0, range, key, sequence + segments.size, map, discontinuity)
                        nextOffset = range?.let { it.offset + it.length } ?: 0L
                        duration = null
                        range = null
                        discontinuity = false
                    }
                }
            }
            return Media(segments, ended, targetDuration)
        }

        /**
         * `length[@offset]` — offset 이 없으면 [continueFrom](앞 조각의 끝). 수가 아니면 null(범위 없음 — 예전부터). 음수거나 끝(offset +
         * length)이 Long 을 넘으면 [Invalid] — 그대로 내주면 받는 쪽의 범위 셈(`Range` 머리·잘라 읽기)이 런타임 예외를 던지고, '범위 없음' 으로
         * 읽으면 파일 전체를 그 조각으로 이어 붙여 틀린 바이트가 조용히 '다 받음' 이 된다.
         */
        private fun byteRange(text: String, continueFrom: Long): ByteRange? {
            val length = text.substringBefore('@').trim().toLongOrNull() ?: return null
            val offset = if ('@' in text) text.substringAfter('@').trim().toLongOrNull() ?: return null else continueFrom
            if (length < 0 || offset < 0 || offset > Long.MAX_VALUE - length) throw Invalid("BYTERANGE 가 틀리다")
            return ByteRange(length, offset)
        }

        /** 속성 목록 — `KEY=VALUE,KEY="VALUE, WITH COMMA",…`. */
        internal fun attributes(text: String): Map<String, String> {
            val out = HashMap<String, String>()
            var i = 0
            while (i < text.length) {
                val eq = text.indexOf('=', i)
                if (eq < 0) break
                val name = text.substring(i, eq).trim().trimStart(',').trim()
                var j = eq + 1
                val value: String
                if (j < text.length && text[j] == '"') {
                    val close = text.indexOf('"', j + 1)
                    val end = if (close < 0) text.length else close
                    value = text.substring(j + 1, end)
                    j = if (close < 0) text.length else close + 1
                } else {
                    val comma = text.indexOf(',', j)
                    val end = if (comma < 0) text.length else comma
                    value = text.substring(j, end).trim()
                    j = end
                }
                if (name.isNotEmpty()) out[name.uppercase(Locale.ROOT)] = value
                i = if (j < text.length && text[j] == ',') j + 1 else j
            }
            return out
        }

        private fun hex(text: String): ByteArray? {
            val h = text.removePrefix("0x").removePrefix("0X")
            if (h.length % 2 != 0 || h.any { it.digitToIntOrNull(16) == null }) return null
            return ByteArray(h.length / 2) { k -> h.substring(k * 2, k * 2 + 2).toInt(16).toByte() }
        }

        /** [ref] 를 [base] 에 대어 푼다([UriRefs] — RFC 3986). 빈칸은 `%20` 으로(재생목록에 날것으로 적힌 이름이 있다). */
        internal fun resolve(base: UriRefs.Base, ref: String): String = base.resolve(ref.replace(" ", "%20"))
    }
}
