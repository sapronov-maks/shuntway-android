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

    /** «ON» пишет только служба VPN — вместе с номером своего процесса (pid). */
    fun write(ctx: Context, state: State, text: String) {
        runCatching {
            val payload = JSONObject().put("state", state.name).put("text", text)
                .put("pid", android.os.Process.myPid()).toString()
            val f = file(ctx)
            val tmp = File(f.parentFile, "status.json.tmp")
            tmp.writeText(payload)
            if (!tmp.renameTo(f)) {
                tmp.delete()
                f.writeText(payload)
            }
        }
    }

    fun read(ctx: Context): Info {
        var pid = 0
        val info = runCatching {
            val o = JSONObject(file(ctx).readText())
            pid = o.optInt("pid")
            Info(State.valueOf(o.getString("state")), o.optString("text"))
        }.getOrDefault(Info(State.OFF, ""))
        // Служба VPN убита системой (нехватка памяти, «оптимизация батареи» HyperOS) — файл остался «ON»,
        // а VPN уже нет. Показываем правду и пишем в журнал, чтобы было видно, что выключил не пользователь.
        if (info.state == State.ON && !vpnAlive(ctx, pid)) {
            write(ctx, State.OFF, "")
            Journal.add(ctx, true, "VPN остановлен системой (служба закрыта Android)")
            return Info(State.OFF, "")
        }
        return info
    }

    /**
     * Жив ли процесс `:vpn`. Две проверки, хватит любой: список своих процессов от Android и /proc по pid
     * из файла (свои процессы видны всегда) — чтобы прошивка с урезанным списком не «выключала» живой VPN.
     */
    private fun vpnAlive(ctx: Context, pid: Int): Boolean {
        val name = ctx.packageName + ":vpn"
        if (pid > 0 && runCatching {
                java.io.File("/proc/$pid/cmdline").readText().trimEnd('\u0000') == name
            }.getOrDefault(false)) return true
        val am = ctx.getSystemService(ActivityManager::class.java) ?: return true
        return am.runningAppProcesses?.any { it.processName == name } ?: true
    }
}
