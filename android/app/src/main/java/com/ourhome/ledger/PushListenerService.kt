package com.ourhome.ledger

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/** 카드사·은행·페이 앱의 푸시 알림을 받아 가계부로 전송 */
class PushListenerService : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val prefs = Prefs(this)
        if (!prefs.pushOn || !prefs.configured) return
        val n = sbn.notification ?: return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val ex = n.extras
        // 활동 기록 대상 앱(네이버 지도 등)의 알림: 「길안내 중 · 목적지」 같은 것
        val logApps = AppLog.apps(this)
        if ((("*" in logApps) || sbn.packageName in logApps) && sbn.packageName != packageName) {
            val ttl = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            // 메신저는 남이 보낸 내용 대신 보낸 사람만
            val t = AppLog.mask(if (sbn.packageName in AppLog.MESSENGERS) "$ttl (메시지)" else
                (ttl + " " + ex.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()).trim())
            if (t.isNotEmpty() && Dedup.firstSeen("act:" + t)) AppLog.add(this, sbn.packageName, "알림", t, "")
        }
        if (n.flags and Notification.FLAG_ONGOING_EVENT != 0) return

        val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val big = ex.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        val body = big ?: ex.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        if (body.isBlank()) return
        if (!TxFilter.acceptPush(sbn.packageName, title, body)) return

        val text = "$title\n$body".trim()
        // 같은 알림이 갱신되며 여러 번 오는 경우 방지
        if (!Dedup.firstSeen(text)) return
        Sender.enqueue(this, text, "알림", appLabel(sbn.packageName), sbn.packageName)
    }

    private fun appLabel(pkg: String): String = try {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) { pkg }
}

object Dedup {
    private val seen = LinkedHashMap<Int, Long>()
    @Synchronized
    fun firstSeen(text: String): Boolean {
        val now = System.currentTimeMillis()
        seen.entries.removeAll { now - it.value > 5 * 60_000 }
        val h = text.hashCode()
        if (seen.containsKey(h)) return false
        seen[h] = now
        return true
    }
}
