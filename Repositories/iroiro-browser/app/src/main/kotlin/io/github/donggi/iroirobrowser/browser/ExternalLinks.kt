package io.github.donggi.iroirobrowser.browser

import android.content.Intent
import android.net.Uri
import java.net.URISyntaxException
import java.util.Locale

/**
 * WebView 가 다루지 않는 스킴(`intent:`·`market:`·`tel:`·`mailto:` …)을 다른 앱으로 넘기는 규칙 — 크롬과 같게: **주 프레임에서, 사용자가
 * 누른 것(또는 그 넘겨주기)만**, 언제나 사용자에게 묻고, 받는 앱을 고르는 것은 시스템이다. `intent:` 의 컴포넌트·셀렉터는 지운다(쪽이 우리
 * 앱의 숨은 화면이나 특정 앱의 내보내지 않은 화면을 겨냥하지 못하게). **다른 앱은 프록시를 거치지 않는다** — 묻는 글이 그렇게 말한다.
 */
object ExternalLinks {

    private val WEB = setOf("http", "https", "about", "data", "blob", "javascript")

    fun isWebScheme(url: Uri): Boolean = url.scheme?.lowercase(Locale.ROOT) in WEB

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
