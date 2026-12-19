package io.github.donggi.iroirobrowser.browser

import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import io.github.donggi.iroirobrowser.core.media.MseSegments
import io.github.donggi.iroirobrowser.download.DownloadCenter
import io.github.donggi.iroirobrowser.download.Remux
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * **가로채기**(MSE) — 쪽의 재생기가 `SourceBuffer` 에 넣는 바이트를 버퍼마다 파일에 잇는다. 쓰기는 일꾼 하나가 차례로 한다(받는 것은 메인 스레드).
 *
 * 버퍼 하나는 여러 **덩이**(run)로 나뉜다 — 초기 조각(`ftyp`/`moov`·EBML 머리)이 올 때와 `timestampOffset` 이 바뀔 때 새 덩이를 연다. 초기 조각
 * 없이 `timestampOffset` 만 바뀌면 마지막 초기 조각을 앞에 다시 적어 덩이마다 홀로 읽히게 한다.
 *
 * **쓰기가 밀리면 버린다**(받은 만큼만): 아직 쓰지 못한 바이트가 [MAX_PENDING] 을 넘으면 초기 조각이 아닌 덩이는 버리고 [dropped] 에 센다 — 대기열에
 * 끝이 없으면 쪽이 디스크보다 빨리 넣을 때 메모리가 바닥난다. 초기 조각은 버리지 않는다(버리면 뒤 조각들이 앞
 * 화질의 초기 조각으로 읽혀 깨진다) — 다만 그것도 [MAX_PENDING_INIT] 까지만이다(초기 조각 꼴은 쪽이 지을 수 있다). 대기는 바이트에 덩이마다
 * [CHUNK_OVERHEAD] 를 더해 센다 — 1 바이트 덩이 수십만 개는 바이트로는 작아도 줄 선 일감만으로 메모리를 쓴다.
 *
 * **바이트도 덩이도 쪽이 정한다** — 그래서 상한으로 묶는다([writable]): 버퍼마다 덩이 [MAX_RUNS_PER_BUFFER] 개·가로채기 전체 [MAX_RUNS] 개, 디스크에
 * 쓴 것 [MAX_SESSION_BYTES](덩이마다 앞에 다시 적은 초기 조각 포함 — `timestampOffset` 만 바꿔 1 바이트씩 넣으면 덩이마다 초기 조각 전체를 다시
 * 쓴다), 그리고 저장소에 빈 자리를 남긴다([reserveFor] — 시작할 때 빈 자리의 절반, 200 MB..1 GB). 닿으면 더 받지 않고 한 번 알린다(쓰기
 * 실패와 같은 꼴 — 막대의 '버림'). 통로를 같은 사이트의 틀로 좁히지 않는다 — 다른 사이트에 퍼간 재생기도 받아야 한다.
 *
 * **영상마다**(MediaSource — 같은 사이트 안에서 다음 영상으로 가면 새 것이다) 처음 잡힌 때와 그때의 페이지 제목을 적는다([Clip]). 저장할 때
 * 고르고 그 제목이 이름이 된다. 막대에는 저장하면 담길 크기를
 * 보인다([savables]).
 *
 * **되살리기**: 무엇을 어디에 썼는지(버퍼·덩이·영상의 제목)를 폴더의 `meta.json` 에 적어 둔다(바뀌면 많아야 [META_MS] 에 한 번 — 덩이를 열 때도
 * 묶는다, 열 때마다 적으면 덩이 수의 제곱이다. 마지막 바뀜도 [META_MS] 뒤에 적힌다). 시스템이
 * 앱을 정리해도 다음에 뜰 때 그것으로 저장한다([restore]).
 *
 * 저장([job])은 일꾼에서: 고른 영상(없으면 담길 것이 가장 많은 것)의 버퍼마다 **같은 초기 조각의 덩이들**(같은 화질 — 바이트가 가장 많은 무리)만
 * 첫 시각 차례로 담으며, 같은 시각의 표본은 한 번만 담는다(되감아 다시 받은 조각). 화질이 바뀐 구간은 빠진다.
 */
