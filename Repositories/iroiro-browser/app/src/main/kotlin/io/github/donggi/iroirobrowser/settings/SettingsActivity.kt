package io.github.donggi.iroirobrowser.settings

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewDatabase
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import androidx.webkit.WebStorageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.github.donggi.iroirobrowser.BuildConfig
import io.github.donggi.iroirobrowser.R
import io.github.donggi.iroirobrowser.WebApp
import io.github.donggi.iroirobrowser.adblock.AdBlockActivity
import io.github.donggi.iroirobrowser.core.Bypass
import io.github.donggi.iroirobrowser.core.LiveTabs
import io.github.donggi.iroirobrowser.core.ProxySettings
import io.github.donggi.iroirobrowser.core.Retention
import io.github.donggi.iroirobrowser.netspeed.NetSpeedService
import io.github.donggi.iroirobrowser.setup.SetupBundle
import io.github.donggi.iroirobrowser.setup.SetupFiles
import io.github.donggi.iroirobrowser.sites.SiteDataActivity
import io.github.donggi.iroirobrowser.ui.Ui

/**
 * 설정 — 프록시(호스트·포트·계정·예외·출구 확인 주소), 광고 차단, 화면, 사이트별 데이터·사용 기록 지우기·보관 기간, 팝업, 정보(검색은 Google 고정이라
 * 고르는 칸이 없다). **프록시를 켜고 끄는 것은 브라우저 화면 왼쪽 위의 스위치뿐이다**(사용자 지정 — 같은 단추를 다른 곳에 두지 않는다). 여기서는 어느 프록시로 나갈지만 정한다.
 *
 * 비밀번호 칸은 비워 두면 저장된 비밀번호를 그대로 둔다(다시 칠 필요가 없게). 화면 상태 저장에서 빠진다(`isSaveEnabled = false`).
 * 저장하면 길이 바뀌었을 때만 중계를 새로 세우고(새 세션 계정) WebView 의 길을 다시 걸고 출구를 다시 본다
 * ([io.github.donggi.iroirobrowser.proxy.NetworkPath.update] — 길이 그대로면 저장만 한다). 바꾸고 저장하지 않은 채 나가면 묻는다.
 */
@Suppress("DEPRECATION") // Switch: 플랫폼 위젯을 쓴다(새 의존 없이)
class SettingsActivity : Activity() {

