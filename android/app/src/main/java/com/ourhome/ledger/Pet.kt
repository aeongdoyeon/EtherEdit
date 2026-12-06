package com.ourhome.ledger

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Toast
import kotlin.math.abs

/**
 * 화면 구석에 사는 비서 고양이 (도트 그림).
 * - 비서가 폰을 다룰 때: 폰 들고 열심히 일함 / 말할 때: 입 벙긋 / 음성 대화 중: 귀 쫑긋 듣기 / 한참 조용하면: 졸기
 * - 끌어서 옮기기, 누르면 비서와 채팅(어디서든), 길게 누르면 숨기기 (비서 탭 메뉴에서 다시 켬)
 * 접근성(화면 가져오기)이 켜져 있으면 그 표시창으로, 아니면 「다른 앱 위에 표시」 허용일 때만 보임.
 */
object Pet {
    private val ui = Handler(Looper.getMainLooper())
    private var view: PetView? = null
    @Volatile private var mood = "idle"
    @Volatile private var moodUntil = 0L
    @Volatile private var lastAct = System.currentTimeMillis()

    private fun sp(ctx: Context) = ctx.getSharedPreferences("pet", Context.MODE_PRIVATE)
    fun on(ctx: Context) = sp(ctx).getBoolean("on", true)
    fun set(ctx: Context, on: Boolean) { sp(ctx).edit().putBoolean("on", on).apply(); if (on) ensure(ctx) else hide() }

    /** 지금 할 일 표시: work(폰 다루는 중)·talk(말하는 중)·listen. ms 동안 유지 */
    fun poke(m: String, ms: Long = 6000) {
        mood = m; moodUntil = System.currentTimeMillis() + ms; lastAct = System.currentTimeMillis()
        ActivityLogService.live()?.let { ensure(it) }
    }

    fun current(): String {
        val now = System.currentTimeMillis()
        if (now < moodUntil) return mood
        if (VoicePill.active || VoiceActivity.open || ChatPopActivity.open) { lastAct = now; return "listen" }
        return if (now - lastAct > 120_000) "sleep" else "idle"
    }

    fun ensure(ctx: Context) = ui.post {
        if (view != null || !on(ctx)) return@post
        val s = ActivityLogService.live()
        val (c, type) = when {
            s != null -> s to WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            Settings.canDrawOverlays(ctx) -> ctx.applicationContext to WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else -> return@post
        }
        val dm = c.resources.displayMetrics
        val size = (78 * dm.density).toInt()
        val lp = WindowManager.LayoutParams(size, size, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            x = sp(ctx).getInt("x", dm.widthPixels - size - (6 * dm.density).toInt())
            y = sp(ctx).getInt("y", (dm.heightPixels * 0.62).toInt())
        }
        val v = PetView(c, lp)
        try { c.getSystemService(WindowManager::class.java).addView(v, lp); view = v } catch (_: Exception) {}
    }

    fun hide() = ui.post {
        val v = view ?: return@post; view = null; v.stop()
        try { v.context.getSystemService(WindowManager::class.java).removeView(v) } catch (_: Exception) {}
    }

    /** 접근성 서비스가 꺼질 때: 그 표시창이 사라지니 다른 방법으로 다시 */
    fun detach(ctx: Context) { val v = view; if (v != null && v.context is ActivityLogService) { hide(); ui.postDelayed({ ensure(ctx.applicationContext) }, 300) } }

    /** 채팅창 머리의 고양이 얼굴 (도트가 번지지 않게 확대) */
    fun avatar(ctx: Context): android.graphics.drawable.Drawable =
        android.graphics.drawable.BitmapDrawable(ctx.resources, Bitmap.createScaledBitmap(frames.getValue("idle")[0], 128, 128, false))

    private val frames: Map<String, List<Bitmap>> by lazy {
        PetSprites.FRAMES.mapValues { (_, list) -> list.map { rows ->
            Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply {
                for (y in rows.indices) for (x in rows[y].indices) { val ch = rows[y][x]; if (ch != '.') setPixel(x, y, PetSprites.PAL[ch] ?: 0) }
            } } }
    }

    private class PetView(c: Context, val lp: WindowManager.LayoutParams) : View(c) {
        private val paint = Paint().apply { isFilterBitmap = false; isAntiAlias = false }
        private val dst = Rect()
        private var i = 0
        private var shown = ""
        private var running = true
        private var bounce = 0
        private val tick = object : Runnable { override fun run() {
            if (!running) return
            val m = current(); if (m != shown) { shown = m; i = 0 } else i++
            if (bounce > 0) bounce--
            invalidate()
            postDelayed(this, when (m) { "work" -> 220L; "talk" -> 180L; "sleep" -> 900L; else -> 450L })
        } }
        init { post(tick) }
        fun stop() { running = false; removeCallbacks(tick) }

        override fun onDraw(cv: Canvas) {
            val list = frames[shown.ifEmpty { "idle" }] ?: return
            // 가만히 있을 땐 눈 깜빡임은 가끔만
            val f = if (shown == "idle") (if (i % 12 == 11) 3 else (i / 3) % 3).coerceAtMost(list.size - 1) else i % list.size
            val off = if (bounce > 0) -(bounce * width / 64) else 0
            dst.set(0, off, width, height + off)
            cv.drawBitmap(list[f], null, dst, paint)
        }

        private var dx = 0f; private var dy = 0f; private var sx = 0f; private var sy = 0f; private var moved = false; private var downAt = 0L
        private val slop = ViewConfiguration.get(c).scaledTouchSlop
        private val long = Runnable { if (!moved) { performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS); set(context, false)
            Toast.makeText(context.applicationContext, "고양이를 숨겼어요. 가계부 → 비서 메뉴에서 다시 켤 수 있어요", Toast.LENGTH_LONG).show() } }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; dx = lp.x - e.rawX; dy = lp.y - e.rawY; moved = false; downAt = System.currentTimeMillis(); postDelayed(long, 700) }
                MotionEvent.ACTION_MOVE -> {
                    if (!moved && (abs(e.rawX - sx) > slop || abs(e.rawY - sy) > slop)) { moved = true; removeCallbacks(long) }
                    if (moved) { lp.x = (e.rawX + dx).toInt(); lp.y = (e.rawY + dy).toInt()
                        try { context.getSystemService(WindowManager::class.java).updateViewLayout(this, lp) } catch (_: Exception) {} }
                }
                MotionEvent.ACTION_UP -> {
                    removeCallbacks(long)
                    if (moved) sp(context).edit().putInt("x", lp.x).putInt("y", lp.y).apply()
                    else if (System.currentTimeMillis() - downAt < 600) {   // 누르면: 깡총 + 채팅창
                        bounce = 4; lastAct = System.currentTimeMillis()
                        if (!ChatPopActivity.open && !VoiceActivity.open) {
                            val i = Intent(context, ChatPopActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                            if (!ActivityLogService.show(i)) try { context.startActivity(i) } catch (_: Exception) {}
                        }
                    }
                }
                MotionEvent.ACTION_CANCEL -> removeCallbacks(long)
            }
            return true
        }
    }
}
