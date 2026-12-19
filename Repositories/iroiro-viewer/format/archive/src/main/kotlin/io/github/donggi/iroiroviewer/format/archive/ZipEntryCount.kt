package io.github.donggi.iroiroviewer.format.archive

import io.github.donggi.iroiroviewer.format.DocumentSource
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SeekableByteChannel

/**
 * ZIP 의 엔트리 개수를 목록을 만들기 전에 안다 — **스스로 적어 둔 수**와, 중앙 목록에서 **실제로 센 레코드 수**(아래).
 *
 * ## 왜 필요한가
 *
 * commons-compress 의 `ZipFile` 은 생성자에서 중앙 디렉터리를 전부 읽어 객체로 만든다.
 * 엔트리 백만 개짜리 작은 파일 하나로 힙이 넘어갈 수 있으므로 **열기 전에** 개수를 알아야 한다.
 *
 * ## 상계를 쓰지 않는다
 *
 * `파일크기 / 46`(중앙 디렉터리 레코드의 최소 길이) 같은 **상계**는 "이만큼까지 있을 수 있다" 는
 * 뜻이라 개수 상한과 견주면, 460,000바이트만 넘어도 **엔트리가 3개인 zip 을 '10,000개를 넘는다'** 며
 * 거절한다. 상계로는 '너무 많다' 를 판정할 수 없다. 그래서 추측하지 않고 **적힌 수를 읽고, 실제 레코드를 센다.**
 *
 * ## 읽는 법
 *
 * 끝에서부터 EOCD(`50 4B 05 06`)를 찾는다. 주석이 최대 65,535바이트라 뒤 64 KiB +
 * 22바이트만 보면 된다. 개수 칸이 `0xFFFF` 면 ZIP64 이므로 바로 앞의 로케이터
 * (`50 4B 06 07`)를 따라 ZIP64 EOCD(`50 4B 06 06`)에서 8바이트 값을 읽는다.
 *
 * ## 적힌 수만 믿지 않는다 — 실제 레코드를 센다
 *
 * commons-compress 의 `populateFromCentralDirectory` 는 적힌 개수를 보지 않는다 — 중앙 목록의 처음부터 **`CFH` 서명
 * (`50 4B 01 02`)이 이어지는 동안** 읽는다(1.28.0 바이트코드). 그래서 EOCD 에 3 을 적고 레코드를 수십만 개 둔 파일은 적힌 수
 * 검사를 지나 라이브러리가 그것을 전부 객체로 만든다(수십 MB 파일로 힙이 넘어간다 — `.cbz` 면 폴더를 열 때 표지 만들기가
 * 그 길을 탄다). 그래서 **라이브러리가 읽기 시작하는 바로 그 자리부터** 레코드를 세어, 적힌 수와 센 수 가운데 큰 것을
 * 답한다. 세기는 [cap] + 1 에서 멈춘다 — 상한을 넘었다는 것만 알면 된다. 셈은 상계가 아니다: 서명이 실제로 이어진 레코드다.
 *
 * 라이브러리가 고르는 자리는 셋으로 정해진다(1.28.0 `positionAtCentralDirectory32`·`64`) — EOCD 는 **끝에서 가장 가까운
 * 서명**(주석 길이를 보지 않는다), 그 앞 20바이트에 로케이터 서명이 있으면 ZIP64 EOCD 의 중앙 목록 위치(오프셋 48)를 그대로,
 * 아니면 EOCD 의 위치(오프셋 16) + 앞에 붙은 것의 길이(`max(EOCD 자리 − 목록 크기 − 목록 위치, 0)` — 자기 풀림 실행 파일).
 * 우리가 주석 길이로 고른 EOCD 와 라이브러리의 것이 다를 수 있으므로(주석 속 가짜 서명) **둘 다** 센다.
 */
internal object ZipEntryCount {

    /**
     * 엔트리 수 — 적힌 수와, 중앙 목록에서 실제로 센 레코드 수([cap] + 1 에서 멈춘다) 가운데 큰 것. 주석 길이가 맞는 EOCD 가
     * 없으면 적힌 수는 0 으로 치고 라이브러리의 EOCD 로 센다. EOCD 서명이 아예 없으면 null — **그때는 추측하지 않는다**(라이브러리도
     * 열지 않는다).
     */
    fun read(source: DocumentSource, cap: Int = Int.MAX_VALUE - 1): Long? {
        val channel = source.openChannel() ?: return null
        return channel.use { read(it, cap) }
    }

