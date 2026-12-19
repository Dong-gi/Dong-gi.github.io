package io.github.donggi.iroiroviewer.docview.pdf.crypt

/**
 * PDF 파일의 뼈대 — xref(어느 객체가 어디 있는가)와 트레일러, 그리고 객체 하나를 읽는 법.
 *
 * ## xref 를 믿되, 무너지면 다시 세운다
 *
 * 정상 파일은 `startxref` → xref 표(또는 xref 스트림) → `/Prev` 로 이전 판을 잇는다. 그런데
 * 실물에는 오프셋이 몇 바이트씩 밀린 파일이 흔하다(줄 끝을 CRLF 로 바꿔 저장한 도구가 있다).
 * pdfium 은 그런 파일을 **처음부터 훑어 객체를 다시 찾아** 연다. 우리도 복호화하려면 같은 일을
 * 해야 한다 — 우리가 못 열면 pdfium 이 열 수 있는 파일도 사용자는 못 본다.
 *
 * ## 막는 것
 *
 * `/Prev` 가 자기 자신을 가리키는 파일(무한 루프), xref 구역이 수만 개인 파일, `/Size` 가
 * 수십억인 파일. 각각 방문 집합·구역 상한·객체 수 상한으로 끊는다. 그리고 **번호표의 항목 수를 파일
 * 크기로** 묶는다([XrefBudget]) — 몇 KB 로 압축한 xref 스트림이 항목 수백만 개를 적어 표 하나가 수백 MB 가 되는 파일.
 */
