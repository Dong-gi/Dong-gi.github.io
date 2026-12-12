package io.github.donggi.iroirobrowser.netspeed

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 네트워크 속도 표시의 배선 — 매니페스트(제 프로세스·내보내지 않음·specialUse), 서비스 소스가 브라우저의 것을 부르지 않는가, 무엇을 세는가,
 * 켜고 끄는 길(브라우저 화면·설정·알림 권한의 답).
 */
class NetSpeedWiringTest {

    private val android = "http://schemas.android.com/apk/res/android"
    private val base = "src/main/kotlin/io/github/donggi/iroirobrowser"

    private fun source(path: String) = File("$base/$path").readText().replace("\r\n", "\n")

    private fun service(): Element {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = factory.newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val nodes = doc.getElementsByTagName("service")
        return (0 until nodes.length).map { nodes.item(it) as Element }
            .single { it.getAttributeNS(android, "name") == ".netspeed.NetSpeedService" }
    }

    @Test
    fun 제_프로세스의_specialUse_서비스이고_내보내지_않는다() {
        val s = service()
        assertEquals(":netspeed", s.getAttributeNS(android, "process"))
        assertEquals("false", s.getAttributeNS(android, "exported"))
        assertEquals("specialUse", s.getAttributeNS(android, "foregroundServiceType"))
        assertEquals("false", s.getAttributeNS(android, "stopWithTask"))
        val property = s.getElementsByTagName("property").item(0) as Element
        assertEquals("android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE", property.getAttributeNS(android, "name"))
        assertTrue(property.getAttributeNS(android, "value").isNotBlank())
    }

    @Test
    fun 서비스는_브라우저의_것을_부르지_않고_설정을_읽지_않는다() {
        val code = source("netspeed/NetSpeedService.kt")
        val imports = code.lines().filter { it.startsWith("import io.github.donggi.iroirobrowser.") }.map { it.removePrefix("import ") }.toSet()
        // R·셈(core)·알림을 누르면 여는 설정 화면(그 화면은 주 프로세스에서 뜬다 — 클래스 이름만 쓴다).
        assertEquals(
            setOf(
                "io.github.donggi.iroirobrowser.R",
                "io.github.donggi.iroirobrowser.core.NetSpeed",
                "io.github.donggi.iroirobrowser.settings.SettingsActivity",
            ),
            imports,
        )
        // 주석(무엇을 왜 하지 않는가를 적는다)은 빼고 본다.
        val body = code.lines().filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/**") || t.startsWith("//") } }.joinToString("\n")
        for (word in listOf("WebApp", "SettingsStore", "getSharedPreferences", "WebView")) assertFalse(word in body, word)
    }

    @Test
    fun 인터넷으로_나가는_망의_인터페이스를_세고_셀_수_없으면_전체로_물러선다() {
        val code = source("netspeed/NetSpeedService.kt")
        assertTrue("NetworkCapabilities.NET_CAPABILITY_INTERNET" in code)
        assertTrue("NetworkCapabilities.NET_CAPABILITY_NOT_VPN" in code)
        assertTrue("TrafficStats.getRxBytes(link.iface)" in code && "TrafficStats.getTxBytes(link.iface)" in code)
        assertTrue("TrafficStats.getTotalRxBytes()" in code)
        // 464XLAT 이면 clatd 의 v4-<바탕> 도 센다(바탕 인터페이스의 셈에 clatd 의 IPv4 가 없다).
        assertTrue("lp.nat64Prefix != null" in code && "CLAT_PREFIX = \"v4-\"" in code)
        assertTrue("TrafficStats.getRxBytes(clat)" in code)
        // 화면이 꺼지면 세지 않는다.
        assertTrue("stopTicking()" in code.substringAfter("Intent.ACTION_SCREEN_OFF ->").substringBefore("}"))
    }

    @Test
    fun 채널은_소리_없는_기본_중요도() {
        val code = source("netspeed/NetSpeedService.kt")
        assertTrue("NotificationManager.IMPORTANCE_DEFAULT" in code)
        assertTrue("setSound(null, null)" in code && "enableVibration(false)" in code)
        assertTrue("setOnlyAlertOnce(true)" in code)
    }

    @Test
    fun 켜고_끄는_길() {
        val sync = source("netspeed/NetSpeedService.kt").substringAfter("fun sync(")
        assertTrue("!canShow(context)" in sync && "context.stopService(intent)" in sync)
        val service = source("netspeed/NetSpeedService.kt")
        val canShow = service.substringAfter("fun canShow(")
        assertTrue("Manifest.permission.POST_NOTIFICATIONS" in canShow && "areNotificationsEnabled()" in canShow && "IMPORTANCE_NONE" in canShow)
        // 차례 — 끄기는 시작 요청으로, 멈출 때는 그 요청의 번호로, 포그라운드에 선 뒤에야 알림을 본다.
        val start = service.substringAfter("override fun onStartCommand(").substringBefore("override fun onDestroy()")
        assertFalse("stopSelf()" in start)
        assertTrue(start.indexOf("startForeground(") < start.indexOf("!canShow(this)"))
        assertTrue("setAction(ACTION_STOP)" in service.substringAfter("fun stop("))
        val browser = source("browser/BrowserActivity.kt")
        assertTrue("syncNetSpeed()" in browser.substringAfter("override fun onResume()").substringBefore("override fun onPause()"))
        assertTrue("settings.netSpeedAsked = true" in browser)
        assertTrue("NetSpeedService.sync(this, app.settings.netSpeed)" in browser.substringAfter("override fun onRequestPermissionsResult"))
        val settings = source("settings/SettingsActivity.kt")
        assertTrue("app.settings.netSpeed = on" in settings)
        assertTrue("!on -> NetSpeedService.stop(this@SettingsActivity)" in settings)
        assertTrue("NetSpeedService.sync(this@SettingsActivity, true)" in settings)
        assertTrue("NetSpeedService.sync(this, app.settings.netSpeed)" in settings.substringAfter("override fun onRequestPermissionsResult"))
        // 기본 켬(사용자 결정).
        assertTrue("prefs.getBoolean(K_NET_SPEED, true)" in source("proxy/SettingsStore.kt"))
    }
}