@OptIn(UnstableApi::class)
class CaptureSession(
    val dir: File,
    /** 가로채기를 건 사이트(등록 도메인 어림) — 그 사이트를 떠나면 가로채기가 끝난다([PageBridge]). */
    val site: String,
    private val trace: (String) -> Unit = {},
) {

    class Buffer(val sb: Int, val ms: String, mime: String, val file: File) {
        class Run(val start: Long, var length: Long, val tsoUs: Long, val initKey: Int)

        /** 일꾼만 만진다(저장은 일꾼이 남은 쓰기를 다 한 뒤에 읽는다). */
        val runs = ArrayList<Run>()

        @Volatile var mime: String = mime
        @Volatile var bytes = 0L

        /** 저장하면 담길 바이트 — 같은 초기 조각 무리 가운데 가장 큰 것. 일꾼이 고치고 막대가 읽는다. */
        @Volatile var savable = 0L

        internal var out: FileOutputStream? = null
        internal var lastInit: ByteArray? = null
        internal var lastTsoUs = Long.MIN_VALUE
        private val groups = HashMap<Int, Long>()

        val isVideo: Boolean get() = mime.startsWith("video/")
        val needsInit: Boolean get() = !(mime.startsWith("audio/mpeg") || mime.startsWith("audio/aac"))

        /** 영상 버퍼의 MIME 에 소리 코덱도 있는가(한 버퍼에 섞인 것). */
        val hasAudioCodec: Boolean
            get() = Regex("""\b(mp4a|opus|vorbis|ac-3|ec-3|flac)""").containsMatchIn(mime)

        internal fun grow(run: Run, n: Long) {
            run.length += n
            val total = (groups[run.initKey] ?: 0L) + n
            groups[run.initKey] = total
            if (total > savable) savable = total
        }
    }

    /** 영상 하나(MediaSource) — 처음 잡힌 때(벽시계)와 그때의 페이지 제목. */
    class Clip(val ms: String, val title: String, val firstAt: Long)

    /** 저장하면 담길 것 — 영상 하나의 영상·소리 바이트. */
    class Savable(val clip: Clip, val video: Long, val audio: Long) {
        val total: Long get() = video + audio
    }

    val buffers = ConcurrentHashMap<Int, Buffer>()
    val clips = ConcurrentHashMap<String, Clip>()

    @Volatile var drm = false
    @Volatile var closed = false

    /** 쓰기가 실패했다(저장 공간이 찼다 등) — 그 뒤로는 받지 않고 버린다(줄 서 있던 덩이도). 받은 데까지는 온전하다. */
    @Volatile private var writeFailed = false

    /** 상한([writable])에 닿았다 — 그 뒤로는 받지 않고 버린다(쓰기 실패와 같은 꼴). 받은 데까지는 온전하다. */
    @Volatile private var limitHit = false

    /** 쓰기 실패·상한을 한 번 알렸다(메인 스레드) — 앞서 밀려서 버린 적이 있어도 따로 알린다. */
    private var failNoticed = false

    val started = SystemClock.elapsedRealtime()

    /** 아직 쓰지 못한 것 — 바이트와 덩이마다 [CHUNK_OVERHEAD]. */
    private val pending = AtomicLong()

    /** 일꾼이 버린 바이트(줄 서 있다가 쓰기 실패·상한 뒤라 쓰지 않은 것). */
    private val droppedOnWriter = AtomicLong()

    /**
     * 일꾼. 닫는 정책은 기본값 그대로 둔다 — 안드로이드의 [ScheduledThreadPoolExecutor] 는 `executeExistingDelayedTasksAfterShutdownPolicy` 를
     * 끄면 닫을 때 지연 0 으로 넣은 `execute` 일감까지 취소한다(b/202927404 — 자바의 것과 다르다). 그러면 버리기의 지우기·닫기의 `meta.json` 이
     * 돌지 않는다. 닫은 뒤의 미뤄 둔 적기는 [finished] 가 막는다.
     */
    private val writer = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "web-capture").apply { isDaemon = true } }

    /**
     * 마지막 일감(지우기·닫기·저장으로 넘기기)이 돌았다 — 그 뒤에 도는 미뤄 둔 `meta.json` 적기는 아무것도 하지 않는다(지운 폴더에 `meta.json` 을
     * 다시 만들면 다음에 뜰 때 버린 가로채기를 또 묻는다).
     */
    @Volatile
    private var finished = false

    /** 미뤄 둔 `meta.json` 적기 — 마지막 일감이 취소한다(일꾼). */
    private var metaFuture: ScheduledFuture<*>? = null

    /** 마지막으로 `meta.json` 을 적은 때 — 일꾼. */
    private var metaAt = 0L

    /** 파일에 쓴 바이트의 합(다시 적은 초기 조각 포함)·덩이의 합 — 일꾼. */
    private var diskBytes = 0L
    private var runCount = 0

    /** 저장소의 빈 자리 — [META_MS] 에 한 번 묻고 그 사이에 쓴 만큼 뺀다(일꾼). */
    private var freeBytes = Long.MAX_VALUE
    private var freeAt = Long.MIN_VALUE / 2

    /** 저장소에 남길 빈 자리 — 처음 물을 때의 빈 자리로 정한다([reserveFor] — 일꾼). */
    private var reserve = MIN_FREE_BYTES

    init {
        dir.mkdirs()
    }

    /** 버퍼가 생겼다. [title] 은 지금 페이지의 제목 — 그 영상이 처음 잡힌 때의 것으로 남는다(저장할 이름). */
    fun addBuffer(frame: String, ms: Int, sb: Int, mime: String, title: String) {
        // 버퍼의 수·MIME·제목은 쪽이 정한다 — 끝없이 만들거나 아주 긴 글을 주면 장부와 1초마다 다시 적는 meta.json 이 끝없이 는다. 상한을 넘은
        // 버퍼는 받지 않는다(그 덩이는 '모르는 버퍼' 로 버려진다).
        if (!admits(buffers.size, buffers.containsKey(sb))) return
        val key = "$frame:$ms"
        clips.putIfAbsent(key, Clip(key, title.take(MAX_TITLE), System.currentTimeMillis()))
        if (buffers.putIfAbsent(sb, Buffer(sb, key, mime.take(MAX_MIME), File(dir, "sb-$sb.bin"))) == null) execute { metaChanged() }
    }

    fun changeType(sb: Int, mime: String) {
        buffers[sb]?.let { b ->
            execute {
                b.mime = mime.take(MAX_MIME)
                b.lastInit = null
            }
        }
    }

    /** 지금 저장할 수 있는가 — 담긴 것이 있고 DRM 이 아니다(막대의 '저장' 이 보이는 조건). */
    val canSave: Boolean get() = !drm && savables().isNotEmpty()

    /**
     * 덩이 하나를 쓰기에 넘긴다(메인 스레드). 쓰기가 [MAX_PENDING] 넘게 밀렸으면 초기 조각이 아닌 것은 버린다 — 이번에 처음 버리기 시작했으면
     * true(부르는 쪽이 사용자에게 한 번 알린다).
     */
    fun append(sb: Int, tsoSeconds: Double, data: ByteArray, offset: Int): Boolean {
        if (closed) return false
        val length = (data.size - offset).toLong()
        if (length <= 0) return false
        if (writeFailed || limitHit) {
            // 쓰지 못했거나 상한에 닿았다 — 더 받지 않는다. 처음이면 알린다(버린 크기는 막대에 보인다).
            val first = !failNoticed
            failNoticed = true
            droppedHere += length
            return first
        }
        if (!buffers.containsKey(sb)) {
            // 받지 않은 버퍼([MAX_BUFFERS] 를 넘었다)의 덩이 — 말없이 버리지 않고 버린 크기에 센다(처음이면 알린다).
            val first = dropped == 0L
            droppedHere += length
            return first
        }
        // 대기는 덩이마다 [CHUNK_OVERHEAD] 를 더해 센다(머리말).
        val cost = length + CHUNK_OVERHEAD
        val waiting = pending.get()
        if (waiting + cost > MAX_PENDING) {
            val b = buffers[sb]
            val init = b != null && b.needsInit && MseSegments.initLength(b.mime, data, offset) > 0
            // 초기 조각도 [MAX_PENDING_INIT] 까지만 — 초기 조각 꼴은 쪽이 지을 수 있다([accepts]).
            if (!accepts(waiting, cost, init)) {
                val first = dropped == 0L
                droppedHere += length
                return first
            }
        }
        pending.addAndGet(cost)
        val queued = execute {
            try {
                val b = buffers[sb]
                // 앞 덩이의 쓰기가 실패했거나 상한에 닿았으면 줄 서 있던 덩이도 쓰지 않는다 — 쓰면 가운데가 빈 파일이 된다.
                if (writeFailed || limitHit) {
                    droppedOnWriter.addAndGet(length)
                    return@execute
                }
                if (b == null) trace("capture data for unknown sb=$sb") else write(b, tsoSeconds, data, offset)
            } catch (e: IOException) {
                // 쓰지 못했다(저장소가 찼다 등) — 장부는 write 가 되돌렸다. 더 받지 않고 다음 덩이에서 한 번 알린다. 저장하면 받은 데까지 담긴다.
                writeFailed = true
                trace("capture write failed ${e.javaClass.simpleName}")
            } catch (e: RuntimeException) {
                trace("capture write failed ${e.javaClass.simpleName} ${e.message}")
            } finally {
                pending.addAndGet(-cost)
            }
        }
        if (!queued) pending.addAndGet(-cost)
        return false
    }

    /** 쓰기가 밀려·실패해·상한에 닿아 버린 바이트(막대의 '버림'). */
    val dropped: Long get() = droppedHere + droppedOnWriter.get()

    /** 메인 스레드가 버린 바이트. */
    @Volatile private var droppedHere = 0L

    private fun write(b: Buffer, tsoSeconds: Double, data: ByteArray, offset: Int) {
        val length = data.size - offset
        if (length <= 0) return
        val out = b.out ?: FileOutputStream(b.file, true).also { b.out = it }
        val tsoUs = if (tsoSeconds.isFinite()) (tsoSeconds * 1_000_000).toLong() else 0L
        val initLength = if (b.needsInit) MseSegments.initLength(b.mime, data, offset) else 0
        val current = b.runs.lastOrNull()
        // 장부(lastInit·runs·bytes)는 **파일에 쓴 뒤에** 고친다 — 쓰기가 실패하면(저장 공간이 찼다) 일부만 쓰인 파일을 장부의 길이로 되자르고
        // 던진다. 먼저 고치면 그 뒤 조각들의 자리가 모두 어긋난다.
        var newInit: ByteArray? = null
        var prefix: ByteArray? = null
        var hash = 0
        var opened = true
        when {
            initLength > 0 -> {
                newInit = data.copyOfRange(offset, offset + initLength)
                hash = newInit.contentHashCode()
            }
            !b.needsInit && current == null -> Unit
            current == null || (b.needsInit && tsoUs != current.tsoUs) -> {
                // 초기 조각 없이 새 덩이 — 마지막 초기 조각을 앞에 다시 적는다(없으면 읽을 수 없으니 버린다).
                prefix = b.lastInit ?: return
                hash = prefix.contentHashCode()
            }
            else -> opened = false
        }
        val adding = (prefix?.size ?: 0).toLong() + length
        if (!writable(diskBytes, adding, b.runs.size, runCount, opened, freeSpace(), reserve)) {
            // 상한에 닿았다 — 이 덩이부터 쓰지 않는다(받은 데까지는 온전하다). 메인 스레드가 다음 덩이에서 한 번 알린다.
            limitHit = true
            droppedOnWriter.addAndGet(length.toLong())
            trace("capture limit disk=$diskBytes runs=$runCount")
            return
        }
        try {
            prefix?.let { out.write(it) }
            out.write(data, offset, length)
        } catch (e: IOException) {
            runCatching { out.channel.truncate(b.bytes) }
            throw e
        }
        if (newInit != null) b.lastInit = newInit
        if (opened) {
            b.runs += Buffer.Run(b.bytes, 0, tsoUs, hash)
            runCount++
        }
        b.bytes += adding
        diskBytes += adding
        freeBytes -= adding
        b.grow(b.runs.last(), adding)
        b.lastTsoUs = tsoUs
        metaChanged()
    }

    /** 저장소의 빈 자리(어림) — [META_MS] 에 한 번 묻는다(일꾼). 묻지 못하면 모르는 것으로(막지 않는다). */
    private fun freeSpace(): Long {
        val now = SystemClock.elapsedRealtime()
        if (now - freeAt >= META_MS) {
            val first = freeAt == Long.MIN_VALUE / 2
            freeAt = now
            freeBytes = dir.usableSpace.takeIf { it > 0 } ?: Long.MAX_VALUE
            if (first) reserve = reserveFor(freeBytes)
        }
        return freeBytes
    }

    /**
     * 장부가 바뀌었다 — `meta.json` 을 적되 [META_MS] 에 한 번까지(일꾼). 지금 적을 수 없으면 그때 적도록 한 번 걸어 둔다 — 마지막 바뀜이
     * 적히지 않은 채 남지 않게.
     */
    private fun metaChanged() {
        if (finished) return
        val wait = META_MS - (SystemClock.elapsedRealtime() - metaAt)
        if (wait <= 0) {
            saveMeta()
            return
        }
        if (metaFuture != null) return
        metaFuture = try {
            writer.schedule({
                metaFuture = null
                if (!finished) saveMeta()
            }, wait, TimeUnit.MILLISECONDS)
        } catch (e: RejectedExecutionException) {
            null
        }
    }

    /** 마지막 일감의 머리 — 미뤄 둔 적기를 거두고 더 적지 않게 한다(일꾼). */
    private fun finish() {
        finished = true
        metaFuture?.cancel(false)
        metaFuture = null
    }

    /** 저장하면 담길 것 — 영상(MediaSource)마다, 많은 것부터. 아직 담긴 것이 없으면 빈 목록. */
    fun savables(): List<Savable> = buffers.values.groupBy { it.ms }.mapNotNull { (ms, list) ->
        val video = list.filter { it.isVideo }.maxOfOrNull { it.savable } ?: 0L
        val audio = list.filter { !it.isVideo }.maxOfOrNull { it.savable } ?: 0L
        if (video + audio <= 0L) null else Savable(clips[ms] ?: Clip(ms, "", 0L), video, audio)
    }.sortedByDescending { it.total }

    /** 저장 — 일꾼에서 부른다(덩이의 첫 시각을 읽는다). [ms] 는 고른 영상(없으면 담길 것이 가장 많은 것). */
    fun job(ms: String?, audioOnly: Boolean): DownloadCenter.RemuxJob {
        // 쓰기가 다 끝나기를 기다리고 일꾼을 닫는다.
        if (!writer.isShutdown) writer.submit { finish(); closeFiles(); saveMeta() }.get()
        writer.shutdown()
        val pick = ms ?: savables().firstOrNull()?.clip?.ms
        val chosen = buffers.values.filter { it.bytes > 0 && it.ms == pick }
        val video = chosen.filter { it.isVideo }.maxByOrNull { it.savable }
        val audio = chosen.filter { !it.isVideo }.maxByOrNull { it.savable } ?: video?.takeIf { it.hasAudioCodec }
        val sources = listOfNotNull(
            if (audioOnly) null else video?.let { source(it, C.TRACK_TYPE_VIDEO) },
            audio?.let { source(it, C.TRACK_TYPE_AUDIO) },
        )
        val fallback = listOfNotNull(if (audioOnly) null else video, audio?.takeIf { it !== video }).mapNotNull { fallbackOf(it) }
        return DownloadCenter.RemuxJob(sources, fallback, dir)
    }

    private fun containerOf(b: Buffer): Remux.Container = when {
        b.mime.contains("webm") -> Remux.Container.WEBM
        b.mime.startsWith("audio/mpeg") -> Remux.Container.MP3
        b.mime.startsWith("audio/aac") -> Remux.Container.ADTS
        else -> Remux.Container.FMP4
    }

    /**
     * 버퍼 하나의 줄기 — 같은 초기 조각 무리 가운데 바이트가 가장 많은 것, 첫 시각 차례, 같은 시각은 한 번. 첫 시각을 읽어 차례로 놓는 일은 담을 때
     * [Remux] 가 한다([Remux.Source.sortByFirstTime] — 저장을 그만두면 그 자리에서 멈춘다. 덩이가 수만 개일 수 있다).
     */
    private fun source(b: Buffer, type: Int): Remux.Source {
        val container = containerOf(b)
        val group = b.runs.groupBy { it.initKey }.maxByOrNull { (_, runs) -> runs.sumOf { it.length } }?.value ?: emptyList()
        val runs = group.map { Remux.Run(b.file, container, it.start, it.length, it.tsoUs) }
        val seen = HashSet<Long>()
        return Remux.Source(runs, type, skip = { _, timeUs -> !seen.add(timeUs) }, sortByFirstTime = true)
    }

    /** 담지 못할 때 남길 것 — 그 버퍼의 가장 긴 덩이를 그대로(초기 조각 + 조각들 — 홀로 재생된다). */
    private fun fallbackOf(b: Buffer): DownloadCenter.RemuxJob.Fallback? {
        val run = b.runs.maxByOrNull { it.length } ?: return null
        val ext = when (containerOf(b)) {
            Remux.Container.WEBM -> "webm"
            Remux.Container.MP3 -> "mp3"
            Remux.Container.ADTS -> "aac"
            else -> if (b.isVideo) "mp4" else "m4a"
        }
        val f = File(dir, "fallback-${b.sb}.$ext")
        RandomAccessFile(b.file, "r").use { raf ->
            FileOutputStream(f).use { out ->
                raf.seek(run.start)
                val buffer = ByteArray(256 * 1024)
                var left = run.length
                while (left > 0) {
                    val n = raf.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                    if (n <= 0) break
                    out.write(buffer, 0, n)
                    left -= n
                }
            }
        }
        val mime = when (ext) {
            "webm" -> if (b.isVideo) "video/webm" else "audio/webm"
            "mp3" -> "audio/mpeg"
            "aac" -> "audio/aac"
            "m4a" -> "audio/mp4"
            else -> "video/mp4"
        }
        return DownloadCenter.RemuxJob.Fallback(f, ext, mime, audio = !b.isVideo)
    }

    /** 버린다(저장하지 않고). */
    fun discard() {
        closed = true
        if (!execute { finish(); closeFiles(); dir.deleteRecursively() }) dir.deleteRecursively()
        writer.shutdown()
    }

    /** 저장으로 넘긴다 — 더 받지 않는다(남은 쓰기는 [job] 이 기다린 뒤 일꾼을 닫는다. 파일은 저장 일이 지운다). */
    fun close() {
        closed = true
    }

    /** 화면이 사라진다 — 더 받지 않고 **파일은 남긴다**(다음에 뜰 때 저장할지 묻는다 — [CaptureRecovery]). */
    fun release() {
        closed = true
        execute { finish(); closeFiles(); saveMeta() }
        writer.shutdown()
    }

    private fun closeFiles() {
        buffers.values.forEach {
            runCatching { it.out?.close() }
            it.out = null
        }
    }

    /** 무엇을 어디에 썼는지 — 일꾼에서. */
    private fun saveMeta() {
        metaAt = SystemClock.elapsedRealtime()
        val clipArray = JSONArray()
        clips.values.forEach { clipArray.put(JSONObject().put("ms", it.ms).put("title", it.title).put("at", it.firstAt)) }
        val bufferArray = JSONArray()
        buffers.values.forEach { b ->
            val runArray = JSONArray()
            b.runs.forEach { r -> runArray.put(JSONArray().put(r.start).put(r.length).put(r.tsoUs).put(r.initKey)) }
            bufferArray.put(JSONObject().put("sb", b.sb).put("ms", b.ms).put("mime", b.mime).put("file", b.file.name).put("runs", runArray))
        }
        writeMeta(dir, JSONObject().put("kind", KIND).put("site", site).put("clips", clipArray).put("buffers", bufferArray))
    }

    /** 일꾼에 넘긴다 — 일꾼이 이미 닫혔으면 false. */
    private fun execute(task: () -> Unit): Boolean = try {
        writer.execute(task)
        true
    } catch (e: RejectedExecutionException) {
        false
    }

    companion object {
        /** 쓰지 못하고 기다리는 바이트의 상한 — 넘으면 버린다(머리말). */
        const val MAX_PENDING = 48L * 1024 * 1024

        /**
         * 초기 조각이 든 덩이는 [MAX_PENDING] 을 넘겨도 받되 여기까지만. 끝이 없으면 덩이마다 초기 조각 꼴(8 바이트짜리 `moov` 상자)을 앞에 붙이는
         * 쪽이 쓰기 대기열을 끝없이 늘려 메모리가 바닥난다. 진짜 초기 조각은 수십 KB 다.
         */
        const val MAX_PENDING_INIT = MAX_PENDING + 16L * 1024 * 1024

        /** 한 가로채기가 쥐는 버퍼(SourceBuffer)의 수 — 영상 하나에 둘쯤이라 수백 편을 이어 봐도 닿지 않는다. */
        const val MAX_BUFFERS = 1024

        /** 버퍼의 MIME·영상의 제목으로 쥐는 글자 수(쪽이 정한 글이다 — 제목은 저장할 이름이 된다). */
        const val MAX_MIME = 256
        const val MAX_TITLE = 300

        /**
         * 덩이를 쓰기에 넘길까 — [pending] 은 아직 쓰지 못한 것, [cost] 는 이 덩이(바이트 + [CHUNK_OVERHEAD]), [init] 은 덩이의 앞이 초기 조각인가.
         * [MAX_PENDING] 안이면 받고, 넘으면 초기 조각이 든 덩이만 [MAX_PENDING_INIT] 까지 받는다.
         */
        internal fun accepts(pending: Long, cost: Long, init: Boolean): Boolean =
            pending + cost <= MAX_PENDING || (init && pending + cost <= MAX_PENDING_INIT)

        /** 버퍼를 새로 받을까 — 이미 아는 버퍼([known])는 늘 받고, 새 버퍼는 [MAX_BUFFERS] 까지. */
        internal fun admits(count: Int, known: Boolean): Boolean = known || count < MAX_BUFFERS

        /**
         * 대기에 덩이 하나마다 더하는 바이트 — 줄 선 일감·덩이의 배열 머리 따위. 바이트만 세면 1 바이트 덩이 수십만 개가 [MAX_PENDING] 에 닿지
         * 않은 채 메모리를 쓴다.
         */
        const val CHUNK_OVERHEAD = 256L

        /** 버퍼 하나의 덩이 수 — 초기 조각이 오거나 `timestampOffset` 이 바뀔 때마다 하나다. 조각마다 그래도 2초 조각으로 아홉 시간이다. */
        const val MAX_RUNS_PER_BUFFER = 16_384

        /** 가로채기 하나의 덩이 수 합 — `meta.json` 이 덩이마다 한 줄이라 그 크기를 묶는다. */
        const val MAX_RUNS = 32_768

        /**
         * 가로채기 하나가 디스크에 쓰는 바이트(덩이 앞에 다시 적은 초기 조각 포함). 담기는 길이는 비트레이트에 달렸다 — 어림으로 5 Mbps(1080p 쯤)면
         * 세 시간 남짓, 20 Mbps(4K 쯤)면 한 시간 남짓.
         */
        const val MAX_SESSION_BYTES = 8L * 1024 * 1024 * 1024

        /** 저장소에 남기는 빈 자리의 위 끝 — 가로채기가 기기의 저장 공간을 다 쓰지 않게(저장할 때 담을 자리도 든다). */
        const val MIN_FREE_BYTES = 1L * 1024 * 1024 * 1024

        /** 저장소에 남기는 빈 자리의 아래 끝. */
        const val MIN_FREE_FLOOR = 200L * 1024 * 1024

        /**
         * 저장소에 남길 빈 자리 — 가로채기를 시작할 때 빈 자리 [free] 의 절반, [MIN_FREE_FLOOR]..[MIN_FREE_BYTES] 안에서. 빈 자리가 2 GB 이하면
         * 받은 만큼을 저장할 때 담을 자리가 남는다(그보다 넓으면 1 GB 만 남기므로 [MAX_SESSION_BYTES] 까지 받은 것을 담을 자리는 장담하지 않는다).
         * 1 GB 로 못 박으면 빈 자리가 1 GB 가 안 되는 폰은 첫 덩이부터 버린다.
         */
        internal fun reserveFor(free: Long): Long = (free / 2).coerceIn(MIN_FREE_FLOOR, MIN_FREE_BYTES)

        /**
         * 덩이 하나([adding] 바이트 — 앞에 다시 적을 초기 조각 포함)를 파일에 쓸까. [disk] 는 이미 쓴 바이트, [bufferRuns]·[totalRuns] 는 그 버퍼와
         * 가로채기 전체의 덩이 수, [opening] 은 이 덩이가 새 덩이를 여는가, [free] 는 저장소의 빈 자리, [reserve] 는 남길 자리([reserveFor]).
         * 하나라도 넘으면 false — 더 받지 않는다.
         */
        internal fun writable(disk: Long, adding: Long, bufferRuns: Int, totalRuns: Int, opening: Boolean, free: Long, reserve: Long): Boolean =
            disk + adding <= MAX_SESSION_BYTES &&
                free - adding >= reserve &&
                (!opening || (bufferRuns < MAX_RUNS_PER_BUFFER && totalRuns < MAX_RUNS))

        private const val META_MS = 1_000L
        private const val KIND = "capture"

        /**
         * 앞 프로세스가 남긴 가로채기를 `meta.json` 으로 되살린다 — 가로채기가 아니거나 읽지 못하면 null. 덩이는 적힌 길이만큼만 담는다(적은 뒤에
         * 쓴 것은 다음 적기 전에 끊겼다 — 파일이 더 짧으면 그만큼).
         */
        fun restore(dir: File): CaptureSession? {
            val o = readMeta(dir) ?: return null
            if (o.optString("kind") != KIND) return null
            val s = CaptureSession(dir, o.optString("site"))
            s.closed = true
            o.optJSONArray("clips")?.let { a ->
                for (i in 0 until a.length()) {
                    val c = a.optJSONObject(i) ?: continue
                    val ms = c.optString("ms")
                    s.clips[ms] = Clip(ms, c.optString("title"), c.optLong("at"))
                }
            }
            val buffers = o.optJSONArray("buffers") ?: return null
            for (i in 0 until buffers.length()) {
                val bo = buffers.optJSONObject(i) ?: continue
                // 폴더 밖을 가리키지 않게 이름만.
                val file = File(dir, File(bo.optString("file")).name)
                if (!file.isFile) continue
                val b = Buffer(bo.optInt("sb"), bo.optString("ms"), bo.optString("mime"), file)
                val size = file.length()
                val runs = bo.optJSONArray("runs") ?: continue
                for (k in 0 until runs.length()) {
                    val r = runs.optJSONArray(k) ?: continue
                    val start = r.optLong(0)
                    val length = minOf(r.optLong(1), size - start)
                    if (start < 0 || length <= 0) continue
                    val run = Buffer.Run(start, 0, r.optLong(2), r.optInt(3))
                    b.runs += run
                    b.grow(run, length)
                    b.bytes = maxOf(b.bytes, start + length)
                }
                if (b.runs.isNotEmpty()) s.buffers[b.sb] = b
            }
            return s
        }
    }
}

