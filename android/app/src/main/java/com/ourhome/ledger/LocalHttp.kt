package com.ourhome.ledger

import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest

/** 폰 안(127.0.0.1)에서만 열리는 아주 작은 HTTP 통로. 폰 밖에서는 접속할 수 없고, 열쇠(X-Token)가 맞아야 함. */
class LocalHttp(private val port: Int, private val token: String, private val handle: (path: String, body: String) -> Reply) {
    class Reply(val code: Int, val type: String, val data: ByteArray) { constructor(t: String, code: Int = 200) : this(code, "text/plain; charset=utf-8", t.toByteArray()) }
    @Volatile private var ss: ServerSocket? = null

    fun start() {
        val s = ServerSocket(port, 8, InetAddress.getByName("127.0.0.1")); ss = s
        Thread { while (!s.isClosed) { val c = try { s.accept() } catch (_: Exception) { break }; Thread { serve(c) }.apply { isDaemon = true; start() } } }.apply { isDaemon = true; start() }
    }
    fun stop() { try { ss?.close() } catch (_: Exception) {}; ss = null }

    private fun same(x: String) = MessageDigest.isEqual(x.toByteArray(), token.toByteArray())

    private fun serve(c: Socket) = c.use {
        try {
            c.soTimeout = 10_000
            val inp = BufferedInputStream(c.getInputStream()); val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) { val b = inp.read(); if (b < 0 || head.length > 8192) return@use; head.append(b.toChar()) }
            val lines = head.toString().trim().split("\r\n"); val path = lines[0].split(' ').getOrElse(1) { "/" }
            fun h(n: String) = lines.drop(1).firstOrNull { it.startsWith("$n:", true) }?.substringAfter(':')?.trim().orEmpty()
            val len = h("Content-Length").toIntOrNull() ?: 0
            // 설치 글만 주소에 열쇠를 넣어 받음 (붙여 넣기 한 줄로 되게), 나머지는 머리글 열쇠
            val setup = path.startsWith("/setup/") || path.startsWith("/conf/")
            val r = if (len > (if (path == "/hook") 2_000_000 else 20_000)) Reply("too big", 413)
                else if (!same(if (setup) path.substringAfterLast('/') else h("X-Token"))) Reply("열쇠가 달라요", 403)
                else { val buf = ByteArray(len); var n = 0; while (n < len) { val k = inp.read(buf, n, len - n); if (k < 0) break; n += k }
                    handle(if (setup) path.substringBeforeLast('/') else path, String(buf, 0, n, Charsets.UTF_8)) }
            c.getOutputStream().apply { write("HTTP/1.1 ${r.code} OK\r\nContent-Type: ${r.type}\r\nContent-Length: ${r.data.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(r.data); flush() }
        } catch (_: Exception) {}
    }
}

/** 「open 하나은행; tap? 닫기; wait 500」 → 단계 목록 (assistant/ledger.mjs parsePlan과 같은 말) */
object Plan {
    class Step(val op: String, val arg: String)
    private val OPS = setOf("open", "tap", "tap?", "find", "type", "hold", "swipe", "drag", "scroll", "back", "back?", "backto", "home", "wait", "waitfor", "waitfor?", "if", "note", "screen", "ask", "login")
    /** 모르는 동작이 있으면 그 이름을 던짐. 보내기, 가져오기, 공유는 여기서 안 됨 */
    fun parse(t: String): List<Step> = t.split(';', '\n').map { it.trim() }.filter { it.isNotEmpty() }.map {
        val v = it.substringBefore(' '); if (v !in OPS) throw IllegalArgumentException(v); val r = it.substringAfter(' ', "").trim()
        if (v == "if") parse(r.substringAfter(':', "")).ifEmpty { throw IllegalArgumentException("if 글: 단계") }   // 안쪽 단계도 허용된 것만
        Step(v, r) }.also { l -> if (l.dropLast(1).any { it.op == "ask" }) throw IllegalArgumentException("ask 뒤에는 단계를 못 붙여요. 답을 받고 나서 다음을 시키세요") }
    /** 「질문 | 좋아 | 아니」 → 질문, 단추들 (3개까지) */
    fun ask(t: String): Pair<String, List<String>> { val l = t.split('|').map { it.trim() }.filter { it.isNotEmpty() }; return (l.firstOrNull() ?: "").take(300) to l.drop(1).take(3).map { it.take(12) } }
}
