package com.ourhome.ledger

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import kotlin.random.Random

/**
 * 화면에 사는 아기 턱시도 비서 고양이 「모찌」 (도트, assistant/pet/tux.py로 그림).
 *
 * 비서 상태에 따라 (먼저 것이 우선):
 *  쓰담 받는 중(하트) → 말하는 중(입 벙긋) → 듣는 중(귀 쫑긋·소리 물결) → 일하는 중(노트북·메모·돋보기·서류 나르기·폰·도장 번갈아)
 *  → 생각 중(말풍선 …·?) → 내 말 기다리는 중(채팅창 열림: 올려다보며 꼬리 살랑) → 그 밖엔 혼자 놀기
 * 혼자 놀기: 걷기·뛰기·점프·물 마시기·밥 먹기·응아(모래 덮기)·낚싯대 놀이·공 굴리기·그루밍·기지개·앉아 있기,
 *  3분 넘게 아무 일 없으면 잠 (가끔 깨서 물·밥·기지개).
 * 손: 톡 → 쓰담쓰담, 톡톡(두 번) → 채팅창, 끌기 → 옮기기(화면 밖으로 안 나감), 길게 → 숨기기.
 */
object Pet {
    private val ui = Handler(Looper.getMainLooper())
    private var view: PetView? = null

    @Volatile private var talkUntil = 0L
    @Volatile private var workUntil = 0L
    @Volatile private var thinkUntil = 0L
    @Volatile private var sendUntil = 0L
    @Volatile var lastAct = System.currentTimeMillis()
    /** 채팅창이 열려 있으면 그 위(창 꼭대기)에 앉음 */
    @Volatile private var perchY = -1

    private fun sp(ctx: Context) = ctx.getSharedPreferences("pet", Context.MODE_PRIVATE)
    fun on(ctx: Context) = sp(ctx).getBoolean("on", true)
    fun set(ctx: Context, on: Boolean) { sp(ctx).edit().putBoolean("on", on).apply(); if (on) ensure(ctx) else hide() }

    /** work(폰 다루는 중) · talk(말하는 중) */
    fun poke(m: String, ms: Long = 6000) {
        val until = System.currentTimeMillis() + ms; lastAct = System.currentTimeMillis()
        when (m) { "talk" -> { talkUntil = until; thinkUntil = 0 }; "work" -> workUntil = until }
        ActivityLogService.live()?.let { ensure(it) }
    }
    /** 비서가 카톡을 직접 보냄: 종이비행기 + 누구에게 보냈는지 알림 */
    fun sent(ctx: Context, to: String) {
        sendUntil = System.currentTimeMillis() + 3600; lastAct = System.currentTimeMillis()
        ui.post { Toast.makeText(ctx.applicationContext, "📨 모찌가 " + (if (to.isNotBlank()) to.replace(Regex(",.*"), "").trim() + "한테 " else "") + "카톡 보냈다냥!", Toast.LENGTH_LONG).show() }
        ActivityLogService.live()?.let { ensure(it) }
    }
    /** 비서에게 말을 보냄 → 답이 올 때까지 생각하는 모습 */
    fun thinking() { thinkUntil = System.currentTimeMillis() + 9 * 60_000; lastAct = System.currentTimeMillis() }
    /** 비서 답이 옴 */
    fun replied() { thinkUntil = 0; lastAct = System.currentTimeMillis() }
    fun perch(y: Int) { perchY = y; view?.let { ui.post { it.perched() } } }
    fun unperch() { perchY = -1; view?.let { ui.post { it.perched() } } }

    /** 지금 비서가 하는 일 (null이면 혼자 놀기) */
    private fun duty(): String? {
        val now = System.currentTimeMillis()
        return when {
            now < sendUntil -> "send"
            now < talkUntil -> "talk"
            VoicePill.active || VoiceActivity.open -> { lastAct = now; "listen" }
            now < workUntil -> "work"
            now < thinkUntil -> "think"
            ChatPopActivity.open -> { lastAct = now; "wait" }
            else -> null
        }
    }

