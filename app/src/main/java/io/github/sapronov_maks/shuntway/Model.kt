package io.github.sapronov_maks.shuntway

import org.json.JSONArray
import org.json.JSONObject

/*
 * Настройки. JSON — тот же по форме, что в Shuntway для Windows (группы, прокси с тегом "type", цель "via"),
 * чтобы логику и разбор ссылок переносить без переделки. Хранится в файлах приложения
 * (пароли прокси — открытым текстом, только внутри приложения; в git не попадают).
 */

/** Режимы — как в Windows-версии: «Всё через VPN», «Всё, кроме исключений», «Порты и программы» (здесь — приложения). */
enum class Mode(val key: String, val title: String, val note: String) {
    /** Весь телефон через выход VPN, правила приложений и сайтов не действуют. */
    ALL_VPN("all_vpn", "Всё через VPN", "Весь телефон через выход, без исключений"),

    /** Весь телефон через выход VPN, приложения и сайты из «Правил» — по своим правилам. */
    ALL("all", "Всё через VPN, кроме…", "Исключения — в «Правилах»"),

    /** Всё напрямую, через VPN — только приложения и сайты из «Правил». */
    SELECTED("selected", "Всё напрямую, кроме…", "Через VPN — только выбранные в «Правилах»");

    /** Остальной трафик идёт через выход VPN (нужен выход). */
    val viaVpn: Boolean get() = this != SELECTED

    /** Действуют правила приложений и сайтов. */
    val rules: Boolean get() = this != ALL_VPN

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: SELECTED
    }
}

data class ProxyServer(
    val address: String,
    val port: Int,
    val user: String = "",
    val pass: String = "",
)

/** VLESS — поля как в Shuntway для Windows (`model.rs`, `Vless`). */
data class Vless(
    val address: String,
    val port: Int,
    val id: String,
    val flow: String = "",
    val network: String = "tcp",
    val security: String = "none",
    val sni: String = "",
    val fingerprint: String = "",
    val publicKey: String = "",
    val shortId: String = "",
    val spiderX: String = "",
    val path: String = "",
    val host: String = "",
    val mode: String = "",
    val alpn: String = "",
    /** Доп. настройки XHTTP из ссылки (`extra`, объект JSON текстом): лимиты XMUX и пр. Xray получает их как есть
     *  (`xhttpSettings.extra`). Только для XHTTP; нет — пусто. */
    val extra: String = "",
    /** VLESS encryption (none или mlkem768x25519plus…), как на ПК. */
    val encryption: String = "",
    /** Reality ML-DSA-65 (pqv=). */
    val pqv: String = "",
    /** TLS: ECH (echConfigList), pinnedPeerCertSha256 (pcs=), verifyPeerCertByName (vcn=). */
    val ech: String = "",
    val pcs: String = "",
    val vcn: String = "",
    /** gRPC authority. */
    val authority: String = "",
)

sealed class ProxyKind {
    data class Http(val server: ProxyServer) : ProxyKind()
    data class Socks(val server: ProxyServer) : ProxyKind()

    /** VLESS — через Xray внутри приложения. */
    data class VlessKind(val v: Vless) : ProxyKind()

    /**
     * Сервер из подписки — выход Xray целиком, как на ПК (`ProxyKind::Xray`): так проходит всё, что провайдер
     * положил в конфиг (finalmask, шифрование VLESS и пр.), без разбора каждого поля. Менять в окне нельзя —
     * затрёт обновление подписки.
     */
    data class XrayRaw(val outbound: String) : ProxyKind() {
        val protocol: String
        val host: String
        val hostPort: Int

        init {
            val o = runCatching { JSONObject(outbound) }.getOrDefault(JSONObject())
            protocol = o.optString("protocol")
            // Адрес и порт: vnext (VLESS/VMess), servers (Trojan, Shadowsocks, SOCKS, HTTP) или прямо в settings.
            val s = o.optJSONObject("settings") ?: JSONObject()
            val first = listOfNotNull(s.optJSONArray("vnext")?.optJSONObject(0), s.optJSONArray("servers")?.optJSONObject(0), s)
                .firstOrNull { it.has("address") }
            // WireGuard: «адрес:порт» одной строкой у первого пира (`[v6]:порт` — в скобках). Без этого такие
            // серверы подписки выпадали как «без адреса» (критика 02.12).
            val ep = if (first == null) s.optJSONArray("peers")?.optJSONObject(0)?.optString("endpoint").orEmpty() else ""
            val colon = ep.lastIndexOf(':')
            if (first == null && colon > 0) {
                host = ep.substring(0, colon).removePrefix("[").removeSuffix("]")
                hostPort = ep.substring(colon + 1).toIntOrNull() ?: 0
            } else {
                host = first?.optString("address").orEmpty()
                hostPort = first?.optString("port")?.toIntOrNull() ?: 0
            }
        }
    }

    /** UDP (игры, звонки): HTTP-прокси его не возит — такой UDP блокируется. */
    val udp: Boolean get() = this !is Http && (this !is XrayRaw || !protocol.equals("http", ignoreCase = true))

