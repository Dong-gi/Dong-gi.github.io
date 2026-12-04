package io.github.donggi.iroirobrowser.proxy

import io.github.donggi.iroirobrowser.crypto.DeviceKeyCipher
import java.io.IOException
import java.security.GeneralSecurityException

/**
 * 프록시 비밀번호를 **기기 키**(AndroidKeyStore 의 AES-256-GCM, 밖으로 꺼낼 수 없는 키 — 별칭 `web-proxy-password`, 잠그고 여는 일은
 * [DeviceKeyCipher])로 잠가 설정 파일에 둔다. 백업은 이미 꺼져 있다(`allowBackup=false`, 이전 규칙도 모두 뺀다) — 키가 기기를 떠나지 않으니
 * 잠긴 값도 다른 기기에서 열리지 않는다.
 *
 * 잠그지 못하면 null([sealOrNull] — 설정을 저장하지 않고 화면이 알린다, 던지지 않는다). 열지 못하면(키가 지워졌다 — 앱 데이터를 지우는 등,
 * 꼴이 틀렸다) null — 사용자가 다시 넣는다. 기기 키가 망가져 잠그지도 열지도 못하게 되면 키를 새로 만든다([sealOrNull]).
 */
internal object SecretBox {

    private val cipher = DeviceKeyCipher("web-proxy-password")

    /**
     * 잠근다 — 잠그지 못하면 null. [stored] 는 지금 저장돼 있는 잠긴 값(없으면 null)이다: 잠그지 못했는데 그것도 열리지 않으면(또는 없으면) 기기
     * 키가 망가진 것으로 보고 **키를 새로 만들어 한 번 더** 해 본다 — 옛 키로 잠근 값은 어차피 열 수 없어 잃는 것이 없고, 그러지 않으면 비밀번호를
     * 다시 넣을 길이 앱 데이터 지우기뿐이다. 저장된 값이 **열리면** 키는 멀쩡하다(잠깐의 실패) — 키를 버리지 않는다(버리면 그 값까지 잃는다).
     * [stored] 에 기본값을 두지 않는다 — 빼고 부르면 '저장된 값 없음' 으로 읽혀 첫 실패에 확인 없이 키를 버린다.
     *
     * 알고 둔 것: 잠그기와 열기가 **함께** 잠깐 실패하면(키 저장소의 하드웨어 쪽만 잠깐 불통) 멀쩡한 키를 버리고, 새로 잠그기까지 실패하면 저장돼
     * 있던 옛 비밀번호를 잃는다 — 사용자가 바꾸려던 값이고, 다시 저장하면 풀린다(그 사이 다시 뜨면 빈 비밀번호라 '계정 거절' — 새지 않는다).
     */
    fun sealOrNull(plain: String, stored: String?): String? =
        sealWithRecovery(seal = { cipher.seal(plain) }, storedOpens = { stored != null && open(stored) != null }, reset = { cipher.reset() })

    /**
     * [sealOrNull] 의 판단(시험이 가짜로 본다) — 잠그면 그것. 못 잠갔는데 저장된 값이 열리면([storedOpens]) null(키를 버리지 않는다). 그것도 안
     * 열리면 [reset] 뒤 한 번 더 — 버리기나 다시 잠그기가 던지면 null. 열리는지 묻다가 던지면 알 수 없는 것이라 버리지 않는다. 무엇도 밖으로
     * 던지지 않는다(설정 저장은 메인 스레드다).
     */
    internal fun sealWithRecovery(seal: () -> String, storedOpens: () -> Boolean, reset: () -> Unit): String? {
        attempt(seal)?.let { return it }
        val keep = try {
            storedOpens()
        } catch (e: Exception) {
            true
        }
        if (keep) return null
        return attempt {
            reset()
            seal()
        }
    }

    /** 키 저장소의 일 — 실패하면 null(GeneralSecurityException 일 수도, 런타임 예외(ProviderException 등)일 수도, 저장소를 여는 IOException 일 수도 있다). */
    private fun attempt(work: () -> String): String? = try {
        work()
    } catch (e: GeneralSecurityException) {
        null
    } catch (e: RuntimeException) {
        null
    } catch (e: IOException) {
        null
    }

    fun open(blob: String): String? = try {
        cipher.open(blob)
    } catch (e: GeneralSecurityException) {
        null
    } catch (e: RuntimeException) {
        // 꼴이 틀렸거나(IllegalArgumentException·IndexOutOfBoundsException) 키 저장소가 실패했다 — AndroidKeyStore 는 런타임 예외
        // (ProviderException 'Keystore operation failed' 등)도 던진다. 앱이 뜰 때 설정을 읽는 자리라 놓치면 뜰 때마다 죽는다.
        null
    }
}
