package io.github.sapronov_maks.shuntway

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ResultReceiver
import org.json.JSONArray
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Проверка серверов через Xray (VLESS, серверы подписки) — в отдельном коротком процессе `:check`. Xray (Go)
 * в окне не загружается, а соединения, которые Xray держит для повторного использования (XMUX), не висят после
 * проверки: процесс завершается сразу, как только проверок не осталось.
 *
 * Как проверяется: ОДИН временный Xray на всю пачку (как `check_group` на ПК) — на каждый сервер вход SOCKS5 на
 * 127.0.0.1 (случайные порт, логин, пароль) → тот же запрос, что у HTTP/SOCKS5 ([Checker]), по 8 одновременно.
 */
class CheckService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var active = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val receiver = intent?.getParcelableExtra(EXTRA_RECEIVER, ResultReceiver::class.java)
        // Список — файлом (полные настройки серверов подписки могут не влезть в Intent), читается и удаляется.
        val proxies = intent?.getStringExtra(EXTRA_PROXIES)?.let { name ->
            val f = java.io.File(cacheDir, name)
            runCatching {
                if (f.parentFile != cacheDir || !f.name.startsWith("check-")) error("не тот файл")
                JSONArray(f.readText()).let { a -> (0 until a.length()).mapNotNull { Settings.proxyFrom(a.getJSONObject(it)) } }
            }.getOrNull().also { f.delete() }
        }
        if (receiver == null || proxies.isNullOrEmpty()) {
            receiver?.send(DONE, Bundle())
            finishIfIdle()
            return START_NOT_STICKY
        }
        active++
        Thread {
            runChecks(proxies) { id, c ->
                receiver.send(RESULT, Bundle().apply {
                    putString("id", id); putBoolean("ok", c.ok); putInt("ms", c.ms); putString("ip", c.ip); putString("country", c.country)
                })
            }
            receiver.send(DONE, Bundle())
            main.post { active--; finishIfIdle() }
        }.start()
        return START_NOT_STICKY
    }

    private fun runChecks(list: List<Proxy>, done: (String, Check) -> Unit) {
        val inbounds = Core.allocate(list)
        val ctl = try {
            Core.launch(this, Core.config(inbounds))
        } catch (e: Exception) {
            list.forEach { done(it.id, Checker.failed()) }
            return
        }
        val pool = Executors.newFixedThreadPool(8)
        try {
            inbounds.forEach { b ->
                pool.execute {
                    val c = try {
                        Checker.trace(ProxyServer("127.0.0.1", b.port, b.user, b.pass), http = false)
                    } catch (e: Exception) {
                        Checker.failed()
                    }
                    done(b.proxy.id, c)
                }
            }
            pool.shutdown()
            pool.awaitTermination(3, TimeUnit.MINUTES)
        } finally {
            runCatching { ctl.stopLoop() }
        }
    }

    private fun finishIfIdle() {
        if (active > 0) return
        // Не сразу: следующая пачка (или вторая проверка) может быть уже в пути к этому процессу.
        main.postDelayed({
            if (active > 0) return@postDelayed
            stopSelf()
            // Процесс только для проверки: выходим целиком — Go и его соединения уходят вместе с ним.
            android.os.Process.killProcess(android.os.Process.myPid())
        }, 2000)
    }

    companion object {
        private const val EXTRA_PROXIES = "proxies"
        private const val EXTRA_RECEIVER = "receiver"
        private const val RESULT = 1
        private const val DONE = 2

        /** Один сервер (из окна, не из главного потока). null — проверить не дали (окно в фоне). */
        fun check(ctx: Context, p: Proxy): Check? {
            var result: Check? = null
            if (!checkMany(ctx, listOf(p)) { _, c -> result = c }) return null
            return result ?: Checker.failed()
        }

        /**
         * Пачка серверов одним Xray; результат по каждому — в [each] (из другого потока). Ждёт конца.
         * false — Android не дал запустить проверку (окно ушло в фон): серверы не проверены, но и не «не отвечают».
         */
        fun checkMany(ctx: Context, list: List<Proxy>, each: (Proxy, Check) -> Unit): Boolean {
            if (list.isEmpty()) return true
            val byId = list.associateBy { it.id }
            val latch = CountDownLatch(1)
            val receiver = object : ResultReceiver(null) {
                override fun onReceiveResult(code: Int, data: Bundle?) {
                    if (code == RESULT && data != null) {
                        val p = byId[data.getString("id")] ?: return
                        each(p, Check(data.getBoolean("ok"), data.getInt("ms"), data.getString("ip").orEmpty(),
                            data.getString("country").orEmpty(), Checker.now()))
                    } else if (code == DONE) latch.countDown()
                }
            }
            val arr = JSONArray().apply { list.forEach { put(Settings.proxyJson(it)) } }
            val file = java.io.File(ctx.cacheDir, "check-${java.util.UUID.randomUUID()}.json")
            try {
                file.writeText(arr.toString())
                ctx.startService(Intent(ctx, CheckService::class.java)
                    .putExtra(EXTRA_PROXIES, file.name)
                    .putExtra(EXTRA_RECEIVER, receiver.forIpc()))
            } catch (e: Exception) {
                // Из фона Android службы не запускает (IllegalStateException / BackgroundServiceStartNotAllowed).
                file.delete()
                return false
            }
            latch.await(40L + list.size * 3L, TimeUnit.SECONDS)
            return true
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