    val typeName: String
        get() = when (this) {
            is Http -> "HTTP"
            is Socks -> "SOCKS5"
            is VlessKind -> "VLESS"
            is XrayRaw -> when (protocol) {
                "vless" -> "VLESS"
                "vmess" -> "VMess"
                "trojan" -> "Trojan"
                "shadowsocks" -> "SS"
                "hysteria2", "hysteria" -> "Hysteria"
                "wireguard" -> "WireGuard"
                "socks" -> "SOCKS5"
                "http" -> "HTTP"
                else -> protocol.uppercase()
            }
        }

    val address: String
        get() = when (this) {
            is Http -> server.address
            is Socks -> server.address
            is VlessKind -> v.address
            is XrayRaw -> host
        }

    val port: Int
        get() = when (this) {
            is Http -> server.port
            is Socks -> server.port
            is VlessKind -> v.port
            is XrayRaw -> hostPort
        }

    /** Нужен Xray. */
    val core: Boolean get() = this is VlessKind || this is XrayRaw
}

/** Последняя проверка прокси (кнопкой). */
data class Check(val ok: Boolean, val ms: Int, val ip: String, val country: String, val at: String)

/**
 * noUdp — UDP через этот прокси не пускать (блок): если провайдер режет UDP к прокси или банит за него.
 * gone — сервер пропал из подписки, но на него есть правила: остаётся серым, пока пользователь не выберет другой.
 */
data class Proxy(val id: String, val name: String, val kind: ProxyKind, val check: Check? = null,
                 val noUdp: Boolean = false, val gone: Boolean = false) {
    val title: String get() = name.ifEmpty { "${kind.address}:${kind.port}" }

    /** Возит ли UDP (звонки, игры): HTTP — никогда, остальные — если не выключено. */
    val udp: Boolean get() = kind.udp && !noUdp
}

/**
 * Группа прокси. sub — id подписки, если группа — её раздел (section — название раздела у провайдера; sameAs —
 * раздел с тем же набором серверов, который выше по списку, — у провайдера «Резервные» и т. п.).
 */
data class Group(val id: String, val name: String, val proxies: List<Proxy>,
                 val sub: String = "", val section: String = "", val sameAs: String = "",
                 /** «Автовыбор»: у группы есть выход «Авто — лучший из группы» (id — [AUTO] + id группы). */
                 val auto: Boolean = false,
                 /** Лучший по последней проверке группы — с него «Авто» начинает. */
                 val autoPick: String = "",
                 /** Проверка «Авто» по расписанию (как `autosel` на ПК). У раздела подписки с «Авто во всех» — как у подписки. */
                 val autoCfg: AutoCfg = AutoCfg(),
                 /** Последняя проверка группы для «Авто», unix-время (с). */
                 val autoChecked: Long = 0,
                 /**
                  * Когда «Авто» последний раз выбрало сервер по проверке (мс; только на телефоне). Новое решение служба
                  * применяет, даже если порядок серверов тот же: пересылка могла уйти с выбранного при сбое.
                  */
                 val autoDecided: Long = 0,
                 /** Своё название «Авто» (долгое нажатие на «Авто» → «Переименовать», В7 отзыва 02.12); пусто — по группе. */
                 val autoName: String = "",
                 /** Свои имена серверов из загруженной копии (В17) — наложатся при первом обновлении подписки. */
                 val pendingNames: Map<String, String> = emptyMap()) {
    val autoId: String get() = AUTO + id

    /**
     * Название «Авто» вне своей группы — везде одинаково (список, шапка, «Правила», выбор выхода, «Соединения»): своё,
     * если задано; иначе по имени группы, а если в нём уже есть «Авто» (так называют разделы подписки) — без повтора
     * (п. 18 отзыва 02.12). Обновление подписки названия не трогает.
     */
    val autoTitle: String get() = autoName.ifEmpty { if (name.contains("авто", ignoreCase = true)) name else "Авто — $name" }

    /** Когда проверять «Авто» по расписанию (unix, с); null — «Авто» нет или «Не проверять». */
    fun autoDue(): Long? = if (!auto || !autoCfg.check) null else autoChecked + autoCfg.every * 60L

    /**
     * Проверка группы закончилась (итоги уже в прокси): запомнить время и при нужде сменить сервер «Авто» — как
     * `auto_checked` на ПК. Текущий не отвечает — на лучший из отвечающих; «на более быстрый» — ещё и когда другой
     * заметно быстрее (на 30 % и не меньше чем на 50 мс), чтобы выход не прыгал между почти равными.
     */
    /** toBest — на лучший, даже если текущий отвечает (проверка при «Включить», решение пользователя 02.12). */
    fun afterCheck(now: Long, toBest: Boolean = false): Group {
        val alive = proxies.filter { !it.gone && it.check?.ok == true }
        val best = alive.minByOrNull { it.check!!.ms }
        val cur = proxies.firstOrNull { it.id == autoPick && !it.gone }
        val to = when {
            best == null -> null
            cur == null -> best.id
            cur.check?.ok != true -> best.id
            toBest -> best.id
            autoCfg.faster && best.id != cur.id -> {
                val cm = cur.check.ms
                val bm = best.check!!.ms
                if (bm * 10 <= cm * 7 && cm - bm >= 50) best.id else null
            }
            else -> null
        }
        return copy(autoChecked = now, autoPick = to ?: autoPick, autoDecided = System.currentTimeMillis())
    }

    /**
     * Кандидаты «Авто» по порядку: выбранный при последней проверке (если отвечал), затем отвечавшие — по
     * отклику, не проверенные, не ответившие. Пропавшие из подписки — нет.
     */
    fun autoCandidates(): List<Proxy> {
        val live = proxies.filter { !it.gone }
        val pick = live.firstOrNull { it.id == autoPick && it.check?.ok != false }
        val ok = live.filter { it.check?.ok == true && it !== pick }.sortedBy { it.check!!.ms }
        val none = live.filter { it.check == null && it !== pick }
        val bad = live.filter { it.check?.ok == false }
        return listOfNotNull(pick) + ok + none + bad
    }
}

