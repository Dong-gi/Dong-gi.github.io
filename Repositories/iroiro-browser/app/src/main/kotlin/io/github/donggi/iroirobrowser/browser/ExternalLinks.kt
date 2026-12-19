package io.github.donggi.iroirobrowser.browser

import android.content.Intent
import android.net.Uri
import java.net.URISyntaxException
import java.util.Locale

/**
 * WebView 가 다루지 않는 스킴(`intent:`·`market:`·`tel:`·`mailto:` …)을 다른 앱으로 넘기는 규칙 — 크롬과 같게: **주 프레임에서, 사용자가
 * 누른 것(또는 누름·주소창으로 시작한 사슬의 넘겨주기 — [mayAsk])만, 지금 탭의 것만**, 언제나 사용자에게 묻고, 받는 앱을 고르는 것은 시스템이다. `intent:` 의 컴포넌트·셀렉터는 지운다(쪽이 우리
 * 앱의 숨은 화면이나 특정 앱의 내보내지 않은 화면을 겨냥하지 못하게). **다른 앱은 프록시를 거치지 않는다** — 묻는 글이 그렇게 말한다.
 */
object ExternalLinks {

    private val WEB = setOf("http", "https", "about", "data", "blob", "javascript")

    fun isWebScheme(url: Uri): Boolean = url.scheme?.lowercase(Locale.ROOT) in WEB

    /**
     * 새 탭에서 열 수 있는 주소인가 — **http(s) 만**. `javascript:`·`data:`·`blob:`·`about:` 은 WebView 가 다루는 스킴이지만 새 탭에 열 것이
     * 아니다(`javascript:` 는 빈 탭에서 스크립트를 돌리고, `blob:` 은 연 쪽의 것이라 새 탭에서 열리지 않는다).
     */
    fun opensInNewTab(url: String): Boolean = isHttp(url)

    /** 스킴이 http·https 인가(대소문자 무시). */
    fun isHttp(url: String): Boolean = url.startsWith("https:", ignoreCase = true) || url.startsWith("http:", ignoreCase = true)

    /** 누름으로 시작한 주 틀 이동 사슬의 표를 어떻게 하나([chainStep]). */
    enum class Chain { START, KEEP, BREAK }

    /**
     * 주 틀의 이동 하나가 사슬의 표에 하는 일 — 누른 이동은 새 사슬을 연다, 넘겨주기는 그 사슬을 잇는다. 누르지 않은 새 이동(쪽의 스크립트가 연
     * `location.href`·누른 팝업의 첫 이동)은 **살아 있는 사슬**([inChain] — 시작한 지 [CHAIN_MS] 안) 안이면 잇고(시작 시각은 그대로라 사슬이
     * 길어지지 않는다), 표가 없거나 지났으면 끊는다 — 누름 없이 시작한 이동의 넘겨주기는 그래서 묻지 않는다. 표는 탭에 둔다([Tab.userNavAt]).
     */
    fun chainStep(gesture: Boolean, redirect: Boolean, startedAt: Long, now: Long): Chain = when {
        redirect -> Chain.KEEP
        gesture -> Chain.START
        inChain(startedAt, now) -> Chain.KEEP
        else -> Chain.BREAK
    }

    /** 사슬의 표 [startedAt](0 이면 없다)이 [now] 에 살아 있는가 — [CHAIN_MS] 안(거꾸로 간 시계는 아니다). */
    fun inChain(startedAt: Long, now: Long): Boolean = startedAt > 0 && now >= startedAt && now - startedAt <= CHAIN_MS

    /**
     * 다른 앱으로 열지 물어도 되는가 — 주 틀에서, 사용자가 누른 이동이거나 **누름(또는 주소창·북마크 따위 — 사용자가 시작한 이동)으로 시작한
     * 사슬**의 넘겨주기일 때만. 사슬 안이라도 누르지 않은 새 이동이 곧바로 다른 앱 고리로 가는 것은 묻지 않는다(쪽의 스크립트가 누름 뒤 10초 동안
     * 창을 거듭 띄우지 못하게 — 그 이동의 넘겨주기는 묻는다). 누르지 않고 시작한 이동이 넘겨주기로 `intent:` 에 가는 것은 조용히 막는다.
     * 물었으면 그 사슬은 다 쓴 것이다 — 부르는 쪽([PageClient])이 표를 지운다(한 사슬에서 한 번만 묻는다: 눌러 들어간 쪽이 10초 동안
     * 스크립트 이동 → 302 → `intent:` 를 되풀이해 창을 쌓지 못하게).
     */
    fun mayAsk(mainFrame: Boolean, gesture: Boolean, redirect: Boolean, startedAt: Long, now: Long): Boolean {
        if (!mainFrame) return false
        if (gesture) return true
        return redirect && inChain(startedAt, now)
    }

    /** 다른 앱 창의 제목에 '거쳐 온' 호스트로 적을 것 — 사슬의 마지막 웹 홉 [last] 가 시작한 호스트 [start] 와 다를 때만, 아니면 null. */
    fun viaHost(start: String, last: String): String? = last.takeIf { it.isNotEmpty() && !it.equals(start, ignoreCase = true) }

    /** 누름으로 시작한 이동의 넘겨주기를 다른 앱으로 넘길지 물을 수 있는 시간(ms) — 넘겨주기 사슬은 보통 몇 초 안에 끝난다. */
    const val CHAIN_MS = 10_000L

    /** 다른 앱에 줄 인텐트. 읽지 못하면 null. */
    fun intentFor(url: String): Intent? {
        if (url.startsWith("intent:", ignoreCase = true)) {
            val intent = try {
                Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
            } catch (e: URISyntaxException) {
                return null
            } catch (e: RuntimeException) {
                // `Intent.parseUri` 는 수가 아닌 값(`i.a=b`·`launchFlags=zz`)에 NumberFormatException 을 그대로 던진다 — 쪽의 고리 하나로 앱이 죽었다.
                return null
            }
            intent.addCategory(Intent.CATEGORY_BROWSABLE)
            intent.component = null
            intent.selector = null
            intent.flags = intent.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION).inv()
            return intent.takeUnless { isLocalData(it.data) }
        }
        val data = Uri.parse(url)
        if (isLocalData(data)) return null
        return Intent(Intent.ACTION_VIEW, data).addCategory(Intent.CATEGORY_BROWSABLE)
    }

    /**
     * 이 기기의 자료를 가리키는 데이터(`file:`·`content:`)인가 — 그런 인텐트는 짓지 않는다. `file:` 은 플랫폼이 `startActivity` 에서
     * FileUriExposedException(런타임 예외)을 던지고(`intent:…;scheme=file` 고리 하나로 앱이 죽었다), `content:` 는 쪽이 다른 앱의 자료를 겨냥하는 길이다.
     */
    private fun isLocalData(data: Uri?): Boolean = data?.scheme?.lowercase(Locale.ROOT).let { it == "file" || it == "content" }

    /** `intent:` 의 `S.browser_fallback_url` — 받을 앱이 없을 때 대신 열 http(s) 주소. */
    fun fallbackUrl(url: String): String? {
        if (!url.startsWith("intent:", ignoreCase = true)) return null
        val intent = try {
            Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
        } catch (e: URISyntaxException) {
            return null
        } catch (e: RuntimeException) {
            // [intentFor] 와 같다 — 수가 아닌 값의 NumberFormatException.
            return null
        }
        return intent.getStringExtra("browser_fallback_url")?.takeIf {
            it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true)
        }
    }

    /** 묻는 글에 보일 이름(스킴). */
    fun label(url: String): String = url.substringBefore(':').lowercase(Locale.ROOT)
}