/**
 * **실시간 녹화** — 쪽의 MediaRecorder 가 1초마다 넘기는 조각난 그릇을 파일 하나에 잇는다. 저장은 [job] — 길이와 찾기 표가 있는 그릇으로 다시 담는다.
 *
 * 쓰기가 [CaptureSession.MAX_PENDING] 넘게 밀리면 버린다(첫 덩이 — 그릇의 머리 — 는 버리지 않는다). '녹화 중 · 1:23' 은 **실제로 담긴 시간**이다 —
 * 요소가 멈추면 녹화도 멈추고 쪽이 그 사실과 그때까지 담긴 시간을 알린다([onState] — '지금 − 시작' 이 아니다. 멈춰 있던 시간은 세지 않는다).
 * 무엇을 녹화하는지는 `meta.json` 에 적어, 시스템이 앱을 정리해도 다음에 뜰 때 저장한다([restore]).
 */
@OptIn(UnstableApi::class)
class RecordingSession(
    val dir: File,
    val id: Int,
    val frame: String,
    val mime: String,
    val audioOnly: Boolean,
    val hasVideo: Boolean,
    /** 녹화를 시작한 때의 페이지 제목 — 저장할 이름. */
    val title: String,
) {

    val file = File(dir, "recording.part")
    val started = SystemClock.elapsedRealtime()

    @Volatile var bytes = 0L
    @Volatile var stopping = false
    @Volatile var closed = false

    /** 쓰기가 밀려 버린 바이트(메인 스레드가 센다). */
    @Volatile var dropped = 0L
        private set

    /** 쓰기가 실패했다(저장 공간이 찼다 등) — 그 뒤로는 받지 않고 버린다(줄 서 있던 덩이도). 받은 데까지는 온전하다. */
    @Volatile private var writeFailed = false

    /** 쓰기 실패를 한 번 알렸다(메인 스레드) — 앞서 밀려서 버린 적이 있어도 따로 알린다. */
    private var failNoticed = false

    /** 요소가 멈춰 녹화도 멈췄다. */
    @Volatile var paused = false
        private set

    @Volatile private var recordedMs = 0L
    @Volatile private var resumedAt = started

    /** 첫 덩이를 받았다 — 메인 스레드. */
    private var accepted = false
    private val pending = AtomicLong()
    private val writer: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "web-record").apply { isDaemon = true } }
    private var out: FileOutputStream? = null

    init {
        dir.mkdirs()
        execute {
            writeMeta(
                dir,
                JSONObject().put("kind", KIND).put("mime", mime).put("audioOnly", audioOnly).put("hasVideo", hasVideo).put("title", title),
            )
        }
    }

    /** 쪽이 녹화를 멈췄거나(요소가 멈췄다) 다시 시작했다 — [ms] 는 그때까지 실제로 담긴 시간. 메인 스레드. */
    fun onState(paused: Boolean, ms: Long) {
        recordedMs = ms
        resumedAt = SystemClock.elapsedRealtime()
        this.paused = paused
    }

    /** 실제로 담긴 시간(밀리초). */
    fun recordedMs(now: Long = SystemClock.elapsedRealtime()): Long = if (paused) recordedMs else recordedMs + (now - resumedAt)

    /** 덩이 하나를 쓰기에 넘긴다(메인 스레드). 쓰기가 밀려 이번에 처음 버리기 시작했으면 true. */
    fun append(data: ByteArray, offset: Int): Boolean {
        if (closed) return false
        val length = (data.size - offset).toLong()
        if (length <= 0) return false
        if (writeFailed) {
            // 쓰지 못했다 — 더 받지 않는다. 처음이면 알린다.
            val first = !failNoticed
            failNoticed = true
            dropped += length
            return first
        }
        if (accepted && pending.get() + length > CaptureSession.MAX_PENDING) {
            val first = dropped == 0L
            dropped += length
            return first
        }
        accepted = true
        pending.addAndGet(length)
        val queued = execute {
            try {
                // 앞 덩이의 쓰기가 실패했으면 줄 서 있던 덩이도 쓰지 않는다(이어진 한 줄기라 그 뒤가 깨진다).
                if (writeFailed) return@execute
                val o = out ?: FileOutputStream(file, true).also { out = it }
                try {
                    o.write(data, offset, length.toInt())
                } catch (e: IOException) {
                    // 일부만 쓰였을 수 있다 — 받은 데까지로 되자른다(잘린 덩이 뒤에 다음 덩이가 붙지 않게).
                    runCatching { o.channel.truncate(bytes) }
                    throw e
                }
                bytes += length
            } catch (e: IOException) {
                // 쓰지 못했다(저장소가 찼다 등) — 더 받지 않고 다음 덩이에서 한 번 알린다. 저장하면 받은 데까지 담긴다.
                writeFailed = true
            } finally {
                pending.addAndGet(-length)
            }
        }
        if (!queued) pending.addAndGet(-length)
        return false
    }

    private val container: Remux.Container get() = if (mime.contains("webm")) Remux.Container.WEBM else Remux.Container.FMP4

    val extension: String get() = if (container == Remux.Container.WEBM) "webm" else if (audioOnly || !hasVideo) "m4a" else "mp4"

    /** 저장 — 일꾼에서 부른다. */
    fun job(): DownloadCenter.RemuxJob {
        if (!writer.isShutdown) writer.submit { closeFile() }.get()
        writer.shutdown()
        val run = Remux.Run(file, container)
        val sources = listOfNotNull(
            if (audioOnly || !hasVideo) null else Remux.Source(listOf(run), C.TRACK_TYPE_VIDEO),
            Remux.Source(listOf(run), C.TRACK_TYPE_AUDIO),
        )
        val raw = DownloadCenter.RemuxJob.Fallback(file, extension, mime.substringBefore(';'), audio = audioOnly || !hasVideo)
        return DownloadCenter.RemuxJob(sources, listOf(raw), dir)
    }

    fun discard() {
        closed = true
        if (!execute { closeFile(); dir.deleteRecursively() }) dir.deleteRecursively()
        writer.shutdown()
    }

    /** 저장으로 넘긴다 — 더 받지 않는다(남은 쓰기는 [job] 이 기다린다). */
    fun close() {
        closed = true
    }

    /** 화면이 사라진다 — 더 받지 않고 **파일은 남긴다**(다음에 뜰 때 저장할지 묻는다 — [CaptureRecovery]). */
    fun release() {
        closed = true
        execute { closeFile() }
        writer.shutdown()
    }

    private fun closeFile() {
        runCatching { out?.close() }
        out = null
    }

    private fun execute(task: () -> Unit): Boolean = try {
        writer.execute(task)
        true
    } catch (e: RejectedExecutionException) {
        false
    }

    companion object {
        private const val KIND = "recording"

        /** 앞 프로세스가 남긴 녹화를 `meta.json` 으로 되살린다 — 녹화가 아니거나 읽지 못하면 null. */
        fun restore(dir: File): RecordingSession? {
            val o = readMeta(dir) ?: return null
            if (o.optString("kind") != KIND) return null
            val file = File(dir, "recording.part")
            if (!file.isFile) return null
            return RecordingSession(dir, 0, "", o.optString("mime"), o.optBoolean("audioOnly"), o.optBoolean("hasVideo", true), o.optString("title"))
                .apply {
                    bytes = file.length()
                    closed = true
                    // 더 쓸 것이 없다 — 머리말을 다시 적는 일만 끝내고 일꾼을 내린다(버리면 일꾼이 남지 않게).
                    writer.shutdown()
                }
        }
    }
}

/** 녹화·가로채기의 폴더에 두는 메모 — 무엇을 어디에 썼는지(되살리기). */
private const val META = "meta.json"

/** `meta.json` 을 통째로 바꿔 쓴다 — 임시 파일에 쓰고 이름을 바꾼다(도중에 죽어도 앞 것이 남는다). 쓰지 못하면 그만이다(되살리기만 못 한다). */
private fun writeMeta(dir: File, o: JSONObject) {
    val tmp = File(dir, "$META.tmp")
    try {
        tmp.writeText(o.toString())
        if (!tmp.renameTo(File(dir, META))) tmp.delete()
    } catch (e: IOException) {
        tmp.delete()
    }
}

private fun readMeta(dir: File): JSONObject? = try {
    JSONObject(File(dir, META).readText())
} catch (e: IOException) {
    null
} catch (e: JSONException) {
    null
}
