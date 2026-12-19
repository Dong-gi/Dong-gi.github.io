package io.github.donggi.iroirobrowser.browser

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Message
import android.os.SystemClock
import android.view.View
import android.webkit.GeolocationPermissions
import android.webkit.HttpAuthHandler
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.Navigation
import androidx.webkit.NavigationListener
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.github.donggi.iroirobrowser.net.LocalRelay
import io.github.donggi.iroirobrowser.proxy.NetworkPath

/** 탭의 WebView 가 화면(브라우저 화면)에 알리고 묻는 것. */
interface PageHost {
    val network: NetworkPath

    fun onStarted(tab: Tab, url: String)
    fun onFinished(tab: Tab, url: String)
    fun onUrlChanged(tab: Tab, url: String)

    /** 같은 문서 안에서 주소가 바뀌었다(SPA 의 `pushState`·`replaceState`·조각) — 주 틀만, 커밋된 것만([PageNavigation]). */
    fun onSameDocumentNavigation(tab: Tab, url: String, reload: Boolean)
    fun onProgress(tab: Tab, progress: Int)
    fun onTitle(tab: Tab, title: String)

    /** 주 문서가 열리지 않았다 — 연결 오류·중계가 막음·프록시 서버의 오류 쪽([PageErrors.Source]). */
    fun onMainFrameError(tab: Tab, url: String, source: PageErrors.Source)

    /** 인증서 오류(넘기지 않는다) — 주 문서의 것인지는 화면이 가린다(하위 자원 하나의 인증서로 쪽 전체가 막힌 것처럼 보이지 않게). */
    fun onSslError(tab: Tab, url: String)
    /** 사이트의 HTTP 인증(401) — [tab] 이 지금 탭이 아니거나 [host] 가 그 탭의 주 문서와 다른 사이트면 묻지 않고 취소한다. */
    fun askSiteLogin(tab: Tab, host: String, realm: String, handler: HttpAuthHandler)

    /** 다른 앱으로 열지 묻는다 — [tab] 이 지금 탭이 아니면 묻지 않는다. 받을 앱이 없을 때의 대신 열 주소는 [tab] 에. */
    fun askExternal(tab: Tab, url: String)

    /** 새 창 — [userGesture] 면 그 새 탭의 첫 이동을 사용자가 시작한 사슬로 친다([Tab.userNavAt]). */
    fun openWindow(opener: Tab, resultMsg: Message, userGesture: Boolean): Boolean

    /**
     * 쪽의 JS 대화상자(alert·confirm·prompt·떠나기 확인) — **늘 [result] 를 끝낸다**. 지금 탭이 아니면 띄우지 않고 취소한다, 같은 쪽이 짧은 사이에
     * 거듭 띄우면 저절로 닫는다([PageDialogs.JsGate]). [url] 은 청한 틀의 주소(제목에 그 호스트).
     */
    fun jsDialog(tab: Tab, kind: PageDialogs.JsKind, url: String, message: String, defaultValue: String?, result: JsResult)

    /** 사용자가 누르지 않은 팝업을 열어도 되는가 — 그 사이트를 허용했을 때만. */
    fun popupAllowed(opener: Tab): Boolean

    /** 사용자가 누르지 않은 팝업을 막았다 — 알리고 사이트 허용을 권한다. */
    fun onPopupBlocked(opener: Tab)
    fun closeWindow(tab: Tab)
    fun showCustomView(view: View, callback: WebChromeClient.CustomViewCallback)
    fun hideCustomView()
    fun pickFiles(callback: ValueCallback<Array<Uri>>, params: WebChromeClient.FileChooserParams): Boolean

    /** 렌더러가 사라졌다 — [crashed] 면 쪽이 멈추게 했고, 아니면 시스템이 메모리를 찾으려 닫았다. */
    fun onRendererGone(tab: Tab, crashed: Boolean)

    /** 쪽이 DRM 재생(보호된 미디어)을 청해 주었다. */
    fun onProtectedMedia(tab: Tab, origin: String)