    fun ensure(ctx: Context) = ui.post {
        if (view != null || !on(ctx)) return@post
        val s = ActivityLogService.live()
        val (c, type) = when {
            s != null -> s to WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            Settings.canDrawOverlays(ctx) -> ctx.applicationContext to WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else -> return@post
        }
        val u = 2.4f * c.resources.displayMetrics.density   // 도트 한 칸 크기
        val w = (PetAnims.CW * u).toInt(); val h = (PetAnims.CH * u).toInt()
        val (sw, sh) = screen(c)
        val lp = WindowManager.LayoutParams(w, h, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            x = sp(ctx).getInt("x", sw - w - (8 * c.resources.displayMetrics.density).toInt()).coerceIn(0, maxOf(0, sw - w))
            y = sp(ctx).getInt("y", (sh * 0.66).toInt()).coerceIn(0, maxOf(0, sh - h))
        }
        val v = PetView(c, lp)
        try { c.getSystemService(WindowManager::class.java).addView(v, lp); view = v } catch (_: Exception) {}
    }

    /** 떠 있어야 하는데 없어졌으면(창이 떨어짐, 접근성 재연결 등) 다시 띄움. 주기적으로 불림 */
    fun check(ctx: Context) = ui.post {
        if (!on(ctx)) return@post
        val v = view
        val stale = v != null && (!v.isAttachedToWindow || (v.context is ActivityLogService && ActivityLogService.live() !== v.context))
        if (stale) { try { v!!.stop(); v.context.getSystemService(WindowManager::class.java).removeView(v) } catch (_: Exception) {}; view = null }
        // 접근성이 살아났는데 일반 표시창으로 떠 있으면 접근성 표시창으로 옮김 (더 잘 안 죽음)
        val cur = view
        if (cur != null && cur.context !is ActivityLogService && ActivityLogService.live() != null) {
            try { cur.stop(); cur.context.getSystemService(WindowManager::class.java).removeView(cur) } catch (_: Exception) {}; view = null
        }
        if (view == null) ensure(ActivityLogService.live() ?: ctx.applicationContext)
    }

    fun hide() = ui.post {
        val v = view ?: return@post; view = null; v.stop()
        try { v.context.getSystemService(WindowManager::class.java).removeView(v) } catch (_: Exception) {}
    }

    /** 접근성 서비스가 꺼질 때: 그 표시창이 사라지니 다른 방법으로 다시 */
    fun detach(ctx: Context) { val v = view; if (v != null && v.context is ActivityLogService) { hide(); ui.postDelayed({ ensure(ctx.applicationContext) }, 300) } }

    private fun screen(c: Context): Pair<Int, Int> {
        val wm = c.getSystemService(WindowManager::class.java)
        return if (android.os.Build.VERSION.SDK_INT >= 30) wm.currentWindowMetrics.bounds.let { it.width() to it.height() }
        else c.resources.displayMetrics.let { it.widthPixels to it.heightPixels }
    }

    @Volatile private var sheet: Bitmap? = null
    private fun sheet(c: Context): Bitmap = sheet ?: BitmapFactory.decodeResource(c.resources, R.drawable.pet_tux, BitmapFactory.Options().apply { inScaled = false }).also { sheet = it }

    /** 채팅창 머리의 고양이 얼굴 */
    fun avatar(ctx: Context): android.graphics.drawable.Drawable {
        val f = PetAnims.A.getValue("wait").frames[0]; val sh = sheet(ctx)
        val crop = Bitmap.createBitmap(sh, (f % PetAnims.COLS) * PetAnims.CW + 10, (f / PetAnims.COLS) * PetAnims.CH, 20, 20)
        return android.graphics.drawable.BitmapDrawable(ctx.resources, Bitmap.createScaledBitmap(crop, 120, 120, false))
    }

    /** 옆모습 동작 (왼쪽으로 갈 땐 뒤집어 그림) */
    private val SIDE = setOf("walk", "run", "jump", "ball", "work_carry", "work_search", "drink", "eat", "stretch")

