package io.github.sapronov_maks.shuntway

import android.content.Context
import android.content.Intent
import android.graphics.drawable.Drawable
import android.net.Uri
import org.json.JSONObject
import java.security.SecureRandom

/** Приложения телефона для правил: те, что видны в меню запуска (+ уже с правилами). Только пока окно открыто. */
object Apps {
    data class App(val pkg: String, val label: String)

    private var cache: List<App>? = null
    private val labels = HashMap<String, String>()
    private val icons = HashMap<String, Drawable?>()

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

    fun label(ctx: Context, pkg: String): String = labels.getOrPut(pkg) {
        runCatching {
            val pm = ctx.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)
    }

    fun icon(ctx: Context, pkg: String): Drawable? = icons.getOrPut(pkg) {
        runCatching { ctx.packageManager.getApplicationIcon(pkg) }.getOrNull()
    }
}

/** Короткие случайные id прокси и групп (как теги выходов в xray-desk: латиница и цифры). */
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
    fun export(a: MainActivity, uri: Uri) {
        runCatching {
            a.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(a.settings.toJson().toString(1).toByteArray()) }
        }.onSuccess { a.toast("Сохранено") }.onFailure { a.toast("Не сохранилось: ${it.message}") }
    }

    fun import(a: MainActivity, uri: Uri) {
        runCatching {
            val text = a.contentResolver.openInputStream(uri)!!.use { it.readBytes().toString(Charsets.UTF_8) }
            Settings.fromJson(JSONObject(text))
        }.onSuccess { s ->
            a.confirm("Загрузить настройки?", "Прокси: ${s.proxies.size}, правил приложений: ${s.apps.size}, сайтов: ${s.sites.size}. " +
                "Текущие настройки заменятся.", "Загрузить") {
                a.save(s)
                Journal.add(a, false, "Настройки загружены из файла")
                a.render()
            }
        }.onFailure { a.toast("Не читается: ${it.message}") }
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

    private fun load(ctx: Context): List<Pair<String, Long>> =
        prefs(ctx).getString("marks", "").orEmpty().lines().mapNotNull { l ->
            val i = l.lastIndexOf(' ')
            if (i <= 0) null else l.substring(0, i) to (l.substring(i + 1).toLongOrNull() ?: return@mapNotNull null)
        }

    fun add(ctx: Context, id: String?) {
        if (id.isNullOrEmpty()) return
        val now = System.currentTimeMillis()
        val marks = (load(ctx).filter { now - it.second < DAYS30 } + (id to now)).takeLast(300)
        prefs(ctx).edit().putString("marks", marks.joinToString("\n") { "${it.first} ${it.second}" }).apply()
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
}
