package io.github.sapronov_maks.shuntway

import android.content.Context
import android.content.Intent
import android.graphics.drawable.Drawable
import android.net.Uri
import android.util.LruCache
import org.json.JSONObject
import java.security.SecureRandom

/** Приложения телефона для правил: те, что видны в меню запуска (+ уже с правилами). Только пока окно открыто. */
/**
 * Android 17 (targetSdk 37): подключаться к устройствам локальной сети (192.168.x, 10.x, 172.16–31.x, fc00::/7 …)
 * приложение может только с разрешением ACCESS_LOCAL_NETWORK («Устройства поблизости»). Нужно, если прокси или
 * ссылка подписки — в локальной сети (прокси на ПК или роутере дома); иначе не спрашиваем.
 */
object LocalNet {
    const val PERM = "android.permission.ACCESS_LOCAL_NETWORK"

    fun needed(s: Settings): Boolean =
        s.proxies.any { !it.gone && isLocal(it.kind.address) } ||
            s.subs.any { isLocal(runCatching { java.net.URI(it.url).host }.getOrNull().orEmpty()) }

    fun isLocal(host: String): Boolean {
        val h = host.trim().trim('[', ']').lowercase()
        if (h.isEmpty()) return false
        if (h.endsWith(".local") || h.endsWith(".lan") || h.endsWith(".home.arpa")) return true
        val v4 = h.split('.').mapNotNull { it.toIntOrNull() }
        if (v4.size == 4 && h.count { it == '.' } == 3) {
            val (a, b) = v4
            return a == 10 || (a == 192 && b == 168) || (a == 172 && b in 16..31) || (a == 169 && b == 254)
        }
        return h.contains(':') && (h.startsWith("fc") || h.startsWith("fd") || h.startsWith("fe80"))
    }
}

object Apps {
    data class App(val pkg: String, val label: String)

    private var cache: List<App>? = null
    private val labels = HashMap<String, String>()
    // Не меньше, чем строк в списке «Все» (300): иначе каждая перерисовка грузила бы иконки заново.
    private val icons = LruCache<String, Drawable>(320)

    /** Список — заранее, в фоне (при открытии окна): в «Правилах» он уже готов, главный поток не ждёт. */
    fun warm(ctx: Context) {
        if (cache != null) return
        val app = ctx.applicationContext
        Thread { runCatching { all(app) } }.start()
    }

    @Synchronized
    fun all(ctx: Context): List<App> {
        cache?.let { return it }
        val pm = ctx.packageManager
        val list = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.activityInfo.packageName }
            .filter { it != ctx.packageName }
            .distinct()
            .map { App(it, label(ctx, it)) }
            .sortedBy { it.label.lowercase() }
        cache = list
        return list
    }

    private var newest: List<String>? = null

    /** Недавно установленные и обновлённые приложения (из списка «Все») — первыми; считается один раз за запуск. */
    @Synchronized
    fun newest(ctx: Context): List<String> = newest ?: all(ctx).map { it.pkg }.sortedByDescending { pkg ->
        runCatching { ctx.packageManager.getPackageInfo(pkg, 0).lastUpdateTime }.getOrDefault(0L)
    }.take(10).also { newest = it }

    @Synchronized
    fun label(ctx: Context, pkg: String): String = labels.getOrPut(pkg) {
        runCatching {
            val pm = ctx.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)
    }

    fun icon(ctx: Context, pkg: String): Drawable? {
        icons.get(pkg)?.let { return it }
        val d = runCatching { ctx.packageManager.getApplicationIcon(pkg) }.getOrNull() ?: return null
        icons.put(pkg, d)
        return d
    }

    private val iconLoader = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    /** Иконка в [into]: из кэша сразу, иначе — загрузка в фоне (строка уже на экране, иконка появится). */
    fun iconInto(ctx: Context, pkg: String, into: android.widget.ImageView) {
        icons.get(pkg)?.let { into.setImageDrawable(it); return }
        into.tag = pkg
        val app = ctx.applicationContext
        iconLoader.execute {
            val d = icon(app, pkg) ?: return@execute
            main.post { if (into.tag == pkg) into.setImageDrawable(d) }
        }
    }
}

/** Короткие случайные id прокси и групп (как теги выходов в Shuntway для Windows: латиница и цифры). */
object Ids {
    private val rnd = SecureRandom()
    fun next(): String = (1..8).map { "abcdefghijkmnpqrstuvwxyz23456789"[rnd.nextInt(32)] }.joinToString("")
}

/** Экран первого запуска — пока не дано разрешение VPN. */
object FirstRun {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("ui", Context.MODE_PRIVATE)
    fun needed(ctx: Context): Boolean = !prefs(ctx).getBoolean("first_done", false) && android.net.VpnService.prepare(ctx) != null
    fun done(ctx: Context) = prefs(ctx).edit().putBoolean("first_done", true).apply()
}

/** Копия настроек в файл и из файла (пароли — открытым текстом, пользователь предупреждён). */
object Backup {
    private const val MAX_IMPORT = 5 * 1024 * 1024