    private class PetView(c: Context, val lp: WindowManager.LayoutParams) : View(c) {
        private val paint = Paint().apply { isFilterBitmap = false; isAntiAlias = false }
        private val src = Rect(); private val dst = Rect()
        private val wm = c.getSystemService(WindowManager::class.java)
        private var anim = "sit"; private var fi = 0; private var loops = 0
        private var face = if (Random.nextBoolean()) 1 else -1
        /** 혼자 놀기: 지금 하는 놀이와 끝나는 때 */
        private var play = "sit"; private var playEnd = 0L; private var targetX = -1
        private var workKind = "work_laptop"; private var workSwitch = 0L
        private var petUntil = 0L
        private var running = true
        private var homeY = lp.y
        private val u = 2.4f * c.resources.displayMetrics.density

        private val tick = object : Runnable { override fun run() {
            if (!running) return
            // 배터리: 화면 꺼져 있으면 그리지 않고 5초 뒤 다시 보기, 자는 중엔 천천히
            if (!pm.isInteractive) { postDelayed(this, 5000); return }
            step()
            invalidate()
            val ms = PetAnims.A[anim]?.ms ?: 400L
            postDelayed(this, if (anim == "sleep" || anim == "sit") maxOf(ms, 700L) else ms)
        } }
        private val pm = c.getSystemService(android.os.PowerManager::class.java)
        init { post(tick) }
        fun stop() { running = false; removeCallbacks(tick) }

        fun perched() {
            val (_, sh) = screen(context)
            lp.y = if (perchY >= 0) (perchY - lp.height + (3 * u).toInt()).coerceIn(0, sh - lp.height) else homeY
            try { wm.updateViewLayout(this, lp) } catch (_: Exception) {}
        }

        private fun choose(name: String) { if (anim != name) { anim = name; fi = 0; loops = 0 } }

        private fun step() {
            val now = System.currentTimeMillis()
            val a = PetAnims.A[anim]
            if (a != null) { fi++; if (fi >= a.frames.size) { fi = 0; loops++ } }
            val d = if (now < petUntil) "pet" else duty()
            when (d) {
                "pet", "send", "talk", "listen", "think", "wait" -> choose(d)
                "work" -> {   // 일할 땐 여러 가지를 번갈아
                    if (now > workSwitch || !anim.startsWith("work")) {
                        workKind = listOf("work_laptop", "work_write", "work_search", "work_carry", "work_phone", "work_stamp").filter { it != workKind }.random()
                        workSwitch = now + Random.nextLong(4500, 8000)
                    }
                    choose(workKind)
                }
                else -> idle(now)
            }
            move()
        }

        /** 혼자 놀기 */
        private fun idle(now: Long) {
            val bored = now - lastAct > 180_000
            if (now < playEnd && !(play == "sleep" && !bored)) {
                if ((play == "walk" || play == "run") && targetX >= 0 && abs(lp.x - targetX) < (4 * u)) playEnd = 0   // 도착
                else { choose(play); return }
            }
            val (sw, _) = screen(context)
            if (bored) {   // 잠. 가끔(약 1/6) 깨서 물·밥·기지개 하고 다시 잠
                play = if (play == "sleep" && Random.nextInt(6) == 0) listOf("drink", "eat", "stretch", "groom", "poop").random() else "sleep"
            } else {
                val r = Random.nextInt(100)
                play = when {
                    r < 20 -> "sit"; r < 40 -> "walk"; r < 47 -> "run"; r < 52 -> "jump"
                    r < 59 -> "drink"; r < 66 -> "eat"; r < 69 -> "poop"; r < 77 -> "fish"
                    r < 85 -> "ball"; r < 92 -> "groom"; else -> "stretch"
                }
            }
            val n = PetAnims.A[play]!!
            val once = n.frames.size * n.ms
            playEnd = now + when (play) {
                "sleep" -> Random.nextLong(60_000, 240_000)
                "walk", "run", "ball" -> 20_000
                "jump" -> once
                "poop", "stretch" -> once
                else -> once * Random.nextLong(2, 5)
            }
            targetX = if (play == "walk" || play == "run" || play == "ball") Random.nextInt(0, maxOf(1, sw - lp.width)) else -1
            if (targetX >= 0) face = if (targetX > lp.x) 1 else -1
            choose(play)
        }

