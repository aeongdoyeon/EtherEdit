package com.ourhome.ledger

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「화면 가져오기」 버튼 (접근성 버튼): 지금 보고 있는 화면을 비서에게.
 * 카톡 대화방이면 위로 넘기며 대화 글과 사진을 모아 옴 → 「비서에게」 창이 열리고 "오빠한테 보내 줘" 한마디면 끝.
 * 누를 때만 동작하고, 그 외엔 아무것도 안 읽음.
 */
class ScreenGrab(private val svc: AccessibilityService) {
    private val ui = Handler(Looper.getMainLooper())
    private var busy = false
    private val pages = mutableListOf<List<String>>()
    private val photos = mutableListOf<File>()
    private val shots = mutableListOf<File>()
    private val seenPhoto = HashSet<Long>()
    private var title = ""
    private var pkg = ""
    private lateinit var dir: File

    private var done: () -> Unit = {}

    fun start(onDone: () -> Unit) {
        if (busy) return
        done = onDone
        val root = svc.rootInActiveWindow ?: run { toast("화면을 읽을 수 없어요"); onDone(); return }
        pkg = root.packageName?.toString().orEmpty()
        if (pkg == svc.packageName) { toast("다른 앱 화면에서 눌러 주세요"); onDone(); return }
        busy = true; pages.clear(); photos.clear(); shots.clear(); seenPhoto.clear()
        dir = File(svc.cacheDir, "grab").apply { deleteRecursively(); mkdirs() }
        title = titleOf(root)
        val chat = pkg in AppLog.MESSENGERS
        toast(if (chat) "대화를 모으는 중… 화면을 그대로 두세요" else "화면을 가져오는 중")
        step(0, if (chat) MAX_PAGES else 1)
    }

    private fun step(i: Int, max: Int) {
        val root = svc.rootInActiveWindow
        if (root == null || root.packageName?.toString() != pkg) return finish()
        val lines = texts(root)
        val same = pages.isNotEmpty() && pages.last() == lines
        if (!same) pages.add(lines)
        capture(root) {
            if (same || i + 1 >= max) { finish(); return@capture }
            val list = scrollable(root)
            if (list == null || !list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) { finish(); return@capture }
            ui.postDelayed({ step(i + 1, max) }, 750)
        }
    }