/** Приставка id выхода «Авто» группы (как `auto-` на ПК). */
const val AUTO = "auto-"

/**
 * Проверка «Авто» по расписанию (В19 отзыва 02.12, как `AutoSettings` на ПК; решение пользователя 02.12): check —
 * проверять ли (по умолчанию нет). Проверять — пока VPN включён и «Авто» где-то выбрано, группа проверяется раз в
 * every минут (light — лёгкая проверка, только подключение к серверу; иначе полная, запрос через сервер; faster —
 * переходить и на заметно более быстрый). Уход с упавшего сервера (три неудачи подряд → контрольная проверка → мёртв —
 * следующий) у «Авто» есть всегда, от расписания не зависит.
 * В файле — как на ПК: every 0 — не проверять; частота запоминается отдельно (freq).
 */
data class AutoCfg(val check: Boolean = false, val every: Int = 60, val light: Boolean = true, val faster: Boolean = false) {
    companion object {
        /** Частоты на выбор, минут (меньше 30 — нельзя). */
        val EVERY = listOf(30, 60, 120, 240)

        fun everyText(m: Int): String = when {
            m < 60 -> "раз в $m мин"
            m == 60 -> "раз в час"
            else -> "раз в ${m / 60} ч"
        }
    }

    /** Что показать у группы: «Проверка раз в час, лёгкая» / «Без проверки по расписанию». */
    val text: String get() = if (!check) "Без проверки по расписанию"
        else "Проверка " + everyText(every) + if (light) ", лёгкая" else ", полная"
}

/** Как часто обновлять подписку: как просит провайдер, раз в N часов, только вручную. */
data class Every(val how: String = "provider", val hours: Int = 0)

/** Сведения от провайдера (заголовки ответа): название, трафик, срок, как часто обновлять. */
data class SubInfo(
    val title: String = "",
    val upload: Long = 0,
    val download: Long = 0,
    /** Лимит трафика, байт; 0 — без лимита. */
    val total: Long = 0,
    /** Срок, unix-время; 0 — бессрочно / не сказано. */
    val expire: Long = 0,
    /** Как часто обновлять, часов; 0 — не сказано. */
    val interval: Int = 0,
    val announce: String = "",
    val supportUrl: String = "",
)

/**
 * Подписка — как на ПК (`subscription.rs`): ссылка (секрет — только в настройках), кем представляться (от этого
 * формат: Happ/INCY — полный JSON для Xray, остальные — ссылки), ID устройства (так панели считают лимит устройств).
 * Каждый раздел — своя группа.
 */
data class Subscription(
    val id: String,
    val url: String,
    /** happ | incy | shuntway | custom */
    val client: String = "happ",
    val userAgent: String = "",
    val hwid: String = "",
    val every: Every = Every(),
    /** Разделы, которые пользователь не берёт (по названию). */
    val off: List<String> = emptyList(),
    /** Разделы последнего ответа — для галочек «что брать». */
    val sections: List<String> = emptyList(),
    val info: SubInfo = SubInfo(),
    /** Последнее удачное обновление и последняя попытка, unix-время (с). */
    val updated: Long = 0,
    val tried: Long = 0,
    /** Ошибка последней попытки; пусто — обошлось. */
    val error: String = "",
    /**
     * «Авто» во всех разделах (В19): включено — у всех разделов подписки, и у новых, «Авто» есть, проверка по
     * расписанию — как задано здесь; в разделе не выключить. Выключено — у каждого раздела своё.
     */
    val autoAll: Boolean = false,
    val autoCfg: AutoCfg = AutoCfg(),
    /** Проверять серверы сразу после обновления (и выбрать лучший для «Авто» разделов — по этой проверке). */
    val checkAfter: Boolean = true,
) {
    /** Через сколько часов обновлять; null — только вручную. Провайдер не просит — раз в сутки. */
    fun periodHours(): Int? = when (every.how) {
        "manual" -> null
        "hours" -> every.hours.coerceAtLeast(1)
        else -> if (info.interval > 0) info.interval else 24
    }

    /** Когда обновлять (unix, с); null — только вручную. Неудача — повтор не раньше чем через час. */
    fun due(): Long? {
        val h = periodHours()?.toLong() ?: return null
        val next = updated + h * 3600
        return if (tried > updated) maxOf(next, tried + minOf(3600L, h * 3600)) else next
    }

    val title: String get() = info.title.ifEmpty { "Подписка" }
}

