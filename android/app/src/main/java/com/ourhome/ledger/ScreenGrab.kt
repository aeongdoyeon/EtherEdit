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
    private var startedAt = 0L
    private var saveTries = 0
    // 원본 받기가 왜 안 됐는지 비서가 알 수 있게 기록
    private var triedOrig = 0; private var opened = 0; private var btnFound = 0; private var viewerLabels = ""; private var origWhy = ""
    /** 이번 페이지에서 새로 본 사진 칸 → 하나씩 눌러 카톡 「저장」으로 원본을 받아 둠 */
    private val toSave = ArrayDeque<Rect>()

    /** 비서가 시켜서 열었을 때: 다 모으면 묻지 않고 이 말과 함께 바로 보냄 */
    private var auto: String? = null

    private var voice = false
    @Volatile private var cancelled = false
    fun cancel() { cancelled = true }

    fun start(onDone: () -> Unit, autoText: String? = null, fromVoice: Boolean = false) {
        if (busy) return
        done = onDone; auto = autoText; voice = fromVoice; cancelled = false
        val root = svc.rootInActiveWindow ?: run { toast("화면을 읽을 수 없어요"); onDone(); return }
        pkg = root.packageName?.toString().orEmpty()
        if (pkg == svc.packageName) { toast("다른 앱 화면에서 눌러 주세요"); onDone(); return }
        busy = true; startedAt = System.currentTimeMillis(); saveTries = 0; triedOrig = 0; opened = 0; btnFound = 0; viewerLabels = ""; origWhy = ""; toSave.clear(); pages.clear(); photos.clear(); shots.clear(); seenPhoto.clear()
        dir = File(svc.cacheDir, "grab").apply { deleteRecursively(); mkdirs() }
        title = titleOf(root)
        val chat = pkg in AppLog.MESSENGERS
        toast(if (chat) "대화를 모으는 중… 화면을 그대로 두세요" else "화면을 가져오는 중")
        step(0, if (chat) MAX_PAGES else 1)
    }

    private fun step(i: Int, max: Int) {
        if (auto != null) (svc as? ActivityLogService)?.let { PhoneAgent.showStatus(it, "비서가 대화를 모으는 중 · ${i + 1}쪽" + if (photos.isNotEmpty()) " · 사진 ${photos.size}장" else "") }
        if (cancelled) return finish()
        val root = svc.rootInActiveWindow
        if (root == null || root.packageName?.toString() != pkg) return finish()
        val lines = texts(root)
        val same = pages.isNotEmpty() && pages.last() == lines
        if (!same) pages.add(lines)
        capture(root) {
            saveNext {
                if (same || i + 1 >= max) { finish(); return@saveNext }
                val r2 = svc.rootInActiveWindow
                if (r2 == null || r2.packageName?.toString() != pkg) { finish(); return@saveNext }
                val list = scrollable(r2)
                if (list == null || !list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) { finish(); return@saveNext }
                ui.postDelayed({ step(i + 1, max) }, 550)
            }
        }
    }

    /**
     * 원본 받기: 사진을 눌러 크게 연 뒤 카톡의 「저장」(다운로드) 버튼을 누르고 돌아옴.
     * 카톡이 원본을 갤러리(Pictures/KakaoTalk)에 저장 → 끝날 때 그 파일들을 가져감.
     * 사진이 안 열리면(화면 그대로) 뒤로 가기를 누르지 않아 대화방을 벗어나지 않음.
     */
    private fun saveNext(next: () -> Unit) {
        val box = toSave.removeFirstOrNull()
        if (box != null && pkg == KAKAO && !Files.allowed()) origWhy = "「모든 파일 접근」이 꺼져 있어 원본을 못 읽음"
        if (box == null || cancelled || saveTries >= MAX_ORIG || pkg != KAKAO || !Files.allowed()) { toSave.clear(); next(); return }
        val root = svc.rootInActiveWindow ?: run { next(); return }
        val before = sig(root)
        saveTries++; triedOrig++
        if (!tap(root, box)) { saveNext(next); return }
        ui.postDelayed({
            val v = svc.rootInActiveWindow
            if (v == null || v.packageName?.toString() != pkg || sig(v) == before) { saveNext(next); return@postDelayed }
            opened++
            val btn = find(v, Regex("^(전체 ?저장|모두 ?저장)$")) ?: find(v, Regex("^(저장|다운로드|사진 ?저장|이미지 ?저장|Save|Download)$", RegexOption.IGNORE_CASE))
            if (btn != null) { btnFound++; clickable(btn)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
            else if (viewerLabels.isEmpty()) viewerLabels = labels(v)
            ui.postDelayed({
                svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                ui.postDelayed({ saveNext(next) }, 500)
            }, if (btn != null) 700 else 100)
        }, 1000)
    }

    /** 사진 화면의 버튼 이름들 (저장 버튼 이름을 맞추려고) */
    private fun labels(root: AccessibilityNodeInfo): String {
        val out = LinkedHashSet<String>()
        fun walk(n: AccessibilityNodeInfo?, d: Int) { if (n == null || d > 30 || out.size > 20) return
            val s = (n.contentDescription ?: n.text)?.toString()?.trim().orEmpty()
            if (s.length in 1..20 && (n.isClickable || n.parent?.isClickable == true)) out.add(s)
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1) }
        walk(root, 0); return out.joinToString(", ")
    }

    private fun sig(root: AccessibilityNodeInfo) = texts(root).take(40).hashCode()

    /** 사진 칸 누르기: 그 자리의 눌리는 칸을 찾아 클릭 */
    private fun tap(root: AccessibilityNodeInfo, box: Rect): Boolean {
        var hit: AccessibilityNodeInfo? = null
        fun walk(n: AccessibilityNodeInfo?, d: Int) {
            if (n == null || d > 40) return
            val r = Rect(); n.getBoundsInScreen(r)
            if (r.contains(box.centerX(), box.centerY()) && Rect(r).apply { intersect(box) }.let { it.width() * it.height() > box.width() * box.height() / 2 }) hit = n
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1)
        }
        walk(root, 0)
        return clickable(hit)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }

    private fun clickable(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var x = n; var d = 0
        while (x != null && d < 6) { if (x.isClickable) return x; x = x.parent; d++ }
        return null
    }

    private fun find(root: AccessibilityNodeInfo, re: Regex): AccessibilityNodeInfo? {
        var hit: AccessibilityNodeInfo? = null
        fun walk(n: AccessibilityNodeInfo?, d: Int) {
            if (n == null || d > 40 || hit != null) return
            val s = (n.contentDescription ?: n.text)?.toString()?.trim().orEmpty()
            if (s.isNotEmpty() && re.matches(s)) { hit = n; return }
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1)
        }
        walk(root, 0); return hit
    }

    /** 가져오는 동안 카톡이 저장한 원본 사진 (오래된 것부터) */
    private fun originals(): List<File> {
        if (!Files.allowed()) return emptyList()
        val r = android.os.Environment.getExternalStorageDirectory()
        return listOf("Pictures/KakaoTalk", "DCIM/KakaoTalk", "Download/KakaoTalk", "Pictures", "DCIM")
            .flatMap { File(r, it).listFiles()?.toList() ?: emptyList() }
            .filter { it.isFile && it.lastModified() >= startedAt - 3000 && Regex("\\.(jpe?g|png|webp|heic|gif)$", RegexOption.IGNORE_CASE).containsMatchIn(it.name) }
            .distinctBy { it.canonicalPath }.sortedBy { it.lastModified() }
    }

    /** 화면 캡처 → 큰 사진 칸만 잘라 냄 (없으면 화면 전체) */
    private fun capture(root: AccessibilityNodeInfo, next: () -> Unit) {
        if (Build.VERSION.SDK_INT < 30) { next(); return }
        val boxes = imageBoxes(root)
        val videos = videoBoxes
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
                                if (b !in videos) toSave.addLast(Rect(b))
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

    private var videoBoxes = listOf<Rect>()
    private fun imageBoxes(root: AccessibilityNodeInfo): List<Rect> {
        val dm = svc.resources.displayMetrics; val out = mutableListOf<Rect>(); val vids = mutableListOf<Rect>()
        fun walk(n: AccessibilityNodeInfo?, d: Int) {
            if (n == null || d > 40) return
            val cls = n.className?.toString().orEmpty(); val cd = n.contentDescription?.toString().orEmpty()
            val r = Rect(); n.getBoundsInScreen(r)
            val big = r.width() > dm.widthPixels * 0.3 && r.height() > dm.density * 90 && r.top > dm.heightPixels * 0.08
            if (big && (cls.endsWith("ImageView") || Regex("사진|이미지|동영상|photo|image", RegexOption.IGNORE_CASE).containsMatchIn(cd)) && n.text.isNullOrEmpty() && !nearLink(n)) {
                if (out.none { Rect(it).apply { intersect(r) }.let { x -> x.width() * x.height() > r.width() * r.height() / 2 } }) {
                    out.add(r); if (Regex("동영상|video", RegexOption.IGNORE_CASE).containsMatchIn(cd)) vids.add(r)
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1)
        }
        walk(root, 0); videoBoxes = vids; return out
    }

    /** 링크 미리보기 카드 안의 그림인가 (주소·도메인 글이 같은 카드 안에 있음) → 사진으로 안 셈 */
    private fun nearLink(n: AccessibilityNodeInfo): Boolean {
        var p = n.parent; var d = 0
        while (p != null && d < 3) {
            var hit = false
            fun walk(x: AccessibilityNodeInfo?, k: Int) { if (x == null || k > 4 || hit) return
                val t = (x.text ?: x.contentDescription)?.toString().orEmpty()
                if (LINKY.containsMatchIn(t)) hit = true
                for (i in 0 until x.childCount) walk(x.getChild(i), k + 1) }
            walk(p, 0); if (hit) return true
            p = p.parent; d++
        }
        return false
    }

    /** 글 속 링크의 실제 주소 (화면엔 「naver.me」처럼 줄여 보여도 안에 든 주소) */
    private fun urls(cs: CharSequence?): List<String> {
        val sp = cs as? android.text.Spanned ?: return emptyList()
        return sp.getSpans(0, sp.length, android.text.style.URLSpan::class.java).mapNotNull { it.url }.distinct()
    }

    /** 긴 숫자 가리기 — 단 링크 주소는 그대로 (가리면 링크가 깨짐) */
    private fun maskKeepUrl(t: String): String {
        val re = Regex("https?://\\S+"); val out = StringBuilder(); var i = 0
        for (m in re.findAll(t)) { out.append(AppLog.mask(t.substring(i, m.range.first))).append(m.value); i = m.range.last + 1 }
        return out.append(AppLog.mask(t.substring(i))).toString()
    }

    private fun texts(root: AccessibilityNodeInfo): List<String> {
        val out = mutableListOf<String>()
        fun walk(n: AccessibilityNodeInfo?, d: Int) {
            if (n == null || d > 40) return
            if (!n.isPassword && !n.isEditable) {
                val t = n.text?.toString()?.trim().orEmpty()
                val links = urls(n.text) + urls(n.contentDescription)
                val extra = links.filter { u -> !t.contains(u) }.let { if (it.isEmpty()) "" else " (링크: " + it.joinToString(" ") + ")" }
                if (t.isNotEmpty() && t.length < 2000) out.add(maskKeepUrl(t) + extra)
                else { val cd = n.contentDescription?.toString()?.trim().orEmpty(); if (cd.length in 2..300 && n.childCount == 0) out.add("[" + maskKeepUrl(cd) + "]" + extra) else if (extra.isNotEmpty()) out.add(extra.trim()) }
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
        // 카톡이 마지막 원본을 다 쓸 때까지 잠깐 기다렸다가 마무리
        if (saveTries > 0) { saveTries = 0; toast("원본 사진 정리 중"); ui.postDelayed({ finish() }, 1500); return }
        busy = false; done()
        // 위로 넘기며 모았으니 오래된 쪽부터, 겹친 줄은 한 번만
        val lines = mutableListOf<String>(); val tail = ArrayDeque<String>()
        for (p in pages.reversed()) for (l in p) { if (l in tail) continue; lines.add(l); tail.addLast(l); if (tail.size > 60) tail.removeFirst() }
        val app = try { svc.packageManager.getApplicationLabel(svc.packageManager.getApplicationInfo(pkg, 0)).toString() } catch (_: Exception) { pkg }
        val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.KOREA).format(Date())
        val origNote = if (pkg != KAKAO) "" else "\n[원본 사진: 시도 $triedOrig · 사진 열림 $opened · 저장 버튼 찾음 $btnFound · 받은 원본 ${originals().size}" +
            (if (origWhy.isNotEmpty()) " · $origWhy" else "") + (if (viewerLabels.isNotEmpty()) " · 사진 화면 버튼: $viewerLabels" else "") + "]"
        val head = "[$app${if (title.isNotEmpty()) " · $title" else ""}] $stamp 가져옴$origNote\n\n"
        val txt = File(dir, "${app}_${title.ifEmpty { "화면" }}.txt".replace(Regex("[/\\\\:*?\"<>|]"), "_")).apply { writeText(head + lines.joinToString("\n")) }
        // 원본을 받았으면 원본, 못 받았으면 화면에서 잘라 낸 사진, 그것도 없으면 화면 캡처
        val orig = originals().takeLast(MAX_ORIG)
        val pics = if (orig.isNotEmpty()) orig else if (photos.isNotEmpty()) photos else shots
        val files = arrayListOf(txt.path); files.addAll(pics.map { it.path })
        svc.startActivity(Intent(svc, QuickAskActivity::class.java).setAction("grab")
            .putStringArrayListExtra("files", files).putExtra("title", "$app${if (title.isNotEmpty()) " · $title" else ""}")
            .putExtra("lines", lines.size).putExtra("photos", if (orig.isNotEmpty()) orig.size else photos.size).putExtra("orig", orig.isNotEmpty()).putExtra("auto", auto).putExtra("voice", voice)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
    }

    private fun toast(s: String) { ui.post { Toast.makeText(svc, s, Toast.LENGTH_SHORT).show() } }

    companion object { private val LINKY = Regex("https?://|\\b[a-z0-9-]+\\.(com|net|me|kr|co|io|ly|link|page|app|org)\\b", RegexOption.IGNORE_CASE); const val MAX_PAGES = 15; const val MAX_ORIG = 40; const val KAKAO = "com.kakao.talk" }
}
