package com.ourhome.ledger

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony

/** 카드·은행 문자를 받아 가계부로 전송 */
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val prefs = Prefs(context)
        if (!prefs.smsOn || !prefs.configured) return
        val msgs = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        // 긴 문자는 여러 조각으로 오므로 발신번호별로 합칩니다
        msgs.groupBy { it.originatingAddress ?: "" }.forEach { (from, parts) ->
            val text = parts.joinToString("") { it.messageBody ?: "" }
            if (TxFilter.isTransaction(text) && Dedup.firstSeen(text)) {
                Sender.enqueue(context, text, "문자", from)
            }
        }
    }
}
