package io.github.sapronov_maks.shuntway

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ResultReceiver
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Проверка VLESS — в отдельном коротком процессе `:check`. Xray (Go) в окне не загружается, а соединения
 * с сервером, которые Xray держит для повторного использования (XMUX), не висят после проверки: процесс
 * завершается сразу, как только проверок не осталось.
 *
 * Как проверяется: временный Xray с одним входом SOCKS5 на 127.0.0.1 (случайные порт, логин, пароль) и
 * выходом VLESS → тот же запрос, что у HTTP/SOCKS5 ([Checker]) — отклик, выходной IP и страна.
 */
class CheckService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var active = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val receiver = intent?.getParcelableExtra(EXTRA_RECEIVER, ResultReceiver::class.java)
        val proxy = intent?.getStringExtra(EXTRA_PROXY)?.let { runCatching { Settings.proxyFrom(JSONObject(it)) }.getOrNull() }
        if (receiver == null || proxy == null) {
            receiver?.send(0, Bundle())
            finishIfIdle()
            return START_NOT_STICKY
        }
        active++
        Thread {
            val c = runCheck(proxy)
            receiver.send(1, Bundle().apply {
                putBoolean("ok", c.ok); putInt("ms", c.ms); putString("ip", c.ip); putString("country", c.country)
            })
            main.post { active--; finishIfIdle() }
        }.start()
        return START_NOT_STICKY
    }

    private fun runCheck(p: Proxy): Check {
        val b = Core.allocate(listOf(p)).first()
        val ctl = try {
            Core.launch(this, Core.config(listOf(b)))
        } catch (e: Exception) {
            return Checker.failed()
        }
        return try {
            Checker.trace(ProxyServer("127.0.0.1", b.port, b.user, b.pass), http = false)
        } catch (e: Exception) {
            Checker.failed()
        } finally {
            runCatching { ctl.stopLoop() }
        }
    }

    private fun finishIfIdle() {
        if (active > 0) return
        stopSelf()
        // Процесс только для проверки: выходим целиком — Go и его соединения уходят вместе с ним.
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    companion object {
        private const val EXTRA_PROXY = "proxy"
        private const val EXTRA_RECEIVER = "receiver"

        /** Из окна (не из главного потока): ждёт результат проверки в `:check`. */
        fun check(ctx: Context, p: Proxy): Check {
            val latch = CountDownLatch(1)
            var result: Check? = null
            val receiver = object : ResultReceiver(null) {
                override fun onReceiveResult(code: Int, data: Bundle?) {
                    if (code == 1 && data != null) result = Check(data.getBoolean("ok"), data.getInt("ms"),
                        data.getString("ip").orEmpty(), data.getString("country").orEmpty(), Checker.now())
                    latch.countDown()
                }
            }
            val intent = Intent(ctx, CheckService::class.java)
                .putExtra(EXTRA_PROXY, Settings.proxyJson(p).toString())
                .putExtra(EXTRA_RECEIVER, receiver.forIpc())
            ctx.startService(intent)
            latch.await(40, TimeUnit.SECONDS)
            return result ?: Checker.failed()
        }

        /**
         * В другой процесс — обычный ResultReceiver с тем же Binder, а не наш безымянный подкласс:
         * разбор подкласса в `:check` зависел бы от его имени после R8.
         */
        private fun ResultReceiver.forIpc(): ResultReceiver {
            val parcel = android.os.Parcel.obtain()
            writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            val r = ResultReceiver.CREATOR.createFromParcel(parcel)
            parcel.recycle()
            return r
        }
    }
}