/** Куда идёт приложение или сайт. */
sealed class Target {
    /** Как задано режимом: в «Весь телефон» — выход VPN. */
    data object Default : Target()
    data object Direct : Target()
    data object Block : Target()
    /** Через общий выход VPN (`Settings.vpn`), каким бы он ни был; выход не выбран — не в VPN. */
    data object Vpn : Target()
    data class Via(val proxyId: String) : Target()
}

data class AppRule(val pkg: String, val target: Target)

/** Правило сайта: домен (с поддоменами) или IP / подсеть. */
data class SiteRule(val pattern: String, val target: Target)

data class Settings(
    val groups: List<Group> = emptyList(),
    val apps: List<AppRule> = emptyList(),
    val sites: List<SiteRule> = emptyList(),
    val mode: Mode = Mode.SELECTED,
    /** Выход VPN для режима «Весь телефон» (id прокси). */
    val vpn: String? = null,
    val subs: List<Subscription> = emptyList(),
    /** Показывать значок VPN в шторке (уведомление службы). По умолчанию — нет (решение пользователя 01.12). */
    val notifyIcon: Boolean = false,
    /** Вести журнал соединений всё время, пока VPN включён (а не только пока открыт экран). По умолчанию — нет. */
    val connLog: Boolean = false,
    /**
     * Проверки «Авто» и обновление подписок и во сне (В19): Android будит телефон к сроку (не чаще ~раза в 15 мин).
     * Выключено (по умолчанию) — работа ждёт, пока телефон проснётся сам: лишних пробуждений нет.
     */
    val sleepWork: Boolean = false,
    /** Служба VPN погибла (Android закрыл, падение), а VPN не выключали — уведомление «нажмите, чтобы включить». */
    val notifyDown: Boolean = true,
    /** Искать новую версию раз в сутки, когда открыто окно; выключено — только кнопкой «Проверить». */
    val updateCheck: Boolean = true,
    /** Что было до «Экономии батареи» (JSON, вернуть при её выключении); null — нечего возвращать. */
    val ecoBack: String? = null,
) {
    /*
     * Экономия батареи (решение пользователя 02.12): не отдельный режим, а положение настроек — подписки только
     * вручную, без проверки после обновления, «Авто» выключено везде, «во сне», «VPN выключился», журнал
     * соединений и поиск новой версии выключены. Включена, пока все они такие: поменяли любую где угодно — выключена.
     */

    /** Что мешает экономии (для подсказки «вы включили …»); null — экономия включена. */
    fun ecoBreak(): String? {
        subs.firstOrNull { it.every.how != "manual" }?.let { return "обновление подписки «${it.title}» по сроку" }
        subs.firstOrNull { s -> s.checkAfter && (s.autoAll || groups.any { it.sub == s.id && it.auto }) }
            ?.let { return "проверку «Авто» после обновления подписки «${it.title}»" }
        subs.firstOrNull { it.autoAll }?.let { return "«Авто» во всех разделах у подписки «${it.title}»" }
        groups.firstOrNull { it.auto }?.let { return "«Авто» у группы «${it.name}»" }
        return when {
            sleepWork -> "«Проверять и во сне»"
            notifyDown -> "«Сообщать, если VPN выключился сам»"
            connLog -> "журнал соединений"
            updateCheck -> "поиск новой версии"
            else -> null
        }
    }

    val ecoOn: Boolean get() = ecoBreak() == null

    /** Включить экономию: всё экономное, «Авто» выключено (выбранное переведено на текущий сервер), прежнее — в [ecoBack]. */
    fun withEco(now: Map<String, String>): Settings {
        var s = this
        val autoGroups = JSONArray()
        val moved = JSONArray()
        for (g in groups) {
            if (!g.auto) continue
            autoGroups.put(JSONObject().put("id", g.id).put("check", g.autoCfg.check))
            val server = now[g.autoId]?.takeIf { sid -> g.proxies.any { it.id == sid && !it.gone } }
                ?: g.autoCandidates().firstOrNull()?.id
            if (server != null) {
                if (s.vpn == g.autoId) moved.put(JSONObject().put("kind", "vpn").put("key", "").put("auto", g.autoId).put("server", server))
                s.apps.forEach { a ->
                    if ((a.target as? Target.Via)?.proxyId == g.autoId)
                        moved.put(JSONObject().put("kind", "app").put("key", a.pkg).put("auto", g.autoId).put("server", server))
                }
                s.sites.forEach { r ->
                    if ((r.target as? Target.Via)?.proxyId == g.autoId)
                        moved.put(JSONObject().put("kind", "site").put("key", r.pattern).put("auto", g.autoId).put("server", server))
                }
            }
            s = s.moveExit(g.autoId, server)
        }
        val back = JSONObject()
            .put("subs", JSONObject().apply {
                subs.forEach { put(it.id, JSONObject().put("how", it.every.how).put("hours", it.every.hours)
                    .put("check_after", it.checkAfter).put("auto_check", it.autoCfg.check).put("auto_all", it.autoAll)) }
            })
            .put("groups", JSONArray().apply { groups.filter { it.auto && it.autoCfg.check }.forEach { put(it.id) } })
            .put("auto_groups", autoGroups)
            .put("moved", moved)
            .put("sleep_work", sleepWork).put("notify_down", notifyDown).put("conn_log", connLog).put("update_check", updateCheck)
        return s.copy(
            subs = s.subs.map { it.copy(every = Every("manual"), checkAfter = false, autoAll = false, autoCfg = it.autoCfg.copy(check = false)) },
            groups = s.groups.map { it.copy(auto = false, autoCfg = it.autoCfg.copy(check = false)) },
            sleepWork = false, notifyDown = false, connLog = false, updateCheck = false,
            ecoBack = back.toString(),
        )
    }

    /**
     * Выключить экономию: вернуть, что было до неё (подписки и группы, что появились позже, — как по умолчанию).
     * Возвращать нечего (всё выключили по одному) — как по умолчанию.
     */
    fun withoutEco(): Settings {
        val b = ecoBack?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
        val bs = b.optJSONObject("subs") ?: JSONObject()
        val checked = b.optJSONArray("groups").let { a -> (0 until (a?.length() ?: 0)).map { a!!.optString(it) }.toSet() }
        val autoGroups = buildMap {
            val a = b.optJSONArray("auto_groups") ?: return@buildMap
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isNotEmpty()) put(id, o.optBoolean("check"))
            }
        }
        var s = copy(
            subs = subs.map { sub ->
                val o = bs.optJSONObject(sub.id)
                if (o == null) sub.copy(every = Every(), checkAfter = true)
                else sub.copy(
                    every = Every(o.optString("how", "provider").ifEmpty { "provider" }, o.optInt("hours")),
                    checkAfter = o.optBoolean("check_after", true),
                    autoAll = o.optBoolean("auto_all", sub.autoAll),
                    autoCfg = sub.autoCfg.copy(check = o.optBoolean("auto_check")),
                )
            },
            groups = groups.map { g ->
                when {
                    g.id in autoGroups -> g.copy(auto = true, autoCfg = g.autoCfg.copy(check = autoGroups[g.id] == true))
                    g.auto && g.id in checked -> g.copy(autoCfg = g.autoCfg.copy(check = true))
                    else -> g
                }
            },
            sleepWork = b.optBoolean("sleep_work", false),
            notifyDown = b.optBoolean("notify_down", true),
            connLog = b.optBoolean("conn_log", false),
            updateCheck = b.optBoolean("update_check", true),
            ecoBack = null,
        )
        b.optJSONArray("moved")?.let { a ->
            for (i in 0 until a.length()) {
                val m = a.optJSONObject(i) ?: continue
                val auto = m.optString("auto")
                val server = m.optString("server")
                if (auto.isEmpty() || server.isEmpty() || s.autoGroup(auto) == null) continue
                val key = m.optString("key")
                s = when (m.optString("kind")) {
                    "vpn" -> if (s.vpn == server) s.copy(vpn = auto) else s
                    "app" -> if (key.isEmpty()) s else s.copy(apps = s.apps.map { r ->
                        if (r.pkg == key && r.target == Target.Via(server)) r.copy(target = Target.Via(auto)) else r
                    })
                    "site" -> if (key.isEmpty()) s else s.copy(sites = s.sites.map { r ->
                        if (r.pattern == key && r.target == Target.Via(server)) r.copy(target = Target.Via(auto)) else r
                    })
                    else -> s
                }
            }
        }
        s.subs.filter { it.autoAll }.forEach { s = s.withSubAuto(it.id) }
        // Причина экономии могла пропасть (удалили подписку или группу) — вернуть значения по умолчанию, чтобы
        // выключение экономии всегда снимало галочку.
        if (s.ecoOn) s = s.copy(
            subs = s.subs.map { it.copy(every = Every(), checkAfter = true) },
            notifyDown = true,
            updateCheck = true,
        )
        return s
    }

    val proxies: List<Proxy> get() = groups.flatMap { it.proxies }

    fun proxy(id: String?): Proxy? =
        if (id == null) null else groups.firstNotNullOfOrNull { g -> g.proxies.firstOrNull { it.id == id } }

    fun groupOf(id: String): Group? = groups.firstOrNull { g -> g.proxies.any { it.id == id } }

    /** Группа выхода «Авто» по его id. */
    fun autoGroup(id: String?): Group? =
        if (id == null || !id.startsWith(AUTO)) null else groups.firstOrNull { it.auto && it.autoId == id }

    /** Есть ли такой выход: прокси или «Авто» группы. */
    fun exitExists(id: String?): Boolean = proxy(id) != null || autoGroup(id) != null

    /** Название выхода для окна: прокси или «Авто — группа». */
    fun exitTitle(id: String?): String? = proxy(id)?.title ?: autoGroup(id)?.autoTitle

    /** Убрать группу: её прокси и её «Авто» из правил (станут «по умолчанию»). */
    fun withoutGroup(g: Group): Settings {
        var s = this
        g.proxies.forEach { s = s.withoutProxy(it.id) }
        s = s.withoutProxy(g.autoId)
        return s.copy(groups = s.groups.filter { it.id != g.id })
    }

    fun appTarget(pkg: String): Target = apps.firstOrNull { it.pkg == pkg }?.target ?: Target.Default

    fun withApp(pkg: String, t: Target): Settings {
        val rest = apps.filter { it.pkg != pkg }
        return copy(apps = if (t == Target.Default) rest else rest + AppRule(pkg, t))
    }

    /** Добавить или заменить прокси в группе (из другой группы — перенести). */
    fun withProxy(groupId: String, p: Proxy): Settings = copy(groups = groups.map { g ->
        val has = g.proxies.any { it.id == p.id }
        when {
            g.id == groupId && has -> g.copy(proxies = g.proxies.map { if (it.id == p.id) p else it })
            g.id == groupId -> g.copy(proxies = g.proxies + p)
            has -> g.copy(proxies = g.proxies.filter { it.id != p.id })
            else -> g
        }
    })

    /** Прокси удалён — правила на него становятся «по умолчанию» / сайт удаляется, выход VPN сбрасывается. */
    fun withoutProxy(id: String): Settings = copy(
        groups = groups.map { g -> g.copy(proxies = g.proxies.filter { it.id != id }) },
        apps = apps.filter { (it.target as? Target.Via)?.proxyId != id },
        sites = sites.filter { (it.target as? Target.Via)?.proxyId != id },
        vpn = if (vpn == id) null else vpn,
    )

    fun withCheck(id: String, c: Check): Settings = copy(groups = groups.map { g ->
        g.copy(proxies = g.proxies.map { if (it.id == id) it.copy(check = c) else it })
    })

    /** «Авто» во всех разделах подписки: у всех её разделов «Авто» включено, расписание проверки — как у подписки. */
    fun withSubAuto(subId: String): Settings {
        val sub = subs.firstOrNull { it.id == subId } ?: return this
        if (!sub.autoAll) return this
        return copy(groups = groups.map { g -> if (g.sub == subId) g.copy(auto = true, autoCfg = sub.autoCfg) else g })
    }

    /** Группы с «Авто», которое где-то выбрано (выход VPN или правило): только их и проверяем по таймеру. */
    fun usedAutos(): List<Group> {
        val ids = buildSet {
            vpn?.let { add(it) }
            apps.forEach { a -> (a.target as? Target.Via)?.let { add(it.proxyId) } }
            sites.forEach { r -> (r.target as? Target.Via)?.let { add(it.proxyId) } }
        }
        return groups.filter { it.auto && it.autoId in ids }
    }

    /**
     * Перевести всё, что шло через выход from (правила приложений и сайтов, общий выход), на to; to == null — «Без
     * правила» (у общего выхода — не выбран). Для пропавших из подписки серверов (В17: спросить, что делать).
     */
    fun moveExit(from: String, to: String?): Settings = copy(
        apps = apps.mapNotNull { a -> if ((a.target as? Target.Via)?.proxyId != from) a else to?.let { a.copy(target = Target.Via(it)) } },
        sites = sites.mapNotNull { r -> if ((r.target as? Target.Via)?.proxyId != from) r else to?.let { r.copy(target = Target.Via(it)) } },
        vpn = if (vpn == from) to else vpn,
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("groups", JSONArray().apply { groups.forEach { put(groupJson(it)) } })
        put("apps", JSONArray().apply { apps.forEach { put(JSONObject().put("pkg", it.pkg).put("target", targetJson(it.target))) } })
        put("sites", JSONArray().apply { sites.forEach { put(JSONObject().put("domain", it.pattern).put("target", targetJson(it.target))) } })
        put("mode", mode.key)
        vpn?.let { put("vpn", it) }
        if (subs.isNotEmpty()) put("subs", JSONArray().apply { subs.forEach { put(subJson(it)) } })
        if (notifyIcon) put("notify_icon", true)
        if (connLog) put("conn_log", true)
        if (sleepWork) put("sleep_work", true)
        if (!notifyDown) put("notify_down", false)
        if (!updateCheck) put("update_check", false)
        ecoBack?.let { put("eco_back", it) }
    }

    /**
     * Копия настроек в файл (В17): у подписок — ссылка, настройки и свои изменения, без самих серверов (их отдаст
     * провайдер при обновлении после загрузки). Свои имена серверов подписки — отдельно («names»: id → имя):
     * id сервера не меняется при обновлении (раздел и сервер у провайдера), имя наложится снова.
     */
    fun exportJson(): JSONObject = toJson().apply {
        val groupsOut = JSONArray()
        groups.forEach { g ->
            val o = groupJson(g)
            if (g.sub.isNotEmpty()) {
                o.remove("proxies")
                val names = JSONObject()
                g.proxies.forEach { p -> if (p.name.isNotEmpty() && !p.gone) names.put(p.id, p.name) }
                if (names.length() > 0) o.put("names", names)
            }
            groupsOut.put(o)
        }
        put("groups", groupsOut)
        optJSONArray("subs")?.let { a -> for (i in 0 until a.length()) a.getJSONObject(i).apply { remove("updated"); remove("tried"); remove("error") } }
    }

    companion object {
        fun fromJson(o: JSONObject): Settings = Settings(
            groups = o.optJSONArray("groups").objects().map(::group),
            apps = o.optJSONArray("apps").objects().mapNotNull { a ->
                val pkg = a.optString("pkg").ifEmpty { return@mapNotNull null }
                AppRule(pkg, target(a.optJSONObject("target")))
            },
            sites = o.optJSONArray("sites").objects().mapNotNull { a ->
                val d = a.optString("domain").ifEmpty { return@mapNotNull null }
                SiteRule(d, target(a.optJSONObject("target")))
            },
            mode = Mode.of(o.optString("mode")),
            vpn = o.optString("vpn").ifEmpty { null },
            subs = o.optJSONArray("subs").objects().mapNotNull(::sub),
            notifyIcon = o.optBoolean("notify_icon"),
            connLog = o.optBoolean("conn_log"),
            sleepWork = o.optBoolean("sleep_work"),
            notifyDown = o.optBoolean("notify_down", true),
            updateCheck = o.optBoolean("update_check", true),
            ecoBack = o.optString("eco_back").ifEmpty { null },
        )

        /** Подписка — те же ключи, что в настройках Windows-версии (`subs`). */
        private fun sub(o: JSONObject): Subscription? {
            val id = o.optString("id").ifEmpty { return null }
            val e = o.optJSONObject("every")
            val i = o.optJSONObject("info") ?: JSONObject()
            return Subscription(
                id = id,
                url = o.optString("url"),
                client = o.optString("client", "happ").ifEmpty { "happ" },
                userAgent = o.optString("user_agent"),
                hwid = o.optString("hwid"),
                every = Every(e?.optString("how", "provider")?.ifEmpty { "provider" } ?: "provider", e?.optInt("hours") ?: 0),
                off = o.optJSONArray("off").strings(),
                sections = o.optJSONArray("sections").strings(),
                info = SubInfo(
                    title = i.optString("title"), upload = i.optLong("upload"), download = i.optLong("download"),
                    total = i.optLong("total"), expire = i.optLong("expire"), interval = i.optInt("interval"),
                    announce = i.optString("announce"), supportUrl = i.optString("support_url"),
                ),
                updated = o.optLong("updated"),
                tried = o.optLong("tried"),
                error = o.optString("error"),
                autoAll = o.optBoolean("auto_all"),
                autoCfg = autoCfg(o.optJSONObject("autosel")),
                checkAfter = o.optBoolean("check_after", true),
            )
        }

        /**
         * «autosel» (ключи как на ПК: every 0 — не проверять). Нет частоты (настройки до В19) — не проверять;
         * нет «light» (настройки с ПК) — полная, как там; частота с ПК меньше 30 мин — 30.
         */
        private fun autoCfg(a: JSONObject?): AutoCfg {
            if (a == null || !a.has("every")) return AutoCfg()
            val every = a.optInt("every", 0)
            val freq = a.optInt("freq", if (every > 0) every else 60)
            return AutoCfg(
                check = every > 0,
                every = AutoCfg.EVERY.firstOrNull { it >= freq } ?: AutoCfg.EVERY.last(),
                light = a.optBoolean("light", false),
                faster = a.optBoolean("faster"),
            )
        }

        private fun autoCfgJson(c: AutoCfg) = JSONObject().put("every", if (c.check) c.every else 0).put("freq", c.every)
            .put("light", c.light).put("faster", c.faster)

        private fun subJson(s: Subscription) = JSONObject().apply {
            put("id", s.id)
            put("url", s.url)
            put("client", s.client)
            if (s.userAgent.isNotEmpty()) put("user_agent", s.userAgent)
            put("hwid", s.hwid)
            put("every", JSONObject().put("how", s.every.how).apply { if (s.every.how == "hours") put("hours", s.every.hours) })
            put("off", JSONArray(s.off))
            put("sections", JSONArray(s.sections))
            put("info", JSONObject().put("title", s.info.title).put("upload", s.info.upload).put("download", s.info.download)
                .put("total", s.info.total).put("expire", s.info.expire).put("interval", s.info.interval)
                .put("announce", s.info.announce).put("support_url", s.info.supportUrl))
            put("updated", s.updated)
            put("tried", s.tried)
            put("error", s.error)
            if (s.autoAll) put("auto_all", true)
            put("autosel", autoCfgJson(s.autoCfg))
            if (!s.checkAfter) put("check_after", false)
        }

        private fun JSONArray?.strings(): List<String> =
            if (this == null) emptyList() else (0 until length()).mapNotNull { optString(it).ifEmpty { null } }

        private fun JSONArray?.objects(): List<JSONObject> =
            if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

        private fun group(o: JSONObject) = Group(
            id = o.optString("id"),
            name = o.optString("name"),
            proxies = o.optJSONArray("proxies").objects().mapNotNull(::proxy),
            sub = o.optString("sub"),
            section = o.optString("section"),
            sameAs = o.optString("same_as"),
            auto = o.optBoolean("auto"),
            autoPick = o.optJSONObject("autosel")?.optString("pick").orEmpty(),
            autoName = o.optString("auto_name"),
            autoCfg = autoCfg(o.optJSONObject("autosel")),
            autoChecked = o.optJSONObject("autosel")?.optLong("checked") ?: 0,
            autoDecided = o.optJSONObject("autosel")?.optLong("decided") ?: 0,
            pendingNames = o.optJSONObject("names")?.let { n -> n.keys().asSequence().associateWith { n.optString(it) } } ?: emptyMap(),
        )

        /** Прокси из JSON (как в файле настроек); для передачи в `:check`. */
        fun proxyFrom(o: JSONObject): Proxy? = proxy(o)

        private fun proxy(o: JSONObject): Proxy? {
            val k = o.optJSONObject("kind") ?: return null
            val kind = when (k.optString("type")) {
                "http" -> ProxyKind.Http(server(k))
                "socks" -> ProxyKind.Socks(server(k))
                "vless" -> ProxyKind.VlessKind(
                    Vless(
                        address = k.optString("address"), port = k.optInt("port"), id = k.optString("id"),
                        flow = k.optString("flow"), network = k.optString("network", "tcp"),
                        security = k.optString("security", "none"), sni = k.optString("sni"),
                        fingerprint = k.optString("fingerprint"), publicKey = k.optString("public_key"),
                        shortId = k.optString("short_id"), spiderX = k.optString("spider_x"),
                        path = k.optString("path"), host = k.optString("host"), mode = k.optString("mode"),
                        alpn = k.optString("alpn"), extra = k.optJSONObject("extra")?.toString() ?: "",
                        encryption = k.optString("encryption"), pqv = k.optString("pqv"), ech = k.optString("ech"),
                        pcs = k.optString("pcs"), vcn = k.optString("vcn"), authority = k.optString("authority"),
                    )
                )
                "xray" -> ProxyKind.XrayRaw(k.optJSONObject("outbound")?.toString() ?: return null)
                else -> return null
            }
            val c = o.optJSONObject("check")?.let {
                Check(it.optBoolean("ok"), it.optInt("ms"), it.optString("exit_ip"), it.optString("country"), it.optString("at"))
            }
            return Proxy(o.optString("id"), o.optString("name"), kind, c, o.optBoolean("no_udp"), o.optBoolean("gone"))
        }

        private fun server(k: JSONObject) = ProxyServer(
            address = k.optString("address"),
            port = k.optInt("port"),
            user = k.optString("user"),
            pass = k.optString("pass"),
        )

        private fun target(t: JSONObject?): Target = when (t?.optString("via")) {
            "direct" -> Target.Direct
            "block" -> Target.Block
            "vpn" -> Target.Vpn
            "proxy" -> Target.Via(t.optString("id"))
            else -> Target.Default
        }

        private fun targetJson(t: Target): JSONObject = when (t) {
            Target.Default -> JSONObject().put("via", "default")
            Target.Direct -> JSONObject().put("via", "direct")
            Target.Block -> JSONObject().put("via", "block")
            Target.Vpn -> JSONObject().put("via", "vpn")
            is Target.Via -> JSONObject().put("via", "proxy").put("id", t.proxyId)
        }

        private fun groupJson(g: Group) = JSONObject().apply {
            put("id", g.id)
            put("name", g.name)
            put("proxies", JSONArray().apply { g.proxies.forEach { put(proxyJson(it)) } })
            if (g.sub.isNotEmpty()) put("sub", g.sub)
            if (g.section.isNotEmpty()) put("section", g.section)
            if (g.sameAs.isNotEmpty()) put("same_as", g.sameAs)
            if (g.auto) put("auto", true)
            put("autosel", autoCfgJson(g.autoCfg).put("pick", g.autoPick).put("checked", g.autoChecked)
                .put("decided", g.autoDecided))
            if (g.autoName.isNotEmpty()) put("auto_name", g.autoName)
            if (g.pendingNames.isNotEmpty()) put("names", JSONObject(g.pendingNames))
        }

        fun proxyJson(p: Proxy) = JSONObject().apply {
            put("id", p.id)
            if (p.name.isNotEmpty()) put("name", p.name)
            put("kind", kindJson(p.kind))
            if (p.noUdp) put("no_udp", true)
            if (p.gone) put("gone", true)
            p.check?.let {
                put("check", JSONObject().put("ok", it.ok).put("ms", it.ms).put("exit_ip", it.ip)
                    .put("country", it.country).put("at", it.at))
            }
        }

        fun kindJson(k: ProxyKind): JSONObject = when (k) {
            is ProxyKind.Http -> serverJson("http", k.server)
            is ProxyKind.Socks -> serverJson("socks", k.server)
            is ProxyKind.VlessKind -> JSONObject().apply {
                val v = k.v
                put("type", "vless"); put("address", v.address); put("port", v.port); put("id", v.id)
                put("flow", v.flow); put("network", v.network); put("security", v.security); put("sni", v.sni)
                put("fingerprint", v.fingerprint); put("public_key", v.publicKey); put("short_id", v.shortId)
                put("spider_x", v.spiderX); put("path", v.path); put("host", v.host); put("mode", v.mode)
                put("alpn", v.alpn)
                if (v.extra.isNotEmpty()) put("extra", JSONObject(v.extra))
                for ((key, value) in listOf("encryption" to v.encryption, "pqv" to v.pqv, "ech" to v.ech, "pcs" to v.pcs,
                    "vcn" to v.vcn, "authority" to v.authority)) if (value.isNotEmpty()) put(key, value)
            }
            is ProxyKind.XrayRaw -> JSONObject().put("type", "xray").put("outbound", JSONObject(k.outbound))
        }

        private fun serverJson(type: String, s: ProxyServer) = JSONObject().apply {
            put("type", type)
            put("address", s.address)
            put("port", s.port)
            if (s.user.isNotEmpty()) put("user", s.user)
            if (s.pass.isNotEmpty()) put("pass", s.pass)
        }
    }
}
