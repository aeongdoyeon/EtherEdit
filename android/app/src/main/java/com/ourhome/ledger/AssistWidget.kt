package com.ourhome.ledger

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/** 홈 화면 위젯: 비서의 마지막 말 + 「비서에게 물어보기」 + 최근 스크린샷 보내기 */
class AssistWidget : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) = draw(ctx, mgr, ids)

    companion object {
        private fun sp(ctx: Context) = ctx.getSharedPreferences("widget", Context.MODE_PRIVATE)

        fun refresh(ctx: Context, lastText: String? = null) {
            if (lastText != null) sp(ctx).edit().putString("last", lastText.replace(Regex("\\s+"), " ").take(200)).apply()
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, AssistWidget::class.java))
            if (ids.isNotEmpty()) draw(ctx, mgr, ids)
        }

        private fun pi(ctx: Context, code: Int, i: Intent) =
            PendingIntent.getActivity(ctx, code, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        private fun draw(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
            val v = RemoteViews(ctx.packageName, R.layout.widget_assist)
            v.setTextViewText(R.id.w_text, sp(ctx).getString("last", null) ?: "무엇이든 물어보세요. 스크린샷이나 파일도 보낼 수 있습니다.")
            val chat = Intent(ctx, DashboardActivity::class.java).setAction("open_chat").putExtra("open", "chat")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            v.setOnClickPendingIntent(R.id.w_msg, pi(ctx, 1, chat))
            v.setOnClickPendingIntent(R.id.w_ask, pi(ctx, 2, Intent(ctx, QuickAskActivity::class.java).setAction("ask").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)))
            v.setOnClickPendingIntent(R.id.w_mic, pi(ctx, 4, Intent(ctx, VoiceActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)))
            v.setOnClickPendingIntent(R.id.w_shot, pi(ctx, 3, Intent(ctx, QuickAskActivity::class.java).setAction("screenshot").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)))
            mgr.updateAppWidget(ids, v)
        }
    }
}
