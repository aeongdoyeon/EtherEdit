package com.ourhome.ledger

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 폰 안의 Claude(Termux)가 폰을 바로 다루는 통로. 구글 서버를 안 거쳐서 빠름.
 * 주인이 설정에서 켤 때만 열리고(기본 꺼짐), 폰 안에서만 접속됨. 보내기, 결제, 송금, 삭제 같은 버튼은 PhoneAgent가 그대로 막음.
 */
object LocalServer {
    private const val PORT = 8377
    private var http: LocalHttp? = null
    private fun sp(ctx: Context) = ctx.getSharedPreferences("local", Context.MODE_PRIVATE)
    fun on(ctx: Context) = sp(ctx).getBoolean("on", false)

    @Synchronized fun start(ctx: Context) {
        if (!on(ctx) || http != null) return
        val app = ctx.applicationContext
        http = try { LocalHttp(PORT, sp(app).getString("token", "")!!) { p, b -> answer(app, p, b) }.also { it.start() } } catch (_: Exception) { null }
    }
    @Synchronized fun stop() { http?.stop(); http = null }

    /** 켜고, Termux에 붙여 넣을 한 줄을 돌려줌. 켤 때마다 열쇠를 새로 만듦 */
    fun enable(ctx: Context): String {
        val t = ByteArray(24).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        sp(ctx).edit().putString("token", t).putBoolean("on", true).commit(); stop(); start(ctx)
        return "curl -fsS http://127.0.0.1:$PORT/setup/$t -o m.sh && bash m.sh"
    }
    fun disable(ctx: Context) { sp(ctx).edit().putBoolean("on", false).remove("token").commit(); stop() }

    private fun answer(ctx: Context, path: String, body: String): LocalHttp.Reply {
        if (path == "/hook") { try { Live.hook(ctx, JSONObject(body)) } catch (_: Exception) {}; return LocalHttp.Reply("") }
        if (path == "/setup" || path == "/conf") return LocalHttp.Reply(ctx.assets.open(if (path == "/setup") "mochi-setup.sh" else "mochi-conf.sh").bufferedReader().readText().replace("@TOKEN@", sp(ctx).getString("token", "")!!).replace("@PORT@", "$PORT"))
        if (path == "/apps") return LocalHttp.Reply(Apps.all(ctx).map { it.label }.sorted().joinToString("\n"))
        if (path == "/ledger") return try { LocalHttp.Reply(Ledger.answer(data(ctx), body)) } catch (e: Exception) { LocalHttp.Reply("가계부를 못 읽었어요: ${e.message}", 502) }
        val s = ActivityLogService.live() ?: return LocalHttp.Reply("가계부 앱의 「화면 가져오기 버튼」(접근성)이 꺼져 있어요. 켜야 폰을 다룰 수 있어요.", 503)
        if (path == "/more") return job?.let { await(it) } ?: LocalHttp.Reply("기다리는 일이 없어요", 404)
        if (path == "/shot") {
            if (Ask.login) return LocalHttp.Reply("도연님이 로그인하시는 중이라 화면을 안 찍어요. phone more 로 기다리세요", 409)
            val l = CountDownLatch(1); var f: java.io.File? = null
            PhoneAgent.shotLocal(s) { f = it; l.countDown() }; l.await(8, TimeUnit.SECONDS)
            return f?.let { LocalHttp.Reply(200, "image/jpeg", it.readBytes()) } ?: LocalHttp.Reply("화면 사진을 못 찍었어요 (은행 앱처럼 캡처를 막았거나 비밀번호, 인증번호를 넣는 화면일 수 있어요)", 500)
        }
        if (path != "/run" && path != "/send") return LocalHttp.Reply("없는 주소", 404)
        val steps = JSONArray()
        try { Plan.parse(body).forEach { p -> steps.put(step(p)) } } catch (e: IllegalArgumentException) { if (e.message.orEmpty().startsWith("ask ")) return LocalHttp.Reply(e.message!!, 400); return LocalHttp.Reply("모르는 동작: ${e.message} (ask, login, open, tap, tap?, hold, swipe, drag, find, type, scroll, back, back?, backto, home, wait, waitfor, if, note, screen)", 400) }
        val j = Job(); job = j
        PhoneAgent.runLocal(s, steps, path == "/send") { j.out = it + "\n(${"%.1f".format((System.currentTimeMillis() - j.t0) / 1000.0)}초)"; j.end = System.currentTimeMillis(); j.done.countDown() }
        return await(j)
    }

