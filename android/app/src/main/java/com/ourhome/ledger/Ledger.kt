package com.ourhome.ledger

import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** 폰 안의 모찌가 가계부를 글로 보는 것 (보기만, 고치기 없음). 계산은 assistant/ledger.mjs와 같음: 카드는 쓴 날 기준, 카드대금과 통장 이동과 저축은 뺌 */
object Ledger {
    private val NOT_SPEND = setOf("내부이동", "카드대금", "저축/투자", "저축인출")
    private class Tx(val d: Long, val type: String, val amt: Long, val shop: String, val cat: String, val who: String, val acc: String, val memo: String, val bal: Long?) {
        val spend get() = type == "지출" && cat !in NOT_SPEND
        fun line() = listOf(day(d), shop, "$type ${won(amt)}", cat, who, acc, memo).filter { it.isNotBlank() }.joinToString(" | ")
    }
    private fun iso(s: String): Long = try { SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(s)?.time ?: 0 } catch (_: Exception) { 0 }
    private fun day(t: Long) = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.KOREA).format(Date(t))
    private fun won(n: Long) = "%,d원".format(n)
    private fun top(l: List<Tx>, n: Int, key: (Tx) -> String) = l.groupBy(key).mapValues { e -> e.value.sumOf { it.amt } }.entries.sortedByDescending { it.value }.take(n).joinToString(", ") { "${it.key} ${won(it.value)}" }

    const val HELP = "ledger (오늘과 이번 달) | ledger recent 20 | ledger search 쿠팡 | ledger month 2026-11 | ledger balance | ledger fixed"

    fun answer(d: JSONObject, cmd: String, now: Long = System.currentTimeMillis()): String {
        val a = d.getJSONArray("txs")
        val txs = (0 until a.length()).map { a.getJSONObject(it) }.map { Tx(iso(it.optString("date")), it.optString("type"), it.optLong("amount"), it.optString("merchant"), it.optString("category"),
            it.optString("who"), it.optString("account"), it.optString("memo"), if (it.isNull("balance")) null else it.optLong("balance")) }.sortedByDescending { it.d }
        val w = cmd.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }; val arg = w.drop(1)
        fun cal(f: Calendar.() -> Unit) = Calendar.getInstance().apply { timeInMillis = now; set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0); f() }.timeInMillis
        return when (w.firstOrNull() ?: "overview") {
            "overview" -> {
                val d0 = cal {}; val d1 = cal { add(Calendar.DATE, 1) }; val m0 = cal { set(Calendar.DATE, 1) }
                val td = txs.filter { it.spend && it.d in d0 until d1 }; val mo = txs.filter { it.spend && it.d in m0 until d1 }
                val b = d.optJSONObject("budgets")?.optLong("전체") ?: 0
                val ns = d.optJSONArray("notices"); val soon = (0 until (ns?.length() ?: 0)).map { ns!!.getJSONObject(it) }.map { iso(it.optString("dueDate")) to it }.filter { it.first >= d0 && it.first < d0 + 31 * 86400000L }.sortedBy { it.first }
                "지금 ${day(now)}\n오늘 지출 ${won(td.sumOf { it.amt })} (${td.size}건)\n" + td.joinToString("") { "- ${it.line()}\n" } +
                    "이번 달(1일부터) 지출 ${won(mo.sumOf { it.amt })}" + (if (b > 0) ", 예산 ${won(b)}" else "") + "\n카테고리: ${top(mo, 10) { it.cat }}" +
                    (if (soon.isEmpty()) "" else "\n곧 나갈 돈: " + soon.joinToString(", ") { "${day(it.first).substring(5, 10)} ${it.second.optString("name")} ${won(it.second.optLong("amount"))}" })
            }
            "recent" -> txs.filter { it.d <= now }.take((arg.firstOrNull()?.toIntOrNull() ?: 20).coerceIn(1, 100)).joinToString("\n") { it.line() }.ifEmpty { "없음" }
            "search" -> {
                if (arg.isEmpty()) return "찾을 말을 적어요: ledger search 쿠팡"
                val h = txs.filter { t -> arg.all { t.line().contains(it, true) || t.amt.toString().contains(it.replace(",", "")) } }
                "${h.size}건, 지출 합계 ${won(h.filter { it.spend }.sumOf { it.amt })}" + (if (h.size > 40) " (최근 40건만)" else "") + h.take(40).joinToString("") { "\n" + it.line() }
            }
            "month" -> {
                val m = Regex("^(\\d{4})-(\\d{1,2})$").find(arg.firstOrNull() ?: day(now).substring(0, 7)) ?: return "달은 2026-11처럼 적어요"
                val f = cal { set(m.groupValues[1].toInt(), m.groupValues[2].toInt() - 1, 1) }; val t = Calendar.getInstance().apply { timeInMillis = f; add(Calendar.MONTH, 1) }.timeInMillis
                val l = txs.filter { it.d in f until t }; val sp = l.filter { it.spend }
                "${m.value} 지출 ${won(sp.sumOf { it.amt })}, 수입 ${won(l.filter { it.type == "수입" && it.cat !in NOT_SPEND }.sumOf { it.amt })}\n카테고리: ${top(sp, 20) { it.cat }}\n가게: ${top(sp, 15) { it.shop }}"
            }
            "balance" -> {
                val sms = txs.filter { it.bal != null && it.d <= now }.distinctBy { it.acc }.map { "${it.acc}: ${won(it.bal!!)} (${day(it.d)} 문자)" }
                val bs = d.optJSONObject("balances"); val set = bs?.keys()?.asSequence()?.map { k -> val o = bs.getJSONObject(k); "$k: ${won(o.optLong("amount"))} (${day(iso(o.optString("at")))} 기준)" }?.toList().orEmpty()
                "문자에 마지막으로 찍힌 잔액\n" + sms.joinToString("\n").ifEmpty { "없음" } + (if (set.isEmpty()) "" else "\n앱에 적어 둔 잔액\n" + set.joinToString("\n"))
            }
            "fixed" -> { val f = d.optJSONArray("fixedManual"); (0 until (f?.length() ?: 0)).map { f!!.getJSONObject(it) }.sortedBy { it.optInt("day") }
                .joinToString("\n") { "매달 ${it.optInt("day")}일 | ${it.optString("name")} | ${won(it.optLong("amount"))} | ${it.optString("who").ifEmpty { d.optString("me") }}" }.ifEmpty { "없음" } }
            else -> HELP
        }
    }
}
