package io.github.donggi.iroirobrowser.proxy

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import io.github.donggi.iroirobrowser.core.LocalNetwork
import io.github.donggi.iroirobrowser.net.HttpFetcher
import java.net.Proxy
import java.net.URL

/**
 * Android 17 의 '로컬 망 보호' — targetSdk 37 인 앱은 17 부터 `ACCESS_LOCAL_NETWORK`(런타임 권한, 묶음은 '근처 기기')가 있어야 사설망의
 * 주소로 나가고 들어오는 연결을 받는다. 없으면 시스템이 **말없이** 막는다(TCP 는 시간 초과) — 앱은 막힌 까닭을 읽을 수 없어 권한의
 * 상태로 미리 가른다.
 *
 * **16 에는 이 권한이 없다**(API 37 에 생겼다) — 16 에서 청하면 곧바로 거절로 돌아오므로 모든 검사를 [enforced] 로 가른다. 이름은
 * 글자로 둔다(플랫폼의 상수는 API 37 의 것이다).
 *
 * 쓰는 자리는 둘이다: 테더링 켜기(핫스팟 손님의 들어오는 연결 — `TetherPermissions`)와, 브라우저가 사설망 주소를 **바로** 열 때
 * (프록시를 껐거나 예외 규칙에 든 주소 — 프록시로 가는 요청은 이 기기에서 프록시 서버로만 나간다). 127.0.0.1 의 중계는 대상이 아니다.
 */
internal object LocalNetworkPermission {

    const val NAME = "android.permission.ACCESS_LOCAL_NETWORK"

    /** 이 권한이 생긴 API 수준(Android 17). */
    private const val SINCE = 37

    /** 이 기기가 로컬 망을 권한으로 막는가. */
    fun enforced(sdk: Int = Build.VERSION.SDK_INT): Boolean = sdk >= SINCE

    /** 권한이 필요한데 없다 — 16 에서는 늘 false. */
    fun missing(context: Context): Boolean =
        enforced() && context.checkSelfPermission(NAME) != PackageManager.PERMISSION_GRANTED

    /**
     * [url] 을 지금 [route] 로 열면 로컬 망으로 **바로** 나가는가 — 호스트가 로컬 망 후보([LocalNetwork.isCandidate])이고 길이 프록시가
     * 아니다. 읽지 못하는 주소와 http·https 가 아닌 것은 false.
     */
    fun goesToLocalNetwork(url: String, route: HttpFetcher.Route): Boolean {
        val parsed = try {
            URL(url)
        } catch (_: Exception) {
            return false
        }
        if (parsed.protocol != "http" && parsed.protocol != "https") return false
        if (!LocalNetwork.isCandidate(parsed.host)) return false
        return route.proxyFor(parsed) == Proxy.NO_PROXY
    }
}