internal class PdfFile private constructor(
    private val src: PdfSource,
    val entries: Map<Int, Entry>,
    val trailer: PdfDict,
    /** xref 를 다시 세웠는가. 진단에만 쓴다. */
    val rebuilt: Boolean,
) {

    sealed interface Entry
    data class InFile(val offset: Long, val gen: Int) : Entry
    data class InStream(val stream: Int, val index: Int) : Entry

    /** 해제된 번호. 이전 판의 같은 번호가 되살아나지 않게 자리를 막는다. */
    data object Free : Entry

    /** `N G obj … endobj` 하나. 스트림이면 데이터의 자리를 함께 싣는다. */
    class Indirect(
        val num: Int,
        val gen: Int,
        val value: PdfObj,
        /** 스트림 데이터가 시작하는 자리. 스트림이 아니면 -1. */
        val dataStart: Long,
    ) {
        val isStream: Boolean get() = dataStart >= 0
        val dict: PdfDict? get() = value as? PdfDict
    }

    val size: Long get() = src.size

    /** [offset] 에 있는 객체를 읽는다. 스트림 데이터는 읽지 않는다. */
    fun readAt(offset: Long): Indirect? {
        if (offset < 0 || offset >= src.size) return null
        val c = PdfCursor(src, offset)
        val p = PdfParser(c)
        val numTok = p.parseObject() as? PdfNum ?: return null
        val genTok = p.parseObject() as? PdfNum ?: return null
        val kw = p.parseObject() as? PdfParser.Keyword ?: return null
        if (kw.text != "obj") return null
        val num = numTok.int ?: return null
        val gen = genTok.int ?: return null
        val value = p.parseObject() ?: return null
        if (value is PdfParser.Keyword) {
            // `N G obj endobj` — 빈 객체. null 로 본다.
            return Indirect(num, gen, PdfNull, -1)
        }
        // 스트림인가?
        p.skipWhite()
        val save = c.pos
        val next = p.parseObject()
        if (value is PdfDict && next is PdfParser.Keyword && next.text == "stream") {
            // `stream` 뒤에는 CRLF 또는 LF 가 온다. CR 하나만 둔 파일도 있어 그것도 받는다.
            // **그 사이의 공백·탭을 건너뛴다**(`stream \r\n`). 명세 위반이지만 pdfium(`ToNextLine`)·
            // pdf.js·qpdf 가 다 받는다 — 건너뛰지 않으면 공백이 데이터의 첫 바이트가 되어
            // AES 의 IV 와 RC4 의 열쇠 흐름이 통째로 어긋난다.
            var d = c.pos
            while (peekAt(d) == 32 || peekAt(d) == 9) d++
            val b1 = peekAt(d)
            if (b1 == 13) {
                d++
                if (peekAt(d) == 10) d++
            } else if (b1 == 10) {
                d++
            }
            return Indirect(num, gen, value, d)
        }
        c.seek(save)
        return Indirect(num, gen, value, -1)
    }

    /**
     * xref 가 객체 머리와 맞는가 — **번호가 가장 작은 쓰는 항목 몇 개**를 읽어 본다.
     *
     * pdfium 은 첫 항목을 확인하고 어긋나면 다시 세운다. 우리가 그러지 않으면 '표가 1 번에서
     * 시작한다' 같은 흔한 도구 결함에서 모든 항목이 한 칸씩 밀려, `/Encrypt` 가 엉뚱한 객체로
     * 풀리고(암호를 묻지 않거나) 복호기가 객체를 전부 버린다. 셋이면
     * 밀림은 잡고, 수만 개를 다 읽는 값은 치르지 않는다.
     */
    internal fun headersMatch(): Boolean {
        val sample = entries.entries.asSequence()
            .filter { it.value is InFile }
            .sortedBy { it.key }
            .take(3)
            .toList()
        for ((num, e) in sample) {
            val obj = try {
                readAt((e as InFile).offset)
            } catch (x: PdfSyntaxException) {
                null
            } ?: return false
            if (obj.num != num) return false
        }
        return true
    }

    fun peekAt(pos: Long): Int {
        if (pos < 0 || pos >= src.size) return -1
        val b = ByteArray(1)
        return if (src.read(pos, b, 0, 1) == 1) b[0].toInt() and 0xFF else -1
    }

    fun readBytes(pos: Long, len: Int): ByteArray {
        val out = ByteArray(len)
        var done = 0
        while (done < len) {
            val n = src.read(pos + done, out, done, len - done)
            if (n <= 0) break
            done += n
        }
        return if (done == len) out else out.copyOf(done)
    }

    /**
     * 스트림 데이터의 길이. `/Length` 를 먼저 믿고, **그 자리에 `endstream` 이 없으면** 찾는다.
     *
     * `/Length` 가 틀린 파일이 흔하다 — 특히 간접 참조(`/Length 12 0 R`)를 쓰는 도구가
     * 나중에 값을 채우다 실수한다. 그 한 스트림 때문에 문서 전체를 못 여는 것보다 찾는 편이 낫다.
     */
    fun streamLength(obj: Indirect, resolve: (PdfObj?) -> PdfObj?): Long {
        val declared = (resolve(obj.dict?.get("Length")) as? PdfNum)?.long
        if (declared != null && declared >= 0 && obj.dataStart + declared <= src.size) {
            if (endstreamNear(obj.dataStart + declared)) return declared
        }
        return findEndstream(obj.dataStart)
    }

    /**
     * 스트림이 온전히 끝나는가 — 적힌 길이 자리에, 아니면 찾아서 `endstream` 이 있다. 찾을 때는 **이 객체 안에서만** 찾는다 — `endobj` 나
     * 다음 객체의 머리(`N G obj`)가 먼저 나오면 거짓이다(제 `endstream` 이 망가진 스트림이 뒤 스트림의 것을 빌려 통과하지 않게 — 독립 검토).
     * 원본 자리를 바꾸는 다시 쓰기(`PdfDecryptor` 의 엄격한 길)만 묻는다. 데이터 안에 우연히 그 글자가 있으면 멀쩡한 스트림도 거절한다 — 안전한 쪽이다.
     */
    fun streamIsWhole(obj: Indirect, resolve: (PdfObj?) -> PdfObj?): Boolean {
        val declared = (resolve(obj.dict?.get("Length")) as? PdfNum)?.long
        if (declared != null && declared >= 0 && obj.dataStart + declared <= src.size && endstreamNear(obj.dataStart + declared)) return true
        return endsBeforeNextObject(obj.dataStart)
    }

    /** [start] 뒤에서 `endstream`·`endobj`·객체 머리 가운데 처음 나오는 것이 `endstream` 인가. */
    private fun endsBeforeNextObject(start: Long): Boolean {
        val buf = ByteArray(64 * 1024)
        val keep = 48 // 경계에 걸친 표식을 놓치지 않을 만큼(번호 10자리 + 세대 5자리 + 공백)
        var pos = start
        var carry = 0
        while (pos < src.size) {
            val n = src.read(pos, buf, carry, buf.size - carry)
            if (n <= 0) break
            val total = carry + n
            STREAM_BOUNDARY.find(String(buf, 0, total, Charsets.ISO_8859_1))?.let { return it.value == "endstream" }
            val k = minOf(keep, total)
            System.arraycopy(buf, total - k, buf, 0, k)
            pos += n
            carry = k
        }
        return false
    }

    /** 이 자리(공백 몇 개 뒤)에 `endstream` 이 있는가. */
    private fun endstreamNear(at: Long): Boolean {
        val probe = readBytes(at, 32)
        var i = 0
        while (i < probe.size && PdfChars.isWhite(probe[i].toInt() and 0xFF)) i++
        return String(probe, i, probe.size - i, Charsets.ISO_8859_1).startsWith("endstream")
    }

    /** `endstream` 을 찾아 그 앞의 줄 끝을 뗀 길이. 못 찾으면 파일 끝까지. */
    private fun findEndstream(start: Long): Long = findEndstreamOrNull(start) ?: (src.size - start)

    /** `endstream` 을 찾아 그 앞의 줄 끝을 뗀 길이. 못 찾으면 null. */
    private fun findEndstreamOrNull(start: Long): Long? {
        val needle = "endstream".toByteArray(Charsets.ISO_8859_1)
        val buf = ByteArray(64 * 1024)
        var pos = start
        var carry = 0
        while (pos < src.size) {
            val n = src.read(pos, buf, carry, buf.size - carry)
            if (n <= 0) break
            val total = carry + n
            val idx = indexOf(buf, total, needle)
            if (idx >= 0) {
                var end = pos - carry + idx
                // 앞의 줄 끝은 데이터가 아니다(명세 7.3.8.1).
                if (end - 1 >= start && peekAt(end - 1) == 10) end--
                if (end - 1 >= start && peekAt(end - 1) == 13) end--
                return end - start
            }
            // 경계에 걸친 바늘을 놓치지 않으려고 꼬리를 남긴다.
            val keep = minOf(needle.size - 1, total)
            System.arraycopy(buf, total - keep, buf, 0, keep)
            pos += n
            carry = keep
        }
        return null
    }

    private fun indexOf(buf: ByteArray, len: Int, needle: ByteArray): Int {
        outer@ for (i in 0..len - needle.size) {
            for (j in needle.indices) if (buf[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    companion object {

        /** xref 구역 수 상한. 증분 저장을 수천 번 한 파일은 없다. */
        const val MAX_SECTIONS = 1024

        /** 스트림 데이터 뒤에서 찾는 경계 — 제 끝(`endstream`), 객체의 끝(`endobj`), 다음 객체의 머리(`N G obj`). */
        private val STREAM_BOUNDARY = Regex("""endstream|endobj|(?<![0-9])[0-9]{1,10}[ \t\r\n\u000C\u0000]+[0-9]{1,5}[ \t\r\n\u000C\u0000]+obj(?![A-Za-z0-9])""")

        /** 객체 번호 상한(명세의 구현 한계, 부록 C). */
        const val MAX_OBJECTS = 8_388_607

        /** 표(`xref`) 항목 하나의 길이 — 명세 7.5.4 가 정확히 20 바이트로 정한다. */
        const val TABLE_ENTRY_BYTES = 20

        /**
         * xref 스트림 항목 하나에 셈하는 파일 바이트. 말뭉치 PDF 25건에서 가장 빽빽한 것이 항목 하나에 109 바이트였다(xref
         * 스트림, 2026-12 — 적힌 항목 수 / 파일 크기). 객체 스트림에 몰린 작은 사전(양식의 칸 등)이 압축되면 그보다 훨씬
         * 빽빽할 수 있어 넉넉히 잡았다 — 근거는 재 본 값이지 명세가 아니다.
         */
        const val STREAM_ENTRY_BYTES = 8

        /** 고전 표에서 읽을 수 있는 항목 수(모든 표 구역의 합) — [TABLE_ENTRY_BYTES] 와 [MAX_OBJECTS]. */
        internal fun tableCap(fileSize: Long): Long = minOf(maxOf(fileSize, 0L) / TABLE_ENTRY_BYTES, MAX_OBJECTS.toLong() + 1)

        /** 번호표가 가질 수 있는 **서로 다른 번호**의 수(xref 스트림이 더할 때) — [STREAM_ENTRY_BYTES] 와 [MAX_OBJECTS]. */
        internal fun streamCap(fileSize: Long): Long = minOf(maxOf(fileSize, 0L) / STREAM_ENTRY_BYTES, MAX_OBJECTS.toLong() + 1)

        /** xref 스트림에서 읽는 레코드의 총수(모든 스트림, 같은 번호를 다시 적은 것까지) — 일의 양. 파일 바이트 하나에 하나. */
        internal fun streamWorkCap(fileSize: Long): Long = maxOf(fileSize, 0L)

        /**
         * xref 로 읽는 번호표가 가질 수 있는 항목 수. 객체 번호 상한([MAX_OBJECTS])만으로는 메모리를 막지 못한다 — xref
         * 스트림의 `/W` 가 `[1 0 0]` 이면 항목 하나가 풀린 바이트 하나이고 그 바이트들은 거의 다 같아 몇 KB 로 압축된다.
         * `/Index` 가 800만 개를 적으면 `HashMap` 항목이 800만 개(수백 MB)다. 그래서 둘로 나눠 센다.
         *
         * - **고전 표** — 레코드가 파일 안의 바이트 그 자체다. 표 구역들의 길이 합은 파일 크기를 넘지 못하므로 명세대로 쓴
         *   파일은 [tableCap] 을 넘을 수 없다. 넘는 것은 레코드를 20 바이트보다 짧게 쓴 파일이다.
         * - **xref 스트림** — 한 스트림의 레코드 수는 **풀린 길이 / 레코드 폭**(`/W` 의 합)을 넘지 못한다(그 너머는 읽지
         *   않는다 — 정확한 상한). 폭의 합이 0 이면 레코드가 바이트를 차지하지 않아 상한이 없으므로 그 스트림은 깨진 것으로
         *   친다. 풀린 길이는 압축으로 얼마든 늘어나므로 파일 전체를 한 번 더 묶는다 — 메모리를 정하는 **서로 다른 번호의 수**
         *   (`entries.size`)는 [streamCap] 으로, 같은 번호를 다시 적은 것까지 센 **레코드 총수**(일의 양)는 [streamWorkCap] 으로.
         *   둘을 가르는 까닭 — 고칠 때마다 표 전체(`/Index [0 Size]`)를 다시 적는 도구가 있다. 압축된 레코드는 1~3 바이트라
         *   레코드 총수를 [streamCap] 에 견주면 그런 파일이 몇 번의 고침 만에 다시 세우기로 갔다(다시 세우기의 한계가 아래다).
         *
         * 넘으면 [PdfSyntaxException] 으로 **다시 세우기**에 넘긴다(거절이 아니다). 그러니 상한에 닿은 정상 파일이 잃는 것은
         * 다시 세우기의 한계다 — 다시 세우기는 `N G obj` 를 실제로 찾은 것만 적으므로 **객체 스트림 안의 객체를 표에 갖지
         * 못하고**(글 꺼내기는 객체 스트림을 훑어 나중에 찾고, 복호기는 쓰면서 알아 간다), 제자리 다시 쓰기(PDF 잠그기·풀기)는
         * 다시 세운 파일을 '상했다' 로 거절한다. 렌더(pdfium)는 이 표를 쓰지 않는다.
         */
        internal class XrefBudget(fileSize: Long) {
            private val tableMax = tableCap(fileSize)
            private val streamMax = streamCap(fileSize)
            private val streamWorkMax = streamWorkCap(fileSize)
            private var table = 0L
            private var streamRecords = 0L

            fun tableRecord() {
                if (++table > tableMax) throw PdfSyntaxException("xref 표 항목이 파일 크기에 비해 많다")
            }

            /** xref 스트림의 레코드 하나를 읽기 전에. */
            fun streamRecord() {
                if (++streamRecords > streamWorkMax) throw PdfSyntaxException("xref 스트림 레코드가 파일 크기에 비해 많다")
            }

            /** xref 스트림의 레코드를 번호표에 넣은 뒤에 — [distinct] 는 번호표의 크기. */
            fun streamNumbers(distinct: Int) {
                if (distinct > streamMax) throw PdfSyntaxException("xref 스트림의 번호가 파일 크기에 비해 많다")
            }
        }

        /**
         * @param checkCancelled xref 구역마다, 다시 세울 때는 1 MiB 마다 부른다. 취소면 여기서 던져라.
         *   다시 세우기는 파일 전체를 훑으므로(수백 MB 일 수 있다) 이것이 없으면 여는 시간 상한도
         *   뒤로 가기도 닿지 않는다.
         */
        fun open(src: PdfSource, checkCancelled: () -> Unit = {}): PdfFile {
            // **다시 세우기는 한 번만 한다.** `readXref ?: rebuild` 가 던진 catch 에서 또 `rebuild` 를
            // 부르면 뿌리 없는 큰 파일을 두 번 통째로 훑는다.
            val viaXref = try {
                readXref(src, checkCancelled)?.takeIf { it.headersMatch() }
            } catch (e: PdfSyntaxException) {
                null
            }
            return viaXref ?: rebuild(src, checkCancelled)
        }

        // ---- 정상 경로: startxref 부터 ----------------------------------------------

        private fun readXref(src: PdfSource, checkCancelled: () -> Unit): PdfFile? {
            val start = findStartXref(src) ?: return null
            val entries = HashMap<Int, Entry>()
            val budget = XrefBudget(src.size)
            val trailer = LinkedHashMap<String, PdfObj>()
            val visited = HashSet<Long>()
            var offset: Long? = start
            var sections = 0
            val probe = PdfFile(src, entries, PdfDict(trailer), false)
            while (offset != null) {
                checkCancelled()
                if (!visited.add(offset)) break // /Prev 가 되돌아왔다
                if (++sections > MAX_SECTIONS) throw PdfSyntaxException("xref 구역이 너무 많다")
                val section = readSection(src, probe, offset, entries, budget) ?: return null
                for ((k, v) in section.map) {
                    if (k !in XREF_ONLY_KEYS) trailer.putIfAbsent(k, v)
                }
                // 혼합형(hybrid) 파일: 표 구역의 트레일러가 xref 스트림을 따로 가리킨다.
                val xrefStm = (section["XRefStm"] as? PdfNum)?.long
                if (xrefStm != null && visited.add(xrefStm)) {
                    readSection(src, probe, xrefStm, entries, budget)
                }
                offset = (section["Prev"] as? PdfNum)?.long
            }
            if (trailer["Root"] == null) return null
            return PdfFile(src, entries, PdfDict(trailer), false)
        }

        /** 파일 끝 몇 KB 에서 `startxref` 를 찾는다. 끝에 쓰레기가 붙은 파일이 있어 넉넉히 본다. */
        private fun findStartXref(src: PdfSource): Long? {
            val tail = minOf(src.size, 8192L).toInt()
            val buf = ByteArray(tail)
            var done = 0
            while (done < tail) {
                val n = src.read(src.size - tail + done, buf, done, tail - done)
                if (n <= 0) break
                done += n
            }
            val text = String(buf, 0, done, Charsets.ISO_8859_1)
            val at = text.lastIndexOf("startxref")
            if (at < 0) return null
            val m = Regex("""startxref\s+(\d+)""").find(text, at) ?: return null
            return m.groupValues[1].toLongOrNull()?.takeIf { it in 0 until src.size }
        }

        /**
         * xref 구역 하나 — 표든 스트림이든. 들어 있던 항목을 [entries] 에 **없을 때만** 넣는다
         * (새 판부터 읽으므로 먼저 넣은 것이 이긴다).
         *
         * @return 그 구역의 트레일러(표) 또는 스트림 사전. 구역이 아니면 null.
         */
        private fun readSection(
            src: PdfSource,
            file: PdfFile,
            offset: Long,
            entries: MutableMap<Int, Entry>,
            budget: XrefBudget,
        ): PdfDict? {
            val c = PdfCursor(src, offset)
            val p = PdfParser(c)
            p.skipWhite()
            val save = c.pos
            val first = p.parseObject()
            if (first is PdfParser.Keyword && first.text == "xref") {
                return readTable(p, entries, budget)
            }
            c.seek(save)
            val obj = file.readAt(offset) ?: return null
            val dict = obj.dict ?: return null
            if (dict.name("Type") != "XRef" || !obj.isStream) return null
            readXrefStream(file, obj, entries, budget)
            return dict
        }

        private fun readTable(p: PdfParser, entries: MutableMap<Int, Entry>, budget: XrefBudget): PdfDict? {
            while (true) {
                val a = p.parseObject() ?: return null
                if (a is PdfParser.Keyword) {
                    if (a.text != "trailer") return null
                    return p.parseObject() as? PdfDict
                }
                val startNum = (a as? PdfNum)?.int ?: return null
                val count = (p.parseObject() as? PdfNum)?.int ?: return null
                if (startNum < 0 || count < 0 || startNum.toLong() + count > MAX_OBJECTS) {
                    throw PdfSyntaxException("xref 소구역이 범위를 넘는다")
                }
                for (i in 0 until count) {
                    budget.tableRecord()
                    val off = (p.parseObject() as? PdfNum)?.long ?: return null
                    val gen = (p.parseObject() as? PdfNum)?.int ?: return null
                    val kind = (p.parseObject() as? PdfParser.Keyword)?.text ?: return null
                    val num = startNum + i
                    if (kind == "n") {
                        if (off > 0) entries.putIfAbsent(num, InFile(off, gen))
                    } else {
                        // 해제된 객체도 자리는 차지한다 — 이전 판의 같은 번호를 되살리면 안 된다.
                        entries.putIfAbsent(num, Free)
                    }
                }
            }
        }

        private fun readXrefStream(file: PdfFile, obj: Indirect, entries: MutableMap<Int, Entry>, budget: XrefBudget) {
            val dict = obj.dict ?: return
            val w = (dict["W"] as? PdfArray)?.items?.map { (it as? PdfNum)?.int ?: 0 }
                ?: throw PdfSyntaxException("xref 스트림에 W 가 없다")
            if (w.size < 3 || w.any { it < 0 || it > 8 }) throw PdfSyntaxException("W 가 이상하다")
            val size = dict.int("Size") ?: 0
            val index = (dict["Index"] as? PdfArray)?.items?.map { (it as? PdfNum)?.int ?: 0 }
                ?: listOf(0, size)
            // xref 스트림은 암호화되지 않는다(명세 7.6.1) — 그대로 푼다.
            val len = file.streamLength(obj) { it }
            if (len > PdfFilters.MAX_DECODED) throw PdfSyntaxException("xref 스트림이 너무 크다")
            val rec = w[0] + w[1] + w[2]
            // 폭이 0 이면 레코드가 바이트를 차지하지 않는다 — '풀린 길이 / 폭' 이라는 상한이 없다([XrefBudget]).
            if (rec == 0) throw PdfSyntaxException("xref 스트림의 W 가 모두 0 이다")
            val data = PdfFilters.decode(dict, file.readBytes(obj.dataStart, len.toInt()))
            var p = 0
            var i = 0
            while (i + 1 < index.size) {
                val start = index[i]
                val count = index[i + 1]
                if (start < 0 || count < 0 || start.toLong() + count > MAX_OBJECTS) {
                    throw PdfSyntaxException("xref 스트림 색인이 범위를 넘는다")
                }
                for (k in 0 until count) {
                    if (p + rec > data.size) return // 풀린 길이 / 폭 — 그 너머의 레코드는 없다
                    budget.streamRecord()
                    val type = if (w[0] == 0) 1L else field(data, p, w[0])
                    val f2 = field(data, p + w[0], w[1])
                    val f3 = field(data, p + w[0] + w[1], w[2])
                    p += rec
                    val num = start + k
                    when (type) {
                        0L -> entries.putIfAbsent(num, Free)
                        1L -> if (f2 > 0) entries.putIfAbsent(num, InFile(f2, f3.toInt()))
                        2L -> entries.putIfAbsent(num, InStream(f2.toInt(), f3.toInt()))
                        else -> Unit // 모르는 종류는 명세가 '무시하라' 고 한다
                    }
                    budget.streamNumbers(entries.size)
                }
                i += 2
            }
        }

        private fun field(data: ByteArray, at: Int, width: Int): Long {
            var v = 0L
            for (i in 0 until width) v = (v shl 8) or (data[at + i].toLong() and 0xFF)
            return v
        }

        // ---- 무너졌을 때: 처음부터 훑어 다시 세운다 ----------------------------------

        /**
         * `N G obj` 를 전부 찾아 **나중에 나온 것이 이기게** 표를 만들고, 마지막 트레일러를 쓴다.
         *
         * 객체 스트림 안의 객체는 여기서 알 수 없다(그 스트림이 암호화되어 있다). 복호기가
         * 객체 스트림을 풀면서 그 안의 번호를 나중에 채운다([PdfDecryptor]).
         */
        private fun rebuild(src: PdfSource, checkCancelled: () -> Unit): PdfFile {
            val entries = HashMap<Int, Entry>()
            val trailer = LinkedHashMap<String, PdfObj>()
            val file = PdfFile(src, entries, PdfDict(trailer), true)
            val objRe = Regex("""(\d{1,10})\s+(\d{1,5})\s+obj\b""")
            val chunk = 1 shl 20
            var pos = 0L
            val buf = ByteArray(chunk + 64)
            while (pos < src.size) {
                checkCancelled()
                val n = src.read(pos, buf, 0, buf.size)
                if (n <= 0) break
                val text = String(buf, 0, n, Charsets.ISO_8859_1)
                for (m in objRe.findAll(text)) {
                    // 겹쳐 읽은 꼬리에서 이미 본 것은 건너뛴다.
                    if (m.range.first >= chunk) continue
                    val at = pos + m.range.first
                    // 앞이 줄 끝·공백·파일 처음이어야 한다 — `123 0 obj` 가 문자열 속에 든 경우를 줄인다.
                    val before = if (at == 0L) 10 else file.peekAt(at - 1)
                    if (!PdfChars.isWhite(before) && before != '>'.code && before != ']'.code) continue
                    val num = m.groupValues[1].toLongOrNull() ?: continue
                    val gen = m.groupValues[2].toIntOrNull() ?: continue
                    if (num <= 0 || num > MAX_OBJECTS) continue
                    entries[num.toInt()] = InFile(at, gen)
                }
                val t = text.lastIndexOf("trailer")
                if (t in 0 until chunk) {
                    val c = PdfCursor(src, pos + t + "trailer".length)
                    val d = runCatching { PdfParser(c).parseObject() as? PdfDict }.getOrNull()
                    if (d != null) for ((k, v) in d.map) trailer[k] = v
                }
                pos += chunk
            }
            // xref 스트림의 사전도 트레일러 노릇을 한다(/Root·/Encrypt·/ID 가 거기 있다).
            if (trailer["Root"] == null || trailer["Encrypt"] == null) {
                for ((_, e) in entries.toList().sortedBy { (it.second as InFile).offset }) {
                    checkCancelled()
                    val obj = runCatching { file.readAt((e as InFile).offset) }.getOrNull() ?: continue
                    val d = obj.dict ?: continue
                    if (d.name("Type") == "XRef") {
                        for ((k, v) in d.map) if (k !in XREF_ONLY_KEYS) trailer[k] = v
                    }
                }
            }
            if (trailer["Root"] == null) throw PdfSyntaxException("문서 뿌리(/Root)를 찾지 못했다")
            return PdfFile(src, entries, PdfDict(trailer), true)
        }

        /** xref 스트림 사전에만 있고 트레일러로 옮기면 안 되는 키. */
        private val XREF_ONLY_KEYS = setOf(
            "Type", "W", "Index", "Length", "Filter", "DecodeParms", "Prev", "XRefStm", "Size",
        )

    }
}