    /** 요청마다 — **WebView 의 스레드에서**(메인이 아니다). 광고면 막는 응답, 아니면 null. */
    fun intercept(tab: Tab, request: WebResourceRequest): WebResourceResponse?
}

/**
 * 탭의 WebViewClient. 브라우저로서의 결정이 여기 있다:
 *
 * - **프록시 인증**: 중계의 407(무작위 realm 으로 가린다)에만 중계 계정으로 답한다. 그 밖의 인증 요청은 사이트의 401 이다 — 지금 탭이고 주
 *   문서와 같은 사이트일 때만 사용자에게 묻는다(아니면 취소 — [PageDialogs.siteLoginAllowed]). 원격 프록시의 계정은 WebView 에 아예 없다(중계가 붙인다).
 * - **SSL 오류는 넘기지 않는다**(크롬처럼 '그래도 열기' 를 두지 않는다).
 * - WebView 가 다루지 않는 스킴은 [ExternalLinks] 의 규칙대로 사용자에게 묻는다 — 누른 이동이 연 사슬을 탭에 적어 둔다([Tab.userNavAt]).
 */
// MissingOnRenderProcessGone: 아래에 있다 — androidx.webkit 1.17 의 lint 가 Kotlin 의 상위 생성자 호출을 맨 WebViewClient 로 잘못 읽는다.
@SuppressLint("MissingOnRenderProcessGone")
class PageClient(private val host: PageHost, private val tab: Tab) : WebViewClient() {

    private var relayAttempts = 0

