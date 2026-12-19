package io.github.donggi.iroiroviewer.model

/**
 * 경로에서 사람에게 보일 이름을 뗀다.
 *
 * 뷰어 넷(문서·텍스트·압축·만화)이 여는 중·실패 화면의 제목에 파일 이름을 적는다 — 무엇을 열다 실패했는지, '다른 앱으로
 * 열기' 가 무엇을 넘기는지 보이게 하려는 것이다. feature 끼리 참조할 수 없어 모듈마다
 * 한 벌씩 들면 한쪽만 고쳐지는 날이 오므로 여기 하나로 둔다.
 */
object PathNames {

    /**
     * 경로의 마지막 조각. **전체 경로를 화면에 적지 않는다** — 막대 한 줄에 들지 않고, 캡처·화면 공유로 폴더 구조가 새어 나간다.
     *
     * 안드로이드의 구분자는 언제나 `/` 라 글자로 자른다 — `File.name` 은 윈도에서 도는 JVM 시험에서 역슬래시까지 구분자로
     * 읽어, 기기와 다른 답을 시험하게 된다(`ShareHelper.isUnderRoots` 와 같은 까닭). 끝의 빗금은 떼고 자른다(`File` 이 그렇게
     * 정규화한다).
     */
    fun lastSegment(path: String): String = path.trimEnd('/').substringAfterLast('/')

    /**
     * 글의 방향을 바꾸는 **보이지 않는 글자**인가 — 파일 이름에 넣어 확장자를 위장할 수 있다.
     * U+061C(아랍 글자 표시)·U+200E·U+200F(왼쪽에서 오른쪽·오른쪽에서 왼쪽 표시)·U+202A~202E(끼워 넣기·덮어쓰기 — U+202E 가
     * '오른쪽에서 왼쪽으로 덮어쓰기')·U+2066~2069(격리). 이름에 끼면 `invoice` + U+202E + `fdp.apk` 가 화면에서 'invoicekpa.pdf' 로
     * 보인다 — 확장자를 속인다. 이 앱이 짓거나 받는 이름에서는 `_` 로 바꾸고(`PathRules.sanitize`), 이미 있는 이름은 화면에서만
     * [forDisplay] 로 드러낸다. (소스에 그 글자를 날것으로 적지 않는다 — 언제나 이스케이프로.)
     */
    fun isBidiControl(c: Char): Boolean =
        c == '\u061C' || c == '\u200E' || c == '\u200F' ||
            c in '\u202A'..'\u202E' || c in '\u2066'..'\u2069'

    /**
     * 이름에 끼면 **보이지 않거나 빈칸처럼 보여** 두 이름을 같아 보이게 하거나 이름을 끊어 보이게 하는 글자([cp] — 코드 포인트)인가 — 어디에 있든
     * 가린다. 기본은 일반 범주로 본다 — C1 제어 문자(U+0080~009F)와 서식 문자(Cf — 방향 제어, U+200B 폭 없는 빈칸, U+00AD 무른 붙임표, U+2060~2064,
     * U+206A~206F, U+180E, U+FEFF, 언어 태그 U+E0001, 악보의 U+1D173~1D17A …), 줄·문단 나눔(Zl·Zp — U+2028·2029). 범주가 다른 보이지 않는
     * 글자도 더한다 — U+034F(조합 글자 이음), U+17B4·17B5(크메르의 소리 없는 모음), U+2800(빈 점자), 한글 채움 글자(U+115F·1160·3164·FFA0 — 글꼴이
     * 빈칸으로 그린다).
     *
     * 빼는 것 — **보이게 그려지는** 서식 문자(아랍의 숫자 앞 기호 U+0600~0605·06DD·0890·0891·08E2, 시리아의 U+070F, 카이티의 U+110BD·110CD),
     * 자리를 보고 가르는 글자([isHiddenAt] — 잇는 글자 ZWNJ·ZWJ, 깃발 이모지의 태그 글자 U+E0020~E007F). 이체 선택자(U+FE00~FE0F 등)는 서식 문자가
     * 아니고(Mn) 이모지·한자에 늘 쓰이므로 두었다. C0 제어 문자와 DEL 은 여기서 다루지 않는다 — 이름을 짓는 쪽이 저마다 이미 거른다
     * (`PathRules.sanitize` 는 `_` 로, 편집기의 `OutputNames`·`cleanName` 은 뺀다).
     */
    fun isAlwaysHidden(cp: Int): Boolean {
        if (cp == ZWNJ || cp == ZWJ || cp in TAG_RANGE) return false
        if (cp in VISIBLE_FORMAT) return false
        if (cp in EXTRA_HIDDEN) return true
        if (cp < 0x20 || cp == 0x7F) return false
        return when (Character.getType(cp).toByte()) {
            Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> true
            else -> false
        }
    }

