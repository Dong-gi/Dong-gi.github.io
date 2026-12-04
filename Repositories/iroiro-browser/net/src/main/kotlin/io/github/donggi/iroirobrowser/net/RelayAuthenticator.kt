package io.github.donggi.iroirobrowser.net

import java.net.Authenticator
import java.net.PasswordAuthentication

/**
 * 앱의 `HttpURLConnection` 이 중계의 407 에 답하게 한다 — **중계에게만**. 프로세스 전체에 하나 건다(`Authenticator.setDefault`).
 *
 * 가리는 것: 묻는 쪽이 프록시이고(`RequestorType.PROXY`), 포트가 지금 중계의 포트이고, 주소가 루프백이고, **realm 이 지금 중계의 것**이다
 * (`requestingPrompt` — JDK 와 안드로이드의 OkHttp 둘 다 도전의 realm 을 넘긴다). 이름은 보지 않는다 — 플랫폼은 프록시 주소를 거꾸로 찾은
 * 이름(127.0.0.1 → `localhost`)으로 넘긴다(실측). 사이트의 401(`SERVER`)에는 아무것도 주지 않는다.
 *
 * realm 을 보는 까닭: 중계를 거쳐 **터널 안에서** 목적지가 낸 407 도 플랫폼은 프록시의 도전으로 읽어 이 콜백을 같은 값(프록시·중계의 포트·
 * 루프백)으로 부르고, 받은 계정을 그 목적지에 가는 요청에 싣는다(안드로이드의 OkHttp — 소스로 읽은 것). 그러면 https 사이트 하나가 407 한 번으로
 * 세션 계정을 받는다. **realm 은 비밀이 아니다** — 같은 기기의 앱은 중계의 407 에서 읽을 수 있다. 그런 앱과 손잡은 사이트까지 막지는 못한다
 * (계정을 목적지에 묶는 설계가 있어야 한다).
 *
 * 예외 규칙으로 **바로** 붙는 연결(`Proxy.NO_PROXY` — 사설망·루프백의 다른 곳)이 407 을 내도 여기까지 오지 않는다 — JDK 는 프록시를 쓰지
 * 않는 연결의 407 에 프록시 인증을 묻지 않고(시험 `HttpFetcherTest`), 안드로이드의 OkHttp 는 그 407 을 `ProtocolException` 으로 끝낸다(소스로
 * 읽은 것 — 기기에서 재지 않았다). 그 연결의 401 은 `SERVER` 라 위에서 거른다.
 */
class RelayAuthenticator(private val current: () -> LocalRelay?) : Authenticator() {

    override fun getPasswordAuthentication(): PasswordAuthentication? {
        val relay = current() ?: return null
        if (requestorType != RequestorType.PROXY) return null
        if (requestingPort != relay.port) return null
        if (requestingSite?.isLoopbackAddress != true) return null
        if (requestingPrompt != relay.realm) return null
        return PasswordAuthentication(relay.sessionUser, relay.sessionPassword.toCharArray())
    }
}
