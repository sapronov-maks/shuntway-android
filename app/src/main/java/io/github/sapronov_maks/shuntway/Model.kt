package io.github.sapronov_maks.shuntway

import org.json.JSONArray
import org.json.JSONObject

/*
 * Настройки. JSON — тот же по форме, что в xray-desk (группы, прокси с тегом "type", цель "via"),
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

/** VLESS — поля как в xray-desk (`model.rs`, `Vless`). */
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
                .firstOrNull { it.has("address") } ?: JSONObject()
            host = first.optString("address")
            hostPort = first.optString("port").toIntOrNull() ?: 0
        }
    }

    /** UDP (игры, звонки): HTTP-прокси его не возит — такой UDP блокируется. */
    val udp: Boolean get() = this !is Http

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
                 val autoPick: String = "") {
    val autoId: String get() = AUTO + id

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
) {
    val proxies: List<Proxy> get() = groups.flatMap { it.proxies }

    fun proxy(id: String?): Proxy? =
        if (id == null) null else groups.firstNotNullOfOrNull { g -> g.proxies.firstOrNull { it.id == id } }

    fun groupOf(id: String): Group? = groups.firstOrNull { g -> g.proxies.any { it.id == id } }

    /** Группа выхода «Авто» по его id (если автовыбор у неё включён). */
    fun autoGroup(id: String?): Group? =
        if (id == null || !id.startsWith(AUTO)) null else groups.firstOrNull { it.auto && it.autoId == id }

    /** Есть ли такой выход: прокси или «Авто» группы. */
    fun exitExists(id: String?): Boolean = proxy(id) != null || autoGroup(id) != null

    /** Название выхода для окна: прокси или «Авто — группа». */
    fun exitTitle(id: String?): String? = proxy(id)?.title ?: autoGroup(id)?.let { "Авто — ${it.name}" }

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

    fun toJson(): JSONObject = JSONObject().apply {
        put("groups", JSONArray().apply { groups.forEach { put(groupJson(it)) } })
        put("apps", JSONArray().apply { apps.forEach { put(JSONObject().put("pkg", it.pkg).put("target", targetJson(it.target))) } })
        put("sites", JSONArray().apply { sites.forEach { put(JSONObject().put("domain", it.pattern).put("target", targetJson(it.target))) } })
        put("mode", mode.key)
        vpn?.let { put("vpn", it) }
        if (subs.isNotEmpty()) put("subs", JSONArray().apply { subs.forEach { put(subJson(it)) } })
        if (notifyIcon) put("notify_icon", true)
        if (connLog) put("conn_log", true)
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
            )
        }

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
            if (g.autoPick.isNotEmpty()) put("autosel", JSONObject().put("pick", g.autoPick))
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
