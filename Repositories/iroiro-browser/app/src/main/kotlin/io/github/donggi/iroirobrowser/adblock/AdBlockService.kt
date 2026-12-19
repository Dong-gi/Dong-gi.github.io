package io.github.donggi.iroirobrowser.adblock

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import io.github.donggi.iroirobrowser.AppUserAgent
import io.github.donggi.iroirobrowser.BuildConfig
import io.github.donggi.iroirobrowser.core.Streams
import io.github.donggi.iroirobrowser.core.adblock.AdBlocker
import io.github.donggi.iroirobrowser.core.adblock.Domains
import io.github.donggi.iroirobrowser.core.adblock.FilterParser
import io.github.donggi.iroirobrowser.core.adblock.ListRegex
import io.github.donggi.iroirobrowser.core.adblock.NetworkRule
import io.github.donggi.iroirobrowser.core.adblock.ParsedList
import io.github.donggi.iroirobrowser.net.HttpFetcher
import io.github.donggi.iroirobrowser.proxy.NetErrors
import io.github.donggi.iroirobrowser.proxy.NetworkPath
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

/**
 * 광고 차단 — 목록·엔진·사이트별 허용·갱신.
 *
 * - 목록은 **실행 중에 내려받아 이 기기에서 엔진을 짓는다**(저장소에 넣지 않는다). 받기는 앱의 HTTP 로 — 길은 [NetworkPath.httpRoute](중계 —
 *   프록시를 켰으면 프록시를 거친다. 사용자가 더한 목록의 주소가 예외 규칙에 든 사설망이면 WebView 처럼 바로).
 * - **앱을 켤 때 받지 않는다**(켤 때마다 받던 브라우저 탓에 EasyList 의 트래픽이 크게 뛴 적이 있다). 하루 한 번 깨어([AdBlockUpdateJob])
 *   만료(목록의 `! Expires:` — 하루~일주일로 묶는다)가 지난 것만 `If-None-Match`·`If-Modified-Since` 로 묻는다. 처음 켠 목록과 '지금 갱신' 만
 *   바로 받는다.
 * - 엔진([AdBlocker])은 만든 뒤 바뀌지 않는다 — 다시 지으면 통째로 바꿔 끼운다(요청마다 다른 스레드가 읽는다).
 * - 사이트별 허용은 **등록 도메인**(어림) 단위다 — `www.example.com` 에서 끄면 `m.example.com` 에서도 꺼진다.
 *
 * 디스크·네트워크 일은 일꾼 스레드 하나가 차례로 한다. 화면에는 [Listener] 로 알린다(메인 스레드).
 */
class AdBlockService(context: Context, private val network: NetworkPath) {

    /** 목록 하나. 상태는 일꾼 스레드가 바꾸고 화면이 읽는다. */
    class FilterList(val id: String, val title: String, val url: String, val builtin: Boolean) {
        @Volatile var enabled: Boolean = false
        @Volatile var lastSuccess: Long = 0
        @Volatile var lastCheck: Long = 0
        @Volatile var etag: String? = null
        @Volatile var lastModified: String? = null
        @Volatile var expiresMs: Long = DEFAULT_EXPIRES_MS
        @Volatile var ruleCount: Int = 0
        @Volatile var error: String? = null

        /** 사용자가 켜고 끈 횟수 — 일꾼이 끄기 전에 그 사이 사용자가 손댔는지 본다([turnOff]). [stateLock] 안에서 바꾼다. */
        @Volatile internal var toggles: Int = 0
    }

    fun interface Listener {
        fun onChanged()
    }

    /** 엔진을 짓다 던진 때 끌 목록의 후보([culprit]) — 들어 있는 목록인가와 무게([ParsedList.weight] — 아직 읽지 못한 것은 [estimate]). */
    internal class Candidate(val builtin: Boolean, val weight: Long)

    /** 지난 프로세스가 끝난 까닭 하나 — [ApplicationExitInfo] 에서 쓰는 것만(JVM 시험이 지을 수 있게). */
    internal class PastExit(val pid: Int, val process: String, val timestamp: Long, val reason: Int)