    override fun onReceivedHttpAuthRequest(view: WebView, handler: HttpAuthHandler, authHost: String, realm: String) {
        val relay = host.network.relay
        if (relay != null && host.network.isRelayChallenge(relay, authHost, realm)) {
            // 중계의 계정은 세션 내내 같다 — 거듭 묻는다면 무언가 어긋났다. 끝없이 되묻지 않게 끊는다.
            if (++relayAttempts <= MAX_RELAY_ATTEMPTS) handler.proceed(relay.sessionUser, relay.sessionPassword) else handler.cancel()
            return
        }
        host.askSiteLogin(tab, authHost, realm, handler)
    }

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? = host.intercept(tab, request)

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        val url = request.url
        val now = SystemClock.elapsedRealtime()
        if (request.isForMainFrame) {
            // 누른 이동은 사슬을 열고, 넘겨주기와 사슬 안의 누르지 않은 이동은 잇고, 표가 없을 때의 누르지 않은 새 이동(쪽의 스크립트)은 끊는다 —
            // 그 사슬의 넘겨주기만 다른 앱으로 열지 묻는다. 사슬이 지나간 웹 홉의 호스트는 묻는 창의 제목에(userNavLastHost).
            when (ExternalLinks.chainStep(request.hasGesture(), request.isRedirect, tab.userNavAt, now)) {
                ExternalLinks.Chain.START -> {
                    tab.userNavAt = now
                    tab.userNavHost = PageDialogs.hostOf(tab.committedUrl)
                    tab.userNavLastHost = ""
                    // 눌러 다른 사이트로 가면 사용자가 고른 JS 대화상자 막기를 푼다(JsGate.pressedTo).
                    if (ExternalLinks.isHttp(url.toString())) tab.jsDialogs.pressedTo(tab.userNavHost, PageDialogs.hostOf(url.toString()))
                }
                ExternalLinks.Chain.KEEP -> Unit
                ExternalLinks.Chain.BREAK -> {
                    tab.userNavAt = 0
                    tab.userNavLastHost = ""
                }
            }
            if (ExternalLinks.isHttp(url.toString())) tab.userNavLastHost = PageDialogs.hostOf(url.toString())
        }
        if (ExternalLinks.isWebScheme(url)) return false
        // 다른 앱으로: 주 프레임에서, 사용자가 누른 것(또는 누름·주소창으로 시작한 사슬의 넘겨주기)만 묻는다. 그 밖은 조용히 막는다.
        if (ExternalLinks.mayAsk(request.isForMainFrame, request.hasGesture(), request.isRedirect, tab.userNavAt, now)) {
            // 한 사슬에서 한 번만 묻는다 — 물었으면 표를 지운다(쪽이 같은 사슬로 창을 쌓지 못하게).
            tab.userNavAt = 0
            host.askExternal(tab, url.toString())
        }
        return true
    }

    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
        host.onStarted(tab, url)
    }

    override fun onPageFinished(view: WebView, url: String) {
        relayAttempts = 0
        host.onFinished(tab, url)
    }

    override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
        host.onUrlChanged(tab, url)
    }

    /**
     * 중계가 스스로 만든 오류 응답(정하지 않음·원격 불통·계정 거절 — `X-Iroiro-Relay` 머리)도 주 문서의 오류로 친다(기록에 적지 않게, 덮개가
     * 까닭을 말하게). 프록시 서버(Squid)가 만든 오류 쪽(`X-Squid-Error`)도 — 그 쪽은 영어라 덮개가 우리말로 까닭을 덧붙인다.
     *
     * **그 머리는 사이트도 달 수 있다** — 믿을지는 [PageErrors.proxyAnswer] 가 정한다(평문 http 주소에서만, 중계의 표는 중계가 방금 그 까닭으로
     * 응답을 만들었을 때만). 믿지 않으면 여느 사이트의 오류 응답이다(그 쪽을 그대로 보인다).
     */
    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
        if (!request.isForMainFrame) return
        val headers = errorResponse.responseHeaders ?: return
        val url = request.url.toString()
        val relay = host.network.relay
        val source = PageErrors.proxyAnswer(
            url = url,
            status = errorResponse.statusCode,
            relayMarker = headers.entries.firstOrNull { it.key.equals(LocalRelay.MARKER, ignoreCase = true) }?.let { it.value.orEmpty() },
            squidError = headers.entries.firstOrNull { it.key.equals(SQUID_ERROR, ignoreCase = true) }?.let { it.value.orEmpty() },
            proxyConfigured = relay?.isConfigured == true,
            relayAnswered = { marker -> relay?.answeredRecently(marker) == true },
        ) ?: return
        host.onMainFrameError(tab, url, source)
    }

    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
        if (request.isForMainFrame) {
            host.onMainFrameError(tab, request.url.toString(), PageErrors.Source.Network(error.errorCode, error.description?.toString().orEmpty()))
        }
    }

    override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
        handler.cancel()
        host.onSslError(tab, error.url ?: "")
    }

    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        // true 를 돌려주는 대가로 이 WebView 를 떼어 내 부숴야 한다(문서의 약속) — 화면이 한다.
        host.onRendererGone(tab, detail.didCrash())
        return true
    }

    private companion object {
        const val MAX_RELAY_ATTEMPTS = 3

        /** Squid 가 제 오류 쪽에 다는 머리(`ERR_ACCESS_DENIED 0` 꼴). */
        const val SQUID_ERROR = "X-Squid-Error"
    }
}

/**
 * 주 틀의 탐색 알림(androidx.webkit 1.17 의 `NavigationListener`) — **같은 문서 안의 이동**(SPA 의 `pushState`·`replaceState`·조각)을
 * 가린다. `doUpdateVisitedHistory` 는 새 문서의 커밋에도 오고 그것이 같은 문서인지 말하지 않아(새 문서는 다 연 뒤 방문 기록에 적으므로 두 번
 * 적게 된다) 이것을 쓴다. 그 기능을 모르는 WebView 면 걸지 않는다 — 그때는 SPA 이동을 방문 기록에 적지 못한다.
 */
class PageNavigation private constructor(private val host: PageHost, private val tab: Tab) : NavigationListener {

    override fun onNavigationCompleted(navigation: Navigation) {
        if (navigation.isSameDocument && navigation.didCommit()) host.onSameDocumentNavigation(tab, navigation.url, navigation.isReload)
    }