    /**
     * [name] 의 [index] 자리(그 자리에서 시작하는 코드 포인트 — 서로게이트 쌍의 뒤쪽 자리면 거짓)가 가릴 글자인가. [isAlwaysHidden] 에 더해 자리를 보는
     * 글자가 셋이다.
     *
     * - **ZWJ**(U+200D) — 이모지 묶음 안(앞이 그림 글자·이모지 꼴 선택자·피부색, 뒤가 그림 글자 — `Character.isExtendedPictographic`)이면 둔다.
     * - **ZWNJ·ZWJ** — 잇는 글자를 쓰는 문자(아랍·시리아·응코·몽골·인도 문자) 안이면 둔다. 앞뒤의 문자를 볼 때 결합 부호·물려받는 문자(아랍의
     *   하라카트 따위)는 건너뛰어 그 바탕 글자의 문자로 보고(최대 [MAX_MARKS]개), 아랍의 늘임 글자(타트윌 U+0640 — 문자는 공통)는 어느 잇는 문자와도
     *   맞는 것으로 본다. 잇는 글자가 **연달아** 오면 어느 것도 잇는 자리가 아니다(옆이 잇는 글자다) — 모두 가린다.
     * - **태그 글자**(U+E0020~E007F) — 검은 깃발(U+1F3F4) 바로 뒤에서 시작해 끝 태그(U+E007F)로 닫히는 묶음 안(지역 깃발 이모지)이면 둔다. 묶음은
     *   [MAX_TAGS]개까지만 본다(실제 깃발의 태그는 열 개도 안 된다).
     *
     * 그 밖(라틴·한글 사이, 이름의 처음·끝, 점 앞)에서는 아무것도 바꾸지 않는 보이지 않는 글자라 `a.pdf` 와 같아 보이는 다른 이름을 짓는다.
     *
     * 한 자리의 판정은 앞뒤를 상한만큼만 본다 — 이름 전체([hasHidden]·[replaceHidden])는 이름 길이에 선형이다. 압축 안의 이름은 64 KiB 까지
     * 올 수 있고 그 목록이 주 스레드에서 [forDisplay] 를 지나므로, 같은 글자를 수만 개 이은 이름이 목록을 멈추게 하면 안 된다.
     */
    fun isHiddenAt(name: CharSequence, index: Int): Boolean {
        val c = name[index]
        if (Character.isLowSurrogate(c) && index > 0 && Character.isHighSurrogate(name[index - 1])) return false
        val cp = Character.codePointAt(name, index)
        return when {
            cp == ZWNJ || cp == ZWJ -> !joins(name, index, cp)
            cp in TAG_RANGE -> !inFlagTags(name, index)
            else -> isAlwaysHidden(cp)
        }
    }

    /** 이름에 가릴 글자([isHiddenAt])가 있는가. */
    fun hasHidden(name: CharSequence): Boolean {
        var i = 0
        while (i < name.length) {
            if (isHiddenAt(name, i)) return true
            i += Character.charCount(Character.codePointAt(name, i))
        }
        return false
    }

    /** 가릴 글자([isHiddenAt])를 [replacement] 하나로 바꾼다(보조 평면의 글자도 하나로). 없으면 같은 문자열을 그대로 돌려준다. */
    fun replaceHidden(name: String, replacement: Char): String = replace(name, replacement, alsoC0 = false)

    /** [isHiddenAt] 인 글자(그리고 [alsoC0] 면 C0 제어 문자와 DEL)를 [replacement] 하나로. 없으면 같은 문자열. */
    private fun replace(name: String, replacement: Char, alsoC0: Boolean): String {
        fun hit(i: Int): Boolean {
            if (alsoC0) {
                val c = name[i].code
                if (c < 0x20 || c == 0x7F) return true
            }
            return isHiddenAt(name, i)
        }
        var first = -1
        var i = 0
        while (i < name.length) {
            if (hit(i)) {
                first = i
                break
            }
            i += Character.charCount(Character.codePointAt(name, i))
        }
        if (first < 0) return name
        return buildString(name.length) {
            append(name, 0, first)
            var j = first
            while (j < name.length) {
                val n = Character.charCount(Character.codePointAt(name, j))
                if (hit(j)) append(replacement) else append(name, j, j + n)
                j += n
            }
        }
    }

    /** 가린 글자를 화면에서 대신하는 표시 — U+FFFD(대체 문자). 무언가 숨어 있었다는 것이 보인다. */
    const val BIDI_MARK = '\uFFFD'

