package io.github.donggi.iroirobrowser.netspeed

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.TrafficStats
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import io.github.donggi.iroirobrowser.R
import io.github.donggi.iroirobrowser.core.NetSpeed
import io.github.donggi.iroirobrowser.settings.SettingsActivity

/**
 * 네트워크 속도 표시 — 상태 표시줄 아이콘(받은 것 + 보낸 것의 합)과 알림(내려받기·올리기, 데이터·Wi-Fi 로 나눠)으로 **폰 전체**의 속도를 1초마다
 * 보인다(사용자 결정 2026-12-12 — 기본 켬, 재부팅 뒤 저절로 켜지 않는다).
 *
 * **무엇을 세나** — 인터넷으로 나가는 망(VPN 이 아닌, 인터넷 능력이 있는 망 — 셀룰러·Wi-Fi·이더넷)의 인터페이스마다 `TrafficStats.getRxBytes(이름)`·
 * `getTxBytes(이름)`(API 31)를 더한다. 그래서 **테더링이 두 번 세어지지 않는다** — 손님의 트래픽은 Wi-Fi Direct·핫스팟·USB 쪽 인터페이스로 들어와
 * 셀룰러로 나가는데, 앞의 것은 망이 아니라 세지 않는다. VPN 도 그 아래 망에서 한 번만 센다. **464XLAT**(IPv6 전용 셀룰러 — 망에 NAT64 접두가 있다)이면
 * clatd 의 인터페이스 `v4-<바탕>` 도 더한다 — 바탕 인터페이스의 셈은 clatd 가 옮긴 IPv4 를 빼고 센다(AOSP `netd.c` 의 BPF 셈 — 소스로 읽은 것, 기기에서
 * 재지 않았다). 그 인터페이스가 없거나 아직이면 0 으로 친다(-1 이면 뺀다). 망 알림을 받지 못했거나 바탕 인터페이스를 셀 수 없으면(-1) 폰 전체의 누적
 * (`getTotalRxBytes` — 테더링을 두 번 센다)으로 물러선다. 인터페이스 이름이 없는 망은 빠진다.
 *
 * **따로 된 프로세스 `:netspeed`** — 늘 떠 있는 포그라운드 서비스라, 주 프로세스에 두면 브라우저의 WebView·탭이 그 우선순위로 메모리에 붙들린다.
 * 이 소스는 브라우저의 것(WebApp·설정·WebView)을 부르지 않는다(`NetSpeedWiringTest`). 켜고 끄는 것은 브라우저가 한다([sync]) — 이 서비스는 설정을
 * 읽지 않는다: 떠 있으면 켜진 것이다(끄면 [sync] 가 멈춰 sticky 로 다시 서지 않는다). 알림 권한·앱의 알림·이 채널이 꺼져 있으면(보이지 않는 알림) 스스로
 * 멈춘다([canShow] — 다시 켜면 브라우저를 열 때 선다).
 *
 * **화면이 꺼진 동안은 세지 않는다** — 볼 사람이 없다(깨우지 않는다). 켜지면 기준부터 다시 잡는다.
 */
