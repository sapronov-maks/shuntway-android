package io.github.sapronov_maks.shuntway

import android.content.Context
import org.json.JSONObject
import java.io.File

/** Настройки в файле приложения: окно пишет, служба VPN (другой процесс) читает при включении. */
object Store {
    private fun file(ctx: Context) = File(ctx.filesDir, "settings.json")

    fun load(ctx: Context): Settings {
        val f = file(ctx)
        if (!f.exists()) return Settings()
        return runCatching { Settings.fromJson(JSONObject(f.readText())) }.getOrElse { Settings() }
    }

    /** Метка последней записи файла (время изменения) — окно замечает, что служба VPN записала свои итоги. */
    fun stamp(ctx: Context): Long = file(ctx).lastModified()

    fun save(ctx: Context, s: Settings) {
        val f = file(ctx)
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(s.toJson().toString(1))
        if (!tmp.renameTo(f)) {
            f.delete()
            tmp.renameTo(f)
        }
    }
}
