package io.github.sapronov_maks.shuntway

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import org.json.JSONObject

/**
 * Связь окна со службой VPN (другой процесс): состояние и экран «Соединения».
 * Привязка без создания службы (флаг 0): VPN выключен — связи нет, служба не запускается.
 */
class Control(private val ctx: Context, private val onChange: () -> Unit) : ServiceConnection {
    private var binder: IBinder? = null
    private var bound = false

    val connected: Boolean get() = binder?.isBinderAlive == true

    fun bind() {
        if (bound) return
        bound = ctx.bindService(Intent(ctx, TunnelService::class.java).setAction(TunnelService.ACTION_CONTROL), this, 0)
    }

    fun unbind() {
        if (!bound) return
        runCatching { ctx.unbindService(this) }
        bound = false
        binder = null
    }

    override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
        binder = service
        onChange()
    }

    override fun onServiceDisconnected(name: ComponentName?) {
        binder = null
        onChange()
    }

    private fun call(code: Int, arg: Int? = null): String? {
        val b = binder ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            if (arg != null) data.writeInt(arg)
            b.transact(code, data, reply, 0)
            reply.readString()
        } catch (e: Exception) {
            null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun state(): JSONObject? = call(TunnelService.CODE_STATE)?.let { runCatching { JSONObject(it) }.getOrNull() }

    fun watch(on: Boolean) {
        call(TunnelService.CODE_WATCH, if (on) 1 else 0)
    }

    /** Строки журнала соединений после номера [after]: {"top": последний номер, "rows": [...]}. */
    fun drain(after: Long): JSONObject? {
        val b = binder ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeLong(after)
            b.transact(TunnelService.CODE_DRAIN, data, reply, 0)
            reply.readString()?.let { runCatching { JSONObject(it) }.getOrNull() }
        } catch (e: Exception) {
            null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }
}
