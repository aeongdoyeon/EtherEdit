package com.ourhome.ledger

/**
 * 알림/문자가 "돈이 오간 기록"인지 판별.
 * 서버에서 한 번 더 파싱하므로 여기서는 금액 + 거래 키워드가 있는지만 빠르게 거릅니다.
 */
object TxFilter {
    private val AMOUNT = Regex("""\d[\d,]*\s*원""")
    private val TX_WORDS = Regex("""승인|결제|입금|출금|이체|취소|환불|사용|보냈|받았|송금|자동납부|납부|체크카드|일시불|할부""")
    private val NOISE = Regex("""인증번호|광고|이벤트|쿠폰|혜택|당첨|무료수신거부|적립\s*예정|예정\s*금액|청구\s*예정|대출\s*가능|한도\s*조회|투자|수익률""")
    private val FIN_HINT = Regex("""카드|은행|뱅크|페이|pay|Pay|PAY|증권|금고|신협|우체국""")

    /** 문자 앱은 SMS 수신기로 이미 받으므로 알림에서는 제외 (중복 방지) */
    private val SKIP_PACKAGES = setOf(
        "com.samsung.android.messaging", "com.google.android.apps.messaging",
        "com.android.mms", "com.lge.message", "com.android.messaging",
        BuildConfigPkg.SELF
    )

    /** 일반 대화가 섞이는 메신저: 금융 단어가 있어야 통과 (카드 승인 알림톡 등) */
    private val CHAT_PACKAGES = setOf("com.kakao.talk", "jp.naver.line.android", "org.telegram.messenger")

    fun isTransaction(text: String): Boolean =
        AMOUNT.containsMatchIn(text) && TX_WORDS.containsMatchIn(text) && !NOISE.containsMatchIn(text)

    fun acceptPush(pkg: String, title: String, text: String): Boolean {
        if (pkg in SKIP_PACKAGES) return false
        val full = "$title\n$text"
        if (!isTransaction(full)) return false
        if (pkg in CHAT_PACKAGES && !FIN_HINT.containsMatchIn(title)) return false
        return true
    }
}

private object BuildConfigPkg { const val SELF = "com.ourhome.ledger" }