    /** 시킨 일 하나. 40초 안에 안 끝나면(도연님 답 기다리기 등) 202를 주고, phone 명령이 /more 로 이어서 기다림. 결과는 다음 일을 시킬 때까지 10분 동안 남아 있음 */
    private class Job { val done = CountDownLatch(1); @Volatile var out = ""; val t0 = System.currentTimeMillis(); @Volatile var end = 0L }
    @Volatile private var job: Job? = null
    private fun await(j: Job): LocalHttp.Reply {
        if (j.end > 0 && System.currentTimeMillis() - j.end > 600_000) { if (job === j) job = null; return LocalHttp.Reply("기다리는 일이 없어요", 404) }
        if (j.done.await(40, TimeUnit.SECONDS)) return LocalHttp.Reply(j.out)
        if (!Ask.open && System.currentTimeMillis() - maxOf(j.t0, PhoneAgent.lastStep) > 60_000) { if (job === j) job = null; return LocalHttp.Reply("1분 동안 안 끝났어요. phone screen 으로 지금 화면을 보세요", 504) }
        return LocalHttp.Reply("", 202)
    }

    /** 가계부 데이터 (보기만). 1분 안에 다시 물으면 받아 둔 것으로 바로 답함. 가계부 열쇠는 앱 안에만 있고 Termux로 안 나감 */
    private var cache: JSONObject? = null
    private var cacheAt = 0L
    @Synchronized private fun data(ctx: Context): JSONObject {
        cache?.let { if (System.currentTimeMillis() - cacheAt < 60_000) return it }
        val p = Prefs(ctx); if (p.viewKey.isEmpty() || p.url.isEmpty()) throw IllegalStateException("가계부 앱을 한 번 열어 주세요")
        val r = Sender.post(p.url, JSONObject().put("rpc", "apiLoad").put("h", p.key).put("k", p.viewKey).put("args", JSONArray()))
        if (!r.optBoolean("ok")) throw IllegalStateException(r.optString("error", "서버 오류"))
        return r.getJSONObject("result").also { cache = it; cacheAt = System.currentTimeMillis() }
    }

    /** 글자, #번호, x,y(0~1000) */
    private fun spot(o: JSONObject, a: String): JSONObject { val n = Regex("^#(\\d+)$").find(a); val xy = Regex("^(\\d+)\\s*,\\s*(\\d+)$").find(a)
        return if (n != null) o.put("n", n.groupValues[1].toInt()) else if (xy != null) o.put("x", xy.groupValues[1].toInt()).put("y", xy.groupValues[2].toInt()) else o.put("text", a) }
    private fun step(p: Plan.Step): JSONObject { val o = JSONObject().put("op", p.op.removeSuffix("?"))
        when (p.op) {
            "open" -> o.put("app", p.arg)
            "tap", "tap?", "hold" -> { if (p.op == "tap?") o.put("opt", true); spot(o, p.arg) }
            // drag A > B, 들렀다 가기: drag A > 990,500@1.5 > 500,400 (@뒤는 머무는 초)
            "drag" -> { val l = p.arg.split('>').map { it.trim() }.filter { it.isNotEmpty() }; if (l.size < 2) throw IllegalArgumentException("drag A > B")
                o.put("pts", JSONArray(l.map { z -> val m = Regex("^(.*\\S)@(\\d+(?:\\.\\d+)?)$").find(z); spot(JSONObject(), m?.groupValues?.get(1) ?: z).apply { if (m != null) put("hold", (m.groupValues[2].toDouble() * 1000).toLong()) } })) }
            "swipe" -> { if (p.arg !in setOf("left", "right", "up", "down")) throw IllegalArgumentException("swipe left|right|up|down"); o.put("dir", p.arg) }
            "waitfor", "waitfor?" -> { if (p.op == "waitfor?") o.put("opt", true)
                val m = Regex("^(.*\\S)\\s+(\\d{1,2})$").find(p.arg)
                o.put("text", m?.groupValues?.get(1) ?: p.arg); if (m != null) o.put("ms", m.groupValues[2].toLong().coerceAtMost(30) * 1000) }
            "back?" -> o.put("op", "backif").put("text", p.arg)
            "backto" -> { if (p.arg.isEmpty()) throw IllegalArgumentException("backto 글"); o.put("op", "backif").put("to", p.arg) }
            "if" -> o.put("text", p.arg.substringBefore(':').trim()).put("step", step(Plan.parse(p.arg.substringAfter(':')).first()))
            "find", "type" -> o.put("text", p.arg)
            "ask", "login" -> { val (q, c) = Plan.ask(p.arg); o.put("op", "ask").put("text", q).put("choices", JSONArray(c)); if (p.op == "login") o.put("login", true) }
            "scroll" -> o.put("dir", p.arg.ifEmpty { "down" })
            "wait" -> o.put("ms", (p.arg.toLongOrNull() ?: 1000).coerceIn(0, 15_000))
        }
        return o }
}