    private fun read(channel: SeekableByteChannel, cap: Int): Long? {
        val size = channel.size()
        if (size < EOCD_MIN) return null

        val tailLen = minOf(size, (MAX_COMMENT + EOCD_MIN).toLong()).toInt()
        val tailStart = size - tailLen
        val tail = readAt(channel, tailStart, tailLen) ?: return null

        // 끝에서부터 찾는다. 주석 안에 EOCD 서명과 같은 바이트가 들어 있을 수 있어서,
        // **주석 길이 칸이 남은 바이트와 맞는 자리**만 진짜로 본다.
        var declared: Long? = null
        var ours = -1
        var at = tail.size - EOCD_MIN
        while (at >= 0) {
            if (matches(tail, at, EOCD_SIG)) {
                val commentLen = u16(tail, at + 20)
                if (at + EOCD_MIN + commentLen == tail.size) {
                    val total = u16(tail, at + 10).toLong()
                    declared = if (total != 0xFFFFL) total else readZip64(channel, tail, at, tailStart)
                    ours = at
                    break
                }
            }
            at--
        }
        // 라이브러리의 EOCD — 끝에서 가장 가까운 서명(같은 창 — 끝에서 22 바이트부터 65,557 바이트까지).
        var library = tail.size - EOCD_MIN
        while (library >= 0 && !matches(tail, library, EOCD_SIG)) library--
        // **우리 것이 없어도 라이브러리의 것이 있으면 센다.** 주석 길이가 맞지 않는 EOCD(정상 ZIP 끝에 바이트 하나를 붙인 것)도
        // 라이브러리는 그대로 쓰고 레코드를 전부 만든다. 적힌 수는 믿을 EOCD 가 없으므로 0 으로 친다. 서명이 아예 없을
        // 때만 null — 그 파일은 라이브러리도 'Archive is not a ZIP archive' 로 열지 않는다.
        if (ours < 0 && library < 0) return null

        var counted = 0L
        for (eocd in setOf(ours, library)) {
            if (eocd < 0) continue
            val start = centralDirectoryStart(channel, tail, eocd, tailStart) ?: continue
            counted = maxOf(counted, countRecords(channel, start, cap))
        }
        return maxOf(declared ?: 0L, counted)
    }

    /** 라이브러리가 중앙 목록을 읽기 시작하는 자리(머리말의 셋째 문단). 모르면 null. */
    private fun centralDirectoryStart(channel: SeekableByteChannel, tail: ByteArray, eocdAt: Int, tailStart: Long): Long? {
        val locatorAt = eocdAt - ZIP64_LOCATOR_LEN
        val eocdOffset = tailStart + eocdAt
        if (eocdOffset > ZIP64_LOCATOR_LEN) {
            val locator = if (locatorAt >= 0) tail.copyOfRange(locatorAt, locatorAt + ZIP64_LOCATOR_LEN)
            else readAt(channel, eocdOffset - ZIP64_LOCATOR_LEN, ZIP64_LOCATOR_LEN)
            if (locator != null && matches(locator, 0, ZIP64_LOCATOR_SIG)) {
                val z64 = u64(locator, 8)
                if (z64 < 0 || z64 >= channel.size()) return null
                val head = readAt(channel, z64, ZIP64_EOCD_MIN) ?: return null
                if (!matches(head, 0, ZIP64_EOCD_SIG)) return null
                return u64(head, 48)
            }
        }
        val cdSize = u32(tail, eocdAt + 12)
        val cdOffset = u32(tail, eocdAt + 16)
        val prefix = maxOf(eocdOffset - cdSize - cdOffset, 0L)
        return cdOffset + prefix
    }

