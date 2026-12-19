package io.github.donggi.iroirobrowser.download

import android.app.ApplicationExitInfo
import io.github.donggi.iroirobrowser.adblock.AdBlockService
import io.github.donggi.iroirobrowser.browser.CaptureSession
import io.github.donggi.iroirobrowser.core.adblock.FilterParser
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 2026-12 보안 점검의 고침 — 광고 목록과 내려받기. 적대적 목록이 엔진을 지을 때마다 앱을 죽이던 것(목록만 끈다), 목록을 평문으로 받던 것, 가로채기의
 * 덩이·디스크, 합치기의 표본·되감기. 판단은 순수 함수로 떼어 여기서 보고, 안드로이드·media3 에 묶여 JVM 에서 돌릴 수 없는 이음새는 **소스로** 박는다.
 */
class AdblockCaptureLimitsTest {

    private val main = File("src/main/kotlin/io/github/donggi/iroirobrowser")

    /** 소스의 글 — 줄 끝의 CR 은 뗀다(이 저장소에는 CRLF 파일이 섞여 있다). */
    private fun source(path: String): String = File(main, path).readText().replace(Char(13).toString(), "")

    /** [head] 로 시작하는 함수의 몸 — 다음 함수의 머리(네 칸·여덟 칸 들여 쓴 `fun`) 앞까지. */
    private fun body(text: String, head: String): String {
        val start = text.indexOf(head)
        assertTrue(start >= 0, "$head 를 찾지 못했다")
        val next = Regex("(?m)^ {4}( {4})?(private |internal |override )?fun ").find(text, start + head.length)?.range?.first ?: text.length
        return text.substring(start, next)
    }

