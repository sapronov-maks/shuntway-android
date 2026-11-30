package io.github.sapronov_maks.shuntway

import android.app.ActivityManager
import android.content.Context
import org.json.JSONObject
import java.io.File

/** Состояние VPN для окна: служба (другой процесс) пишет в файл при каждом изменении, окно читает при показе. */
object Status {
    enum class State { OFF, ON, ERROR }

    data class Info(val state: State, val text: String)

    private fun file(ctx: Context) = File(ctx.filesDir, "status.json")

    fun write(ctx: Context, state: State, text: String) {
        runCatching { file(ctx).writeText(JSONObject().put("state", state.name).put("text", text).toString()) }
    }

    fun read(ctx: Context): Info {
        val info = runCatching {
            val o = JSONObject(file(ctx).readText())
            Info(State.valueOf(o.getString("state")), o.optString("text"))
        }.getOrDefault(Info(State.OFF, ""))
        // Служба VPN убита системой (нехватка памяти, «оптимизация батареи» HyperOS) — файл остался «ON»,
        // а VPN уже нет. Показываем правду и пишем в журнал, чтобы было видно, что выключил не пользователь.
        if (info.state == State.ON && !vpnAlive(ctx)) {
            write(ctx, State.OFF, "")
            Journal.add(ctx, true, "VPN остановлен системой (служба закрыта Android)")
            return Info(State.OFF, "")
        }
        return info
    }

    /** Жив ли процесс `:vpn` (свои процессы приложению видны всегда). */
    private fun vpnAlive(ctx: Context): Boolean {
        val am = ctx.getSystemService(ActivityManager::class.java) ?: return true
        val name = ctx.packageName + ":vpn"
        return am.runningAppProcesses?.any { it.processName == name } ?: true
    }
}
