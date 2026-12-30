package com.ourhome.ledger

/** 로그인, 비밀번호, 인증번호를 알아보고 가리는 규칙 (안드로이드 없이 시험할 수 있게 따로) */
object Auth {
    private val SECRET = Regex("비밀 ?번호|인증 ?번호|인증 ?코드|핀 ?번호|보안 ?카드|\\bPIN\\b|\\bOTP\\b|password|passcode|verification code", RegexOption.IGNORE_CASE)
    private val WORD = Regex("패턴을|지문|얼굴 ?인증|생체|본인 ?인증|간편 ?인증|인증서|로그인(하기|해|이 필요| 방법|하세요|하고|하시)|^.{0,8}로그인$|sign ?in|log ?in", RegexOption.IGNORE_CASE)
    /** 비밀번호나 인증번호를 다루는 말 */
    fun secret(t: String) = SECRET.containsMatchIn(t)
    /** 로그인하는 화면에 있는 말. 「최근 로그인 12.30」 같은 건 아님 */
    fun word(t: String) = t.length <= 40 && (secret(t) || WORD.containsMatchIn(t))
    /** 문자, 알림 글 속 인증번호 숫자를 가림 */
    fun hide(t: String) = if (secret(t)) t.replace(Regex("(?<!\\d)\\d{3}[ -]?\\d{1,5}(?!\\d)"), "••••") else t
    /** 로그인 부탁에 단 답에서 비밀번호, 인증번호처럼 보이는 낱말을 지움 */
    fun clean(t: String) = t.replace(Regex("[!-~]{4,}")) { m -> if (m.value.any { !it.isLetter() }) "(비밀 글자 같아서 지움)" else m.value }
}

/** 로그인이 끝났는지: 부탁할 때 보던 그 앱에서, 로그인 화면이 한 번 보였다가 2초쯤 계속 안 보이면 끝난 것 (0.7초마다 물어봄) */
class LoginWatch(private val pkg: String?) {
    private var seen = false; private var clear = 0
    fun tick(cur: String?, auth: Boolean, texts: Int): Boolean {
        if (cur == null || cur != pkg) { clear = 0; return false }   // 문자나 인증 앱을 보러 간 사이
        if (auth) { seen = true; clear = 0; return false }
        if (!seen || texts < 4) { clear = 0; return false }   // 불러오는 중인 빈 화면
        return ++clear >= 3
    }
}
