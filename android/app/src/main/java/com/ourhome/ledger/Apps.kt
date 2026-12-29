package com.ourhome.ledger

import android.content.Context
import android.content.Intent

/**
 * 깔린 앱을 이름으로 찾아 열기. 비서가 패키지 이름을 짐작하지 않아도 되게 폰이 직접 찾음.
 * 「하나은행 열어 줘」처럼 앱만 여는 말은 서버와 비서를 거치지 않고 여기서 바로 처리.
 */
object Apps {
    data class App(val label: String, val pkg: String)

    /** 같은 앱의 다른 이름들 */
    private val ALIAS = listOf(
        listOf("하나은행", "하나원큐"), listOf("국민은행", "kb스타뱅킹", "스타뱅킹"), listOf("신한은행", "신한슈퍼sol", "신한sol뱅크", "쏠뱅크"),
        listOf("우리은행", "우리won뱅킹"), listOf("농협", "농협은행", "nh올원뱅크", "nh스마트뱅킹"), listOf("기업은행", "ionebank", "아이원뱅크"),
        listOf("카톡", "카카오톡", "kakaotalk"), listOf("카뱅", "카카오뱅크"), listOf("유튜브", "youtube"), listOf("인스타", "인스타그램", "instagram"),
        listOf("배민", "배달의민족"), listOf("당근", "당근마켓"), listOf("크롬", "chrome"), listOf("지메일", "gmail"), listOf("클로드", "claude"),
        listOf("슬랙", "slack"), listOf("노션", "notion"), listOf("플레이스토어", "play스토어", "googleplay스토어"), listOf("구글지도", "지도", "maps"),
        listOf("네이버지도", "navermap"), listOf("모니모", "monimo"), listOf("넷플릭스", "netflix"), listOf("가계부", "우리집가계부"))

    private fun norm(s: String) = s.lowercase().replace(Regex("[\\s\\p{Punct}]"), "").removeSuffix("앱")

    fun all(ctx: Context): List<App> {
        val pm = ctx.packageManager
        return pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { App(it.loadLabel(pm).toString().trim(), it.activityInfo.packageName) }.distinctBy { it.pkg }
    }

    /** 이름이 가장 잘 맞는 앱들. 똑같은 이름 > 그 이름으로 시작 > 들어 있음. 여럿이면 여럿 다 돌려줌 */
    fun find(ctx: Context, name: String): List<App> = match(all(ctx), name)

    fun match(apps: List<App>, name: String): List<App> {
        val q = norm(name); if (q.length < 2) return emptyList()
        val names = listOf(q) + ALIAS.filter { g -> g.any { norm(it) == q } }.flatten().map { norm(it) }
        val scored = apps.map { a -> val l = norm(a.label)
            a to (if (l == q) 4 else if (names.any { l == it }) 3 else if (names.any { l.startsWith(it) }) 2 else if (names.any { it.length >= 3 && l.contains(it) }) 1 else 0) }
        val top = scored.maxOfOrNull { it.second } ?: 0
        return if (top == 0) emptyList() else scored.filter { it.second == top }.map { it.first }
    }

    /** 못 찾았을 때 비서에게 알려 줄 비슷한 앱 (다음엔 이름으로 바로 열게) */
    fun near(ctx: Context, name: String): String {
        val words = if (name.contains('.')) name.lowercase().split('.', '_').filter { it.length >= 4 && it !in setOf("android", "mobile", "channel") } else listOf(norm(name).take(2))
        val c = all(ctx).filter { a -> words.any { w -> norm(a.label).contains(w) || (name.contains('.') && (a.pkg.lowercase().contains(w) || (w.length >= 6 && a.pkg.lowercase().contains(w.take(4))))) } }
        return if (c.isEmpty()) "" else " (비슷한 앱: " + c.take(6).joinToString(", ") { it.label } + ")"
    }

    fun open(ctx: Context, pkg: String): Boolean {
        val i = ctx.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        return try { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true } catch (_: Exception) { false }
    }

    private val OPEN = Regex("^(?:모찌야[,!]?\\s*)?(.{2,20}?)(?:\\s*앱)?(?:을|를)?\\s*(?:좀\\s*)?(?:열어|켜|실행해|틀어)\\s*(?:줘|줘요|주세요|봐|라)?[.!~\\s]*$")
    fun asked(text: String): String? = OPEN.find(text.trim())?.groupValues?.get(1)?.trim()

    /** 「○○ 열어 줘」만 있는 말이고 맞는 앱이 딱 하나면 바로 열고 그 이름을 돌려줌. 아니면 null (비서에게 보냄) */
    fun quick(ctx: Context, text: String): String? {
        val name = asked(text) ?: return null
        val hit = find(ctx, name).singleOrNull() ?: return null
        return if (open(ctx, hit.pkg)) hit.label else null
    }
}
