package io.github.sapronov_maks.shuntway

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.VpnService
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress

/**
 * Служба VPN — отдельный процесс ":vpn" (окно закрыто — его процесс выгружается, здесь только пересылка).
 * Ничего не делает по таймерам: пакеты приходят — пересылаем, нет — спим.
 * Окно управляет ею через startService (включить / перечитать настройки / выключить) и bind с
 * [ACTION_CONTROL] (состояние, экран «Соединения»).
 */
class TunnelService : VpnService() {
    private var tun: ParcelFileDescriptor? = null
    private var plan: Plan? = null

    private val control = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            when (code) {
                CODE_STATE -> reply?.writeString(stateJson().toString())
                CODE_WATCH -> {
                    val on = data.readInt() == 1
                    Router.watch(on)
                    if (Native.isRunning()) Native.setWatch(on)
                }
                CODE_DRAIN -> reply?.writeString(JSONArray().apply {
                    Router.drain().forEach {
                        put(JSONObject().put("t", it.time).put("a", it.app).put("p", it.proto).put("h", it.target)
                            .put("e", it.exit).put("b", it.blocked).put("s", it.site))
                    }
                }.toString())
                else -> return super.onTransact(code, data, reply, flags)
            }
            return true
        }
    }

    override fun onBind(intent: Intent?): IBinder? =
        if (intent?.action == ACTION_CONTROL) control else super.onBind(intent)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                shutdown()
                stopSelf()
            }
            else -> {
                // Включение, перечитать настройки или перезапуск системой («Постоянный VPN»).
                startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
                val err = up()
                if (err != null) {
                    Status.write(this, Status.State.ERROR, err)
                    Journal.add(this, true, err)
                    shutdownTunnel()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        // Другой VPN включился или пользователь отключил наш в настройках Android.
        Journal.add(this, true, "VPN отключён системой (включён другой VPN или отозвано разрешение)")
        shutdown()
        stopSelf()
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
        // В процессе ":vpn" живёт только эта служба: VPN выключен — процесс не держим в памяти (кэшем Android).
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    /** null — включено, иначе — почему нет. */
    private fun up(): String? {
        shutdownTunnel()
        val settings = Store.load(this)
        val (p, err) = Plan.build(settings, packageManager, packageName)
        if (p == null) return err

        Core.start(this, p.core)?.let { return it }

        Native.clearExits()
        p.exits.forEachIndexed { i, e ->
            if (!Native.setExit(i, e.type, e.address, e.port, e.user, e.pass)) return "Неверный прокси «${e.label}»"
        }
        Native.setDirect(p.direct)
        for ((pattern, id) in p.sites) Native.addSite(pattern, id)
        Native.setSingle(p.single)
        Native.setWatch(Router.watching)
        Router.setup(getSystemService(ConnectivityManager::class.java), packageManager, p.table)

        val b = Builder()
            .setSession(getString(R.string.app_name))
            .setMtu(MTU)
            .addAddress(TUN_IP4, 32)
            .addAddress(TUN_IP6, 128)
            .addRoute("0.0.0.0", 0)
            .addRoute("::", 0)
            .addDnsServer(DNS_IP4)
            .setMetered(false)
        // Локальная сеть (роутер, принтер) — мимо VPN: через прокси она всё равно недоступна.
        // 100.64.0.0/10 не исключаем — это подменные адреса DNS (mapdns) внутри туннеля.
        for ((ip, bits) in LAN) b.excludeRoute(IpPrefix(InetAddress.getByName(ip), bits))
        if (p.allowed.isNotEmpty()) p.allowed.forEach { runCatching { b.addAllowedApplication(it) } }
        else p.disallowed.forEach { runCatching { b.addDisallowedApplication(it) } }

        val fd = b.establish() ?: return "Android не дал включить VPN (нет разрешения)"
        tun = fd
        if (!Native.start(config(), fd.fd)) return "Не запустилась пересылка"
        plan = p
        Status.write(this, Status.State.ON, p.warnings.joinToString("\n"))
        val what = if (p.mode == Mode.ALL) "весь телефон" else "только выбранные"
        Journal.add(this, false, "VPN включён: $what" + if (p.sites.isNotEmpty()) ", правил сайтов: ${p.sites.size}" else "")
        if (p.core.isNotEmpty()) Journal.add(this, false, "Xray запущен для VLESS: ${p.core.size}")
        p.warnings.forEach { Journal.add(this, true, it) }
        return null
    }

    private fun stateJson(): JSONObject {
        val p = plan
        val o = JSONObject().put("running", Native.isRunning() && p != null)
        if (p != null && Native.isRunning()) {
            val f = Native.fails()
            // «Не отвечает» — 3 и больше неудачных подключений подряд.
            val bad = JSONArray()
            p.exits.forEachIndexed { i, e -> if (i < f.size && f[i] >= 3) bad.put(e.label) }
            o.put("failing", bad)
            o.put("xray", Core.running)
        }
        return o
    }

    private fun shutdownTunnel() {
        if (Native.isRunning()) Native.stop()
        Core.stop()
        tun?.close()
        tun = null
        plan = null
    }

    private fun shutdown() {
        val wasOn = plan != null
        shutdownTunnel()
        if (Status.read(this).state != Status.State.ERROR) Status.write(this, Status.State.OFF, "")
        if (wasOn) Journal.add(this, false, "VPN выключен")
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.channel_vpn), NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_vpn)
            .setContentTitle(getString(R.string.vpn_on))
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val ACTION_STOP = "io.github.sapronov_maks.shuntway.STOP"
        const val ACTION_CONTROL = "io.github.sapronov_maks.shuntway.CONTROL"
        const val CODE_STATE = Binder.FIRST_CALL_TRANSACTION
        const val CODE_WATCH = Binder.FIRST_CALL_TRANSACTION + 1
        const val CODE_DRAIN = Binder.FIRST_CALL_TRANSACTION + 2
        private const val CHANNEL = "vpn"
        private const val MTU = 8500
        private const val TUN_IP4 = "198.18.0.1"
        private const val TUN_IP6 = "fc00::1"
        private const val DNS_IP4 = "198.18.0.2"

        private val LAN = listOf(
            "10.0.0.0" to 8, "172.16.0.0" to 12, "192.168.0.0" to 16, "169.254.0.0" to 16,
            "224.0.0.0" to 4, "255.255.255.255" to 32,
            "fe80::" to 10, "fd00::" to 8, "ff00::" to 8,
        )

        /*
         * Настройки пересылки (YAML hev). socks5 — заглушка формата: адрес выхода у каждой сессии свой
         * (таблица выходов), отсюда берётся только режим UDP — стандартный UDP ASSOCIATE (3proxy, Xray).
         * mapdns — DNS внутри туннеля: приложение получает подменный адрес, в прокси уходит имя сайта.
         */
        private fun config() = """
            tunnel:
              mtu: $MTU
              ipv4: $TUN_IP4
              ipv6: '$TUN_IP6'
            socks5:
              address: 127.0.0.1
              port: 1
              udp: 'udp'
            mapdns:
              address: $DNS_IP4
              port: 53
              network: 100.64.0.0
              netmask: 255.192.0.0
              cache-size: 10000
            misc:
              log-level: warn
        """.trimIndent()

        /** Включить или перечитать настройки (если уже включён). Разрешение VPN — заранее (окно). */
        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, TunnelService::class.java))
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, TunnelService::class.java).setAction(ACTION_STOP))
        }
    }
}
