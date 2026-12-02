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
    // Меняются только в потоке [work]; читает и поток Binder (stateJson).
    @Volatile private var tun: ParcelFileDescriptor? = null
    @Volatile private var plan: Plan? = null
    /** Имена выходов по номерам (для «не отвечает»): обновляются и без перезапуска туннеля. */
    @Volatile private var labels: List<String> = emptyList()
    /** VPN включён (для журнала: «включён» или «настройки обновлены»). */
    @Volatile private var active = false

    override fun onCreate() {
        super.onCreate()
        alive.incrementAndGet()
    }

    private val control = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            when (code) {
                CODE_STATE -> reply?.writeString(stateJson().toString())
                CODE_WATCH -> {
                    Router.watch(data.readInt() == 1)
                    if (Native.isRunning()) Native.setWatch(Router.watching)
                }
                CODE_DRAIN -> {
                    val (top, rows) = Router.since(data.readLong())
                    reply?.writeString(JSONObject().put("top", top).put("rows", JSONArray().apply {
                        rows.forEach {
                            put(JSONObject().put("n", it.n).put("t", it.time).put("a", it.app).put("p", it.proto).put("h", it.target)
                                .put("e", it.exit).put("b", it.blocked).put("s", it.site))
                        }
                    }).toString())
                }
                else -> return super.onTransact(code, data, reply, flags)
            }
            return true
        }
    }

    override fun onBind(intent: Intent?): IBinder? =
        if (intent?.action == ACTION_CONTROL) control else super.onBind(intent)

    /*
     * Включение, перестройка и выключение — в одном фоновом потоке [work] по очереди: остановка пересылки
     * и Xray может занять время, а главный поток службы должен отвечать Android сразу.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            work.execute { shutdown(); stopSelf() }
            return START_NOT_STICKY
        }
        // Включение, перечитать настройки или перезапуск системой (после закрытия службы, «Постоянный VPN»).
        // startForeground — сразу, в главном потоке: Android ждёт его не дольше нескольких секунд.
        try {
            startForeground(1, notification(Store.load(this).notifyIcon), ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
        } catch (e: Exception) {
            // Перезапуск из фона Android может не разрешить — без падения, честно «выключено».
            work.execute {
                Journal.add(this, true, "Android не дал снова включить VPN после закрытия службы")
                shutdown()
                stopSelf()
            }
            return START_NOT_STICKY
        }
        val restarted = intent == null
        work.execute {
            if (restarted) Journal.add(this, true, "Служба VPN была закрыта Android — включена снова")
            val err = try { up() } catch (e: Exception) { "Ошибка включения: ${e.message ?: e.javaClass.simpleName}" }
            if (err != null) {
                Status.write(this, Status.State.ERROR, err)
                Journal.add(this, true, err)
                shutdownTunnel()
                active = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        // Android закрыл службу (память, «оптимизация батареи») — пусть поднимет снова с теми же настройками:
        // VPN выключает только пользователь. После «Выключить» и ошибки служба остановлена сама — не поднимается.
        return START_STICKY
    }

    override fun onRevoke() {
        // Другой VPN включился (Happ поднимает свой и при обновлении подписки — отзыв 02.12) или разрешение отозвано
        // в настройках Android. Включить снова без нажатия пользователя Android не даёт — сказать почему: под кнопкой
        // и уведомлением.
        work.execute {
            Journal.add(this, true, "VPN отключён системой (включён другой VPN или отозвано разрешение)")
            shutdown()
            Status.write(this, Status.State.OFF, REVOKED)
            notifyRevoked()
            stopSelf()
        }
    }

    /** Уведомление «VPN выключен — его забрало другое приложение»; нажатие — открыть Shuntway. */
    private fun notifyRevoked() = runCatching {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ALERT, "VPN выключен системой", NotificationManager.IMPORTANCE_DEFAULT).apply {
            setSound(null, null)
            enableVibration(false)
        })
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        nm.notify(NOTE_REVOKED, Notification.Builder(this, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_vpn)
            .setContentTitle("VPN Shuntway выключен")
            .setContentText("Его забрало другое приложение или отключили в настройках. Нажмите, чтобы открыть.")
            .setStyle(Notification.BigTextStyle().bigText(REVOKED_LONG))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build())
    }

    override fun onDestroy() {
        super.onDestroy()
        alive.decrementAndGet()
        work.execute {
            shutdown()
            // В процессе ":vpn" живёт только эта служба: VPN выключен — процесс не держим в памяти (кэшем Android).
            // Если тем временем VPN включили снова (новая служба в этом же процессе) — не трогаем.
            if (alive.get() == 0) android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    /**
     * Включить или перечитать настройки. null — включено, иначе — почему нет (поломка: нет разрешения,
     * не запустился Xray). Включённый VPN работает, пока его не выключит пользователь: смена режима,
     * прокси и правил только переключает, туннель не опускается ни на миг.
     */
    private fun up(): String? {
        val settings = Store.load(this)
        runCatching { getSystemService(NotificationManager::class.java).cancel(NOTE_REVOKED) }
        val built = Plan.build(settings, packageManager, packageName)
        val cur = plan
        if (cur != null && cur.key == built.key && Native.isRunning()) {
            // Для пересылки ничего не изменилось (добавлен прокси, имя, проверка) — соединения не трогаем.
            // «Авто»: новый лучший сервер того же набора — только порядок кандидатов, на ходу.
            for (a in built.autos) {
                val old = cur.autos.firstOrNull { it.autoId == a.autoId } ?: continue
                if (!old.cands.contentEquals(a.cands)) Native.reorderAuto(old.idx, a.cands)
            }
            val table = Router.Table(cur.table.byUid, cur.table.fallback, built.table.labels)
            plan = cur.withAutos(built.autos, table, built.warnings)
            Router.keep(settings.connLog)
            Native.setWatch(Router.watching)
            labels = built.exits.map { it.label }
            Router.setup(getSystemService(ConnectivityManager::class.java), packageManager, table)
            Status.write(this, Status.State.ON, built.warnings.joinToString("\n"))
            return null
        }
        val p = built.withPorts()

        // Новый интерфейс — до закрытия старого: Android переключает VPN без разрыва
        // (значок и маршруты не пропадают), рвутся только открытые соединения.
        val fd = builder(p).establish() ?: return "Android не дал включить VPN (нет разрешения)"
        shutdownTunnel()
        tun = fd

        // Xray не запустился (сервер с настройками, которые Xray не принимает) — VPN всё равно работает: выключает его
        // только пользователь. Выходы через Xray — в блок (не мимо прокси), причина — под кнопкой и в журнале.
        val coreErr = Core.start(this, p.core)
        val warnings = if (coreErr == null) p.warnings else listOf("$coreErr — выходы через Xray не работают") + p.warnings

        Native.clearExits()
        p.exits.forEachIndexed { i, e ->
            if (e.type == Native.EXIT_AUTO) return@forEachIndexed
            val broken = coreErr != null && (e.type and Native.EXIT_LATE) != 0
            if (!Native.setExit(i, if (broken) Native.EXIT_BLOCK else e.type, e.address, e.port, e.user, e.pass))
                return "Неверный прокси «${e.label}»"
        }
        for (a in p.autos) if (!Native.setAuto(a.exit, a.idx, a.cands)) return "Не задалось «${p.exits[a.exit].label}»"
        Native.setDirect(p.direct)
        for ((pattern, id) in p.sites) Native.addSite(pattern, id)
        Native.setSingle(p.single)
        Router.keep(settings.connLog)
        Native.setWatch(Router.watching)
        Router.setup(getSystemService(ConnectivityManager::class.java), packageManager, p.table)

        if (!Native.start(config(), fd.fd)) return "Не запустилась пересылка"
        val first = !active
        plan = p
        labels = p.exits.map { it.label }
        active = true
        Status.write(this, Status.State.ON, warnings.joinToString("\n"))
        val what = "«${p.mode.title}»"
        Journal.add(this, false, (if (first) "VPN включён: " else "Настройки VPN обновлены: ") + what +
            if (p.sites.isNotEmpty()) ", правил сайтов: ${p.sites.size}" else "")
        if (p.core.isNotEmpty() && coreErr == null) Journal.add(this, false, "Xray запущен для VLESS: ${p.core.size}")
        warnings.forEach { Journal.add(this, true, it) }
        return null
    }

    private fun builder(p: Plan): Builder {
        val b = Builder()
            .setSession(getString(R.string.app_name))
            .setMtu(MTU)
            .addAddress(TUN_IP4, 32)
            .addAddress(TUN_IP6, 128)
            .addRoute("0.0.0.0", 0)
            .addRoute("::", 0)
            .addDnsServer(DNS_IP4)
            // false — лимитная ли сеть, решает настоящая под VPN (мобильная — лимитная, Wi-Fi — нет);
            // true сделал бы лимитным и Wi-Fi.
            .setMetered(false)
        // Локальная сеть (роутер, принтер) — мимо VPN: через прокси она всё равно недоступна.
        // 100.64.0.0/10 не исключаем — это подменные адреса DNS (mapdns) внутри туннеля.
        for ((ip, bits) in LAN) b.excludeRoute(IpPrefix(InetAddress.getByName(ip), bits))
        if (p.allowed.isNotEmpty()) p.allowed.forEach { runCatching { b.addAllowedApplication(it) } }
        else p.disallowed.forEach { runCatching { b.addDisallowedApplication(it) } }
        return b
    }

    private fun stateJson(): JSONObject {
        val p = plan
        val o = JSONObject().put("running", Native.isRunning() && p != null)
        if (p != null && Native.isRunning()) {
            val f = Native.fails()
            // «Не отвечает» — 3 и больше неудачных подключений подряд.
            val bad = JSONArray()
            // Серверы «Авто» — не по одному: C сам уходит с упавшего, о группе говорит autos_down.
            val cands = p.autos.flatMap { it.cands.toList() }.toSet()
            labels.forEachIndexed { i, label -> if (i < f.size && f[i] >= 3 && i !in cands) bad.put(label) }
            o.put("failing", bad)
            o.put("xray", Core.running)
            // «Авто»: какой сервер сейчас (C мог перейти на следующий при сбоях) и группы, где не отвечает ни один.
            val autos = JSONObject()
            val down = JSONArray()
            p.autos.forEach { a ->
                val cur = Native.autoCurrent(a.idx)
                if (cur in p.exits.indices) autos.put(a.autoId, p.exits[cur].proxyId)
                if (Native.autoDown(a.idx)) down.put(a.autoId)
            }
            o.put("autos", autos)
            o.put("autos_down", down)
            // «Постоянный VPN» узнаётся только изнутри службы VPN.
            o.put("always_on", isAlwaysOn)
            o.put("lockdown", isLockdownEnabled)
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
        val wasOn = active
        active = false
        shutdownTunnel()
        // Ошибку и уже записанное «выключено» (с причиной — VPN забрало другое приложение) не затираем: onDestroy
        // после onRevoke зовёт shutdown ещё раз.
        if (Status.read(this).state == Status.State.ON) Status.write(this, Status.State.OFF, "")
        if (wasOn) Journal.add(this, false, "VPN выключен")
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    /**
     * Уведомление службы (Android требует его у службы VPN). Значок в шторке — только если пользователь включил
     * («Настройки»); иначе канал с наименьшей важностью: без значка в строке состояния, внизу шторки свёрнуто.
     * Значок-ключ VPN Android показывает сам в любом случае.
     */
    private fun notification(icon: Boolean): Notification {
        val channel = if (icon) CHANNEL else CHANNEL_QUIET
        val nm = getSystemService(NotificationManager::class.java)
        // Со значком — обычная важность, но без звука и вибрации (тихие уведомления многие прошивки в строке
        // состояния не показывают); без значка — наименьшая (Android поднимает её до «тихой»).
        nm.createNotificationChannel(
            NotificationChannel(channel, getString(R.string.channel_vpn),
                if (icon) NotificationManager.IMPORTANCE_DEFAULT else NotificationManager.IMPORTANCE_MIN).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_vpn)
            .setContentTitle(getString(R.string.vpn_on))
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        /** Очередь работы служб VPN (одна на процесс): включения и выключения не перекрываются. */
        private val work = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "vpn-work") }
        /** Сколько экземпляров службы сейчас создано (быстрое выкл/вкл — новый до уборки старого). */
        private val alive = java.util.concurrent.atomic.AtomicInteger()
        const val ACTION_STOP = "io.github.sapronov_maks.shuntway.STOP"
        const val ACTION_CONTROL = "io.github.sapronov_maks.shuntway.CONTROL"
        const val CODE_STATE = Binder.FIRST_CALL_TRANSACTION
        const val CODE_WATCH = Binder.FIRST_CALL_TRANSACTION + 1
        const val CODE_DRAIN = Binder.FIRST_CALL_TRANSACTION + 2
        private const val CHANNEL = "vpn_icon"
        private const val CHANNEL_QUIET = "vpn_quiet"
        private const val CHANNEL_ALERT = "vpn_alert"
        private const val NOTE_REVOKED = 2
        /** Под кнопкой — коротко (шапка закреплена); подробно — в уведомлении. */
        const val REVOKED = "VPN выключил Android: его забрало другое приложение (Happ и т.п.) или отключили в настройках"
        private const val REVOKED_LONG = "VPN выключил Android: его забрало другое приложение (например, Happ — и при " +
            "обновлении подписки) или его отключили в настройках Android. Включите снова. С «Постоянным VPN» у Shuntway " +
            "другое приложение его не заберёт."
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
              max-session-count: 2048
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
