package com.ourhome.ledger

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * 가계부 서버(Apps Script 웹 앱)로 전송.
 * WorkManager를 써서 인터넷이 끊겨 있어도 연결되면 자동 재전송되고, 재부팅 후에도 유지됩니다.
 */
object Sender {
    fun enqueue(context: Context, text: String, source: String, from: String, pkg: String = "") {
        val req = OneTimeWorkRequestBuilder<SendWorker>()
            .setInputData(Data.Builder()
                .putString("text", text.take(4000))
                .putString("source", source)
                .putString("from", from)
                .putString("pkg", pkg)
                .build())
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueue(req)
    }

    /** @return 서버 응답 JSON (첫 번째 결과) */
    fun post(url: String, payload: JSONObject): JSONObject {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 15_000
            readTimeout = 90_000
            instanceFollowRedirects = false
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
        var code = conn.responseCode
        var body: String
        if (code in 300..399) {
            // Apps Script는 POST 처리 후 결과 페이지로 리다이렉트 → GET으로 결과를 읽음
            val loc = conn.getHeaderField("Location")
            conn.disconnect()
            val c2 = (URL(loc).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000; readTimeout = 30_000
            }
            code = c2.responseCode
            body = (if (code < 400) c2.inputStream else c2.errorStream)?.bufferedReader()?.readText().orEmpty()
            c2.disconnect()
        } else {
            body = (if (code < 400) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
        }
        if (code >= 500) throw java.io.IOException("서버 오류 $code")
        return try { JSONObject(body) } catch (e: Exception) {
            throw java.io.IOException("응답 해석 실패($code): ${body.take(120)}")
        }
    }
}

class SendWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val prefs = Prefs(applicationContext)
        val text = inputData.getString("text") ?: return Result.failure()
        val source = inputData.getString("source") ?: "알림"
        if (!prefs.configured) {
            prefs.addLog("⚠ 설정 필요", source, text)
            return Result.failure()
        }
        return try {
            val res = Sender.post(prefs.url, JSONObject()
                .put("key", prefs.key).put("text", text)
                .put("who", prefs.who).put("source", source)
                .put("app", inputData.getString("from"))
                .put("pkg", inputData.getString("pkg") ?: ""))
            if (!res.optBoolean("ok")) {
                prefs.addLog("✕ 키 오류", source, text)
                return Result.failure()
            }
            val r = res.optJSONArray("results")?.optJSONObject(0)
            val status = when {
                r == null -> "?"
                r.optBoolean("ok") -> "✓ ${r.optString("category")} ${"%,d".format(r.optLong("amount"))}원"
                else -> "– " + r.optString("reason")
            }
            prefs.addLog(status, source, text)
            if (r?.optBoolean("ok") == true) AlertWorker.soon(applicationContext)
            Result.success()
        } catch (e: Exception) {
            if (runAttemptCount >= 8) {
                prefs.addLog("✕ 전송 실패: ${e.message}", source, text)
                Result.failure()
            } else Result.retry()
        }
    }
}
