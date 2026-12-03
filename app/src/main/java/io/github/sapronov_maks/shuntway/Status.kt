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
            // Своё временное имя у каждого процесса (окно и служба VPN пишут независимо).
            val tmp = File(f.parentFile, "status.json.${android.os.Process.myPid()}.tmp")
            tmp.writeText(payload)
            if (!tmp.renameTo(f)) {
                tmp.delete()
                f.writeText(payload)
            }
        }
        VpnTile.refresh(ctx)
    }

    private fun wantFile(ctx: Context) = File(ctx.filesDir, "want_on")

    /**
     * VPN включил пользователь и не выключал (не выключил он сам и не забрало другое приложение) — после обновления
     * приложения включить снова. Отдельно от состояния: то окно после установки перезаписывает раньше, чем успевает
     * приёмник.
     */
    fun want(ctx: Context, on: Boolean) {
        runCatching { if (on) wantFile(ctx).writeText("1") else wantFile(ctx).delete() }
    }

    /** Включать ли VPN после обновления. Отметки ещё нет (обновление с версии без неё) — по файлу состояния. */
    fun wanted(ctx: Context): Boolean = if (wantFile(ctx).exists()) true else
        runCatching { JSONObject(file(ctx).readText()).getString("state") == State.ON.name }.getOrDefault(false) &&
            !File(ctx.filesDir, "want_known").exists()

    /** Отметка ведётся (с этой версии): нет файла want_on — значит, выключено. */
    fun wantKnown(ctx: Context) {
        runCatching { File(ctx.filesDir, "want_known").let { if (!it.exists()) it.writeText("1") } }
    }

    /**
     * Приложение обновили, а этот запуск после обновления ещё не разобран (один раз на установку): true — разобрать
     * сейчас. Свежая установка — false. Отметка — время установки из Android, в файле `seen_update`.
     */
    fun justUpdated(ctx: Context): Boolean = runCatching {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        val f = File(ctx.filesDir, "seen_update")
        val t = pi.lastUpdateTime.toString()
        if (f.exists() && f.readText() == t) return false
        f.writeText(t)
        pi.firstInstallTime != pi.lastUpdateTime
    }.getOrDefault(false)

    /** Под кнопкой, когда служба VPN погибла сама (её закрыл Android), а пользователь VPN не выключал. */
    const val DOWN = "VPN выключился сам: Android закрыл его. Нажмите «Включить»"
    const val DOWN_LOG = "VPN остановлен системой (служба закрыта Android)"

    fun read(ctx: Context): Info {
        var pid = 0
        val info = runCatching {
            val o = JSONObject(file(ctx).readText())
            pid = o.optInt("pid")
            Info(State.valueOf(o.getString("state")), o.optString("text"))
        }.getOrDefault(Info(State.OFF, ""))
        // Служба VPN убита системой (нехватка памяти, «оптимизация батареи» HyperOS) — файл остался «ON»,
        // а VPN уже нет. Показываем правду (под кнопкой — почему, если VPN не выключали) и пишем в журнал, чтобы
        // было видно, что выключил не пользователь.
        if (info.state == State.ON && !vpnAlive(ctx, pid)) {
            val text = if (wanted(ctx)) DOWN else ""
            write(ctx, State.OFF, text)
            // Закрыло обновление приложения — не тревога: VPN включат снова (приёмник или окно), запишут это сами.
            if (lastExit(ctx)?.reason != android.app.ApplicationExitInfo.REASON_PACKAGE_UPDATED)
                Journal.add(ctx, true, DOWN_LOG + downReason(ctx))
            return Info(State.OFF, text)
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
        // Тот же процесс, что записал «ON»: после гибели службы Android может поднять пустой `:vpn` (будильник
        // приёмника) — он не VPN (критика 02.12, №1).
        return am.runningAppProcesses?.any { it.processName == name && (pid <= 0 || it.pid == pid) } ?: true
    }

    /**
     * Почему Android закрыл процесс VPN в прошлый раз (Android 11+ хранит причины): « — нехватка памяти» и т.п.
     * Пусто — не узнать.
     */
    fun downReason(ctx: Context): String = runCatching {
        val e = lastExit(ctx) ?: return ""
        val why = when (e.reason) {
            android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "нехватка памяти"
            android.app.ApplicationExitInfo.REASON_CRASH -> "сбой приложения"
            android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "сбой пересылки (C)"
            android.app.ApplicationExitInfo.REASON_ANR -> "приложение не отвечало"
            android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "слишком много ресурсов"
            android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "остановлено в настройках Android"
            android.app.ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "обновление приложения"
            android.app.ApplicationExitInfo.REASON_SIGNALED -> "закрыто системой (сигнал ${e.status})"
            android.app.ApplicationExitInfo.REASON_FREEZER -> "заморожено системой"
            else -> "причина ${e.reason}"
        }
        val desc = e.description?.takeIf { it.isNotBlank() }?.let { ", $it" }.orEmpty()
        " — $why$desc"
    }.getOrDefault("")

    /** Последнее закрытие процесса `:vpn` по сведениям Android (11+); null — не узнать. */
    private fun lastExit(ctx: Context): android.app.ApplicationExitInfo? = runCatching {
        ctx.getSystemService(ActivityManager::class.java)?.getHistoricalProcessExitReasons(ctx.packageName, 0, 10)
            ?.firstOrNull { it.processName == ctx.packageName + ":vpn" }
    }.getOrNull()
}
