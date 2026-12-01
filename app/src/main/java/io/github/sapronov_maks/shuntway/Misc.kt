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