        private fun move() {
            val a = PetAnims.A[anim] ?: return
            if (a.dx == 0 || System.currentTimeMillis() < holdUntil) return   // 누르는 중엔 제자리 (두 번 톡이 빗나가지 않게)
            val (sw, _) = screen(context)
            var nx = lp.x + (a.dx * u * face).toInt()
            if (nx <= 0 || nx >= sw - lp.width) { face = -face; nx = nx.coerceIn(0, maxOf(0, sw - lp.width)) }   // 끝에 닿으면 돌아섬
            lp.x = nx
            try { wm.updateViewLayout(this, lp) } catch (_: Exception) {}
        }

        override fun onDraw(cv: Canvas) {
            val a = PetAnims.A[anim] ?: return
            val f = a.frames[fi.coerceIn(0, a.frames.size - 1)]
            src.set((f % PetAnims.COLS) * PetAnims.CW, (f / PetAnims.COLS) * PetAnims.CH, (f % PetAnims.COLS + 1) * PetAnims.CW, (f / PetAnims.COLS + 1) * PetAnims.CH)
            dst.set(0, 0, width, height)
            if (face < 0 && anim in SIDE) { cv.save(); cv.scale(-1f, 1f, width / 2f, 0f); cv.drawBitmap(sheet(context), src, dst, paint); cv.restore() }
            else cv.drawBitmap(sheet(context), src, dst, paint)
        }

        // ── 손 ──
        private var dx = 0f; private var dy = 0f; private var sx = 0f; private var sy = 0f; private var moved = false; private var downAt = 0L; private var lastTap = 0L; private var holdUntil = 0L
        private val slop = ViewConfiguration.get(c).scaledTouchSlop
        private val long = Runnable { if (!moved) { performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS); set(context, false)
            Toast.makeText(context.applicationContext, "모찌를 숨겼어요. 가계부 → 비서 메뉴에서 다시 켤 수 있어요", Toast.LENGTH_LONG).show() } }
        private val single = Runnable {   // 한 번 톡: 쓰담쓰담
            petUntil = System.currentTimeMillis() + 2600; lastAct = System.currentTimeMillis(); playEnd = 0
            choose("pet"); invalidate()
            val p = sp(context); if (!p.getBoolean("hint", false)) { p.edit().putBoolean("hint", true).apply()
                Toast.makeText(context.applicationContext, "톡톡 두 번 누르면 모찌랑 채팅할 수 있다냥!", Toast.LENGTH_SHORT).show() }
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; dx = lp.x - e.rawX; dy = lp.y - e.rawY; moved = false; downAt = System.currentTimeMillis(); holdUntil = downAt + 1200; postDelayed(long, 700) }
                MotionEvent.ACTION_MOVE -> {
                    if (!moved && (abs(e.rawX - sx) > slop || abs(e.rawY - sy) > slop)) { moved = true; removeCallbacks(long); choose("wait"); playEnd = 0 }
                    if (moved) {
                        val (sw, sh) = screen(context)   // 화면 밖으로 못 나가게
                        lp.x = (e.rawX + dx).toInt().coerceIn(0, maxOf(0, sw - lp.width)); lp.y = (e.rawY + dy).toInt().coerceIn(0, maxOf(0, sh - lp.height))
                        try { wm.updateViewLayout(this, lp) } catch (_: Exception) {}
                    }
                }
                MotionEvent.ACTION_UP -> {
                    removeCallbacks(long)
                    if (moved) { homeY = lp.y; sp(context).edit().putInt("x", lp.x).putInt("y", lp.y).apply(); lastAct = System.currentTimeMillis() }
                    else if (System.currentTimeMillis() - downAt < 600) {
                        val now = System.currentTimeMillis()
                        if (now - lastTap < 450) {   // 톡톡: 채팅창 (일하는 중이든 뭐든 언제나 열림)
                            removeCallbacks(single); lastTap = 0; lastAct = now
                            val i = Intent(context, ChatPopActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                            if (!ActivityLogService.launch(i)) try { context.startActivity(i) } catch (_: Exception) {}
                        } else { lastTap = now; holdUntil = now + 1200; postDelayed(single, 460) }
                    }
                }
                MotionEvent.ACTION_CANCEL -> removeCallbacks(long)
            }
            return true
        }
    }
}
