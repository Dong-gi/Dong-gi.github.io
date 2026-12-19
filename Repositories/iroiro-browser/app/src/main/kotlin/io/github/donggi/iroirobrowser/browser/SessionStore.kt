package io.github.donggi.iroirobrowser.browser

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * 열린 탭의 주소·제목과 고른 탭 — 앱이 다시 뜰 때 되살린다(세션 되살리기). 앱의 사적 저장소의 파일 하나(`session.json`, 백업·이전에서
 * 빠진다). **뒤로·앞으로 기록은 두지 않는다** — WebView 의 상태 묶음(`saveState`)은 `Parcel` 이라 디스크에 두는 꼴이 아니다(플랫폼 판이
 * 바뀌면 못 읽는다). 앱이 사는 동안 접어 둔 탭의 기록은 메모리에만 있다([Tab.frozen]).
 */
class SessionStore(context: Context) {

    /** 탭 하나 — [desktop] 은 '데스크톱 사이트' 를 켠 탭(없으면 꺼짐 — 옛 파일도 그대로 읽는다). */
    class Saved(val url: String, val title: String, val desktop: Boolean = false)

    class Session(val tabs: List<Saved>, val selected: Int)

    private val file = AtomicFile(File(context.filesDir, "session.json"))

    companion object {
        /** 세션에 남기는 주소의 길이 상한(방문 기록과 같다). */
        const val MAX_URL = 8 * 1024

        /**
         * 세션에 남길 주소 — **http(s) 이고 [MAX_URL] 이하**일 때만 그대로, 아니면 빈 글(빈 탭). `data:` 는 수십 MB 일 수 있고 `about:blank` 는 빈
         * 탭이며, `javascript:`·`blob:` 은 되살리면 빈 탭에서 스크립트를 돌리거나(되살린 탭이 그 주소를 연다) 열리지 않는다.
         */
        fun savable(url: String): String = url.takeIf { it.length <= MAX_URL && ExternalLinks.isHttp(it) }.orEmpty()
    }

    fun load(): Session? = try {
        val json = JSONObject(file.readFully().decodeToString())
        val array = json.getJSONArray("tabs")
        val tabs = (0 until array.length()).map { i ->
            val o = array.getJSONObject(i)
            // 옛 판이 남긴 javascript:·blob: 주소도 되살리지 않는다.
            Saved(savable(o.optString("url")), o.optString("title"), o.optBoolean("desktop"))
        }
        Session(tabs, json.optInt("selected"))
    } catch (e: IOException) {
        null // 아직 없다
    } catch (e: JSONException) {
        null // 깨졌다 — 새로 시작한다
    }

    fun save(session: Session) {
        val array = JSONArray()
        session.tabs.forEach {
            val o = JSONObject().put("url", it.url).put("title", it.title)
            if (it.desktop) o.put("desktop", true)
            array.put(o)
        }
        val bytes = JSONObject().put("tabs", array).put("selected", session.selected).toString().toByteArray()
        val out = try {
            file.startWrite()
        } catch (e: IOException) {
            return
        }
        try {
            out.write(bytes)
            file.finishWrite(out)
        } catch (e: IOException) {
            file.failWrite(out)
        }
    }
}
