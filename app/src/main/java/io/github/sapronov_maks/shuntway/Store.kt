package io.github.sapronov_maks.shuntway

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Настройки — один файл JSON. Пишут окно и служба VPN (разные процессы): у каждого своё временное имя, файл
 * заменяется целиком. Испорченный файл не затирается пустыми настройками (критика 02.12, №9): берётся резервная
 * копия (не чаще раза в 10 мин), а если и её нет — испорченный откладывается в сторону, а не теряется.
 */
object Store {
    private fun file(ctx: Context) = File(ctx.filesDir, "settings.json")
    private fun bak(ctx: Context) = File(ctx.filesDir, "settings.json.bak")
    private const val BAK_EVERY = 10 * 60_000L

    /** Файл есть, но не прочитался ни он, ни копия: при следующей записи он уйдёт в сторону, а не пропадёт. */
    @Volatile private var broken = false

    fun load(ctx: Context): Settings {
        val f = file(ctx)
        val b = bak(ctx)
        // Первый запуск: ни файла, ни копии.
        if (!f.exists() && !b.exists()) return Settings()
        if (f.exists()) runCatching { return Settings.fromJson(JSONObject(f.readText())) }
        runCatching {
            if (b.exists()) return Settings.fromJson(JSONObject(b.readText())).also {
                Journal.add(ctx, true, "Файл настроек не прочитался — взята резервная копия")
            }
        }
        broken = true
        Journal.add(ctx, true, "Файл настроек не прочитался (и копия тоже) — он сохранён отдельно, настройки пустые")
        return Settings()
    }

    /** Метка последней записи файла (время изменения) — окно замечает, что служба VPN записала свои итоги. */
    fun stamp(ctx: Context): Long = file(ctx).lastModified()

    fun save(ctx: Context, s: Settings) {
        val f = file(ctx)
        val pid = android.os.Process.myPid()
        if (broken && f.exists()) {
            f.renameTo(File(ctx.filesDir, "settings.broken-${System.currentTimeMillis()}.json"))
            broken = false
        }
        // Копия прежнего — не чаще раза в 10 мин и только если он читается (испорченный не копировать).
        val b = bak(ctx)
        if (f.exists() && System.currentTimeMillis() - b.lastModified() > BAK_EVERY) runCatching {
            val prev = f.readText()
            JSONObject(prev)
            val bt = File(f.parentFile, "settings.json.bak.$pid.tmp")
            bt.writeText(prev)
            if (!bt.renameTo(b)) bt.delete()
        }
        val tmp = File(f.parentFile, "settings.json.$pid.tmp")
        tmp.writeText(s.toJson().toString())
        if (!tmp.renameTo(f)) {
            f.delete()
            tmp.renameTo(f)
        }
    }
}
