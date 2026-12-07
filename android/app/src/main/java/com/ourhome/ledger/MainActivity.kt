package com.ourhome.ledger

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.RadioButton
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var prefs: Prefs

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)

        val url = findViewById<EditText>(R.id.url)
        val key = findViewById<EditText>(R.id.key)
        val me = findViewById<RadioButton>(R.id.whoMe)
        val partner = findViewById<RadioButton>(R.id.whoPartner)
        val swPush = findViewById<Switch>(R.id.swPush)
        val swSms = findViewById<Switch>(R.id.swSms)

        url.setText(prefs.url)
        key.setText(prefs.key)
        if (prefs.who == "남편") partner.isChecked = true else me.isChecked = true
        swPush.isChecked = prefs.pushOn
        swSms.isChecked = prefs.smsOn
        swPush.setOnCheckedChangeListener { _, v -> prefs.pushOn = v }
        swSms.setOnCheckedChangeListener { _, v -> prefs.smsOn = v }

        findViewById<Button>(R.id.save).setOnClickListener {
            prefs.url = url.text.toString().substringBefore("?")
            prefs.key = key.text.toString()
            prefs.who = if (partner.isChecked) "남편" else "나"
            if (!prefs.consented) { showConsent(); return@setOnClickListener }
            if (!prefs.configured) {
                toast("웹 앱 주소(https://…/exec)와 웹훅 키를 입력하세요"); return@setOnClickListener
            }
            testSend()
        }
        findViewById<Button>(R.id.btnPush).setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            toast("목록에서 「${getString(R.string.app_name)}」을 켜세요")
        }
        findViewById<Button>(R.id.btnSms).setOnClickListener {
            requestPermissions(arrayOf(Manifest.permission.RECEIVE_SMS), 1)
        }
        findViewById<Button>(R.id.btnBattery).setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
        findViewById<Button>(R.id.btnRestricted).setOnClickListener { showRestrictedHelp() }
        findViewById<Button>(R.id.clear).setOnClickListener { prefs.clearLog(); refresh() }
        if (!prefs.consented) showConsent()
        handleSetupLink(intent)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // 처음 설정을 마치고 뒤로 가면 가계부 화면으로
        if (prefs.configured && isTaskRoot) startActivity(Intent(this, DashboardActivity::class.java))
        @Suppress("DEPRECATION") super.onBackPressed()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleSetupLink(intent)
    }

    /** 가계부 설정 화면의 「폰 앱 연결」 링크(ledgersync://setup?url=…&key=…&who=…)로 한 번에 설정 */
    private fun handleSetupLink(i: Intent?) {
        if (i == null) return
        val d = i.data ?: return
        if (d.scheme != "ledgersync" || d.host != "setup") return
        val u = d.getQueryParameter("url") ?: return
        val k = d.getQueryParameter("key") ?: return
        prefs.url = u; prefs.key = k
        prefs.who = if (d.getQueryParameter("who") == "남편") "남편" else "나"
        findViewById<EditText>(R.id.url).setText(prefs.url)
        findViewById<EditText>(R.id.key).setText(prefs.key)
        if (prefs.who == "남편") findViewById<RadioButton>(R.id.whoPartner).isChecked = true
        else findViewById<RadioButton>(R.id.whoMe).isChecked = true
        i.data = null
        if (prefs.consented) testSend() else toast("동의 후 「저장하고 테스트 전송」을 눌러주세요")
    }

    /** 처음 실행 시 수집·전송 항목 고지 및 동의 */
    private fun showConsent() {
        val msg = "이 앱은 우리집 가계부를 자동으로 기록하기 위해 아래 정보를 읽고 전송합니다.\n\n" +
            "■ 읽는 정보\n- 카드, 은행, 페이 앱의 푸시 알림 중 금액과 승인, 결제, 입금, 출금 등의 단어가 있는 알림\n" +
            "- 같은 조건의 카드, 은행 문자\n- 그 외 알림, 문자(대화, 인증번호, 광고)는 읽은 즉시 버리고 보내지 않습니다\n\n" +
            "■ 보내는 곳\n- 직접 입력한 「웹 앱 주소」(본인 Google 계정의 가계부 스프레드시트)로만 전송합니다\n" +
            "- 개발자나 다른 서버로는 아무것도 보내지 않으며, 광고, 분석 기능이 없습니다\n\n" +
            "■ 철회\n- 앱의 스위치를 끄거나 알림 접근, 문자 권한을 해제하거나, 앱을 삭제하면 즉시 중단됩니다"
        AlertDialog.Builder(this)
            .setTitle("정보 수집, 전송 동의")
            .setMessage(msg)
            .setCancelable(false)
            .setPositiveButton("동의합니다") { _, _ -> prefs.consented = true; refresh() }
            .setNegativeButton("동의 안 함") { _, _ -> finish() }
            .show()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED) showRestrictedHelp()
        refresh()
    }

    private fun pushGranted(): Boolean {
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: return false
        val me = ComponentName(this, PushListenerService::class.java).flattenToString()
        return flat.split(":").any { it == me }
    }

    private fun smsGranted() = checkSelfPermission(Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
    private fun batteryOk() = (getSystemService(POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)

    private fun refresh() {
        fun line(id: Int, ok: Boolean, label: String, fix: String) {
            findViewById<TextView>(id).text = if (ok) "✅  $label" else "⚠️  $label — $fix"
        }
        line(R.id.stPush, pushGranted(), "앱 푸시 알림 읽기", "① 버튼으로 허용하세요")
        line(R.id.stSms, smsGranted(), "문자 수신", "② 버튼으로 허용하세요")
        line(R.id.stBattery, batteryOk(), "백그라운드 실행", "③ 버튼으로 제외하세요")
        line(R.id.stConfig, prefs.configured, "가계부 연결", "주소와 키를 입력하세요")

        val logs = prefs.logs()
        findViewById<TextView>(R.id.log).text = if (logs.isEmpty()) "아직 보낸 내역이 없어요.\n카드를 쓰면 여기에 기록돼요."
        else logs.joinToString("\n") { "${it.optString("t")}  ${it.optString("s")}\n   [${it.optString("src")}] ${it.optString("x")}" }
    }

    private fun testSend() {
        val now = SimpleDateFormat("MM/dd HH:mm", Locale.KOREA).format(Date())
        val sample = "[가계부 연결 테스트] 승인 1원 $now 연결테스트"
        toast("테스트 전송 중…")
        thread {
            val msg = try {
                val r = Sender.post(prefs.url, JSONObject().put("key", prefs.key).put("text", sample)
                    .put("who", prefs.who).put("source", "알림"))
                if (r.optBoolean("ok")) {
                    prefs.addLog("✓ 연결 성공", "테스트", sample)
                    "연결 성공! 대시보드에 「연결테스트 1원」이 보이면 삭제해도 돼요."
                } else "웹훅 키가 틀렸어요. setup 실행 로그의 「웹훅 키」를 확인하세요."
            } catch (e: Exception) {
                "연결 실패: ${e.message}\n주소가 …/exec 로 끝나는지, 웹 앱 액세스가 「모든 사용자」인지 확인하세요."
            }
            runOnUiThread {
                refresh()
                AlertDialog.Builder(this).setMessage(msg).setPositiveButton("확인", null).show()
            }
        }
    }

    private fun showRestrictedHelp() {
        val msg = "Play 스토어 밖에서 설치한 앱은 안드로이드 13부터 알림 접근, 문자 권한이 막혀(회색) 있어요.\n\n" +
            "1. 아래 [앱 정보 열기]\n2. 오른쪽 위 ⋮ 메뉴 → 「제한된 설정 허용」\n3. 다시 이 앱으로 돌아와 ①, ② 버튼을 누르세요."
        AlertDialog.Builder(this).setTitle("권한이 막혀 있을 때").setMessage(msg)
            .setPositiveButton("앱 정보 열기") { _, _ ->
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
            .setNegativeButton("닫기", null).show()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