    companion object {
        /** [view] 에 건다 — 그 기능이 없으면 아무것도 하지 않는다. */
        fun attach(view: WebView, host: PageHost, tab: Tab) {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.NAVIGATION_LISTENER)) {
                WebViewCompat.addNavigationListener(view, PageNavigation(host, tab))
            }
        }
    }
}

/** 탭의 WebChromeClient — 진행·제목·새 창·전체 화면·파일 고르기·JS 대화상자, 그리고 권한(보호된 미디어만 준다). */
class PageChrome(private val host: PageHost, private val tab: Tab) : WebChromeClient() {

    override fun onProgressChanged(view: WebView, newProgress: Int) {
        host.onProgress(tab, newProgress)
    }

    override fun onReceivedTitle(view: WebView, title: String?) {
        host.onTitle(tab, title ?: "")
    }

    override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
        // 사용자가 누르지 않은 팝업은 열지 않는다 — 그 사이트를 허용했으면 연다. 막으면 알린다.
        if (!isUserGesture && !host.popupAllowed(tab)) {
            host.onPopupBlocked(tab)
            return false
        }
        return host.openWindow(tab, resultMsg, isUserGesture)
    }

    override fun onCloseWindow(window: WebView) {
        host.closeWindow(tab)
    }

    override fun onShowCustomView(view: View, callback: CustomViewCallback) {
        host.showCustomView(view, callback)
    }

    override fun onHideCustomView() {
        host.hideCustomView()
    }

    // JS 대화상자 — 넷 다 화면이 띄우거나 저절로 끝낸다(WebView 의 기본 창은 지금 탭인지·몇 번째인지 보지 않는다).
    override fun onJsAlert(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
        host.jsDialog(tab, PageDialogs.JsKind.ALERT, url.orEmpty(), message.orEmpty(), null, result)
        return true
    }

    override fun onJsConfirm(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
        host.jsDialog(tab, PageDialogs.JsKind.CONFIRM, url.orEmpty(), message.orEmpty(), null, result)
        return true
    }

    override fun onJsPrompt(view: WebView, url: String?, message: String?, defaultValue: String?, result: JsPromptResult): Boolean {
        host.jsDialog(tab, PageDialogs.JsKind.PROMPT, url.orEmpty(), message.orEmpty(), defaultValue, result)
        return true
    }

    override fun onJsBeforeUnload(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
        host.jsDialog(tab, PageDialogs.JsKind.BEFORE_UNLOAD, url.orEmpty(), message.orEmpty(), null, result)
        return true
    }

    override fun onShowFileChooser(
        webView: WebView,
        filePathCallback: ValueCallback<Array<Uri>>,
        fileChooserParams: FileChooserParams,
    ): Boolean = host.pickFiles(filePathCallback, fileChooserParams)

    /**
     * **보호된 미디어(DRM 재생)만 준다**(사용자 결정). 쪽이 EME 로 라이선스를 청하려면 이것이
     * 있어야 한다(Widevine 은 출처마다 기기 식별자를 쓴다). 카메라·마이크는 이 앱에 그 권한이 없고 주지 않는다 — 함께 청하면 모두 거절한다.
     * DRM 이 걸린 영상은 재생만 되고 받기·가로채기·녹화는 하지 않는다.
     */
    override fun onPermissionRequest(request: PermissionRequest) {
        val resources = request.resources
        if (resources.isNotEmpty() && resources.all { it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID }) {
            request.grant(resources)
            host.onProtectedMedia(tab, request.origin?.toString() ?: "")
        } else {
            request.deny()
        }
    }

    /**
     * 위치는 주지 않는다 — 이 거절과 WebViews 의 `setGeolocationEnabled(false)`. 앱은 위치 권한도 갖지 않는다(minSdk 36 — 12 의 Wi-Fi
     * Direct 가 요구하던 위치 권한을 걷었다) — OS 권한이 바깥 겹이다.
     */
    override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
        callback.invoke(origin, false, false)
    }
}
