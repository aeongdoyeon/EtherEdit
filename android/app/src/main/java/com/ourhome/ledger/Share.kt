package com.ourhome.ledger

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 비서가 정리한 글·사진을 카톡 공유창으로 — 받을 사람 고르고 보내기만 누르면 됨 */
object Share {
    private const val KAKAO = "com.kakao.talk"

    private fun kakao(a: Context) = try { a.packageManager.getPackageInfo(KAKAO, 0); true } catch (_: Exception) { false }

    private fun launch(a: Activity, i: Intent) {
        if (kakao(a)) { i.setPackage(KAKAO); try { a.startActivity(i); return } catch (_: Exception) { i.setPackage(null) } }
        a.startActivity(Intent.createChooser(i, "보낼 앱 고르기"))
    }

    fun text(a: Activity, t: String) =
        a.runOnUiThread { launch(a, Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, t)) }

    /** 서버 첨부를 받아 공유용 파일로 (비서가 직접 보낼 때도 씀) */
    fun fetch(c: Context, k: String, ids: List<String>): Pair<ArrayList<Uri>, String> {
        val p = Prefs(c)
        val dir = File(c.cacheDir, "share").apply { deleteRecursively(); mkdirs() }
        val uris = ArrayList<Uri>(); val types = HashSet<String>()
        for (id in ids) {
            val r = Sender.post(p.url, JSONObject().put("rpc", "apiAssist").put("h", p.key).put("k", k).put("args", JSONArray().put("fileget").put(id)))
            val f = r.optJSONObject("result") ?: continue
            val name = f.optString("name", id).replace(Regex("[/\\\\:]"), "_")
            val out = File(dir, name.ifBlank { id }); out.writeBytes(Base64.decode(f.optString("data"), Base64.DEFAULT))
            uris.add(FileProvider.getUriForFile(c, "com.ourhome.ledger.share", out)); types.add(f.optString("mime", "*/*"))
        }
        val type = if (types.size == 1) types.first() else if (types.all { it.startsWith("image/") }) "image/*" else "*/*"
        return uris to type
    }

    /** 카톡 공유창 열기 (서비스에서도) — 글 또는 파일 */
    fun kakaoIntent(c: Context, text: String?, uris: List<Uri>, type: String): Intent {
        val i = when {
            uris.isEmpty() -> Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text ?: "")
            uris.size == 1 -> Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0]).setType(type)
            else -> Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris)).setType(type)
        }
        if (kakao(c)) i.setPackage(KAKAO)
        return i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** 서버에 있는 첨부(id들)를 받아 카톡으로. 결과: ok | err:.. */
    fun files(a: Activity, k: String, ids: List<String>, view: Boolean = false): String {
        val p = Prefs(a)
        val dir = File(a.cacheDir, "share").apply { deleteRecursively(); mkdirs() }
        val uris = ArrayList<Uri>(); val types = HashSet<String>()
        for (id in ids) {
            val r = Sender.post(p.url, JSONObject().put("rpc", "apiAssist").put("h", p.key).put("k", k).put("args", JSONArray().put("fileget").put(id)))
            val f = r.optJSONObject("result") ?: continue
            val name = f.optString("name", id).replace(Regex("[/\\\\:]"), "_")
            val out = File(dir, name.ifBlank { id }); out.writeBytes(Base64.decode(f.optString("data"), Base64.DEFAULT))
            uris.add(FileProvider.getUriForFile(a, "com.ourhome.ledger.share", out)); types.add(f.optString("mime", "*/*"))
        }
        if (uris.isEmpty()) return "err:파일을 못 받았어요"
        if (view) {   // 보관함에서 열기: 그 파일을 볼 수 있는 앱으로
            val v = Intent(Intent.ACTION_VIEW).setDataAndType(uris[0], types.first()).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            a.runOnUiThread { try { a.startActivity(Intent.createChooser(v, "열기")) } catch (_: Exception) {} }
            return "ok"
        }
        val type = if (types.size == 1) types.first() else if (types.all { it.startsWith("image/") }) "image/*" else "*/*"
        val i = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
            else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        i.setType(type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        a.runOnUiThread { launch(a, i) }
        return "ok"
    }
}
