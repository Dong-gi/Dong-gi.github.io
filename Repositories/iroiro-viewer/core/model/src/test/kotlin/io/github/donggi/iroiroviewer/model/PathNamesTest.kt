package io.github.donggi.iroiroviewer.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PathNamesTest {

    @Test
    fun `마지막 조각만 준다`() {
        assertEquals("보고서 (최종).hwpx", PathNames.lastSegment("/storage/emulated/0/Documents/보고서 (최종).hwpx"))
        assertEquals("a.pdf", PathNames.lastSegment("a.pdf"))
        assertEquals("", PathNames.lastSegment(""))
    }

    @Test
    fun `끝의 빗금은 떼고 자른다`() {
        // 폴더로 연 만화의 경로가 빗금으로 끝날 수 있다(`File` 의 정규화와 같은 답).
        assertEquals("만화", PathNames.lastSegment("/storage/emulated/0/만화/"))
        assertEquals("", PathNames.lastSegment("/"))
    }

    /** 방향을 바꾸는 보이지 않는 글자 열둘 — 그리고 그것이 아닌 비슷한 글자(잇는 글자·아랍 글자)는 건드리지 않는다. */
    @Test
    fun `방향 제어 글자를 가린다`() {
        val controls = listOf(0x061C, 0x200E, 0x200F, 0x202A, 0x202B, 0x202C, 0x202D, 0x202E, 0x2066, 0x2067, 0x2068, 0x2069)
        for (code in controls) assertTrue(PathNames.isBidiControl(Char(code)), "U+%04X".format(code))
        // 잇는 글자(ZWJ·ZWNJ — 이모지와 인도 글자에 쓴다)·아랍 글자·한글·빈칸은 아니다.
        for (code in listOf(0x200C, 0x200D, 0x2029, 0x0627, 0xAC00, 0x0020, 0x202F, 0x2065, 0x206A)) {
            assertFalse(PathNames.isBidiControl(Char(code)), "U+%04X".format(code))
        }
    }

    /** 화면에 보일 이름 — `invoice` + U+202E + `fdp.apk` 가 'invoicekpa.pdf' 로 보이지 않게 그 글자를 보이는 표시로 바꾼다. 실제 이름은 그대로다. */
    @Test
    fun `화면에는 방향 제어 글자를 보이는 표시로 적는다`() {
        val spoofed = "invoice" + Char(0x202E) + "fdp.apk"
        val shown = PathNames.forDisplay(spoofed)
        assertEquals("invoice" + PathNames.BIDI_MARK + "fdp.apk", shown)
        assertTrue(shown.endsWith(".apk"), "진짜 확장자가 끝에 보인다")
        assertTrue(shown.none(PathNames::isBidiControl))
        // 여럿이어도, 격리(U+2066~2069)여도.
        assertEquals("a" + PathNames.BIDI_MARK + "b" + PathNames.BIDI_MARK + "c", PathNames.forDisplay("a" + Char(0x2067) + "b" + Char(0x2069) + "c"))
        // 그 글자가 없으면 같은 문자열 그대로(아랍 글자·이모지·이모지를 잇는 ZWJ 도).
        val plain = "보고서 (최종) " + Char(0x0627) + "👍🏽 👨" + Char(0x200D) + "👩.pdf"
        assertSame(plain, PathNames.forDisplay(plain))
    }

    /** 방향 제어 말고도 보이지 않거나 빈칸처럼 보이는 글자 — 어디에 있든 가린다. */
    @Test
    fun `보이지 않는 글자를 가린다`() {
        val hidden = (0x0080..0x009F) + listOf(0x2028, 0x2029, 0x200B, 0xFEFF, 0x115F, 0x1160, 0x3164, 0xFFA0) +
            listOf(0x061C, 0x200E, 0x200F, 0x202A, 0x202E, 0x2066, 0x2069)
        for (code in hidden) {
            val c = String(Character.toChars(code))
            assertTrue(PathNames.isAlwaysHidden(code), "U+%04X".format(code))
            assertEquals("a" + PathNames.BIDI_MARK + "b.pdf", PathNames.forDisplay("a" + c + "b.pdf"), "U+%04X".format(code))
            assertEquals("a_b.pdf", PathNames.replaceHidden("a" + c + "b.pdf", '_'), "U+%04X".format(code))
        }
        // 보이는 글자·빈칸·한글 음절·옛한글 자모(채움 글자가 아닌 것)·이웃한 코드는 아니다.
        for (code in listOf(0x0020, 0x00A0, 0x007E, 0x00A1, 0xAC00, 0x1100, 0x1161, 0x3131, 0x3165, 0xFFA1, 0x200A, 0x2027, 0x202F, 0xFEFE)) {
            assertFalse(PathNames.isAlwaysHidden(code), "U+%04X".format(code))
        }
    }

    /**
     * 서식 문자(Cf)를 기본으로 가리고, 범주가 달라도 보이지 않는 글자를 더한다 — 보조 평면의 글자(태그·악보 서식)도 코드 포인트 하나로 본다.
     * 보이게 그려지는 서식 문자와 이체 선택자는 둔다.
     */
    @Test
    fun `서식 문자와 보조 평면의 보이지 않는 글자도 가린다`() {
        val hidden = listOf(0x2060, 0x00AD, 0x180E, 0x2061, 0x2062, 0x2063, 0x2064, 0x206A, 0x206F, 0x034F, 0x17B4, 0x17B5, 0x2800) +
            listOf(0xE0001, 0xE0020, 0xE0041, 0xE007F, 0x1D173, 0x1D17A, 0xFFF9)
        for (code in hidden) {
            val c = String(Character.toChars(code))
            assertEquals("a" + PathNames.BIDI_MARK + "b.pdf", PathNames.forDisplay("a" + c + "b.pdf"), "U+%04X".format(code))
            assertEquals("a_b.pdf", PathNames.replaceHidden("a" + c + "b.pdf", '_'), "U+%04X".format(code))
            assertTrue(PathNames.hasHidden("a" + c), "U+%04X".format(code))
        }
        // 여럿이 이어져도 글자마다 하나씩(보조 평면의 글자도 표시 하나).
        val tags = String(Character.toChars(0xE0063)) + String(Character.toChars(0xE0064))
        assertEquals("a__.txt", PathNames.replaceHidden("a" + tags + ".txt", '_'))
        // 보이게 그려지는 서식 문자, 이체 선택자(한자·이모지), 몽골 자유 이체 선택자(Mn)는 둔다. C0·DEL 은 이름을 짓는 쪽이 저마다 거른다.
        for (code in listOf(0x0001, 0x001F, 0x007F, 0x0600, 0x0605, 0x06DD, 0x070F, 0x0890, 0x08E2, 0x110BD, 0x110CD, 0xFE00, 0xFE0E, 0xFE0F, 0xE0100, 0x180B)) {
            assertFalse(PathNames.isAlwaysHidden(code), "U+%04X".format(code))
        }
        val variant = "葛" + String(Character.toChars(0xE0100)) + "飾.txt"
        assertSame(variant, PathNames.forDisplay(variant))
    }

    /** 지역 깃발 이모지(검은 깃발 + 태그 글자 + 끝 태그)의 태그 글자는 둔다 — 그 자리를 벗어나면 가린다. */
    @Test
    fun `깃발 이모지 안의 태그 글자는 둔다`() {
        fun tags(s: String) = s.map { String(Character.toChars(0xE0000 + it.code)) }.joinToString("")
        val cancel = String(Character.toChars(0xE007F))
        val flag = String(Character.toChars(0x1F3F4))
        val scotland = flag + tags("gbsct") + cancel + " 여행.jpg"
        assertSame(scotland, PathNames.forDisplay(scotland))
        val m = PathNames.BIDI_MARK
        // 깃발 없이, 끝 태그 없이, 끝 태그 뒤에 이어진 태그는 가린다.
        assertEquals("a" + m + m + m + ".jpg", PathNames.forDisplay("a" + tags("gb") + cancel + ".jpg"))
        assertEquals(flag + m + m + ".jpg", PathNames.forDisplay(flag + tags("gb") + ".jpg"))
        assertEquals(flag + tags("gb") + cancel + m + ".jpg", PathNames.forDisplay(flag + tags("gb") + cancel + tags("x") + ".jpg"))
    }

    /**
     * 잇는 글자(ZWJ U+200D·ZWNJ U+200C)는 **자리를 보고** 가른다 — 이모지 묶음과 그 글자를 쓰는 문자(아랍·인도 문자) 안에서는 두고,
     * 아무것도 잇지 않는 자리(라틴·한글 사이, 처음·끝, 점 앞)에서는 가린다. 그런 자리의 잇는 글자는 `a.pdf` 와 똑같아 보이는 다른 이름을 짓는다.
     */
    @Test
    fun `잇는 글자는 잇는 자리에서만 둔다`() {
        val zwj = Char(0x200D)
        val zwnj = Char(0x200C)
        // 이모지 묶음(가족·피부색·이모지 꼴 선택자 뒤).
        val family = "👨" + zwj + "👩" + zwj + "👧.jpg"
        assertSame(family, PathNames.forDisplay(family))
        val heart = "❤" + Char(0xFE0F) + zwj + "🔥.png"
        assertSame(heart, PathNames.forDisplay(heart))
        // 뒤 글자가 보조 평면 밖의 그림 글자(U+2194·2195 — 고개 젓기·끄덕이기), 피부색 뒤의 ZWJ.
        val shake = "🙂" + zwj + Char(0x2194) + Char(0xFE0F) + ".gif"
        assertSame(shake, PathNames.forDisplay(shake))
        val nod = "🙂" + zwj + Char(0x2195) + Char(0xFE0F) + ".gif"
        assertSame(nod, PathNames.forDisplay(nod))
        val coder = "👩🏽" + zwj + "💻.png"
        assertSame(coder, PathNames.forDisplay(coder))
        // 페르시아어의 ZWNJ(아랍 문자 사이), 데바나가리의 ZWJ·ZWNJ.
        val persian = "می" + zwnj + "خواهم.txt"
        assertSame(persian, PathNames.forDisplay(persian))
        // 하라카트(물려받는 문자 — U+064E 파트하) 뒤, 타트윌(U+0640 — 공통 문자) 앞뒤의 ZWNJ 도 아랍 문자 안이다.
        val harakat = "ب" + Char(0x064E) + zwnj + "ت.txt"
        assertSame(harakat, PathNames.forDisplay(harakat))
        val tatweel = "ب" + Char(0x0640) + zwnj + "ت.txt"
        assertSame(tatweel, PathNames.forDisplay(tatweel))
        val tatweel2 = "ب" + zwnj + Char(0x0640) + ".txt"
        assertSame(tatweel2, PathNames.forDisplay(tatweel2))
        val hindi = "क्" + zwj + "ष.txt"
        assertSame(hindi, PathNames.forDisplay(hindi))
        val hindi2 = "क्" + zwnj + "ष.txt"
        assertSame(hindi2, PathNames.forDisplay(hindi2))
        // 아무것도 잇지 않는 자리.
        val m = PathNames.BIDI_MARK
        assertEquals("a" + m + "b.pdf", PathNames.forDisplay("a" + zwj + "b.pdf"))
        assertEquals("a" + m + "b.pdf", PathNames.forDisplay("a" + zwnj + "b.pdf"))
        assertEquals("보고" + m + "서.hwp", PathNames.forDisplay("보고" + zwj + "서.hwp"))
        assertEquals(m + "a.pdf", PathNames.forDisplay(zwj + "a.pdf"))
        assertEquals("a.pdf" + m, PathNames.forDisplay("a.pdf" + zwnj))
        assertEquals("👍" + m + ".pdf", PathNames.forDisplay("👍" + zwj + ".pdf"))
        // ZWNJ 는 이모지를 잇지 않는다. 다른 문자끼리(아랍 ↔ 데바나가리)도 잇지 않는다.
        assertEquals("👨" + m + "👩", PathNames.forDisplay("👨" + zwnj + "👩"))
        assertEquals("م" + m + "क", PathNames.forDisplay("م" + zwnj + "क"))
        // 결합 부호만 있고 바탕 글자가 라틴이면 잇지 않는다.
        assertEquals("e" + Char(0x0301) + m + "b", PathNames.forDisplay("e" + Char(0x0301) + zwnj + "b"))
        assertTrue(PathNames.hasHidden("a" + zwj + "b"))
        assertFalse(PathNames.hasHidden(family))
    }

    /** 같은 자리를 가리킬 수 있는 이름의 열쇠 — 대소문자와 조합형·완성형을 하나로 본다. */
    @Test
    fun `겹침 열쇠는 대소문자와 정규화를 모은다`() {
        assertEquals(PathNames.collisionKey("IMG_1.JPG"), PathNames.collisionKey("img_1.jpg"))
        val composed = "caf" + Char(0x00E9) + ".txt"
        val decomposed = "cafe" + Char(0x0301) + ".txt"
        assertEquals(PathNames.collisionKey(composed), PathNames.collisionKey(decomposed))
        assertEquals(PathNames.collisionKey("한글.TXT"), PathNames.collisionKey("한글.txt"))
        // 기기의 언어와 상관없다(터키어의 점 있는 I 같은 갈림이 없다).
        assertEquals("title.pdf", PathNames.collisionKey("TITLE.pdf"))
        assertFalse(PathNames.collisionKey("a.jpg") == PathNames.collisionKey("b.jpg"))
    }

    @Test
    fun `역슬래시는 이름의 글자다`() {
        // 안드로이드에서는 구분자가 아니다 — 윈도의 JVM 이 읽는 대로 자르면 기기와 다른 답을 시험한다.
        assertEquals("a\\b.pdf", PathNames.lastSegment("/storage/emulated/0/a\\b.pdf"))
    }

    /** 잇는 글자가 연달아 오면 모두 가린다. 앞뒤에서 건너뛰는 결합 부호는 상한까지만 — 그 너머의 바탕 글자는 보지 않는다. */
    @Test
    fun `연달아 온 잇는 글자와 긴 결합 부호 줄은 잇지 않는다`() {
        val zwnj = Char(0x200C)
        val zwj = Char(0x200D)
        val m = PathNames.BIDI_MARK
        assertEquals("ب" + m + m + "ت", PathNames.forDisplay("ب" + zwnj + zwnj + "ت"))
        assertEquals("ب" + m + m + "ت", PathNames.forDisplay("ب" + zwj + zwnj + "ت"))
        val fatha = Char(0x064E)
        val few = "ب" + fatha.toString().repeat(32) + zwnj + "ت"
        assertSame(few, PathNames.forDisplay(few))
        val many = "ب" + fatha.toString().repeat(40) + zwnj + "ت"
        assertEquals("ب" + fatha.toString().repeat(40) + m + "ت", PathNames.forDisplay(many))
        // 깃발 태그 묶음이 상한보다 길면 깃발이 아니다.
        val flag = String(Character.toChars(0x1F3F4))
        val cancel = String(Character.toChars(0xE007F))
        val longTags = String(Character.toChars(0xE0061)).repeat(40)
        assertFalse(PathNames.forDisplay(flag + longTags + cancel) == flag + longTags + cancel)
    }

    /**
     * 판정은 이름 길이에 선형이다 — 압축 안의 이름은 64 KiB 까지 오고 그 목록이 주 스레드에서 [PathNames.forDisplay] 를 지난다. 잇는 글자 수만 개,
     * 깃발 + 태그 수만 개, 결합 부호와 잇는 글자를 번갈아 이은 이름이 하나에 1초를 넘지 않는다(고치기 전에는 잇는 글자 줄이 제곱으로 걸었다).
     */
    @Test
    fun `긴 적대적 이름도 선형 시간에 판정한다`() {
        val zwnj = String(Character.toChars(0x200C))
        val names = listOf(
            "ب" + zwnj.repeat(21_000) + "ت",
            String(Character.toChars(0x1F3F4)) + String(Character.toChars(0xE0061)).repeat(16_000),
            String(Character.toChars(0x1F3F4)) + String(Character.toChars(0xE0061)).repeat(16_000) + String(Character.toChars(0xE007F)),
            ("ب" + Char(0x064E).toString().repeat(31) + zwnj).repeat(950) + "ت",
            "ب" + Char(0x064E).toString().repeat(21_000) + zwnj + "ت",
        )
        for (name in names) {
            assertTrue(name.toByteArray().size <= 65_536 + 8, "이름이 64 KiB 안팎이어야 한다: ${name.toByteArray().size}")
            val start = System.nanoTime()
            PathNames.hasHidden(name)
            PathNames.forDisplay(name)
            PathNames.replaceHidden(name, '_')
            val ms = (System.nanoTime() - start) / 1_000_000
            assertTrue(ms < 1_000, "${name.length}자 이름에 ${ms}ms")
        }
    }

    /** 화면에서는 C0 제어 문자와 DEL 도 가린다 — 줄바꿈이 든 이름이 목록 한 줄을 깨지 않게. 짓는 쪽의 [PathNames.replaceHidden] 은 그대로 둔다. */
    @Test
    fun `화면에서는 줄바꿈과 제어 문자도 가린다`() {
        val m = PathNames.BIDI_MARK
        assertEquals("a" + m + "b.txt", PathNames.forDisplay("a\nb.txt"))
        assertEquals("a" + m + "b.txt", PathNames.forDisplay("a\tb.txt"))
        assertEquals("a" + m + m + "b.txt", PathNames.forDisplay("a" + Char(0x0000) + Char(0x007F) + "b.txt"))
        assertEquals("a\nb.txt", PathNames.replaceHidden("a\nb.txt", '_'))
        assertFalse(PathNames.hasHidden("a\nb.txt"))
    }
}
