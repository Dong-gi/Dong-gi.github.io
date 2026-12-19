package io.github.donggi.iroirobrowser.browser

/**
 * 광고 차단의 일반 숨김 — 쪽이 가진 클래스·id 를 모으는 스크립트와 그 답의 상한(순수 — JVM 시험 `PageDialogsTest`). 이름은 쪽이 정한다: 긴 클래스
 * 이름 수천 개로 답을 수십 MB 로 부풀려 앱의 메인 스레드를 묶지 못하게 스크립트가 이름 하나·답 전체를 묶고, 앱은 그보다 큰 답을 버리며 읽기는
 * 일꾼 스레드에서 한다([BrowserActivity] 의 `adCollect`).
 */
object PageNames {

    /** 이름 하나의 길이(UTF-16 단위) — 넘는 이름은 건너뛴다(목록의 일반 숨김 규칙에 그렇게 긴 이름은 없다). */
    const val MAX_NAME = 128

    /**
     * 스크립트가 모으는 이름 글자의 합 — 이 값에 이르면 더 모으지 않는다(요소 하나·클래스 하나마다 본다 — 넘는 것은 마지막 이름 하나, 곧
     * [MAX_NAME] 글자까지).
     */
    const val SCRIPT_BUDGET = 400_000

    /** 앱이 받는 답의 길이(글자) — 넘으면 통째로 버린다. 정직한 쪽의 답은 넘지 않는다(이름 글자 ≤ 40만 128 + 이름 1만 2천 개의 따옴표·쉼표 셋씩). */
    const val MAX_RESULT_CHARS = 512 * 1024

    /**
     * 쪽이 가진 클래스·id 를 모은다(IIFE — 쪽에 이름을 남기지 않는다). 요소 2만·클래스 8,000·id 4,000 까지, **이름은 `[-_A-Za-z0-9]` 로 된 1~[MAX_NAME]
     * 글자만**(광고 목록의 일반 숨김 규칙의 열쇠가 그 꼴이다 — 기본 목록 넷에서 확인. JSON 이스케이프로 답이 부풀지 않는다), 이름 글자의 합
     * [SCRIPT_BUDGET] 까지. 모으는 표는 원형 없는 객체다(`constructor` 같은 이름이 원형의 것과 겹치지 않게). 쪽의 세계에서 돌므로 쪽이 답을 바꿀 수
     * 있다 — 그래서 앱이 [accepts]·[isName] 으로 한 번 더 본다.
     */
    const val COLLECT = "(function(){var c=Object.create(null),i=Object.create(null),n=0,r=/^[-_A-Za-z0-9]{1,$MAX_NAME}$/," +
        "e=document.querySelectorAll('[class],[id]');" +
        "for(var k=0;k<e.length&&k<20000&&n<$SCRIPT_BUDGET;k++){var x=e[k];" +
        "if(typeof x.id==='string'&&r.test(x.id)&&!i[x.id]){i[x.id]=1;n+=x.id.length}var l=x.classList;" +
        "if(l)for(var j=0;j<l.length&&n<$SCRIPT_BUDGET;j++){var y=l[j];if(r.test(y)&&!c[y]){c[y]=1;n+=y.length}}}" +
        "return{c:Object.keys(c).slice(0,8000),i:Object.keys(i).slice(0,4000)}})()"

    /** 이 답을 읽어도 되는가 — 없거나 [MAX_RESULT_CHARS] 를 넘으면 버린다. */
    fun accepts(result: String?): Boolean = result != null && result.length <= MAX_RESULT_CHARS

    /** 쓸 이름인가 — `[-_A-Za-z0-9]` 1~[MAX_NAME] 글자(스크립트의 거르기와 같다 — 쪽이 답을 바꿔 쳐도). */
    fun isName(name: String): Boolean =
        name.length in 1..MAX_NAME && name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }
}
