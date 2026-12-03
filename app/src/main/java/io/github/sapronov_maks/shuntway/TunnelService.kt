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
 * Пакеты приходят — пересылаем, нет — спим. По сроку — только обновление подписок и проверка «Авто» ([Work]):
 * одно отложенное событие на ближайший срок, пока окно закрыто (открыто — это делает оно).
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

    /** Окно открыто (держит связь [ACTION_CONTROL]): работу по сроку делает оно, служба настройки не пишет. */
    @Volatile private var uiBound = false

    override fun onCreate() {
        super.onCreate()
        alive.incrementAndGet()
        current = this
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
        if (intent?.action == ACTION_CONTROL) { uiBound = true; control } else super.onBind(intent)

    override fun onUnbind(intent: Intent?): Boolean {
        if (intent?.action == ACTION_CONTROL) {
            uiBound = false
            // Окно закрылось — подошедшее за это время по сроку сделать сейчас (и поставить следующее).
            work.execute { if (active) schedule() }
            return true
        }
        return super.onUnbind(intent)
    }

    override fun onRebind(intent: Intent?) {
        if (intent?.action == ACTION_CONTROL) uiBound = true
        super.onRebind(intent)
    }

    /**
     * Работа по сроку (В19): подписки и «Авто», только пока VPN включён и окно закрыто. Итоги — в настройки, VPN
     * перечитывает их на ходу (сменился сервер «Авто» — только порядок кандидатов). «Проверять и во сне» — телефон
     * не засыпает, пока идёт работа (не дольше 3 мин).
     */
    /**
     * У «Авто» три неудачи подряд на сервере [id] (C, [Native.suspect]): виноват сервер или сайты?
     * Контрольная проверка через этот же сервер — два надёжных адреса; не ответил ни один — сервер мёртв (дальше по
     * списку), ответил — виноваты сайты (их неудачи на этом сервере не считаются 30 минут). Только по подозрению:
     * пока всё работает — ни запросов, ни таймеров.
     */
    internal fun suspect(idx: Int, id: Int) = controlCheck.execute {
        val p = plan
        val e = p?.exits?.getOrNull(id)
        val a = p?.autos?.firstOrNull { it.idx == idx }
        if (e == null || a == null || !active) { Native.autoVerdict(idx, id, false); return@execute }
        val alive = Checker.alive(ProxyServer(e.address, e.port, e.user, e.pass),
            http = (e.type and Native.EXIT_LATE.inv()) == Native.EXIT_HTTP)
        // Пока шла проверка (до минуты), VPN пересобрали или выключили — номера уже не те: итог не нужен
        // (новый план начал «Авто» с чистого листа).
        if (plan !== p || !active) return@execute
        Native.autoVerdict(idx, id, !alive)
        val title = p.exits.getOrNull(a.exit)?.label ?: "Авто"
        if (alive) Journal.add(this, false, "«$title»: ${e.label} жив (контрольная проверка), не отвечают сайты — остаёмся")
        else {
            val next = p.exits.getOrNull(Native.autoCurrent(idx))?.label
            Journal.add(this, true, "«$title»: ${e.label} не ответил на контрольную проверку" +
                if (next != null && next != e.label) " — переход на $next" else "")
        }
    }

    internal fun tick() = bg.execute {
        // Сеть (скачивание, проверки) — в своём потоке: включение и выключение VPN ([work]) её не ждут.
        if (!active) return@execute
        // Окно открыто — сроки ведёт оно; будильник поставит закрытие окна (onUnbind). Раньше здесь будильник
        // переставлялся на минуту и срабатывал впустую раз в минуту, пока окно открыто (критика 02.12).
        if (uiBound) return@execute
        val s = Store.load(this)
        val lock = if (s.sleepWork) getSystemService(android.os.PowerManager::class.java)
            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "shuntway:work").apply { acquire(3 * 60_000L) } else null
        try {
            val r = Work.runDue(this, s, System.currentTimeMillis() / 1000)
            work.execute {
                // Окно открылось, пока шла работа, — его настройки главнее: итоги не пишем (оно сделает само).
                if (r.changed && active && !uiBound) {
                    Store.save(this, r.settings)
                    // Пересборка не удалась (туннель уже закрыт) — не молчать: окно покажет «Ошибка — включить».
                    // Интерфейс VPN остаётся: напрямую ничего не уходит, пока пользователь не включит снова.
                    val err = try { up(r.settings) } catch (e: Exception) { "Ошибка включения: ${e.message ?: e.javaClass.simpleName}" }
                    if (err != null) {
                        Status.write(this, Status.State.ERROR, err)
                        Journal.add(this, true, "После обновления подписки: $err")
                    }
                    if (r.gone.isNotEmpty()) {
                        GoneAsk.add(this, r.gone)
                        notifyGone(r.gone.mapNotNull { r.settings.proxy(it)?.title ?: r.settings.autoGroup(it)?.let { g -> "раздел «${g.name}»" } })
                    }
                }
                schedule(if (r.changed) r.settings else s)
            }
        } finally {
            runCatching { lock?.release() }
        }
    }

    /** Следующее событие — на ближайший срок; во сне будить — только с «Проверять и во сне». */
    private fun schedule(s0: Settings? = null) {
        val am = getSystemService(android.app.AlarmManager::class.java) ?: return
        val pi = workIntent()
        am.cancel(pi)
        if (!active) return
        val s = s0 ?: Store.load(this)
        val next = Work.nextDue(s) ?: return
        val wait = (next - System.currentTimeMillis() / 1000).coerceAtLeast(60) * 1000
        val at = android.os.SystemClock.elapsedRealtime() + wait
        // Без «во сне» — окно 10 мин (обычный set Android откладывает до +75 % срока) и без пробуждения: спит — ждёт.
        if (s.sleepWork) am.setAndAllowWhileIdle(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
        else am.setWindow(android.app.AlarmManager.ELAPSED_REALTIME, at, 10 * 60_000L, pi)
    }

    private fun workIntent(): PendingIntent = workIntent(this)

    /**
     * Сторож: Android 17 не поднимает погибшую службу VPN (ни START_STICKY, ни «Постоянный VPN»), а интернет тогда
     * идёт мимо VPN. Пока VPN включён — редкое событие без пробуждений (спит телефон — ждёт); служба жива — ничего,
     * погибла — [DownReceiver] скажет уведомлением.
     */
    private fun watch(on: Boolean) {
        val am = getSystemService(android.app.AlarmManager::class.java) ?: return
        val pi = downIntent(this)
        am.cancel(pi)
        if (!on) return
        val first = android.os.SystemClock.elapsedRealtime() + DOWN_EVERY
        am.setInexactRepeating(android.app.AlarmManager.ELAPSED_REALTIME, first, DOWN_EVERY, pi)
    }

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private var netCb: ConnectivityManager.NetworkCallback? = null
    @Volatile private var lastNet: android.net.Network? = null
    private val netDrop = Runnable {
        work.execute {
            if (!active || !Native.isRunning()) return@execute
            // Сначала Xray: при закрытии сессий ниже приложения переподключатся сразу — в уже чистые пулы Xray.
            val hadCore = Core.wanted
            val err = if (hadCore) Core.restart(this@TunnelService) else null
            Native.drop(-1)
            when {
                err != null -> Journal.add(this@TunnelService, true, "Сменилась сеть — Xray не перезапустился: $err")
                hadCore -> Journal.add(this@TunnelService, false, "Сменилась сеть — Xray перезапущен, открытые соединения закрыты, приложения подключатся заново")
                else -> Journal.add(this@TunnelService, false, "Сменилась сеть — открытые соединения закрыты, приложения подключатся заново")
            }
        }
    }

    /** Пауза склеивает частые сигналы при переключении сети в один сброс. */
    private fun scheduleNetDrop() {
        main.removeCallbacks(netDrop)
        main.postDelayed(netDrop, NET_DROP_DELAY_MS)
    }

    /**
     * Сменилась или пропала сеть (Wi-Fi ↔ мобильная): соединения к серверам и пулы Xray (XMUX, gRPC, mux) остались на
     * старой и умерли молча — приложение висело бы до таймаута. Через короткую паузу перезапускаем Xray на тех же
     * входах и закрываем открытые сессии пересылки, чтобы приложения сразу переподключились по новой сети.
     */
    private fun listenNetwork(on: Boolean) {
        if (on && netCb != null) return
        main.removeCallbacks(netDrop)
        val cm = getSystemService(ConnectivityManager::class.java)
        netCb?.let { cb -> cm?.let { runCatching { it.unregisterNetworkCallback(cb) } } }
        netCb = null
        lastNet = null
        if (!on || cm == null) return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                val prev = lastNet
                lastNet = network
                if (prev == null || prev == network) return
                scheduleNetDrop()
            }

            override fun onLost(network: android.net.Network) {
                // lastNet не обнуляем: если после потери поднимется другая сеть, onAvailable увидит смену и снова сбросит;
                // если вернётся та же — сброс уже запланирован здесь.
                if (lastNet == network) scheduleNetDrop()
            }
        }
        // Не «сеть по умолчанию»: у владельца VPN это сам VPN, и смена Wi-Fi ↔ мобильная под ним не видна
        // (проверено на эмуляторе 02.12). Лучшая сеть без VPN — то, через что реально идут серверы.
        val req = android.net.NetworkRequest.Builder()
            .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        runCatching { cm.registerBestMatchingNetworkCallback(req, cb, main) }
            .onSuccess { netCb = cb }
            .onFailure { Journal.add(this, true, "Смену сети не отследить: ${it.message ?: it.javaClass.simpleName}") }
    }

    /** Серверы пропали из подписки, а на них правила (В17): нажатие — окно спросит, что делать. */
    private fun notifyGone(titles: List<String>) = runCatching {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_SUBS, "Подписки: пропавшие серверы", NotificationManager.IMPORTANCE_DEFAULT).apply {
            setSound(null, null)
            enableVibration(false)
        })
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val text = "Пропали из подписки: ${titles.joinToString(", ")}. На них были правила — нажмите, чтобы выбрать, что с ними делать."
        nm.notify(NOTE_GONE, Notification.Builder(this, CHANNEL_SUBS)
            .setSmallIcon(R.drawable.ic_vpn)
            .setContentTitle("Серверы пропали из подписки")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build())
    }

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
        // Настройки — одно чтение на весь запуск (критика 02.12: было четыре).
        val s = Store.load(this)
        try {
            startForeground(1, notification(s.notifyIcon), ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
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
            val err = try { up(s) } catch (e: Exception) { "Ошибка включения: ${e.message ?: e.javaClass.simpleName}" }
            if (err == null) {
                schedule(s)
                watch(s.notifyDown)
                listenNetwork(true)
            }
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
            Status.want(this, false)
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
        if (current === this) current = null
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
    private fun up(settings: Settings = Store.load(this)): String? {
        runCatching { getSystemService(NotificationManager::class.java).cancel(NOTE_REVOKED) }
        val built = Plan.build(settings, packageManager, packageName)
        val cur = plan
        if (cur != null && cur.key == built.key && Native.isRunning()) {
            // Для пересылки ничего не изменилось (добавлен прокси, имя, проверка) — соединения не трогаем.
            // «Авто»: новый лучший сервер того же набора — только порядок кандидатов, на ходу.
            for (a in built.autos) {
                val old = cur.autos.firstOrNull { it.autoId == a.autoId } ?: continue
                // Новое решение по проверке — с первого кандидата, даже при том же порядке (C мог уйти с него при сбое).
                if (!old.cands.contentEquals(a.cands) || old.decided != a.decided) Native.reorderAuto(old.idx, a.cands)
                Native.autoFailover(old.idx, a.failover)
            }
            Native.setEco(settings.ecoOn)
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
        var coreErr = Core.start(this, p.core)
        // Один сервер с настройками, которые Xray не принимает, не должен класть остальные (критика 02.12, №7):
        // найти такие по одному и запустить Xray без них; они — в блок, с предупреждением.
        var badPorts = emptySet<Int>()
        if (coreErr != null && p.core.size > 1) {
            val bad = p.core.filter { Core.test(this, it) != null }
            if (bad.size < p.core.size && Core.start(this, p.core - bad.toSet()) == null) {
                badPorts = bad.map { it.port }.toSet()
                coreErr = null
            }
        }
        val badNames = p.exits.filter { (it.type and Native.EXIT_LATE) != 0 && it.port in badPorts }.map { it.label }.distinct()
        val warnings = when {
            coreErr != null -> listOf("$coreErr — выходы через Xray не работают")
            badNames.isNotEmpty() -> listOf("Xray не принял ${badNames.joinToString(", ")} — через них не работает")
            else -> emptyList()
        } + p.warnings

        Native.clearExits()
        p.exits.forEachIndexed { i, e ->
            if (e.type == Native.EXIT_AUTO) return@forEachIndexed
            val broken = (e.type and Native.EXIT_LATE) != 0 && (coreErr != null || e.port in badPorts)
            if (!Native.setExit(i, if (broken) Native.EXIT_BLOCK else e.type, e.address, e.port, e.user, e.pass))
                return "Неверный прокси «${e.label}»"
        }
        for (a in p.autos) if (!Native.setAuto(a.exit, a.idx, a.cands)) return "Не задалось «${p.exits[a.exit].label}»"
        for (a in p.autos) Native.autoFailover(a.idx, a.failover)
        // Экономия батареи: счёт неудач не ведётся вовсе (решение пользователя 02.12: «при экономии нет вообще проверок»).
        Native.setEco(settings.ecoOn)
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
            // Серверы «Авто» — не по одному: служба сама уходит с упавшего, о группе говорит autos_down.
            val cands = p.autos.filter { it.failover }.flatMap { it.cands.toList() }.toSet()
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
        runCatching { getSystemService(android.app.AlarmManager::class.java)?.cancel(workIntent()) }
        runCatching { watch(false) }
        runCatching { listenNetwork(false) }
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
        const val CHANNEL_QUIET = "vpn_quiet"
        internal const val CHANNEL_ALERT = "vpn_alert"
        /** Как часто сторож смотрит, жива ли служба (неточно, без пробуждений). */
        private const val DOWN_EVERY = 15 * 60_000L
        /** Пауза перед сбросом при смене сети: склеивает частые сигналы. */
        private const val NET_DROP_DELAY_MS = 500L

        internal fun workIntent(ctx: Context): PendingIntent = PendingIntent.getBroadcast(ctx, 0,
            Intent(ctx, WorkReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        internal fun downIntent(ctx: Context): PendingIntent = PendingIntent.getBroadcast(ctx, 1,
            Intent(ctx, DownReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        /**
         * Служба погибла, а VPN не выключали: «выключено» с причиной (окно покажет под кнопкой; если ещё не
         * записано) и уведомление — нажатие включает VPN сразу (разрешение есть) или открывает окно (разрешения нет).
         */
        fun reportDown(ctx: Context) {
            if (Status.read(ctx).state == Status.State.ON) {
                Status.write(ctx, Status.State.OFF, Status.DOWN)
                Journal.add(ctx, true, Status.DOWN_LOG + Status.downReason(ctx))
            }
            if (!Store.load(ctx).notifyDown) return
            runCatching {
                val nm = ctx.getSystemService(NotificationManager::class.java)
                nm.createNotificationChannel(NotificationChannel(CHANNEL_ALERT, "VPN выключен системой",
                    NotificationManager.IMPORTANCE_DEFAULT).apply { setSound(null, null); enableVibration(false) })
                val tap = if (VpnService.prepare(ctx) == null)
                    PendingIntent.getForegroundService(ctx, 2, Intent(ctx, TunnelService::class.java), PendingIntent.FLAG_IMMUTABLE)
                else PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
                nm.notify(NOTE_REVOKED, Notification.Builder(ctx, CHANNEL_ALERT)
                    .setSmallIcon(R.drawable.ic_vpn)
                    .setContentTitle("VPN Shuntway выключился")
                    .setContentText("Android закрыл VPN. Нажмите, чтобы включить снова.")
                    .setContentIntent(tap)
                    .setAutoCancel(true)
                    .build())
            }
        }
        internal const val NOTE_REVOKED = 2
        internal const val NOTE_GONE = 3
        private const val CHANNEL_SUBS = "subs"
        /**
         * Приёмник поднял процесс `:vpn`, а службы в нём нет (погибла раньше): процесс без службы не держать — иначе
         * его видно как «`:vpn` жив», и он занимает память (критика 02.12, №1). Если служба тем временем
         * запускается в этом же процессе — не трогать.
         */
        fun dropEmptyProcess() {
            // Чуть позже — когда приёмник доработает и Android отметит это.
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                if (current == null && alive.get() == 0) android.os.Process.killProcess(android.os.Process.myPid())
            }, 2000)
        }

        /** Служба этого процесса (для [WorkReceiver]). */
        @Volatile internal var current: TunnelService? = null
        /** Работа по сроку (сеть) — отдельно от включения и выключения. */
        private val bg = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "vpn-bg") }
        /** Контрольные проверки «Авто» — отдельно от работы по сроку (та бывает долгой). */
        private val controlCheck = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "vpn-control") }
        /** Под кнопкой — коротко (шапка закреплена); подробно — в уведомлении. */
        const val REVOKED = "VPN выключил Android: его забрало другое приложение (Happ и т.п.) или отключили в настройках"
        private const val REVOKED_LONG = "VPN выключил Android: его забрало другое приложение (например, Happ — и при " +
            "обновлении подписки) или его отключили в настройках Android. Включите снова. С «Постоянным VPN» у Shuntway " +
            "другое приложение его не заберёт."
        private const val MTU = 8500
        /**
         * Тихое соединение закрывается через 30 мин (в hev было 5): пуш и мессенджеры держат связь минутами без
         * трафика, обрыв каждые 5 мин будил бы их на переподключение. Мёртвые после смены сети закрываются сразу
         * ([listenNetwork]), а не по этому сроку.
         */
        internal const val IDLE_MS = 30 * 60_000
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
              tcp-read-write-timeout: $IDLE_MS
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

/**
 * Приложение обновилось (В3 отзыва 02.12): Android закрывает при установке все его процессы, и VPN тоже, а сам его
 * не поднимает. Был включён — включаем снова (сразу после установки Android это разрешает). Выключил пользователь —
 * файл состояния «выключено», ничего не делаем. HyperOS без «Автозапуска» этот сигнал не пропускает (03.12) — тогда
 * VPN включает окно при первом открытии после обновления (MainActivity.onResume).
 */
class ReplacedReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(ctx: android.content.Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        // Кто первый — приёмник или окно (окно открыли сразу после установки, «Открыть» у установщика), — тот и
        // включает; второй ничего не делает (проверка 03.12: было две записи и два запуска).
        if (!Status.justUpdated(ctx)) return
        if (!Status.wanted(ctx) || VpnService.prepare(ctx) != null) return
        Journal.add(ctx, false, "Приложение обновлено — VPN включён снова")
        runCatching { TunnelService.start(ctx) }
            .onFailure { Journal.add(ctx, true, "После обновления Android не дал включить VPN: ${it.message}") }
    }
}

/**
 * Сторож службы VPN (процесс `:vpn`): служба жива — ничего. Нет её, а VPN не выключали (ни кнопкой, ни другим
 * приложением) — процесс погиб: сказать один раз и больше не смотреть.
 */
class DownReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(ctx: android.content.Context, intent: Intent) {
        if (TunnelService.current != null) return
        runCatching { ctx.getSystemService(android.app.AlarmManager::class.java)?.cancel(TunnelService.downIntent(ctx)) }
        // ON — служба погибла, а процесс `:vpn` (этот приёмник) жив; DOWN — гибель уже заметило окно или плитка.
        val st = Status.read(ctx)
        if (Status.wanted(ctx) && (st.state == Status.State.ON || st.text == Status.DOWN)) TunnelService.reportDown(ctx)
        TunnelService.dropEmptyProcess()
    }
}

/** Срок работы по расписанию (подписки, «Авто») — в процессе `:vpn`, службе VPN, если она включена. */
class WorkReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(ctx: android.content.Context, intent: Intent) {
        // Служба погибла (будильник переживает гибель процесса) — снять, чтобы не поднимать процесс впустую.
        TunnelService.current?.tick()
            ?: run {
                runCatching { ctx.getSystemService(android.app.AlarmManager::class.java)?.cancel(TunnelService.workIntent(ctx)) }
                TunnelService.dropEmptyProcess()
            }
    }
}