class NetSpeedService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val meter = NetSpeed.Meter()
    private lateinit var connectivity: ConnectivityManager
    private lateinit var notifications: NotificationManager

    /** 인터넷으로 나가는 망 — 망마다의 인터페이스 이름과 종류(메인 스레드에서만 — 망 알림을 이 핸들러로 받는다). */
    private val links = HashMap<Network, Link>()
    private val kinds = HashMap<Network, Kind>()

    private var ticking = false
    private var lastShown: Shown? = null
    private var iconCache: Pair<NetSpeed.Reading, Icon>? = null
    private var registered = false
    private var lastStartId = 0
    private var ticks = 0

    private enum class Kind { CELLULAR, WIFI, OTHER }

    /** 망의 바탕 인터페이스와, 464XLAT 이면 clatd 의 인터페이스(`v4-<바탕>`). */
    private data class Link(val iface: String, val clat: String?)

    /** 알림에 보인 것 — 바뀔 때만 다시 올린다. */
    private data class Shown(val icon: NetSpeed.Reading, val title: String, val text: String)

    private val tick = object : Runnable {
        override fun run() {
            if (!ticking) return
            // 보이지 않는 알림을 위해 돌지 않는다 — 채널·앱의 알림을 끄면 몇 초 안에 멈춘다.
            if (++ticks % CHECK_EVERY == 0 && !canShow(this@NetSpeedService)) {
                Log.i(TAG, "알림이 꺼져 멈춘다")
                // 셈부터 세운다 — 그새 온 시작 요청 때문에 멈추지 못하면 그 요청이 셈을 다시 연다(ticking 이 남으면 열지 못했다).
                stopTicking()
                stopSelf(lastStartId)
                return
            }
            sampleAndShow()
            handler.postDelayed(this, TICK_MS)
        }
    }

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON -> startTicking()
                Intent.ACTION_SCREEN_OFF -> {
                    stopTicking()
                    // 켤 때 꺼지기 전의 속도가 잠깐 남지 않게.
                    show(shown(NetSpeed.Rate.ZERO, emptyMap(), connected = true))
                }
            }
        }
    }

    private val networks = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            kinds[network] = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Kind.CELLULAR
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Kind.WIFI
                else -> Kind.OTHER
            }
        }

        override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
            // 바탕 인터페이스, 그리고 NAT64 접두가 있으면(464XLAT) clatd 의 v4-<바탕> — 맨 위 KDoc.
            val iface = lp.interfaceName
            if (iface.isNullOrEmpty()) {
                links.remove(network)
            } else {
                links[network] = Link(iface, if (lp.nat64Prefix != null) CLAT_PREFIX + iface else null)
            }
        }

        override fun onLost(network: Network) {
            links.remove(network)
            kinds.remove(network)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        connectivity = getSystemService(ConnectivityManager::class.java)
        notifications = getSystemService(NotificationManager::class.java)
        ensureChannel(this)
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        try {
            connectivity.registerNetworkCallback(request, networks, handler)
            registered = true
        } catch (e: RuntimeException) {
            // 망 알림을 받지 못하면 폰 전체의 누적으로 물러선다(테더링을 두 번 센다).
            Log.w(TAG, "망 알림을 받지 못했다: ${e.javaClass.simpleName}")
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        registerReceiver(screen, filter, RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        // 끄기([stop]) — 보통 시작(`startService`)으로 와서 포그라운드에 서지 않고 멈춘다. 앞서 온 `startForegroundService` 는 차례대로 먼저
        // 처리돼(포그라운드에 섰다) 이 번호로 멈추면 함께 끝난다 — `stopService` 가 그 사이에 끼면 시스템이 앱을 죽인다(아래 [stop]).
        if (intent?.action == ACTION_STOP) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // 시작 요청마다 곧바로 포그라운드에 선다(CLAUDE.md '함정' 의 '포그라운드 서비스의 차례'). 시스템이 막으면(뒤에서 시작하기 제한 — sticky
        // 재시작 등) 앱을 죽이지 않고 멈춘다 — 다음에 브라우저를 열면 다시 선다. 멈출 때는 이 요청의 번호로(뒤에 온 요청을 끌어내리지 않게).
        try {
            startForeground(NOTICE_ID, build(lastShown ?: idle()), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } catch (e: IllegalStateException) {
            Log.w(TAG, "포그라운드로 서지 못했다: ${e.javaClass.simpleName}")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // sticky 로 다시 섰는데 그사이 알림을 껐으면 — 포그라운드에 선 뒤에 멈춘다(차례).
        if (!canShow(this)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (getSystemService(PowerManager::class.java).isInteractive) startTicking()
        return START_STICKY
    }

    override fun onDestroy() {
        stopTicking()
        if (registered) {
            try {
                connectivity.unregisterNetworkCallback(networks)
            } catch (_: IllegalArgumentException) {
            }
        }
        unregisterReceiver(screen)
        // 포그라운드에 서지 못한 채 잠깐 뜬 사이(끄기 요청·막힌 시작) 화면이 꺼져 올린 알림이 남지 않게.
        notifications.cancel(NOTICE_ID)
        super.onDestroy()
    }

    private fun startTicking() {
        if (ticking) return
        ticking = true
        meter.reset()
        handler.post(tick)
    }

    private fun stopTicking() {
        ticking = false
        handler.removeCallbacks(tick)
    }

    /** 누적을 읽어 속도를 셈하고, 보일 것이 바뀌었으면 알림을 다시 올린다. 처음 표본은 기준만 잡는다. */
    private fun sampleAndShow() {
        val counters = HashMap<String, NetSpeed.Counter>()
        val kindOf = HashMap<String, Kind>()
        // 망 알림을 받는다면 인터넷으로 나가는 망의 인터페이스만 — 그런 망이 없으면 비어 0 이다('연결 없음'). 하나라도 셀 수 없으면 물러선다.
        var perInterface = registered
        if (registered) {
            for ((network, link) in links) {
                if (link.iface in counters) continue
                val rx = TrafficStats.getRxBytes(link.iface)
                val tx = TrafficStats.getTxBytes(link.iface)
                if (rx < 0 || tx < 0) {
                    perInterface = false
                    break
                }
                val kind = kinds[network] ?: Kind.OTHER
                counters[link.iface] = NetSpeed.Counter(rx, tx)
                kindOf[link.iface] = kind
                // clatd 의 인터페이스 — 없거나 아직이면 0·-1 이다(-1 은 뺀다. 서면 Meter 가 기준부터 잡는다).
                val clat = link.clat ?: continue
                val crx = TrafficStats.getRxBytes(clat)
                val ctx = TrafficStats.getTxBytes(clat)
                if (crx >= 0 && ctx >= 0) {
                    counters[clat] = NetSpeed.Counter(crx, ctx)
                    kindOf[clat] = kind
                }
            }
        }
        if (!perInterface) {
            counters.clear()
            kindOf.clear()
            val rx = TrafficStats.getTotalRxBytes()
            val tx = TrafficStats.getTotalTxBytes()
            if (rx >= 0 && tx >= 0) counters[TOTAL] = NetSpeed.Counter(rx, tx)
        }
        val rates = meter.sample(SystemClock.elapsedRealtime(), counters) ?: return
        var all = NetSpeed.Rate.ZERO
        val byKind = sortedMapOf<Kind, NetSpeed.Rate>()
        for ((key, rate) in rates) {
            all += rate
            val kind = kindOf[key] ?: continue
            byKind[kind] = (byKind[kind] ?: NetSpeed.Rate.ZERO) + rate
        }
        show(shown(all, byKind, connected = !perInterface || links.isNotEmpty()))
    }

    private fun shown(all: NetSpeed.Rate, byKind: Map<Kind, NetSpeed.Rate>, connected: Boolean): Shown {
        val title = getString(R.string.netspeed_title, NetSpeed.format(all.rx).toString(), NetSpeed.format(all.tx).toString())
        val text = when {
            !connected -> getString(R.string.netspeed_no_network)
            else -> byKind.entries.joinToString(" · ") { (kind, r) ->
                getString(R.string.netspeed_part, label(kind), NetSpeed.format(r.rx).toString(), NetSpeed.format(r.tx).toString())
            }
        }
        return Shown(NetSpeed.format(all.total), title, text)
    }

    private fun label(kind: Kind): String = getString(
        when (kind) {
            Kind.CELLULAR -> R.string.netspeed_cellular
            Kind.WIFI -> R.string.netspeed_wifi
            Kind.OTHER -> R.string.netspeed_other
        },
    )

    private fun idle(): Shown = Shown(NetSpeed.format(0), getString(R.string.netspeed_channel), "")

    private fun show(next: Shown) {
        if (next == lastShown) return
        lastShown = next
        notifications.notify(NOTICE_ID, build(next))
    }

    private fun build(s: Shown): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(icon(s.icon))
            .setContentTitle(s.title)
            .setContentText(s.text.ifEmpty { null })
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setLocalOnly(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    /** 상태 표시줄 아이콘 — 수(위)와 단위(아래)를 흰 글자로. 시스템은 알파만 본다(색은 상태 표시줄이 입힌다). 같은 값이면 앞의 것을 쓴다. */
    private fun icon(reading: NetSpeed.Reading): Icon {
        iconCache?.let { (r, i) -> if (r == reading) return i }
        val bitmap = Bitmap.createBitmap(ICON_PX, ICON_PX, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        }
        drawFitted(canvas, paint, reading.number, size = ICON_PX * 0.58f, baseline = ICON_PX * 0.54f)
        drawFitted(canvas, paint, reading.unit, size = ICON_PX * 0.36f, baseline = ICON_PX * 0.94f)
        return Icon.createWithBitmap(bitmap).also { iconCache = reading to it }
    }

    /** 폭을 넘으면 글자를 가로로만 줄인다(높이는 그대로 — 두 줄의 자리가 흔들리지 않게). */
    private fun drawFitted(canvas: Canvas, paint: Paint, text: String, size: Float, baseline: Float) {
        paint.textSize = size
        paint.textScaleX = 1f
        val width = paint.measureText(text)
        if (width > ICON_PX) paint.textScaleX = ICON_PX / width
        canvas.drawText(text, ICON_PX / 2f, baseline, paint)
    }

    companion object {
        private const val TAG = "WebNetSpeed"
        private const val CHANNEL = "netspeed"
        const val NOTICE_ID = 6
        private const val TICK_MS = 1_000L

        /** 아이콘 비트맵의 한 변(px) — 상태 표시줄 아이콘 24dp 의 xxxhdpi. 시스템이 그 기기의 크기로 줄인다. */
        private const val ICON_PX = 96

        /** clatd 가 464XLAT 의 IPv4 를 내는 인터페이스 이름의 앞머리(AOSP clatd 의 관례). */
        private const val CLAT_PREFIX = "v4-"

        /** 알림을 볼 수 있는지 몇 번의 셈마다 볼지(1초마다 — 5초). */
        private const val CHECK_EVERY = 5

        private const val ACTION_STOP = "io.github.donggi.iroirobrowser.netspeed.STOP"

        /** 물러선 셈(폰 전체의 누적)의 열쇠 — 인터페이스 이름과 겹치지 않는다. */
        private const val TOTAL = "*total"

        /**
         * 채널 — 중요도 '기본'(소리·진동은 끈다). '낮음' 이면 조용한 알림이라 상태 표시줄에 아이콘을 숨기는 기기가 있다(조용한 알림의 아이콘
         * 숨기기). 처음 만들 때만 정해지고 그 뒤는 사용자의 몫이다.
         */
        fun ensureChannel(context: Context) {
            val channel = NotificationChannel(CHANNEL, context.getString(R.string.netspeed_channel), NotificationManager.IMPORTANCE_DEFAULT).apply {
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }

        /**
         * 설정을 따라 켜거나 끈다 — 브라우저 화면이 앞에 올 때·설정의 스위치·알림 권한의 답에서. 알림 권한이 없으면 세우지 않는다(보이지 않는
         * 알림을 위해 늘 떠 있을 까닭이 없다). 시스템이 막으면 앱을 죽이지 않는다.
         */
        fun sync(context: Context, enabled: Boolean) {
            val intent = Intent(context, NetSpeedService::class.java)
            if (!enabled || !canShow(context)) {
                context.stopService(intent)
                return
            }
            try {
                context.startForegroundService(intent)
            } catch (e: IllegalStateException) {
                Log.w(TAG, "서비스를 세우지 못했다: ${e.javaClass.simpleName}")
            }
        }

        /**
         * 끈다 — 설정의 스위치에서(방금 [sync] 로 세웠을 수 있다). `stopService` 가 앞선 `startForegroundService` 의 `startForeground` 보다 먼저
         * 닿으면 시스템이 앱을 죽이므로, 끄기도 시작 요청으로 보내 차례를 지킨다. 앞에 있는 화면에서만 부른다(뒤에서는 서비스를 시작할 수 없다).
         */
        fun stop(context: Context) {
            try {
                context.startService(Intent(context, NetSpeedService::class.java).setAction(ACTION_STOP))
            } catch (e: IllegalStateException) {
                context.stopService(Intent(context, NetSpeedService::class.java))
            }
        }

        /** 알림이 보일 수 있는가 — 알림 권한, 앱의 알림, 이 채널(아직 없으면 볼 수 있는 것으로). */
        fun canShow(context: Context): Boolean {
            if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
            val manager = context.getSystemService(NotificationManager::class.java)
            if (!manager.areNotificationsEnabled()) return false
            val channel = manager.getNotificationChannel(CHANNEL) ?: return true
            return channel.importance != NotificationManager.IMPORTANCE_NONE
        }

        /** 이 채널의 시스템 설정 화면(채널을 처음 만든다). */
        fun channelSettings(context: Context): Intent {
            ensureChannel(context)
            return Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID, CHANNEL)
        }
    }
}