    private lateinit var app: WebApp
    private lateinit var host: EditText
    private lateinit var port: EditText
    private lateinit var user: EditText
    private lateinit var password: EditText
    private lateinit var bypassHosts: EditText
    private lateinit var bypassCidrs: EditText
    private lateinit var privateNetworks: Switch
    private lateinit var simpleHostnames: Switch
    private lateinit var exitUrl: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = WebApp.of(this)
        val s = app.network.settings
        val scroll = ScrollView(this)
        Ui.edgeToEdge(this, scroll)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, Ui.dp(context, 32))
        }
        scroll.addView(column)
        column.addView(Ui.header(this, getString(R.string.settings)) { leave() })

        section(column, R.string.settings_proxy)
        note(column, R.string.settings_proxy_switch_note)
        host = field(column, R.string.settings_host, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI, s.host)
        port = field(column, R.string.settings_port, InputType.TYPE_CLASS_NUMBER, s.port.toString())
        user = field(column, R.string.settings_user, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, s.user)
        password = field(column, if (s.password.isEmpty()) R.string.settings_password else R.string.settings_password_keep,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, "").apply { isSaveEnabled = false }
        val show = CheckBox(this).apply {
            text = getString(R.string.settings_show_password)
            setOnCheckedChangeListener { _, on ->
                password.inputType = InputType.TYPE_CLASS_TEXT or
                    (if (on) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else InputType.TYPE_TEXT_VARIATION_PASSWORD)
                password.setSelection(password.text.length)
            }
        }
        column.addView(padded(show))
        // 프록시 서버를 세우는 스크립트와 설명(README)을 zip 하나로 '내려받기' 에(CLAUDE.md '설정 파일 zip').
        column.addView(padded(Button(this).apply {
            text = getString(R.string.setup_server_files)
            setOnClickListener { SetupFiles.save(this@SettingsActivity, SetupBundle.PROXY_SERVER) }
        }))

        section(column, R.string.settings_bypass)
        note(column, R.string.settings_bypass_note)
        bypassHosts = field(column, R.string.settings_bypass_hosts, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            s.bypass.hosts.joinToString("\n"), multiLine = true)
        bypassCidrs = field(column, R.string.settings_bypass_cidrs, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            s.bypass.cidrs.joinToString("\n"), multiLine = true)
        privateNetworks = Switch(this).apply {
            text = getString(R.string.settings_bypass_private)
            isChecked = s.bypass.privateNetworks
        }
        column.addView(padded(privateNetworks))
        simpleHostnames = Switch(this).apply {
            text = getString(R.string.settings_bypass_simple)
            isChecked = s.bypass.simpleHostnames
        }
        column.addView(padded(simpleHostnames))

        section(column, R.string.settings_exit)
        note(column, R.string.settings_exit_note)
        exitUrl = field(column, R.string.settings_exit_url, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI, s.exitCheckUrl)

        column.addView(padded(Button(this).apply {
            text = getString(R.string.settings_save)
            setOnClickListener { save() }
        }))

        section(column, R.string.adblock)
        val ads = app.adblock
        note(column, 0, if (ads.enabled) getString(R.string.settings_adblock_on, ads.lists.count { it.enabled }) else getString(R.string.settings_adblock_off))
        column.addView(padded(Button(this).apply {
            text = getString(R.string.settings_adblock_open)
            setOnClickListener { startActivity(Intent(this@SettingsActivity, AdBlockActivity::class.java)) }
        }))

        // 전체 화면 — 고르는 즉시 저장한다('저장' 단추를 기다리지 않는다). 브라우저 화면은 돌아갈 때(onResume) 읽는다.
        // 설명은 스위치 아래에 둔다 — 위에 두면 '전체 화면' 바로 밑의 '항상 확대 허용' 설명이 전체 화면의 것으로 읽힌다.
        section(column, R.string.settings_display)
        column.addView(padded(Switch(this).apply {
            text = getString(R.string.settings_fullscreen)
            isChecked = app.settings.fullscreen
            setOnCheckedChangeListener { _, on -> app.settings.fullscreen = on }
        }))
        note(column, R.string.settings_fullscreen_note)
        // 항상 확대 허용 — 같은 까닭으로 곧바로 저장한다. 브라우저 화면은 돌아갈 때(onResume) 열린 탭에 걸거나 걷는다.
        column.addView(padded(Switch(this).apply {
            text = getString(R.string.settings_force_zoom)
            isChecked = app.settings.forceZoom
            setOnCheckedChangeListener { _, on -> app.settings.forceZoom = on }
        }))
        note(column, R.string.settings_force_zoom_note)
        // 네트워크 속도 표시 — 곧바로 저장하고 서비스를 세우거나 멈춘다. 켤 때 알림 권한이 없으면 묻고(답이 오면 세운다), 앱의 알림이나 이 채널이
        // 꺼져 있으면 그 설정 화면으로 보낸다(돌아오면 브라우저 화면이 세운다).
        column.addView(padded(Switch(this).apply {
            text = getString(R.string.settings_netspeed)
            isChecked = app.settings.netSpeed
            setOnCheckedChangeListener { _, on ->
                app.settings.netSpeed = on
                val allowed = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                when {
                    !on -> NetSpeedService.stop(this@SettingsActivity)
                    !allowed -> requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
                    !NetSpeedService.canShow(this@SettingsActivity) -> openNotificationSettings(
                        if (getSystemService(NotificationManager::class.java).areNotificationsEnabled()) {
                            NetSpeedService.channelSettings(this@SettingsActivity)
                        } else {
                            appNotificationSettings()
                        },
                    )
                    else -> NetSpeedService.sync(this@SettingsActivity, true)
                }
            }
        }))
        note(column, R.string.settings_netspeed_note)
        // 살아 있는 탭의 수 — 고르는 즉시 저장한다. 줄이면 브라우저 화면으로 돌아갈 때(onResume) 넘는 탭을 접는다.
        choiceButton(
            column, R.string.settings_live_tabs_title, LiveTabs.CHOICES,
            text = { getString(R.string.settings_live_tabs, it) }, label = { getString(R.string.settings_live_tabs_choice, it) },
            get = { app.settings.liveTabs }, set = { app.settings.liveTabs = it },
        )
        note(column, R.string.settings_live_tabs_note)

        section(column, R.string.settings_data)
        // 보관 기간 — 고르는 즉시 저장한다. 브라우저 화면으로 돌아갈 때 지난 방문 기록을 지우고, 정한 날마다 캐시를 비운다(applyRetention).
        choiceButton(
            column, R.string.settings_history_keep_title, Retention.HISTORY_DAYS,
            text = { getString(R.string.settings_history_keep, historyLabel(it)) }, label = ::historyLabel,
            get = { app.settings.historyDays }, set = { app.settings.historyDays = it },
        )
        choiceButton(
            column, R.string.settings_cache_clear_title, Retention.CACHE_DAYS,
            text = { getString(R.string.settings_cache_clear, cacheLabel(it)) }, label = ::cacheLabel,
            get = { app.settings.cacheDays }, set = { app.settings.cacheDays = it },
        )
        note(column, R.string.settings_retention_note)
        column.addView(padded(Button(this).apply {
            text = getString(R.string.site_data)
            setOnClickListener { startActivity(Intent(this@SettingsActivity, SiteDataActivity::class.java)) }
        }))
        column.addView(padded(Button(this).apply {
            text = getString(R.string.settings_clear_history)
            setOnClickListener { confirmClearHistory() }
        }))
        column.addView(padded(Button(this).apply {
            text = getString(R.string.settings_clear_data)
            setOnClickListener { confirmClear() }
        }))

        section(column, R.string.settings_popups)
        note(column, R.string.settings_popups_note)
        val popupList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(popupList)
        renderPopupSites(popupList)

        section(column, R.string.settings_about)
        val webView = WebViewCompat.getCurrentWebViewPackage(this)?.versionName ?: "?"
        note(column, 0, getString(R.string.settings_about_text, BuildConfig.VERSION_NAME, webView))
        setContentView(scroll)
        // 뒤로는 저장하지 않은 것을 묻는다(BrowserActivity 와 같은 플랫폼 콜백).
        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { leave() }
    }

    /** 나간다 — 바꾼 것이 저장되지 않았으면 먼저 묻는다. */
    private fun leave() {
        if (!isDirty()) {
            finish()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_unsaved_title)
            .setMessage(R.string.settings_unsaved_question)
            .setPositiveButton(R.string.settings_save) { _, _ -> save() }
            .setNegativeButton(R.string.settings_discard) { _, _ -> finish() }
            .setNeutralButton(R.string.cancel, null)
            .show()
    }

    /** 프록시 칸들이 저장된 것과 다른가(화면·보관 기간 같은 것은 고르는 즉시 저장된다). */
    private fun isDirty(): Boolean {
        val s = app.network.settings
        return host.text.toString().trim() != s.host ||
            port.text.toString().trim() != s.port.toString() ||
            user.text.toString() != s.user ||
            password.text.isNotEmpty() ||
            Bypass.split(bypassHosts.text.toString()) != s.bypass.hosts ||
            Bypass.split(bypassCidrs.text.toString()) != s.bypass.cidrs ||
            privateNetworks.isChecked != s.bypass.privateNetworks ||
            simpleHostnames.isChecked != s.bypass.simpleHostnames ||
            exitUrl.text.toString().trim() != s.exitCheckUrl
    }

    private fun save() {
        val errors = ArrayList<String>()
        // 켜고 끄기는 브라우저 화면의 스위치 — 여기서는 그대로 둔다. 켜져 있으면 호스트가 있어야 한다(없으면 아무 데도 나가지 않는다).
        val on = app.network.settings.enabled
        val hostText = host.text.toString().trim()
        val portText = port.text.toString().trim()
        if (on || hostText.isNotEmpty()) {
            ProxySettings.checkHost(hostText)?.let { errors += it }
            ProxySettings.checkPort(portText)?.let { errors += it }
        }
        val hosts = Bypass.split(bypassHosts.text.toString()).mapNotNull { raw ->
            try {
                Bypass.normalizeHost(raw)
            } catch (e: Bypass.Invalid) {
                errors += e.message ?: raw
                null
            }
        }
        val cidrs = Bypass.split(bypassCidrs.text.toString()).mapNotNull { raw ->
            try {
                Bypass.normalizeCidr(raw)
            } catch (e: Bypass.Invalid) {
                errors += e.message ?: raw
                null
            }
        }
        val exit = exitUrl.text.toString().trim()
        if (!exit.startsWith("https://") && !exit.startsWith("http://")) errors += getString(R.string.settings_exit_invalid)
        if (errors.isNotEmpty()) {
            AlertDialog.Builder(this).setTitle(R.string.settings_invalid).setMessage(errors.joinToString("\n")).setPositiveButton(R.string.close, null).show()
            return
        }
        val old = app.network.settings
        val typed = password.text.toString()
        val next = ProxySettings(
            enabled = on,
            host = hostText,
            port = portText.toIntOrNull() ?: ProxySettings.DEFAULT_PORT,
            user = user.text.toString(),
            password = typed.ifEmpty { old.password },
            bypass = Bypass(hosts, cidrs, privateNetworks.isChecked, simpleHostnames.isChecked),
            exitCheckUrl = exit,
        )
        val publicRanges = cidrs.filter(Bypass::isPublicCidr)
        if (publicRanges.isNotEmpty()) {
            AlertDialog.Builder(this)
                .setTitle(R.string.settings_public_title)
                .setMessage(getString(R.string.settings_public_warning, publicRanges.joinToString(", ")))
                .setPositiveButton(R.string.settings_save) { _, _ -> apply(next) }
                .setNegativeButton(R.string.cancel, null)
                .show()
        } else {
            apply(next)
        }
    }

    /**
     * 저장한다. 길이 그대로면(아무것도 바꾸지 않았거나 꺼져 있을 때 주소만 바꿨다) [io.github.donggi.iroirobrowser.proxy.NetworkPath.update] 가
     * 중계를 다시 세우지 않는다 — 다시 세우면 열린 쪽을 모두 다시 부르고 받던 HLS·DASH 가 끊긴다.
     */
    private fun apply(next: ProxySettings) {
        val old = app.network.settings
        val message = when {
            !next.enabled -> R.string.settings_saved_off
            next.sameRoute(old) && next.exitCheckUrl == old.exitCheckUrl -> R.string.settings_unchanged
            else -> R.string.settings_saved_checking
        }
        val saved = app.network.update(next) {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            finish()
        }
        // 비밀번호를 기기 키로 잠그지 못했다(키 저장소의 실패) — 아무것도 바꾸지 않았다. 화면은 그대로 둔다(다시 해 볼 수 있게).
        if (!saved) Toast.makeText(this, R.string.settings_not_saved, Toast.LENGTH_LONG).show()
    }

    private fun confirmClearHistory() {
        AlertDialog.Builder(this)
            .setMessage(R.string.history_clear_question)
            .setPositiveButton(R.string.delete) { _, _ ->
                app.library.clearHistory { Toast.makeText(this, R.string.history_cleared, Toast.LENGTH_SHORT).show() }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_clear_data)
            .setMessage(R.string.settings_clear_question)
            .setPositiveButton(R.string.settings_clear) { _, _ -> clearData() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun clearData() {
        app.sites.clear()
        // 정한 날마다 비우는 캐시는 지금부터 다시 센다.
        app.settings.cacheClearedAt = System.currentTimeMillis()
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        WebViewDatabase.getInstance(this).clearHttpAuthUsernamePassword()
        WebView(this).apply {
            clearCache(true)
            destroy()
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DELETE_BROWSING_DATA)) {
            WebStorageCompat.deleteBrowsingData(WebStorage.getInstance()) { done() }
        } else {
            WebStorage.getInstance().deleteAllData()
            done()
        }
    }

    private fun done() {
        Toast.makeText(this, R.string.settings_cleared, Toast.LENGTH_SHORT).show()
    }

    /** 값 하나를 고르는 단추 — 누르면 고르는 창, 고르는 즉시 저장하고 단추의 글을 고친다. 지금 값이 고르는 값 밖이면 아무것도 고르지 않은 창. */
    private fun choiceButton(
        column: LinearLayout,
        title: Int,
        choices: List<Int>,
        text: (Int) -> String,
        label: (Int) -> String,
        get: () -> Int,
        set: (Int) -> Unit,
    ) {
        val button = Button(this)
        val render = { button.text = text(get()) }
        render()
        button.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(title)
                .setSingleChoiceItems(choices.map(label).toTypedArray(), choices.indexOf(get())) { d, which ->
                    set(choices[which])
                    render()
                    d.dismiss()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
        column.addView(padded(button))
    }

    /** 방문 기록 보관의 글 — 0 은 기간 없음, 365 는 1년. */
    private fun historyLabel(days: Int): String = when (days) {
        0 -> getString(R.string.settings_keep_forever)
        365 -> getString(R.string.settings_keep_year)
        else -> getString(R.string.settings_keep_days, days)
    }

    /** 캐시 비우기의 글 — 0 은 하지 않음, 1 은 매일. */
    private fun cacheLabel(days: Int): String = when (days) {
        0 -> getString(R.string.settings_cache_never)
        1 -> getString(R.string.settings_cache_daily)
        else -> getString(R.string.settings_cache_every, days)
    }

    @Deprecated("플랫폼 Activity 의 결과 받기 — AndroidX 없이")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        // 네트워크 속도 표시를 켜며 물은 알림 권한 — 허용됐으면 세운다. 거절이면 스위치는 켠 채 둔다(권한을 주면 선다). 시스템이 더는 묻지 않는
        // 상태(두 번 거절)면 창 없이 곧바로 거절이 오므로 앱의 알림 설정으로 보낸다 — 아무 일도 없는 스위치가 되지 않게.
        if (requestCode != REQ_NOTIFICATIONS) return
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (granted) {
            NetSpeedService.sync(this, app.settings.netSpeed)
        } else if (!shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
            openNotificationSettings(appNotificationSettings())
        }
    }

    private fun appNotificationSettings(): Intent =
        Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName)

    /** 알림이 꺼져 있어 속도 표시가 보이지 않는다고 알리고 그 설정 화면을 연다. */
    private fun openNotificationSettings(intent: Intent) {
        Toast.makeText(this, R.string.settings_netspeed_blocked, Toast.LENGTH_LONG).show()
        try {
            startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
        }
    }

    private fun section(column: LinearLayout, title: Int) {
        column.addView(TextView(this).apply {
            text = getString(title)
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(Ui.themeColor(context, android.R.attr.colorAccent))
            setPadding(Ui.dp(context, 20), Ui.dp(context, 24), Ui.dp(context, 20), Ui.dp(context, 4))
        })
    }

    private fun note(column: LinearLayout, text: Int, raw: String? = null): TextView {
        val view = TextView(this).apply {
            this.text = raw ?: getString(text)
            textSize = 13f
            alpha = 0.75f
            setPadding(Ui.dp(context, 20), Ui.dp(context, 2), Ui.dp(context, 20), Ui.dp(context, 6))
        }
        column.addView(view)
        return view
    }

    /**
     * 이름이 위에 붙은 칸. 이름을 칸에 잇는다(`labelFor`) — 화면 낭독기가 칸을 읽을 때 '호스트' 처럼 이름을 함께 읽는다(없으면
     * 'edit box' 로만 읽힌다).
     */
    private fun field(column: LinearLayout, label: Int, type: Int, value: String, multiLine: Boolean = false): EditText {
        val edit = EditText(this).apply {
            id = View.generateViewId()
            inputType = type
            setText(value)
            isSingleLine = !multiLine
            if (multiLine) {
                minLines = 2
                gravity = Gravity.TOP or Gravity.START
            }
        }
        column.addView(TextView(this).apply {
            text = getString(label)
            textSize = 13f
            setPadding(Ui.dp(context, 20), Ui.dp(context, 10), Ui.dp(context, 20), 0)
            labelFor = edit.id
        })
        column.addView(padded(edit))
        return edit
    }

    /** 팝업을 허용한 사이트 — 누르면 다시 막을지 묻는다(허용은 브라우저 화면의 '팝업을 막았습니다' 알림에서 한다). */
    private fun renderPopupSites(list: LinearLayout) {
        list.removeAllViews()
        val sites = app.popups.sites()
        if (sites.isEmpty()) {
            list.addView(TextView(this).apply {
                text = getString(R.string.settings_popups_none)
                textSize = 13f
                alpha = 0.75f
                setPadding(Ui.dp(context, 20), Ui.dp(context, 2), Ui.dp(context, 20), Ui.dp(context, 6))
            })
            return
        }
        for (site in sites) {
            list.addView(TextView(this).apply {
                text = site
                textSize = 15f
                minHeight = Ui.dp(context, 48)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(Ui.dp(context, 20), 0, Ui.dp(context, 20), 0)
                setOnClickListener {
                    AlertDialog.Builder(this@SettingsActivity)
                        .setMessage(getString(R.string.settings_popups_remove, site))
                        .setPositiveButton(R.string.delete) { _, _ ->
                            app.popups.setAllowed(site, false)
                            renderPopupSites(list)
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                }
            })
        }
    }

    private fun padded(view: View): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(context, 16), 0, Ui.dp(context, 16), 0)
        }
        box.addView(view, Ui.matchWidth())
        return box
    }

    private companion object {
        /** 네트워크 속도 표시를 켜며 묻는 알림 권한. */
        const val REQ_NOTIFICATIONS = 1
    }
}