    /** 읽은 목록 — 일꾼이 그 목록을 볼 때의 [FilterList.toggles] 와 함께. */
    private class Parsed(val list: FilterList, val parsed: ParsedList, val seen: Int)

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("adblock", Context.MODE_PRIVATE)
    private val dir = File(app.filesDir, "adblock")
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "web-adblock").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Listener>()

    /** 목록의 켜짐·실패 글을 사용자(메인 스레드)와 일꾼이 함께 바꿀 때 — [setListEnabled] 와 [turnOff] 의 차례. */
    private val stateLock = Any()

    /** 지금의 엔진. 아직 짓지 않았거나 켠 목록이 없으면 null. */
    @Volatile
    var engine: AdBlocker? = null
        private set

    /** 일꾼이 목록을 받거나 엔진을 짓는 중. */
    @Volatile
    var busy: Boolean = false
        private set

    @Volatile
    var enabled: Boolean = prefs.getBoolean(K_ENABLED, true)
        private set

    var wifiOnly: Boolean = prefs.getBoolean(K_WIFI_ONLY, false)
        private set

    /** 메인 스레드(화면)와 일꾼이 함께 본다 — 고칠 때마다 베끼는 목록. */
    private val listStore = CopyOnWriteArrayList(loadLists())
    val lists: List<FilterList> get() = listStore

    @Volatile
    private var allowed: Set<String> = prefs.getStringSet(K_ALLOWED, emptySet())!!.toSet()

    init {
        if (!prefs.getBoolean(K_DEFAULTS_V2, false)) {
            // loadLists 가 기본으로 켜는 목록을 켰다 — 바로 적어 두어야 다음에 옛 값(꺼짐)으로 돌아가지 않는다.
            saveLists()
            prefs.edit().putBoolean(K_DEFAULTS_V2, true).apply()
        }
        task {
            rebuild()
            // 켠 목록을 아직 한 번도 받지 않았으면(처음 깔았다) 받는다 — 켤 때마다 받지는 않는다.
            if (lists.any { it.enabled && !file(it).exists() }) update(force = false, onlyMissing = true)
        }
        schedule()
        // 처음 깔았을 때는 프록시를 아직 정하지 않아 첫 받기가 실패한다 — 길이 쓸 만해지면(출구 확인이 됐거나 직접) 못 받은 목록만 다시 받는다.
        network.addListener { s -> if (s.phase == NetworkPath.Phase.OK || s.phase == NetworkPath.Phase.OFF) retryMissing() }
    }

    private var lastRetry = 0L

    /**
     * 켰는데 아직 받지 못한 목록만 받는다 — 1분에 한 번까지. 길의 상태가 바뀔 때마다(스위치·설정·5분마다의 출구 확인) 메인 스레드에서 불리므로
     * 파일이 있는지는 **일꾼이 본다**(메인 스레드에서 디스크를 보지 않게).
     */
    private fun retryMissing() {
        if (busy) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastRetry < RETRY_GAP_MS) return
        lastRetry = now
        task {
            if (lists.any { it.enabled && !file(it).exists() }) update(force = false, onlyMissing = true)
        }
    }

    fun addListener(l: Listener) {
        listeners += l
    }

    fun removeListener(l: Listener) {
        listeners -= l
    }

    // ── 사이트별 허용 ──────────────────────────────────────────────────────────────────────────────────────────

    /** 이 호스트의 사이트에서 광고 차단을 껐는가. */
    fun isAllowed(host: String): Boolean = host.isNotEmpty() && Domains.registrable(host) in allowed

    fun setAllowed(host: String, allow: Boolean) {
        val site = Domains.registrable(host)
        if (site.isEmpty()) return
        allowed = if (allow) allowed + site else allowed - site
        prefs.edit().putStringSet(K_ALLOWED, allowed).apply()
        notifyChanged()
    }

    fun allowedSites(): List<String> = allowed.sorted()

    // ── 켜기·목록 ──────────────────────────────────────────────────────────────────────────────────────────────

    fun setEnabled(on: Boolean) {
        enabled = on
        prefs.edit().putBoolean(K_ENABLED, on).apply()
        notifyChanged()
    }

    fun setWifiOnly(on: Boolean) {
        wifiOnly = on
        prefs.edit().putBoolean(K_WIFI_ONLY, on).apply()
        schedule(replace = true)
        notifyChanged()
    }

    /** 목록을 켜거나 끈다. 켰는데 아직 받지 않았으면 바로 받는다. */
    fun setListEnabled(list: FilterList, on: Boolean) {
        synchronized(stateLock) {
            // 일꾼이 짓다 이 목록을 끄려던 참이면 사용자의 뜻이 이긴다(turnOff 가 toggles 를 본다).
            list.toggles++
            list.enabled = on
            // 읽지 못해 꺼졌던 목록을 사용자가 다시 켰다 — 그 까닭은 지운다(또 그러면 다시 끄고 적는다 — rebuildEngine).
            if (on && list.error in BUILD_ERRORS) list.error = null
        }
        saveLists()
        task {
            if (on && !file(list).exists()) update(force = true, only = list) else rebuild()
        }
        notifyChanged()
    }

    /** 사용자가 주소로 더한 목록 — 더하자마자 받는다. https 주소만 받는다([isListUrl] — 화면이 먼저 거른다). */
    fun addList(url: String, title: String): FilterList? {
        if (!isListUrl(url) || lists.any { it.url == url }) return null
        val list = FilterList("custom-" + Integer.toHexString(url.hashCode()) + "-" + (System.currentTimeMillis() % 100000), title, url, builtin = false)
        listStore += list
        saveLists()
        task { update(force = true, only = list) }
        notifyChanged()
        return list
    }

    fun removeList(list: FilterList) {
        if (list.builtin) return
        listStore -= list
        saveLists()
        task {
            file(list).delete()
            rebuild()
        }
        notifyChanged()
    }

    /** '지금 갱신' — 켠 목록을 모두 다시 묻는다(만료와 Wi-Fi 설정을 보지 않는다 — 사용자가 누른 것이다). */
    fun updateNow(done: () -> Unit = {}) = task(done) {
        update(force = true)
    }

    /** 하루 한 번의 갱신([AdBlockUpdateJob]) — 만료가 지난 것만. Wi-Fi 에서만이면 데이터 요금제에서는 건너뛴다. */
    fun updateDue(done: () -> Unit) = task(done) {
        if (!wifiOnly || isUnmetered()) update(force = false)
    }

    // ── 일꾼 ──────────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * 일꾼의 일 하나 — 뜻밖의 예외(런타임)와 메모리·스택이 모자란 것(`OutOfMemoryError`·`StackOverflowError`)을 여기서 잡는다. 일꾼 스레드 밖으로
     * 나가면 앱이 죽는다(하루 한 번의 갱신이면 뒤에서 말없이, 엔진을 짓다 그러면 켤 때마다). 목록 탓인 것은 [rebuildEngine] 이 먼저 그 목록만 끈다
     * — 여기는 마지막 그물이다. [done] 은 실패해도 메인 스레드에서 부른다(갱신 일감이 끝났다고 알려야 한다).
     */
    private fun task(done: (() -> Unit)? = null, block: () -> Unit) = worker.execute {
        try {
            block()
        } catch (e: RuntimeException) {
            debugLog("adblock task failed ${e.javaClass.simpleName}")
        } catch (e: VirtualMachineError) {
            debugLog("adblock task failed ${e.javaClass.simpleName}")
        }
        if (done != null) main.post(done)
    }

    /** 일꾼 스레드에서. 목록을 받고(필요한 것만) 엔진을 다시 짓는다. */
    private fun update(force: Boolean, only: FilterList? = null, onlyMissing: Boolean = false) {
        busy = true
        notifyChanged()
        try {
            var changed = false
            val now = System.currentTimeMillis()
            for (list in lists) {
                if (!list.enabled || (only != null && list !== only)) continue
                val f = file(list)
                if (onlyMissing && f.exists()) continue
                if (!force && f.exists() && now - list.lastSuccess < list.expiresMs) continue
                changed = fetch(list) || changed
            }
            saveLists()
            if (changed) rebuild()
        } finally {
            // 무엇이 던져도 '받는 중' 으로 남기지 않는다.
            busy = false
            notifyChanged()
        }
    }

    /** 목록 하나를 받는다. 새 글을 받았으면 true. 길이 아직 없으면 연결을 열지 않고 '프록시가 준비되지 않았습니다'(아래 catch — NetErrors). */
    private fun fetch(list: FilterList): Boolean {
        if (!isListUrl(list.url)) {
            // 앞 판에서 http 로 더한 목록 — 받지 않는다(엔진에도 넣지 않는다 — rebuildEngine). 빼고 https 주소로 다시 더하면 된다.
            list.error = ERR_NOT_HTTPS
            return false
        }
        val route = network.httpRoute()
        list.lastCheck = System.currentTimeMillis()
        val f = file(list)
        return try {
            // https 가 아닌 홉(넘겨주기 포함)으로는 가지 않는다 — 목록은 이 기기의 모든 쪽에 걸리는 규칙이다(중간에서 바꿔 치면 쪽을 막거나 숨긴다).
            HttpFetcher(route, httpsOnly = true).get(
                list.url,
                headersFor = {
                    buildMap {
                        put("User-Agent", AppUserAgent.of(app))
                        if (f.exists()) {
                            // 서버가 준 값을 그대로 되돌려 보내는 머리다 — 제어 글자가 든 값은 싣지 않는다(headerSafe: 실으면 플랫폼이 던진다).
                            headerSafe(list.etag)?.let { put("If-None-Match", it) }
                            headerSafe(list.lastModified)?.let { put("If-Modified-Since", it) }
                        }
                    }
                },
            ).use { r ->
                when (r.code) {
                    304 -> {
                        list.lastSuccess = System.currentTimeMillis()
                        list.error = null
                        debugLog("adblock list ${list.id} not modified")
                        false
                    }
                    200 -> {
                        val bytes = readList(r.body, MAX_LIST_BYTES)
                        val text = bytes.decodeToString()
                        if (!looksLikeFilterList(text)) throw IOException(ERR_NOT_A_LIST)
                        dir.mkdirs()
                        val out = AtomicFile(f)
                        val stream = out.startWrite()
                        try {
                            stream.write(bytes)
                            out.finishWrite(stream)
                        } catch (e: IOException) {
                            out.failWrite(stream)
                            throw e
                        }
                        list.etag = headerSafe(r.header("ETag"))
                        list.lastModified = headerSafe(r.header("Last-Modified"))
                        list.expiresMs = expiresOf(text)
                        list.lastSuccess = System.currentTimeMillis()
                        list.error = null
                        debugLog("adblock list ${list.id} ok ${bytes.size} bytes")
                        true
                    }
                    else -> {
                        list.error = NetErrors.describeStatus(r)
                        debugLog("adblock list ${list.id} failed HTTP ${r.code}")
                        false
                    }
                }
            }
        } catch (e: IOException) {
            list.error = NetErrors.describe(e)
            debugLog("adblock list ${list.id} failed ${e.javaClass.simpleName}")
            false
        } catch (e: RuntimeException) {
            // 틀린 주소·머리 따위로 플랫폼의 HTTP 가 던진 것 — 이 목록만 실패로 적고 나머지는 잇는다.
            list.error = ERR_NOT_FETCHED
            debugLog("adblock list ${list.id} failed ${e.javaClass.simpleName}")
            false
        }
    }

    /** 일꾼 스레드에서. 켠 목록의 글로 엔진을 다시 짓는다. */
    private fun rebuild() {
        busy = true
        try {
            rebuildEngine()
        } finally {
            // 무엇이 던져도 '짓는 중' 으로 남기지 않는다(남으면 못 받은 목록을 다시 받지 않는다 — retryMissing). 화면에도 알린다 — 던졌을 때
            // 알리지 않으면 화면은 '짓는 중' 을 본 채로 남는다.
            busy = false
            notifyChanged()
        }
    }

    /**
     * 켠 목록으로 엔진을 짓는다. **목록 하나가 메모리를 다 써도 앱이 죽지 않게**:
     * - 읽다 메모리가 모자라면(`OutOfMemoryError`) 한 번은 그대로 다시 읽는다(다른 스레드가 잠깐 많이 쥐었을 수 있다). 또 모자라면 이 목록 탓인지
     *   앞서 읽어 쥔 목록 탓인지 모르므로 [culprit] 이 고른 하나(사용자가 더한 목록 가운데 규칙이 가장 많은 것부터 — [ParsedList.weight])를 끄고
     *   까닭을 그 목록의 실패 글에 적는다. 앞서 읽은 것을 껐으면 놓고 이 목록을 다시 읽는다. 다 읽은 뒤 엔진을 짓다 모자라도 같다.
     * - 그 밖의 것(런타임 예외·`StackOverflowError`)은 같은 글이면 또 그러므로 읽던 그 목록을 끈다.
     * - 메모리 부족은 짓는 일꾼이 아닌 스레드(메인·WebView)에서 나 프로세스가 죽을 수도 있다 — 지을 때 무엇을 짓는지 적어 두고([K_BUILDING],
     *   동기로) 끝나면 지운다. 다음 프로세스가 앞 프로세스의 끝을 보고 판단한다([interruptedBuild]).
     * 끈 것은 그 자리에서 동기로 적는다([turnOff]) — 다음 목록을 읽다 죽어도 남게(사용자가 다시 켜면 다시 해 본다).
     */
    private fun rebuildEngine() {
        interruptedBuild()
        val parsed = ArrayList<Parsed>()
        val queue = ArrayDeque(lists.filter { it.enabled })
        var retry = true
        while (queue.isNotEmpty()) {
            val list = queue.removeFirst()
            if (!list.enabled) continue
            if (!isListUrl(list.url)) {
                list.error = ERR_NOT_HTTPS
                continue
            }
            val f = file(list)
            if (!f.exists()) continue
            val seen = list.toggles
            markBuilding(list.id)
            val p = try {
                FilterParser.parse(f.readText())
            } catch (e: IOException) {
                list.error = e.message
                continue
            } catch (e: OutOfMemoryError) {
                // 읽던 것은 버려져 메모리가 돌아온다. 한 번은 그대로 다시.
                if (retry) {
                    retry = false
                    queue.addFirst(list)
                    continue
                }
                retry = true
                val pool = parsed.map { it.list to it.seen } + (list to seen)
                val k = culprit(parsed.map { Candidate(it.list.builtin, it.parsed.weight) } + Candidate(list.builtin, estimate(list)))
                val (victim, victimSeen) = pool[k]
                turnOff(victim, victimSeen, ERR_TOO_HEAVY, e)
                if (victim !== list) {
                    parsed.removeAll { it.list === victim }
                    queue.addFirst(list)
                }
                continue
            } catch (e: Throwable) {
                // 스택이 모자랐거나 뜻밖의 것 — 같은 글이면 또 그런다. 읽던 이 목록 탓이다.
                turnOff(list, seen, ERR_UNREADABLE, e)
                continue
            }
            retry = true
            list.ruleCount = p.network.size + p.cosmetic.size
            parsed += Parsed(list, p, seen)
        }
        // 걸음 예산을 넘어 꺼진 정규식 규칙 — 디버그 기록에 규칙의 앞부분만(주소는 싣지 않는다). 요청 스레드에서 불린다.
        val onRegexOff = { rule: NetworkRule -> debugLog("adblock regex off ${ListRegex.preview(rule.text)}") }
        // 요청 하나의 정규식 걸음 합이 상한에 닿은 수(1·2·4… 번째에만).
        val onCapHit = { n: Long -> debugLog("adblock regex cap hit $n") }
        var built: AdBlocker? = null
        markBuilding(BUILDING_ENGINE)
        retry = true
        while (parsed.isNotEmpty()) {
            built = try {
                AdBlocker(parsed.map { it.parsed }, onRegexOff, onCapHit)
            } catch (e: Throwable) {
                if (e is OutOfMemoryError && retry) {
                    retry = false
                    continue
                }
                retry = true
                val k = culprit(parsed.map { Candidate(it.list.builtin, it.parsed.weight) })
                turnOff(parsed[k].list, parsed[k].seen, if (e is OutOfMemoryError) ERR_TOO_HEAVY else ERR_UNREADABLE, e)
                parsed.removeAt(k)
                continue
            }
            break
        }
        engine = built
        markBuilding(null)
        debugLog("adblock ready ${built?.networkRuleCount ?: 0} ${built?.cosmeticRuleCount ?: 0}")
    }

    /**
     * 아직 읽지 못한 목록의 무게 어림 — 주석·빈 줄이 아닌 줄 수. 한 줄씩 세어 메모리를 쥐지 않지만, 메모리가 모자란 자리에서 부르므로 무엇이
     * 던져도(`OutOfMemoryError` 포함) 앞서 센 규칙 수로 대신한다 — 여기서 던지면 짓기 밖으로 나가 엔진이 없는 채로 남는다.
     */
    private fun estimate(list: FilterList): Long = try {
        file(list).useLines { lines -> lines.count { it.isNotBlank() && !it.startsWith("!") }.toLong() }
    } catch (e: Throwable) {
        list.ruleCount.toLong()
    }

    /**
     * 짓는 것을 적는다 — 목록 id, 엔진([BUILDING_ENGINE]), 다 지었으면 null(표시와 잇달아 센 횟수를 지운다). 프로세스가 죽어도 남도록 동기로(일꾼
     * 스레드라 기다려도 된다). 적지 못하면(저장 공간 따위) 앞서 적은 표시가 남아 엉뚱한 목록을 탓하지 않게 표시를 지워 보고, 표시 없이 잇는다.
     */
    private fun markBuilding(what: String?) {
        val e = prefs.edit()
        if (what == null) {
            e.remove(K_BUILDING).remove(K_BUILDING_AT).remove(K_BUILDING_PID).remove(K_BUILD_STRIKES)
        } else {
            e.putString(K_BUILDING, what).putLong(K_BUILDING_AT, System.currentTimeMillis()).putInt(K_BUILDING_PID, Process.myPid())
        }
        if (!e.commit() && what != null) {
            prefs.edit().remove(K_BUILDING).remove(K_BUILDING_AT).remove(K_BUILDING_PID).commit()
            debugLog("adblock building mark failed")
        }
    }

    /**
     * 앞 프로세스가 엔진을 짓다 끝내지 못했는가. 표시를 적은 **그** 프로세스(pid)가 **크래시로** 끝났을 때만 센다([crashedWhileBuilding] — 잡히지
     * 않은 `OutOfMemoryError` 는 자바 크래시로 온다). 사용자가 밀어 닫았거나 시스템이 메모리를 거두려 죽인 것 따위는 목록 탓이 아니다 — 표시만
     * 지운다. 광고 차단을 부르지 않은 프로세스(내려받기 알림 따위 — 이 서비스는 처음 쓸 때 짓는다)가 사이에 끼어도 그것의 끝을 보지 않는다.
     * [BUILD_STRIKES] 번 잇달아 세면 그때 짓던 목록을 끈다 — **사용자가 더한 목록만**. 들어 있는 목록이었거나, 엔진 짓기였는데 사용자가 더한 목록이
     * 없으면 아무것도 끄지 않고 실패 글만 남긴다(들어 있는 목록을 이 어림으로 끄지 않는다). 끈 것을 적은 **뒤에** 표시를 지운다.
     */
    private fun interruptedBuild() {
        val what = prefs.getString(K_BUILDING, null) ?: return
        val since = prefs.getLong(K_BUILDING_AT, 0L)
        val pid = prefs.getInt(K_BUILDING_PID, 0)
        if (!crashedWhileBuilding(pastExits(pid), pid, app.applicationInfo.processName, since)) {
            prefs.edit().remove(K_BUILDING).remove(K_BUILDING_AT).remove(K_BUILDING_PID).remove(K_BUILD_STRIKES).commit()
            return
        }
        val strikes = prefs.getInt(K_BUILD_STRIKES, 0) + 1
        if (strikes < BUILD_STRIKES) {
            prefs.edit().putInt(K_BUILD_STRIKES, strikes).commit()
            return
        }
        val enabled = lists.filter { it.enabled && isListUrl(it.url) && file(it).exists() }
        val target = if (what == BUILDING_ENGINE) {
            val custom = enabled.filter { !it.builtin }
            custom.takeIf { it.isNotEmpty() }?.let { it[culprit(it.map { l -> Candidate(false, estimate(l)) })] }
        } else {
            enabled.firstOrNull { it.id == what && !it.builtin }
        }
        if (target != null) {
            turnOff(target, target.toggles, ERR_CRASHED_OFF, null)
        } else {
            val shown = if (what == BUILDING_ENGINE) enabled else enabled.filter { it.id == what }
            synchronized(stateLock) { shown.forEach { it.error = ERR_CRASHED } }
            saveLists(sync = true)
        }
        prefs.edit().remove(K_BUILDING).remove(K_BUILDING_AT).remove(K_BUILDING_PID).remove(K_BUILD_STRIKES).commit()
    }

    /** 그 pid 였던 이 앱의 지난 프로세스가 끝난 까닭(시스템의 고리 버퍼에 남은 것) — 묻지 못하거나 pid 를 모르면 빈 목록(세지 않는다). */
    private fun pastExits(pid: Int): List<PastExit> = if (pid <= 0) {
        emptyList()
    } else {
        try {
            app.getSystemService(ActivityManager::class.java)
                ?.getHistoricalProcessExitReasons(null, pid, 0)
                ?.map { PastExit(it.pid, it.processName, it.timestamp, it.reason) }
                .orEmpty()
        } catch (e: RuntimeException) {
            emptyList()
        }
    }

    /**
     * 목록 하나를 끈다 — 엔진에 넣지 못했다([reason] 은 실패 글, [e] 는 디버그 기록에 이름만 — 앞 프로세스가 짓다 죽은 것이면 null). [seen] 은 일꾼이
     * 그 목록을 볼 때의 [FilterList.toggles] — 그 사이 사용자가 켜거나 껐으면 그 뜻을 따라 끄지 않는다(바뀐 것은 그 일감이 다시 짓는다). 끄면
     * 바로 동기로 적는다 — 다음 목록을 읽다 프로세스가 죽어도 남게.
     */
    private fun turnOff(list: FilterList, seen: Int, reason: String, e: Throwable?) {
        synchronized(stateLock) {
            if (list.toggles != seen) return
            list.enabled = false
            list.error = reason
        }
        saveLists(sync = true)
        debugLog("adblock list ${list.id} off ${e?.javaClass?.simpleName ?: "interrupted"}")
    }

    private fun file(list: FilterList) = File(dir, "${list.id}.txt")

    private fun isUnmetered(): Boolean {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    /** 하루 한 번의 갱신 일감을 건다 — 이미 걸려 있으면 그대로 둔다(다시 걸면 주기가 처음부터 다시 센다). */
    private fun schedule(replace: Boolean = false) {
        val scheduler = app.getSystemService(JobScheduler::class.java) ?: return
        if (!replace && scheduler.getPendingJob(JOB_ID) != null) return
        val job = JobInfo.Builder(JOB_ID, ComponentName(app, AdBlockUpdateJob::class.java))
            .setPeriodic(DAY_MS)
            .setRequiredNetworkType(if (wifiOnly) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY)
            .build()
        scheduler.schedule(job)
    }

    private fun notifyChanged() {
        main.post { listeners.forEach { it.onChanged() } }
    }

    // ── 설정 파일 ──────────────────────────────────────────────────────────────────────────────────────────────

    private fun loadLists(): List<FilterList> {
        val saved = HashMap<String, JSONObject>()
        val customs = ArrayList<FilterList>()
        try {
            val array = JSONArray(prefs.getString(K_LISTS, "[]"))
            for (i in 0 until array.length()) {
                val o = array.getJSONObject(i)
                saved[o.getString("id")] = o
                if (!o.optBoolean("builtin")) customs += FilterList(o.getString("id"), o.optString("title"), o.getString("url"), builtin = false)
            }
        } catch (e: org.json.JSONException) {
            // 깨졌다 — 기본값으로.
        }
        val all = BUILTIN.map { (id, title, url) -> FilterList(id, title, url, builtin = true) } + customs
        // 기본으로 켜는 목록이 넷이 되기 전에 깔린 앱은 EasyList 하나만 켜 두었으므로 한 번 켜 준다.
        val migrate = !prefs.getBoolean(K_DEFAULTS_V2, false)
        for (l in all) {
            val o = saved[l.id]
            l.enabled = if (migrate && l.builtin && l.id in DEFAULT_ON) true else o?.optBoolean("enabled") ?: (l.id in DEFAULT_ON)
            if (o != null) {
                l.lastSuccess = o.optLong("lastSuccess")
                l.lastCheck = o.optLong("lastCheck")
                l.etag = o.optString("etag").ifEmpty { null }
                l.lastModified = o.optString("lastModified").ifEmpty { null }
                l.expiresMs = o.optLong("expiresMs", DEFAULT_EXPIRES_MS)
                l.ruleCount = o.optInt("ruleCount")
                l.error = o.optString("error").ifEmpty { null }
            }
        }
        return all
    }

    /** 목록을 적는다 — [sync] 면 디스크에 닿을 때까지 기다리고 그 성패를 돌려준다(일꾼에서만). */
    @Synchronized
    private fun saveLists(sync: Boolean = false): Boolean {
        val array = JSONArray()
        for (l in lists.toList()) {
            array.put(
                JSONObject()
                    .put("id", l.id).put("title", l.title).put("url", l.url).put("builtin", l.builtin).put("enabled", l.enabled)
                    .put("lastSuccess", l.lastSuccess).put("lastCheck", l.lastCheck).put("etag", l.etag ?: "")
                    .put("lastModified", l.lastModified ?: "").put("expiresMs", l.expiresMs).put("ruleCount", l.ruleCount)
                    .put("error", l.error ?: ""),
            )
        }
        val e = prefs.edit().putString(K_LISTS, array.toString())
        if (sync) return e.commit()
        e.apply()
        return true
    }

    private fun debugLog(message: String) {
        if (BuildConfig.DEBUG) Log.i("WebUI", message)
    }

    companion object {
        private const val K_ENABLED = "enabled"
        private const val K_WIFI_ONLY = "wifi_only"
        private const val K_LISTS = "lists"
        private const val K_ALLOWED = "allowed_sites"
        private const val K_DEFAULTS_V2 = "defaults_v2"
        private const val K_BUILDING = "building"
        private const val K_BUILDING_AT = "building_at"
        private const val K_BUILDING_PID = "building_pid"
        private const val K_BUILD_STRIKES = "building_strikes"
        private const val BUILDING_ENGINE = "#engine"

        /** 짓다 크래시로 끝난 것을 이만큼 잇달아 보면 그 목록을 끈다([interruptedBuild] — 한 번은 목록과 무관한 크래시일 수 있다). */
        private const val BUILD_STRIKES = 2
        private const val JOB_ID = 4201
        private const val DAY_MS = 24 * 60 * 60 * 1000L
        const val DEFAULT_EXPIRES_MS = 4 * DAY_MS
        private const val MIN_EXPIRES_MS = DAY_MS
        private const val MAX_EXPIRES_MS = 7 * DAY_MS
        private const val MAX_LIST_BYTES = 16 * 1024 * 1024
        private const val RETRY_GAP_MS = 60_000L
        const val ERR_NOT_A_LIST = "광고 목록이 아닙니다"
        const val ERR_NOT_FETCHED = "받지 못했습니다"
        const val ERR_TOO_HEAVY = "목록이 너무 커서 읽지 못해 껐습니다"
        const val ERR_UNREADABLE = "목록을 읽다 오류가 나 껐습니다"
        const val ERR_CRASHED_OFF = "읽는 동안 앱이 잇달아 멈춰 껐습니다"
        const val ERR_CRASHED = "읽는 동안 앱이 잇달아 멈췄습니다"

        /** 엔진을 짓다 생긴 실패 글 — 사용자가 다시 켜면 지운다. */
        private val BUILD_ERRORS = setOf(ERR_TOO_HEAVY, ERR_UNREADABLE, ERR_CRASHED_OFF, ERR_CRASHED)
        const val ERR_NOT_HTTPS = "https 주소가 아니라 받지 않습니다 — 빼고 https 주소로 다시 더하세요"

        /** 목록으로 받는 주소인가 — https 만(목록은 모든 쪽에 걸리는 규칙이라 평문으로 받으면 중간에서 바꿔 칠 수 있다). */
        internal fun isListUrl(url: String): Boolean = url.startsWith("https://", ignoreCase = true) && url.length > "https://".length

        /**
         * 엔진을 짓다 메모리가 모자랐을 때 끌 목록 — 사용자가 더한 목록 가운데 가장 무거운 것(규칙 수 + 정규식 명령 수), 없으면 들어 있는 목록
         * 가운데 가장 무거운 것. 들어 있는 넷은 함께 지어도 수십 MB 라 사용자가 더한 목록이 먼저 의심스럽다. [lists] 는 비어 있지 않다.
         */
        internal fun culprit(lists: List<Candidate>): Int {
            val custom = lists.indices.filter { !lists[it].builtin }
            val pool = custom.ifEmpty { lists.indices.toList() }
            return pool.maxBy { lists[it].weight }
        }

        /**
         * 표시를 적은 프로세스([pid] — 이 앱의 주 프로세스 [process])가 [since](표시를 적은 때 — 벽시계 ms) 뒤에 크래시로 끝났는가. 주 프로세스는
         * 한 번에 하나라 그 프로세스의 끝은 하나다 — 그 뒤에 뜬 다른 프로세스의 끝을 보지 않게 pid 로 맞춘다(pid 가 다시 쓰여도 [since] 와 이름이
         * 거른다). 자바 크래시(잡히지 않은 예외 — `OutOfMemoryError` 가 여기다)와 네이티브 크래시만 센다. `REASON_SIGNALED` 는 세지 않는다 —
         * 낮은 메모리 킬러를 따로 알리지 못하는 기기의 것과 가를 수 없다. 기록이 없으면 세지 않는다.
         */
        internal fun crashedWhileBuilding(exits: List<PastExit>, pid: Int, process: String, since: Long): Boolean {
            val exit = exits.filter { it.pid == pid && it.process == process && it.timestamp >= since }.minByOrNull { it.timestamp } ?: return false
            return exit.reason == ApplicationExitInfo.REASON_CRASH || exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE
        }

        /**
         * 요청 머리에 실어도 되는 값인가 — 제어 글자(U+0000–001F·U+007F)가 들었으면 null. 안드로이드의 `setRequestProperty` 는 그런 값에
         * IllegalArgumentException 을 던진다(탭만 받는다 — 탭이 든 값도 여기서는 버린다). 서버가 준 `ETag`·`Last-Modified` 를 그대로 되돌려 보내므로
         * 목록 서버 하나가 다음 갱신 때마다 예외를 내게 할 수 있었다.
         */
        internal fun headerSafe(value: String?): String? = value?.takeIf { v -> v.none { it < ' ' || it == '\u007f' } }

        /**
         * 들어 있는 목록(주소는 목록이 스스로 밝힌 내려받기 주소). **넷 모두 기본으로 켠다**(사용자 결정 — 꾸준히 갱신되는
         * 목록만). 'Wi-Fi 에서만' 은 정하지 않아 꺼 둔다. List-KR·filterslists-KO 는 주소를 확인하지 못해 넣지 않았다(사용자가 주소로 더할 수 있다).
         */
        private val BUILTIN = listOf(
            Triple("easylist", "EasyList", "https://easylist.to/easylist/easylist.txt"),
            Triple("easyprivacy", "EasyPrivacy(추적 막기)", "https://easylist.to/easylist/easyprivacy.txt"),
            Triple("youslist", "YousList(한국어)", "https://raw.githubusercontent.com/yous/YousList/master/youslist.txt"),
            Triple("ubo-filters", "uBlock filters", "https://ublockorigin.github.io/uAssets/filters/filters.txt"),
        )
        private val DEFAULT_ON = setOf("easylist", "easyprivacy", "youslist", "ubo-filters")

        /** 목록의 `! Expires: 4 days` / `12 hours` — 하루~일주일로 묶는다. 없으면 나흘. */
        internal fun expiresOf(text: String): Long {
            val m = Regex("""^!\s*Expires:\s*(\d+)\s*(day|hour)""", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
                .find(text.take(4096)) ?: return DEFAULT_EXPIRES_MS
            val n = m.groupValues[1].toLongOrNull() ?: return DEFAULT_EXPIRES_MS
            val ms = if (m.groupValues[2].lowercase().startsWith("hour")) n * 60 * 60 * 1000 else n * DAY_MS
            return ms.coerceIn(MIN_EXPIRES_MS, MAX_EXPIRES_MS)
        }

        /** 받은 것이 광고 목록처럼 보이는가 — 로그인 쪽·오류 쪽 HTML 을 목록으로 쓰지 않게. */
        internal fun looksLikeFilterList(text: String): Boolean {
            val head = text.take(2048).trimStart()
            if (head.startsWith("<")) return false
            return head.startsWith("[Adblock") || head.startsWith("!") || text.lineSequence().take(200).any {
                it.startsWith("||") || it.contains("##") || it.startsWith("0.0.0.0 ") || it.startsWith("127.0.0.1 ")
            }
        }

        /** 목록의 몸 — [limit] 바이트까지([Streams.readAll]). 넘으면 이 화면의 글('목록이 너무 큽니다')로 — 목록의 실패 글에 그대로 남는다. */
        private fun readList(input: java.io.InputStream, limit: Int): ByteArray = try {
            Streams.readAll(input, limit)
        } catch (e: Streams.TooLarge) {
            throw IOException("목록이 너무 큽니다")
        }
    }
}