    fun export(a: MainActivity, uri: Uri) {
        runCatching {
            // Без серверов подписок (В17): их отдаст провайдер, когда подписка обновится после загрузки.
            a.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(a.settings.exportJson().toString(1).toByteArray()) }
        }.onSuccess { a.toast("Сохранено") }.onFailure { a.toast("Не сохранилось: ${it.message}") }
    }

    fun import(a: MainActivity, uri: Uri) {
        // Файл может быть в облаке (читается долго) — не в главном потоке.
        Thread {
            val r = runCatching {
                val text = a.contentResolver.openInputStream(uri)!!.use { inp ->
                    val b = inp.readNBytes(MAX_IMPORT + 1)
                    if (b.size > MAX_IMPORT) throw IllegalStateException("файл слишком большой")
                    b.toString(Charsets.UTF_8)
                }
                Settings.fromJson(JSONObject(text))
            }
            a.ui.post {
                if (a.isFinishing) return@post
                r.onSuccess { s ->
                    val own = s.groups.filter { it.sub.isEmpty() }.sumOf { it.proxies.size }
                    a.confirm("Загрузить настройки?", "Прокси: $own, подписок: ${s.subs.size}, правил приложений: ${s.apps.size}, " +
                        "сайтов: ${s.sites.size}. Текущие настройки заменятся." +
                        (if (s.subs.isNotEmpty()) " Серверы подписок скачаются заново." else ""), "Загрузить") {
                        a.save(s)
                        Journal.add(a, false, "Настройки загружены из файла")
                        a.render()
                        // Серверов подписок в копии нет (В17) — скачать сразу.
                        s.subs.forEach { sub -> a.updateSub(sub.id, manual = false) }
                    }
                }.onFailure { a.toast("Не читается: ${it.message}") }
            }
        }.start()
    }
}

/**
 * Свёрнутые группы на «Выходах» — только вид. Пока пользователь не трогал группу: свёрнута, если в ней больше
 * 10 прокси или это повтор раздела подписки (у провайдера «Резервные» — те же серверы).
 */
object Fold {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("fold", Context.MODE_PRIVATE)
    fun folded(ctx: Context, id: String, size: Int, dup: Boolean): Boolean =
        prefs(ctx).let { if (it.contains(id)) it.getBoolean(id, false) else size > 10 || dup }
    fun set(ctx: Context, id: String, folded: Boolean) = prefs(ctx).edit().putBoolean(id, folded).apply()
}

/**
 * Часто используемые выходы: когда выход применён кнопкой («Включить» / «Переключить») — отметка с временем.
 * Хранятся отметки за 30 дней (не больше 300); топ — по числу отметок. Только в окне, без фоновой работы.
 */
object Usage {
    private const val DAYS30 = 30L * 24 * 3600 * 1000
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("usage", Context.MODE_PRIVATE)

    private var cachedRaw: String? = null
    private var cached: List<Pair<String, Long>> = emptyList()

    private fun load(ctx: Context): List<Pair<String, Long>> {
        val raw = prefs(ctx).getString("marks", "").orEmpty()
        if (raw == cachedRaw) return cached
        cached = raw.lines().mapNotNull { l ->
            val i = l.lastIndexOf(' ')
            if (i <= 0) null else l.substring(0, i) to (l.substring(i + 1).toLongOrNull() ?: return@mapNotNull null)
        }
        cachedRaw = raw
        return cached
    }

    fun add(ctx: Context, id: String?) {
        if (id.isNullOrEmpty()) return
        val now = System.currentTimeMillis()
        val marks = (load(ctx).filter { now - it.second < DAYS30 } + (id to now)).takeLast(300)
        prefs(ctx).edit().putString("marks", marks.joinToString("\n") { "${it.first} ${it.second}" }).apply()
    }

    /** Выход, выбранный для приложения или сайта, — тоже отметка (решение пользователя 02.12). */
    fun addTarget(ctx: Context, t: Target) {
        if (t is Target.Via) add(ctx, t.proxyId)
    }

    /** Id выходов по убыванию частоты (за 30 дней); при равенстве — недавний выше. */
    fun top(ctx: Context): List<String> {
        val now = System.currentTimeMillis()
        return load(ctx).filter { now - it.second < DAYS30 }.groupBy { it.first }
            .entries.sortedWith(compareByDescending<Map.Entry<String, List<Pair<String, Long>>>> { it.value.size }
                .thenByDescending { e -> e.value.maxOf { it.second } })
            .map { it.key }
    }
}

/**
 * «Постоянный VPN» и «Блокировать без VPN»: Android сообщает их только самой службе VPN, поэтому окно запоминает
 * последнее, что та сказала, — чтобы показать и при выключенном VPN.
 */
object AlwaysOn {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("ui", Context.MODE_PRIVATE)
    /** null — ещё не известно (VPN ни разу не был включён после установки). */
    fun known(ctx: Context): Boolean? = prefs(ctx).let { if (it.contains("always_on")) it.getBoolean("always_on", false) else null }
    fun lockdown(ctx: Context): Boolean = prefs(ctx).getBoolean("lockdown", false)
    fun set(ctx: Context, on: Boolean, lockdown: Boolean) =
        prefs(ctx).edit().putBoolean("always_on", on).putBoolean("lockdown", lockdown).apply()
    /** Строку «Постоянный VPN выключен» на «Выходах» скрыли («Скрыть») — дальше только в «Настройках». */
    fun hintHidden(ctx: Context): Boolean = prefs(ctx).getBoolean("always_hint_hidden", false)
    fun hideHint(ctx: Context) = prefs(ctx).edit().putBoolean("always_hint_hidden", true).apply()
}

/** Приложения, которым недавно меняли правило, — первыми при нажатии на поиск в «Правилах» (п. 12 отзыва 02.12). */
object RecentRules {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("recent_rules", Context.MODE_PRIVATE)

    fun add(ctx: Context, pkg: String) {
        val list = (listOf(pkg) + top(ctx, 20).filter { it != pkg }).take(20)
        prefs(ctx).edit().putString("pkgs", list.joinToString("\n")).apply()
    }

    fun top(ctx: Context, n: Int): List<String> =
        prefs(ctx).getString("pkgs", "").orEmpty().lines().filter { it.isNotEmpty() }.take(n)
}