    /**
     * [start] 부터 `CFH` 서명이 이어지는 레코드를 센다. [cap] + 1 에 닿거나 서명이 끊기거나 파일이 끝나면 멈춘다. 레코드 하나는
     * 46바이트 머리 + 이름 + 추가 필드 + 주석이다(길이는 머리의 28·30·32 자리).
     */
    private fun countRecords(channel: SeekableByteChannel, start: Long, cap: Int): Long {
        val size = channel.size()
        if (start < 0 || start >= size) return 0
        val limit = cap.toLong() + 1
        val window = ByteBuffer.allocate(WINDOW).order(ByteOrder.LITTLE_ENDIAN)
        var windowStart = 0L
        var windowLen = 0
        var pos = start
        var count = 0L
        val head = ByteArray(CFH_MIN)
        while (count < limit && pos + CFH_MIN <= size) {
            if (pos < windowStart || pos + CFH_MIN > windowStart + windowLen) {
                window.clear()
                channel.position(pos)
                while (window.hasRemaining()) {
                    if (channel.read(window) <= 0) break
                }
                windowStart = pos
                windowLen = window.position()
                if (windowLen < CFH_MIN) break
            }
            System.arraycopy(window.array(), (pos - windowStart).toInt(), head, 0, CFH_MIN)
            if (!matches(head, 0, CFH_SIG)) break
            count++
            pos += CFH_MIN.toLong() + u16(head, 28) + u16(head, 30) + u16(head, 32)
        }
        return count
    }

    /**
     * ZIP64 의 진짜 개수.
     *
     * 로케이터는 EOCD **바로 앞** 20바이트에 있다. 그것이 가리키는 자리에서 ZIP64 EOCD 를
     * 읽어 오프셋 32의 8바이트를 취한다. 하나라도 어긋나면 null 을 돌려주고 추측하지 않는다.
     */
    private fun readZip64(
        channel: SeekableByteChannel,
        tail: ByteArray,
        eocdAt: Int,
        tailStart: Long,
    ): Long? {
        val locatorAt = eocdAt - ZIP64_LOCATOR_LEN
        if (locatorAt < 0 || !matches(tail, locatorAt, ZIP64_LOCATOR_SIG)) return null
        val z64Offset = u64(tail, locatorAt + 8)
        if (z64Offset < 0 || z64Offset >= tailStart + tail.size) return null

        val head = readAt(channel, z64Offset, ZIP64_EOCD_MIN) ?: return null
        if (!matches(head, 0, ZIP64_EOCD_SIG)) return null
        val total = u64(head, 32)
        return if (total < 0) null else total
    }

    private fun readAt(channel: SeekableByteChannel, position: Long, length: Int): ByteArray? {
        if (position < 0 || length <= 0) return null
        val buf = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN)
        channel.position(position)
        var read = 0
        while (read < length) {
            val n = channel.read(buf)
            if (n <= 0) break
            read += n
        }
        return if (read == length) buf.array() else null
    }

    private fun matches(bytes: ByteArray, at: Int, sig: ByteArray): Boolean {
        if (at < 0 || at + sig.size > bytes.size) return false
        return sig.indices.all { bytes[at + it] == sig[it] }
    }

    private fun u16(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun u32(b: ByteArray, at: Int): Long = u16(b, at).toLong() or (u16(b, at + 2).toLong() shl 16)

    private fun u64(b: ByteArray, at: Int): Long {
        if (at + 8 > b.size) return -1
        var v = 0L
        for (i in 7 downTo 0) v = (v shl 8) or (b[at + i].toLong() and 0xFF)
        // 부호 있는 Long 을 넘는 값은 다룰 수 없다. 그런 아카이브는 어차피 상한에 걸린다.
        return if (v < 0) Long.MAX_VALUE else v
    }

    private val EOCD_SIG = byteArrayOf(0x50, 0x4B, 0x05, 0x06)
    private val ZIP64_LOCATOR_SIG = byteArrayOf(0x50, 0x4B, 0x06, 0x07)
    private val ZIP64_EOCD_SIG = byteArrayOf(0x50, 0x4B, 0x06, 0x06)
    private val CFH_SIG = byteArrayOf(0x50, 0x4B, 0x01, 0x02)

    /** 중앙 목록 레코드 머리의 길이(이름·추가 필드·주석 앞까지). */
    private const val CFH_MIN = 46

    /** 레코드를 셀 때 한 번에 읽는 양. */
    private const val WINDOW = 64 * 1024

    /** 주석이 없는 EOCD 의 길이. */
    private const val EOCD_MIN = 22

    /** ZIP 주석의 최대 길이. 개수 칸이 `u16` 이라 그 이상은 불가능하다. */
    private const val MAX_COMMENT = 0xFFFF

    private const val ZIP64_LOCATOR_LEN = 20

    /** ZIP64 EOCD 에서 우리가 보는 자리까지의 최소 길이 — 개수(오프셋 32)와 중앙 목록 위치(오프셋 48 + 8). */
    private const val ZIP64_EOCD_MIN = 56
}
