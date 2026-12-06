package com.ourhome.ledger

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.MimeTypeMap
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

/** 비서에게 사진·파일 보내기: 최근 스크린샷·다운로드 찾기, 사진 줄이기, 서버로 올리기 */
object Files {
    private const val MAX = 8 * 1024 * 1024

    /** 「모든 파일 접근」 허용됐나 (다운로드 폴더를 보려면 필요) */
    fun allowed(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager() else true

    private fun dirs(kind: String): List<File> {
        val root = Environment.getExternalStorageDirectory()
        return when (kind) {
            "screenshot" -> listOf(File(root, "DCIM/Screenshots"), File(root, "Pictures/Screenshots"))
            "photo" -> listOf(File(root, "DCIM/Camera"))
            else -> listOf(File(root, "Download"), File(root, "Download/KakaoTalk"), File(root, "Documents"))
        }
    }

    fun recent(kind: String, n: Int): List<File> = dirs(kind).flatMap { d -> d.listFiles()?.toList() ?: emptyList() }
        .filter { it.isFile && !it.name.startsWith(".") && !it.name.endsWith(".pending") && !it.name.endsWith(".crdownload") }
        .sortedByDescending { it.lastModified() }.take(n.coerceIn(1, 5))

    private fun mimeOf(name: String) = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

    /** 사진은 긴 변 2400px JPEG로 줄임, 그 외는 그대로 (8MB까지) → (이름, 종류, base64) */
    private fun encode(name: String, mime: String, bytes: ByteArray, orig: Boolean = false): Triple<String, String, String>? {
        // 원본 그대로 (8MB까지). 넘으면 아래처럼 줄여서
        if (orig && bytes.size <= MAX) return Triple(name, mime, Base64.encodeToString(bytes, Base64.NO_WRAP))
        if (mime.startsWith("image/") && mime != "image/gif") {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
            var s = 1; while (maxOf(o.outWidth, o.outHeight) / (s * 2) >= 2400) s *= 2
            val bm = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = s })
            if (bm != null) {
                val k = 2400f / maxOf(bm.width, bm.height)
                val sc = if (k < 1f) Bitmap.createScaledBitmap(bm, (bm.width * k).toInt(), (bm.height * k).toInt(), true) else bm
                val out = ByteArrayOutputStream(); sc.compress(Bitmap.CompressFormat.JPEG, 85, out)
                return Triple(name.substringBeforeLast('.') + ".jpg", "image/jpeg", Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))
            }
        }
        if (bytes.size > MAX) return null
        return Triple(name, mime, Base64.encodeToString(bytes, Base64.NO_WRAP))
    }

    private fun post(ctx: Context, k: String, name: String, mime: String, bytes: ByteArray, text: String, src: String, quiet: Boolean = false, orig: Boolean = false): JSONObject {
        val e = encode(name, mime, bytes, orig) ?: return JSONObject().put("ok", false).put("error", "$name: 8MB가 넘어서 못 보내요")
        val p = Prefs(ctx)
        val arg = JSONObject().put("name", e.first).put("mime", e.second).put("data", e.third).put("text", text).put("src", src).put("quiet", quiet)
        return Sender.post(p.url, JSONObject().put("rpc", "apiAssist").put("h", p.key).put("k", k).put("args", JSONArray().put("file").put(arg)))
    }

    /** 최근 스크린샷/다운로드/사진 n개 올리기. 결과: "ok:2" | "perm" | "none" | "err:..." */
    fun uploadRecent(ctx: Context, k: String, kind: String, n: Int, actId: String, text: String = ""): String {
        val sp = ctx.getSharedPreferences("files", Context.MODE_PRIVATE)
        if (actId.isNotEmpty()) synchronized(this) {
            val done = sp.getStringSet("done", emptySet())!!
            if (actId in done) return "done"
            if (!allowed()) return "perm"
            sp.edit().putStringSet("done", (done + actId).toList().takeLast(100).toSet()).apply()
        }
        if (!allowed()) return "perm"
        val list = recent(kind, n); if (list.isEmpty()) return "none"
        val label = when (kind) { "screenshot" -> "최근 스크린샷"; "photo" -> "최근 사진"; else -> "최근 다운로드" }
        var ok = 0; var err = ""
        list.forEachIndexed { i, f ->
            try {
                val r = post(ctx, k, f.name, mimeOf(f.name), f.readBytes(), if (i == 0) (text.ifBlank { "($label ${list.size}개)" }) else "", label)
                if (r.optBoolean("ok")) ok++ else err = r.optString("error")
            } catch (e: Exception) { err = e.message ?: "실패" }
        }
        if (ok > 0) ReplyWorker.start(ctx, k)
        return if (ok > 0) "ok:$ok" else "err:$err"
    }

    /** 이 앱이 만든 파일(화면 가져오기) 올리기 */
    fun uploadFile(ctx: Context, k: String, f: File, text: String, src: String, quiet: Boolean = false): String {
        val r = post(ctx, k, f.name, mimeOf(f.name), f.readBytes(), text, src, quiet, orig = true)
        return if (r.optBoolean("ok")) "ok:1" else "err:" + r.optString("error")
    }

    /** 올리고 파일 id 돌려받기 (폰 화면 사진용). 실패하면 "" */
    fun uploadFileId(ctx: Context, k: String, f: File, src: String): String =
        try { post(ctx, k, f.name, mimeOf(f.name), f.readBytes(), "", src, true, orig = true).optJSONObject("result")?.optString("id").orEmpty() } catch (_: Exception) { "" }

    /** 고른 파일(content://) 올리기 — 공유하기·위젯·파일 고르기 */
    fun uploadUri(ctx: Context, k: String, uri: Uri, text: String): String {
        var name = "file"; var size = -1L
        ctx.contentResolver.query(uri, null, null, null, null)?.use { c -> if (c.moveToFirst()) {
            c.getColumnIndex(OpenableColumns.DISPLAY_NAME).let { if (it >= 0) name = c.getString(it) ?: name }
            c.getColumnIndex(OpenableColumns.SIZE).let { if (it >= 0) size = c.getLong(it) } } }
        val mime = ctx.contentResolver.getType(uri) ?: mimeOf(name)
        if (size > 40L * 1024 * 1024) return "err:$name 너무 커요"
        val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return "err:못 읽었어요"
        val r = post(ctx, k, name, mime, bytes, text, "공유", orig = true)
        return if (r.optBoolean("ok")) "ok:1" else "err:" + r.optString("error")
    }
}
