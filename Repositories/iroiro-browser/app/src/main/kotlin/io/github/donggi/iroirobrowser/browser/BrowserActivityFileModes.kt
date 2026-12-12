package io.github.donggi.iroirobrowser.browser

import java.util.Locale

/**
 * 쪽의 파일 고르기 요청 가운데 받는 것 — '열기'(하나·여럿)뿐이다. 폴더 통째(`MODE_OPEN_FOLDER` 2 — API 37 의 상수라 수로 적는다)와 저장할 파일
 * (`MODE_SAVE` 3)은 File System Access 의 것이고, 쪽에 폴더 전체나 쓸 수 있는 새 파일을 내어 주게 된다 — 받지 않는다(모르는 값도).
 * 받는 요청의 고르는 창도 앱이 짓는다([mimeTypes] — 읽기만 주는 `ACTION_GET_CONTENT`).
 */
internal object BrowserActivityFileModes {
    private const val MODE_OPEN = 0
    private const val MODE_OPEN_MULTIPLE = 1
    private const val MAX_TYPES = 32

    fun isPlainOpen(mode: Int): Boolean = mode == MODE_OPEN || mode == MODE_OPEN_MULTIPLE

    fun isMultiple(mode: Int): Boolean = mode == MODE_OPEN_MULTIPLE

    /**
     * 입력의 `accept` 를 고르는 창에 넘길 MIME 형식들로 — 비었으면 거르지 않는다(모든 파일). 확장자 꼴(`.pdf`)은 [ofExtension] 으로 바꾼다.
     * 하나라도 읽지 못하면(모르는 확장자·형식이 아닌 글) 거르지 않는다 — 걸러서 고를 수 없게 되는 것보다 낫다.
     */
    fun mimeTypes(accept: List<String>, ofExtension: (String) -> String?): List<String> {
        val out = LinkedHashSet<String>()
        for (raw in accept) {
            for (piece in raw.split(',')) {
                val entry = piece.trim().lowercase(Locale.ROOT)
                if (entry.isEmpty()) continue
                val type = if (entry.startsWith(".")) ofExtension(entry.substring(1))?.lowercase(Locale.ROOT) else entry
                if (type == null || !isMimeType(type)) return emptyList()
                out.add(type)
                if (out.size > MAX_TYPES) return emptyList()
            }
        }
        return if ("*/*" in out) emptyList() else out.toList()
    }

    private fun isMimeType(s: String): Boolean {
        val slash = s.indexOf('/')
        if (slash <= 0 || slash != s.lastIndexOf('/') || slash == s.length - 1 || s.length > 127) return false
        return s.all { it == '/' || it == '*' || it in 'a'..'z' || it in '0'..'9' || it in "!#&^_.+-" }
    }
}