    // ── 광고 목록 ─────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun 엔진을_짓다_메모리가_모자라면_그_목록만_끄고_나머지로_짓는다() {
        val service = source("adblock/AdBlockService.kt")
        val rebuild = body(service, "private fun rebuildEngine(")
        val read = rebuild.substring(rebuild.indexOf("FilterParser.parse(f.readText())"), rebuild.indexOf("list.ruleCount ="))
        // 메모리 부족만 '누가 쥐었는지 모르는' 것으로 다룬다 — 한 번은 그대로 다시, 또 그러면 무게로 고른 하나(이 목록이나 앞서 읽어 쥔 것)를 끈다.
        val oom = read.substring(read.indexOf("catch (e: OutOfMemoryError)"), read.indexOf("catch (e: Throwable)"))
        assertTrue(oom.contains("if (retry) {") && oom.indexOf("queue.addFirst(list)") < oom.indexOf("culprit("))
        assertTrue(oom.contains("Candidate(it.list.builtin, it.parsed.weight)") && oom.contains("Candidate(list.builtin, estimate(list))"))
        assertTrue(oom.contains("turnOff(victim, victimSeen, ERR_TOO_HEAVY, e)"))
        assertTrue(oom.contains("parsed.removeAll { it.list === victim }"))
        // 그 밖의 것(런타임 예외·스택 넘침)은 같은 글이면 또 그런다 — 읽던 이 목록 탓.
        val other = read.substring(read.indexOf("catch (e: Throwable)"))
        assertTrue(other.contains("turnOff(list, seen, ERR_UNREADABLE, e)") && !other.contains("culprit("))
        assertTrue(read.indexOf("catch (e: OutOfMemoryError)") < read.indexOf("catch (e: Throwable)"))
        // 엔진 짓기가 던지면 — 메모리 부족은 한 번 그대로 다시, 그다음 무거운 하나를 끄고 나머지로.
        val build = rebuild.substring(rebuild.indexOf("while (parsed.isNotEmpty())"))
        assertTrue(build.contains("if (e is OutOfMemoryError && retry) {") && build.contains("culprit(") && build.contains("parsed.removeAt(k)"))
        assertTrue(build.contains("AdBlocker(parsed.map { it.parsed }, onRegexOff, onCapHit)"), "걸음 합의 상한에 닿은 수를 디버그 기록에")
        // 메모리 부족이 다른 스레드에서 나 프로세스가 죽어도 — 짓는 것을 동기로 적고, 다음 프로세스가 앞 프로세스의 끝을 본다.
        assertTrue(rebuild.startsWith("private fun rebuildEngine() {\n        interruptedBuild()"))
        assertTrue(rebuild.indexOf("markBuilding(list.id)") in 0 until rebuild.indexOf("FilterParser.parse(f.readText())"))
        assertTrue(rebuild.indexOf("markBuilding(BUILDING_ENGINE)") in 0 until rebuild.indexOf("AdBlocker(parsed.map"))
        assertTrue(rebuild.indexOf("markBuilding(null)") > rebuild.indexOf("engine = built"))
        val mark = body(service, "private fun markBuilding(")
        assertTrue(mark.contains("if (!e.commit() && what != null) {"), "적지 못하면 앞 표시를 지우고 표시 없이 잇는다")
        assertTrue(mark.contains("putLong(K_BUILDING_AT, System.currentTimeMillis())"))
        val interrupted = body(service, "private fun interruptedBuild(")
        assertTrue(interrupted.indexOf("crashedWhileBuilding(pastExits(pid), pid, app.applicationInfo.processName, since)") in 0 until interrupted.indexOf("K_BUILD_STRIKES, 0) + 1"))
        assertTrue(interrupted.contains("if (strikes < BUILD_STRIKES) {"))
        // 들어 있는 목록은 이 길로 끄지 않는다 — 끌 사용자 목록이 없으면 실패 글만.
        assertTrue(interrupted.contains("enabled.filter { !it.builtin }") && interrupted.contains("it.id == what && !it.builtin"))
        assertTrue(interrupted.contains("it.enabled && isListUrl(it.url) && file(it).exists()"), "받지 않는 http 목록은 후보가 아니다")
        assertTrue(interrupted.contains("it.error = ERR_CRASHED"))
        // 끈 것을 적은 뒤에 표시를 지운다(turnOff 가 동기로 적는다).
        assertTrue(interrupted.lastIndexOf("remove(K_BUILDING)") > interrupted.indexOf("turnOff(target, target.toggles, ERR_CRASHED_OFF, null)"))
        assertTrue(interrupted.lastIndexOf("remove(K_BUILDING)") > interrupted.indexOf("saveLists(sync = true)"))
        assertTrue(service.contains("private const val BUILD_STRIKES = 2"), "한 번은 목록과 무관한 크래시일 수 있다")
        val off = body(service, "private fun turnOff(")
        assertTrue(off.contains("if (list.toggles != seen) return") && off.contains("list.enabled = false") && off.contains("list.error = reason"))
        assertTrue(off.indexOf("saveLists(sync = true)") > off.indexOf("list.enabled = false"), "끄자마자 동기로 적는다")
        assertTrue(body(service, "private fun saveLists(").contains("if (sync) return e.commit()"))
        // 일꾼의 마지막 그물 — 메모리·스택이 모자란 것도 일꾼 밖으로 내보내지 않는다.
        assertTrue(body(service, "private fun task(").contains("catch (e: VirtualMachineError)"))
        // 사용자의 켜기·끄기와 일꾼의 끄기는 같은 잠금 안에서 차례를 맞추고, 다시 켜면 그 까닭을 지운다.
        val toggle = body(service, "fun setListEnabled(")
        assertTrue(toggle.contains("synchronized(stateLock) {") && toggle.contains("list.toggles++"))
        assertTrue(toggle.contains("if (on && list.error in BUILD_ERRORS) list.error = null"))
        assertTrue(off.contains("synchronized(stateLock) {"))
    }

    @Test
    fun 짓다_멈춘_것은_표시를_적은_프로세스가_크래시로_끝났을_때만_센다() {
        val app = "io.github.donggi.iroirobrowser"
        val pid = 4242
        fun exit(reason: Int, at: Long, p: Int = pid, process: String = app) = AdBlockService.PastExit(p, process, at, reason)
        fun counts(vararg exits: AdBlockService.PastExit) = AdBlockService.crashedWhileBuilding(exits.toList(), pid, app, 100)
        // 잡히지 않은 예외(OutOfMemoryError 포함)와 네이티브 크래시만.
        assertTrue(counts(exit(ApplicationExitInfo.REASON_CRASH, 200)))
        assertTrue(counts(exit(ApplicationExitInfo.REASON_CRASH_NATIVE, 200)))
        for (reason in listOf(
            ApplicationExitInfo.REASON_USER_REQUESTED,
            ApplicationExitInfo.REASON_LOW_MEMORY,
            // SIGKILL 은 낮은 메모리 킬러를 따로 알리지 못하는 기기의 것과 가를 수 없어 세지 않는다.
            ApplicationExitInfo.REASON_SIGNALED,
            ApplicationExitInfo.REASON_EXIT_SELF,
            ApplicationExitInfo.REASON_ANR,
            ApplicationExitInfo.REASON_OTHER,
            ApplicationExitInfo.REASON_UNKNOWN,
        )) {
            assertFalse(counts(exit(reason, 200)), "$reason")
        }
        // 표시를 적기 전에 끝난 것, 다른 프로세스(:tether)의 것은 보지 않는다. 기록이 없으면 세지 않는다.
        assertFalse(counts(exit(ApplicationExitInfo.REASON_CRASH, 99)))
        assertFalse(counts(exit(ApplicationExitInfo.REASON_CRASH, 200, process = "$app:tether")))
        assertFalse(counts())
        // 표시를 적은 프로세스가 크래시로 끝난 뒤 광고 차단을 부르지 않은 프로세스(내려받기 알림 따위)가 떴다 사용자가 닫았다 — 그것은 보지 않는다.
        assertTrue(counts(exit(ApplicationExitInfo.REASON_CRASH, 200), exit(ApplicationExitInfo.REASON_USER_REQUESTED, 300, p = pid + 1)))
        // 거꾸로 — 표시를 적은 프로세스는 사용자가 닫았고 뒤의 다른 프로세스가 크래시였으면 세지 않는다.
        assertFalse(counts(exit(ApplicationExitInfo.REASON_USER_REQUESTED, 200), exit(ApplicationExitInfo.REASON_CRASH, 300, p = pid + 1)))
        // pid 가 다시 쓰였으면 표시 뒤의 첫 끝이 표시를 적은 프로세스다.
        assertTrue(counts(exit(ApplicationExitInfo.REASON_CRASH, 200), exit(ApplicationExitInfo.REASON_USER_REQUESTED, 900)))
        assertFalse(AdBlockService.crashedWhileBuilding(listOf(exit(ApplicationExitInfo.REASON_CRASH, 200)), 0, app, 100), "pid 를 모르는 옛 표시")
        // 이음새 — 표시에 pid 를 적고 그 pid 로 묻는다. 끝을 어림하는 줄 세기는 무엇이 던져도 앞서 센 수로.
        val service = source("adblock/AdBlockService.kt")
        assertTrue(body(service, "private fun markBuilding(").contains("putInt(K_BUILDING_PID, Process.myPid())"))
        assertTrue(body(service, "private fun interruptedBuild(").contains("crashedWhileBuilding(pastExits(pid), pid, app.applicationInfo.processName, since)"))
        assertTrue(body(service, "private fun pastExits(").contains("getHistoricalProcessExitReasons(null, pid, 0)"))
        val estimate = body(service, "private fun estimate(")
        assertTrue(estimate.contains("catch (e: Throwable) {") && estimate.contains("list.ruleCount.toLong()"))
    }

    @Test
    fun 끌_목록은_사용자가_더한_것_가운데_규칙이_가장_많은_것부터() {
        fun c(builtin: Boolean, weight: Long) = AdBlockService.Candidate(builtin, weight)
        assertEquals(2, AdBlockService.culprit(listOf(c(true, 900_000), c(false, 10), c(false, 5_000_000), c(false, 3))))
        assertEquals(1, AdBlockService.culprit(listOf(c(true, 10), c(true, 50_000), c(true, 30))), "사용자가 더한 것이 없으면 들어 있는 것 가운데")
        assertEquals(0, AdBlockService.culprit(listOf(c(false, 1))))
        // 무게는 규칙 수와 정규식 명령 수의 합이다.
        val parsed = FilterParser.parse("||a.test^\n##.ad\n/ab+c/")
        assertEquals(3L + parsed.regexProgram, parsed.weight)
        assertTrue(parsed.regexProgram > 0)
    }

    @Test
    fun 목록은_https_로만_받는다() {
        assertTrue(AdBlockService.isListUrl("https://easylist.to/easylist/easylist.txt"))
        assertTrue(AdBlockService.isListUrl("HTTPS://example.test/list.txt"))
        for (bad in listOf("http://example.test/list.txt", "https://", "ftp://x.test/a", "file:///sdcard/list.txt", "example.test/list.txt", "")) {
            assertFalse(AdBlockService.isListUrl(bad), bad)
        }
        val service = source("adblock/AdBlockService.kt")
        // 받기는 https 밖의 홉(넘겨주기 포함)에 붙지 않는다.
        val fetch = body(service, "private fun fetch(")
        assertTrue(fetch.contains("HttpFetcher(route, httpsOnly = true).get("))
        // 앞 판에서 http 로 더한 목록 — 받지 않고 엔진에도 넣지 않으며 까닭을 보인다.
        assertTrue(fetch.indexOf("if (!isListUrl(list.url))") in 0 until fetch.indexOf("network.httpRoute()"))
        assertTrue(body(service, "private fun rebuildEngine(").contains("list.error = ERR_NOT_HTTPS"))
        assertTrue(body(service, "fun addList(").contains("if (!isListUrl(url) ||"))
        // 화면도 https 만 받는다.
        assertTrue(source("adblock/AdBlockActivity.kt").contains("if (!AdBlockService.isListUrl(u)) {"))
        assertTrue(source("proxy/NetErrors.kt").contains("e is HttpFetcher.InsecureHop ->"))
        val strings = File("src/main/res/values/strings.xml").readText()
        assertTrue(strings.contains("<string name=\"adblock_bad_url\">https:// 로 시작하는 주소를 넣으세요</string>"))
    }

    // ── 가로채기 ──────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun 가로채기의_대기는_덩이마다_오버헤드를_센다() {
        // 1 바이트 덩이 — 바이트만 세면 수천만 개가 대기에 선다. 오버헤드를 세면 MAX_PENDING / 257 개 남짓에서 멈춘다.
        val cost = 1 + CaptureSession.CHUNK_OVERHEAD
        val fit = CaptureSession.MAX_PENDING / cost
        assertTrue(CaptureSession.accepts((fit - 1) * cost, cost, init = false))
        assertFalse(CaptureSession.accepts(fit * cost, cost, init = false))
        assertTrue(fit < 200_000, "$fit")
        val append = body(source("browser/CaptureSessions.kt"), "fun append(sb: Int")
        assertTrue(append.contains("val cost = length + CHUNK_OVERHEAD"))
        assertTrue(append.contains("pending.addAndGet(cost)") && append.contains("pending.addAndGet(-cost)"))
        assertFalse(append.contains("pending.addAndGet(length)"))
    }

    @Test
    fun 가로채기는_덩이_수와_디스크에_상한이_있다() {
        val gib = 1024L * 1024 * 1024
        val mib = 1024L * 1024
        val roomy = 100 * gib
        val keep = CaptureSession.MIN_FREE_BYTES
        assertTrue(CaptureSession.writable(0, 1, 0, 0, opening = true, free = roomy, reserve = keep))
        // 디스크 — 다시 적은 초기 조각까지 센다(adding 에 든다).
        assertTrue(CaptureSession.writable(CaptureSession.MAX_SESSION_BYTES - 10, 10, 0, 0, false, roomy, keep))
        assertFalse(CaptureSession.writable(CaptureSession.MAX_SESSION_BYTES - 10, 11, 0, 0, false, roomy, keep))
        // 저장소에 남길 빈 자리.
        assertTrue(CaptureSession.writable(0, gib, 0, 0, false, keep + gib, keep))
        assertFalse(CaptureSession.writable(0, gib, 0, 0, false, keep + gib - 1, keep))
        // 남길 자리는 시작할 때 빈 자리의 절반, 200 MB..1 GB — 빈 자리가 1 GB 가 안 되는 폰도 받는다.
        assertEquals(CaptureSession.MIN_FREE_BYTES, CaptureSession.reserveFor(roomy))
        assertEquals(CaptureSession.MIN_FREE_BYTES, CaptureSession.reserveFor(Long.MAX_VALUE), "묻지 못한 것")
        assertEquals(400 * mib, CaptureSession.reserveFor(800 * mib))
        assertEquals(CaptureSession.MIN_FREE_FLOOR, CaptureSession.reserveFor(300 * mib))
        assertEquals(200 * mib, CaptureSession.MIN_FREE_FLOOR)
        val small = 800 * mib
        assertTrue(CaptureSession.writable(0, 4 * mib, 0, 0, true, small, CaptureSession.reserveFor(small)), "첫 덩이부터 버리지 않는다")
        // 덩이 수 — 새 덩이를 열 때만 본다(이어 쓰는 것은 받는다).
        val perBuffer = CaptureSession.MAX_RUNS_PER_BUFFER
        assertTrue(CaptureSession.writable(0, 1, perBuffer - 1, 0, true, roomy, keep))
        assertFalse(CaptureSession.writable(0, 1, perBuffer, 0, true, roomy, keep))
        assertTrue(CaptureSession.writable(0, 1, perBuffer, 0, false, roomy, keep))
        assertFalse(CaptureSession.writable(0, 1, 0, CaptureSession.MAX_RUNS, true, roomy, keep))
        assertTrue(CaptureSession.MAX_RUNS >= CaptureSession.MAX_RUNS_PER_BUFFER)
        // 이음새 — 쓰기 전에 보고, 닿으면 더 받지 않고 한 번 알린다(쓰기 실패와 같은 꼴).
        val sessions = source("browser/CaptureSessions.kt")
        val write = body(sessions, "private fun write(b: Buffer")
        val check = write.indexOf("if (!writable(diskBytes, adding, b.runs.size, runCount, opened, freeSpace(), reserve)) {")
        assertTrue(check in 0 until write.indexOf("out.write(data, offset, length)"))
        assertTrue(write.contains("limitHit = true"))
        assertTrue(body(sessions, "private fun freeSpace(").contains("if (first) reserve = reserveFor(freeBytes)"))
        val append = body(sessions, "fun append(sb: Int")
        assertTrue(append.contains("if (writeFailed || limitHit) {"))
    }

    @Test
    fun 덩이를_열_때도_meta_json_은_묶어서_적는다() {
        // 덩이를 열 때마다 모든 덩이를 다시 적으면 덩이 수의 제곱이다.
        val sessions = source("browser/CaptureSessions.kt")
        val write = body(sessions, "private fun write(b: Buffer")
        assertFalse(write.contains("saveMeta()"))
        assertTrue(write.contains("metaChanged()"))
        assertTrue(body(sessions, "fun addBuffer(").contains("execute { metaChanged() }"))
        val changed = body(sessions, "private fun metaChanged(")
        assertTrue(changed.contains("val wait = META_MS - (SystemClock.elapsedRealtime() - metaAt)"))
        assertTrue(changed.contains("writer.schedule("), "마지막 바뀜도 뒤에 적는다")
    }

    @Test
    fun 닫은_뒤에_미뤄_둔_meta_json_은_적지_않고_마지막_일감은_취소되지_않는다() {
        // 안드로이드의 ScheduledThreadPoolExecutor.onShutdown 은 이 정책을 끄면 지연 0 의 execute 일감까지 취소한다(b/202927404) — 버리기의
        // 지우기·닫기의 meta.json 이 돌지 않아 버린 가로채기를 다음에 또 묻는다. 정책은 기본값(true)으로 두고 플래그로 막는다.
        val sessions = source("browser/CaptureSessions.kt")
        assertFalse(sessions.contains("executeExistingDelayedTasksAfterShutdownPolicy ="))
        assertTrue(sessions.contains("@Volatile\n    private var finished = false"))
        val changed = body(sessions, "private fun metaChanged(")
        assertTrue(changed.startsWith("private fun metaChanged() {\n        if (finished) return"))
        assertTrue(changed.contains("if (!finished) saveMeta()"), "미뤄 둔 적기는 돌 때 다시 본다")
        val finish = body(sessions, "private fun finish(")
        assertTrue(finish.contains("finished = true") && finish.contains("metaFuture?.cancel(false)"))
        // 마지막 일감 셋 — 모두 일꾼에서 먼저 finish() 를 부른다.
        assertTrue(body(sessions, "fun discard(").contains("execute { finish(); closeFiles(); dir.deleteRecursively() }"))
        assertTrue(body(sessions, "fun release(").contains("execute { finish(); closeFiles(); saveMeta() }"))
        assertTrue(body(sessions, "fun job(ms: String?").contains("writer.submit { finish(); closeFiles(); saveMeta() }.get()"))
    }

    // ── 합치기 ────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun 합치기는_표본_하나와_되감기에_상한이_있다() {
        assertTrue(RemuxLimits.sampleFits(RemuxLimits.MAX_SAMPLE_BYTES.toLong()))
        assertFalse(RemuxLimits.sampleFits(RemuxLimits.MAX_SAMPLE_BYTES + 1L))
        assertFalse(RemuxLimits.sampleFits(Int.MAX_VALUE.toLong() + 10), "Int 를 넘는 길이도")
        assertTrue(RemuxLimits.seeksAllowed(RemuxLimits.BASE_SEEKS, 0))
        assertFalse(RemuxLimits.seeksAllowed(RemuxLimits.BASE_SEEKS + 1, 0))
        val gib = 1024L * 1024 * 1024
        assertTrue(RemuxLimits.seeksAllowed(RemuxLimits.BASE_SEEKS + 1024, gib), "긴 덩이는 더 준다")
        assertFalse(RemuxLimits.seeksAllowed(RemuxLimits.BASE_SEEKS + 1025, gib))
        val remux = source("download/Remux.kt")
        val ensure = body(remux, "private fun ensure(capacity: Long)")
        assertTrue(ensure.indexOf("if (!RemuxLimits.sampleFits(capacity)) throw SampleTooLarge()") in 0 until ensure.indexOf("pending.copyOf("))
        assertEquals(2, remux.split("ensure(pendingLength.toLong() + length)").size - 1, "두 sampleData 모두 Long 으로")
        val read = body(remux, "private fun readSome(")
        assertTrue(read.contains("catch (e: SampleTooLarge) {") && read.indexOf("catch (e: SampleTooLarge)") < read.indexOf("catch (e: RuntimeException)"))
        assertTrue(read.contains("if (!RemuxLimits.seeksAllowed(++seeks, range!!.length)) throw Unsupported("))
        assertTrue(body(remux, "private fun openNext(").contains("seeks = 0"), "덩이마다 센다")
        assertTrue(body(remux, "fun prime(").contains("queuedBytes < RemuxLimits.PRIME_BYTES"))
    }

    @Test
    fun 덩이의_첫_시각_읽기는_취소를_따른다() {
        val remux = source("download/Remux.kt")
        val first = body(remux, "fun firstTimeUs(")
        assertTrue(first.contains("Remux(listOf(Source(listOf(run), type)), cancelled)"))
        assertTrue(first.indexOf("catch (e: Cancelled)") in 0 until first.indexOf("catch (e: IOException)"), "그만둔 것을 '읽지 못함' 으로 삼키지 않는다")
        assertTrue(body(remux, "private fun openNext(").contains("byFirstTime(source.runs, type, cancelled)"))
        // 가로채기는 차례 놓기를 담는 Remux 에 맡긴다(저장 일의 취소를 따른다) — 취소 없이 덩이마다 Remux 를 짓지 않는다.
        val sessions = source("browser/CaptureSessions.kt")
        assertFalse(sessions.contains("Remux.firstTimeUs("))
        assertTrue(body(sessions, "private fun source(b: Buffer").contains("sortByFirstTime = true"))
    }
}