    /**
     * **화면에 보일** 이름 — 방향 제어 글자와 보이지 않는 글자([isHiddenAt])를 눈에 보이는 표시([BIDI_MARK])로 바꾼다. 그 글자가 없으면 같은
     * 문자열을 그대로 돌려준다. **실제 이름은 바꾸지 않는다** — 파일을 찾고 열고 넘기는 데는 언제나 원래 이름을 쓴다. 목록·격자·정보 시트·받은
     * 화면·뷰어의 제목·압축 안의 항목·재생 화면이 이것을 지난다.
     *
     * 화면에서는 C0 제어 문자와 DEL 도 가린다 — 이름을 짓는 쪽은 저마다 거르지만([isAlwaysHidden]), 이미 있는 이름(리눅스에서는 줄바꿈도 이름의
     * 글자다)이나 압축 안의 항목 이름은 그대로 온다. 줄바꿈이 든 이름이 목록 한 줄을 깨지 않게 한다.
     */
    fun forDisplay(name: String): String = replace(name, BIDI_MARK, alsoC0 = true)

    /**
     * 이름이 **같은 자리를 가리킬 수 있는가**를 견주는 열쇠 — NFC 로 모은 뒤 `Locale.ROOT` 소문자. SD 카드의 FAT·exFAT 는 대소문자를 가리지
     * 않는다(정규화는 가리지 않는다 — 조합형·완성형 `é` 는 다른 이름이다). 공유 저장소(FUSE)의 아래 파일시스템은 ext4 의 casefold 로 대소문자를
     * 가리지 않고, 커널의 UTF-8 casefold 가 정규화까지 모은다고 알고 있다(추측 — 기기에서 확인하지 않았다). 그래서 둘을 함께 모은 쪽으로 넓게 본다 —
     * 한 작업 안에서 이 열쇠가 같은 둘은 서로를 덮을 수 있다고 본다(파일 작업·압축 풀기 — 덮어쓰기를 골랐어도 둘째는 새 이름으로).
     *
     * 한계 — 소문자 변환은 완전한 casefold 가 아니다. `ß` 와 `SS`, 그리스의 끝 시그마 `ς` 와 `σ`, 합자(`ﬁ` 와 `fi`)처럼 casefold 가 모으는 짝
     * 몇을 다른 열쇠로 본다 — 그런 둘을 대소문자를 가리지 않는 볼륨에 함께 옮기면 예전처럼 대상의 있음([java.io.File.exists])만 본다.
     */
    fun collisionKey(name: String): String =
        java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFC).lowercase(java.util.Locale.ROOT)

    private const val ZWNJ = 0x200C
    private const val ZWJ = 0x200D
    private const val TATWEEL = 0x0640
    private const val BLACK_FLAG = 0x1F3F4
    private const val CANCEL_TAG = 0xE007F
    private val TAG_RANGE = 0xE0020..0xE007F

    /** 잇는 글자의 앞뒤에서 건너뛰는 결합 부호의 상한. 실제 글에서 바탕 글자 하나에 붙는 부호는 몇 개다. */
    private const val MAX_MARKS = 32

    /** 깃발 이모지의 태그 묶음으로 보는 태그 글자 수의 상한(끝 태그 포함). 실제 깃발은 `gbsct` + 끝 태그처럼 열 개도 안 된다. */
    private const val MAX_TAGS = 32

    /** 서식 문자(Cf)지만 보이게 그려지는 것 — 아랍의 숫자 앞 기호·쪽 끝 표시, 시리아의 약어 표시, 카이티의 숫자 기호. */
    private val VISIBLE_FORMAT = setOf(0x0600, 0x0601, 0x0602, 0x0603, 0x0604, 0x0605, 0x06DD, 0x070F, 0x0890, 0x0891, 0x08E2, 0x110BD, 0x110CD)

    /** 서식 문자가 아닌데 보이지 않거나 빈칸으로 그려지는 것. */
    private val EXTRA_HIDDEN = setOf(0x034F, 0x17B4, 0x17B5, 0x2800, 0x115F, 0x1160, 0x3164, 0xFFA0)

    /** [index] 의 잇는 글자([cp])가 실제로 무언가를 잇는가. */
    private fun joins(name: CharSequence, index: Int, cp: Int): Boolean {
        if (index == 0 || index + 1 >= name.length) return false
        val before = Character.codePointBefore(name, index)
        val after = Character.codePointAt(name, index + 1)
        if (cp == ZWJ && isEmojiBeforeJoiner(before) && Character.isExtendedPictographic(after)) return true
        val left = scriptBefore(name, index) ?: return false
        val right = scriptAfter(name, index + 1) ?: return false
        return left == ANY_JOINING || right == ANY_JOINING || left == right
    }

    /** ZWJ 앞에 올 수 있는 이모지 조각 — 그림 글자, 이모지 꼴 선택자(U+FE0F), 피부색(U+1F3FB~1F3FF). */
    private fun isEmojiBeforeJoiner(cp: Int): Boolean =
        Character.isExtendedPictographic(cp) || cp == 0xFE0F || Character.isEmojiModifier(cp)

    /** 잇는 문자 판정의 답 — 문자 하나, 또는 늘임 글자처럼 어느 잇는 문자와도 맞는 것. */
    private val ANY_JOINING: Any = Any()

    /** [end] 앞쪽으로 결합 부호·물려받는 글자를 건너뛴(최대 [MAX_MARKS]개) 바탕 글자의 잇는 문자. 없거나 잇는 문자가 아니면 null. */
    private fun scriptBefore(name: CharSequence, end: Int): Any? {
        var j = end
        var skipped = 0
        while (j > 0 && skipped <= MAX_MARKS) {
            val cp = Character.codePointBefore(name, j)
            j -= Character.charCount(cp)
            val r = joiningClass(cp)
            if (r !== SKIP) return r
            skipped++
        }
        return null
    }

    /** [start] 부터 뒤쪽으로 결합 부호·물려받는 글자를 건너뛴(최대 [MAX_MARKS]개) 글자의 잇는 문자. */
    private fun scriptAfter(name: CharSequence, start: Int): Any? {
        var j = start
        var skipped = 0
        while (j < name.length && skipped <= MAX_MARKS) {
            val cp = Character.codePointAt(name, j)
            j += Character.charCount(cp)
            val r = joiningClass(cp)
            if (r !== SKIP) return r
            skipped++
        }
        return null
    }

    private val SKIP: Any = Any()

    /**
     * 글자 하나의 잇는 문자 — 문자, [ANY_JOINING](늘임 글자), [SKIP](결합 부호·물려받는 글자 — 바탕 글자를 본다), 그 밖은 null. 잇는 글자 자신
     * (ZWJ·ZWNJ — 문자는 물려받음)은 건너뛰지 않고 null 이다 — 연달아 온 잇는 글자는 모두 가리고, 판정이 그 줄을 따라 길어지지 않는다.
     */
    private fun joiningClass(cp: Int): Any? {
        if (cp == ZWJ || cp == ZWNJ) return null
        if (cp == TATWEEL) return ANY_JOINING
        val script = try {
            Character.UnicodeScript.of(cp)
        } catch (e: IllegalArgumentException) {
            return null
        }
        if (script in JOINING_SCRIPTS) return script
        if (script == Character.UnicodeScript.INHERITED || isMark(cp)) return SKIP
        return null
    }

    private fun isMark(cp: Int): Boolean = when (Character.getType(cp).toByte()) {
        Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK -> true
        else -> false
    }

    /**
     * [index] 의 태그 글자가 지역 깃발 이모지의 태그 묶음(검은 깃발 바로 뒤에서 시작해 끝 태그로 닫힌다) 안에 있는가. 묶음은 끝 태그까지
     * [MAX_TAGS]개 안이어야 한다 — 그보다 길면 깃발이 아니고, 앞뒤를 그 이상 걷지 않는다.
     */
    private fun inFlagTags(name: CharSequence, index: Int): Boolean {
        var start = index
        var before = 0
        while (start > 0) {
            val cp = Character.codePointBefore(name, start)
            if (cp !in TAG_RANGE) break
            if (cp == CANCEL_TAG || ++before >= MAX_TAGS) return false
            start -= Character.charCount(cp)
        }
        if (start == 0 || Character.codePointBefore(name, start) != BLACK_FLAG) return false
        var end = index
        var count = before
        while (end < name.length && count < MAX_TAGS) {
            val cp = Character.codePointAt(name, end)
            if (cp !in TAG_RANGE) return false
            end += Character.charCount(cp)
            count++
            if (cp == CANCEL_TAG) return true
        }
        return false
    }

    private val JOINING_SCRIPTS = setOf(
        Character.UnicodeScript.ARABIC, Character.UnicodeScript.SYRIAC, Character.UnicodeScript.NKO, Character.UnicodeScript.MONGOLIAN,
        Character.UnicodeScript.DEVANAGARI, Character.UnicodeScript.BENGALI, Character.UnicodeScript.GURMUKHI, Character.UnicodeScript.GUJARATI,
        Character.UnicodeScript.ORIYA, Character.UnicodeScript.TAMIL, Character.UnicodeScript.TELUGU, Character.UnicodeScript.KANNADA,
        Character.UnicodeScript.MALAYALAM, Character.UnicodeScript.SINHALA,
    )
}