    /** 화면 캡처 → 큰 사진 칸만 잘라 냄 (없으면 화면 전체) */
    private fun capture(root: AccessibilityNodeInfo, next: () -> Unit) {
        if (Build.VERSION.SDK_INT < 30) { next(); return }
        val boxes = imageBoxes(root)
        try {
            svc.takeScreenshot(Display.DEFAULT_DISPLAY, svc.mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                    try {
                        val hw = Bitmap.wrapHardwareBuffer(r.hardwareBuffer, r.colorSpace)
                        val bm = hw?.copy(Bitmap.Config.ARGB_8888, false); r.hardwareBuffer.close()
                        if (bm != null) {
                            for (b in boxes) {
                                val c = Rect(b); if (!c.intersect(0, 0, bm.width, bm.height) || c.width() < 120 || c.height() < 120) continue
                                val crop = Bitmap.createBitmap(bm, c.left, c.top, c.width(), c.height())
                                val h = hash(crop); if (!seenPhoto.add(h)) continue
                                photos.add(save(crop, "사진_${photos.size + 1}.jpg"))
                            }
                            if (shots.size < 3) shots.add(save(bm, "화면_${shots.size + 1}.jpg"))
                        }
                    } catch (_: Exception) {}
                    next()
                }
                override fun onFailure(code: Int) { next() }
            })
        } catch (_: Exception) { next() }
    }

    private fun save(b: Bitmap, name: String): File {
        val f = File(dir, name); FileOutputStream(f).use { b.compress(Bitmap.CompressFormat.JPEG, 88, it) }; return f
    }

    /** 사진 겹침 확인용 (작게 줄여서 비교) */
    private fun hash(b: Bitmap): Long {
        val s = Bitmap.createScaledBitmap(b, 8, 8, true); var h = 0L
        for (y in 0 until 8) for (x in 0 until 8) { val p = s.getPixel(x, y); h = h * 31 + ((p shr 16 and 0xff) + (p shr 8 and 0xff) + (p and 0xff)) / 48 }
        return h
    }

    private fun imageBoxes(root: AccessibilityNodeInfo): List<Rect> {
        val dm = svc.resources.displayMetrics; val out = mutableListOf<Rect>()
        fun walk(n: AccessibilityNodeInfo?, d: Int) {
            if (n == null || d > 40) return
            val cls = n.className?.toString().orEmpty(); val cd = n.contentDescription?.toString().orEmpty()
            val r = Rect(); n.getBoundsInScreen(r)
            val big = r.width() > dm.widthPixels * 0.3 && r.height() > dm.density * 90 && r.top > dm.heightPixels * 0.08
            if (big && (cls.endsWith("ImageView") || Regex("사진|이미지|동영상|photo|image", RegexOption.IGNORE_CASE).containsMatchIn(cd)) && n.text.isNullOrEmpty()) {
                if (out.none { Rect(it).apply { intersect(r) }.let { x -> x.width() * x.height() > r.width() * r.height() / 2 } }) out.add(r)
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1)
        }
        walk(root, 0); return out
    }

    private fun texts(root: AccessibilityNodeInfo): List<String> {
        val out = mutableListOf<String>()
        fun walk(n: AccessibilityNodeInfo?, d: Int) {
            if (n == null || d > 40) return
            if (!n.isPassword && !n.isEditable) {
                val t = n.text?.toString()?.trim().orEmpty()
                if (t.isNotEmpty() && t.length < 2000) out.add(AppLog.mask(t))
                else { val cd = n.contentDescription?.toString()?.trim().orEmpty(); if (cd.length in 2..300 && n.childCount == 0) out.add("[$cd]") }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1)
        }
        walk(root, 0); return out
    }

    private fun scrollable(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (n == null) return null
        var best: AccessibilityNodeInfo? = null; var area = 0
        fun walk(x: AccessibilityNodeInfo?, d: Int) {
            if (x == null || d > 30) return
            if (x.isScrollable) { val r = Rect(); x.getBoundsInScreen(r); if (r.width() * r.height() > area) { area = r.width() * r.height(); best = x } }
            for (i in 0 until x.childCount) walk(x.getChild(i), d + 1)
        }
        walk(n, 0); return best
    }

    private fun titleOf(root: AccessibilityNodeInfo): String {
        val dm = svc.resources.displayMetrics; var t = ""
        fun walk(n: AccessibilityNodeInfo?, d: Int) {
            if (n == null || d > 25 || t.isNotEmpty()) return
            val r = Rect(); n.getBoundsInScreen(r)
            val s = n.text?.toString()?.trim().orEmpty()
            if (s.length in 1..40 && r.bottom < dm.heightPixels * 0.13) { t = s; return }
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1)
        }
        walk(root, 0); return t
    }

    private fun finish() {
        busy = false; done()
        // 위로 넘기며 모았으니 오래된 쪽부터, 겹친 줄은 한 번만
        val lines = mutableListOf<String>(); val tail = ArrayDeque<String>()
        for (p in pages.reversed()) for (l in p) { if (l in tail) continue; lines.add(l); tail.addLast(l); if (tail.size > 60) tail.removeFirst() }
        val app = try { svc.packageManager.getApplicationLabel(svc.packageManager.getApplicationInfo(pkg, 0)).toString() } catch (_: Exception) { pkg }
        val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.KOREA).format(Date())
        val head = "[$app${if (title.isNotEmpty()) " · $title" else ""}] $stamp 가져옴\n\n"
        val txt = File(dir, "${app}_${title.ifEmpty { "화면" }}.txt".replace(Regex("[/\\\\:*?\"<>|]"), "_")).apply { writeText(head + lines.joinToString("\n")) }
        val files = arrayListOf(txt.path); files.addAll((if (photos.isNotEmpty()) photos else shots).map { it.path })
        svc.startActivity(Intent(svc, QuickAskActivity::class.java).setAction("grab")
            .putStringArrayListExtra("files", files).putExtra("title", "$app${if (title.isNotEmpty()) " · $title" else ""}")
            .putExtra("lines", lines.size).putExtra("photos", photos.size)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
    }

    private fun toast(s: String) { ui.post { Toast.makeText(svc, s, Toast.LENGTH_SHORT).show() } }

    companion object { const val MAX_PAGES = 15 }
}
