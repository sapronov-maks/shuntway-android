package io.github.sapronov_maks.shuntway

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Плитка в шторке: включить и выключить VPN, не открывая окно (идея из критики 02.12). Включает с тем, что уже
 * применено в приложении (черновик окна — только в окне). Разрешения на VPN нет или Android не дал запустить
 * службу из шторки — открывает окно, и оно включает само.
 */
class VpnTile : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        show()
    }

    override fun onClick() {
        super.onClick()
        if (Status.read(this).state == Status.State.ON) {
            turnOff(this)
            show(false)
            return
        }
        val started = VpnService.prepare(this) == null && runCatching { turnOn(this) }.isSuccess
        if (started) { show(true); return }
        openWindow()
    }

    private fun openWindow() {
        val i = Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_TURN_ON)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(i)
        }
    }

    private fun show(on: Boolean = Status.read(this).state == Status.State.ON) {
        val t = qsTile ?: return
        t.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.label = getString(R.string.app_name)
        t.icon = Icon.createWithResource(this, R.drawable.ic_vpn)
        if (Build.VERSION.SDK_INT >= 29) t.subtitle = if (on) "включён" else "выключен"
        t.updateTile()
    }

    companion object {
        /** Как кнопка «Включить» в окне: отметить, что включил пользователь, и поднять службу. */
        fun turnOn(ctx: Context) {
            Status.write(ctx, Status.State.OFF, "")
            Status.wantKnown(ctx)
            Status.want(ctx, true)
            TunnelService.start(ctx)
        }

        fun turnOff(ctx: Context) {
            Status.wantKnown(ctx)
            Status.want(ctx, false)
            TunnelService.stop(ctx)
        }

        /** Состояние VPN сменилось — плитка перечитает его (если она добавлена в шторку). */
        fun refresh(ctx: Context) {
            runCatching { requestListeningState(ctx, ComponentName(ctx, VpnTile::class.java)) }
        }
    }
}
