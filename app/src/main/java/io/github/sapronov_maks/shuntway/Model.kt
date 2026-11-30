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
)

sealed class ProxyKind {
    data class Http(val server: ProxyServer) : ProxyKind()
    data class Socks(val server: ProxyServer) : ProxyKind()

    /** VLESS — через Xray внутри приложения. */
    data class VlessKind(val v: Vless) : ProxyKind()

    /** UDP (игры, звонки): HTTP-прокси его не возит — такой UDP блокируется. */
    val udp: Boolean get() = this !is Http

    val typeName: String
        get() = when (this) {
            is Http -> "HTTP"
            is Socks -> "SOCKS5"
            is VlessKind -> "VLESS"
        }

    val address: String
        get() = when (this) {
            is Http -> server.address
            is Socks -> server.address
            is VlessKind -> v.address
        }

    val port: Int
        get() = when (this) {
            is Http -> server.port
            is Socks -> server.port
            is VlessKind -> v.port
        }

    /** Нужен Xray. */
    val core: Boolean get() = this is VlessKind
}

/** Последняя проверка прокси (кнопкой). */
data class Check(val ok: Boolean, val ms: Int, val ip: String, val country: String, val at: String)

/** noUdp — UDP через этот прокси не пускать (блок): если провайдер режет UDP к прокси или банит за него. */
data class Proxy(val id: String, val name: String, val kind: ProxyKind, val check: Check? = null,
                 val noUdp: Boolean = false) {
    val title: String get() = name.ifEmpty { "${kind.address}:${kind.port}" }

    /** Возит ли UDP (звонки, игры): HTTP — никогда, остальные — если не выключено. */
    val udp: Boolean get() = kind.udp && !noUdp
}

data class Group(val id: String, val name: String, val proxies: List<Proxy>)

/** Куда идёт приложение или сайт. */
sealed class Target {
    /** Как задано режимом: в «Весь телефон» — выход VPN. */
    data object Default : Target()
    data object Direct : Target()
    data object Block : Target()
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
) {
    val proxies: List<Proxy> get() = groups.flatMap { it.proxies }

    fun proxy(id: String?): Proxy? =
        if (id == null) null else groups.firstNotNullOfOrNull { g -> g.proxies.firstOrNull { it.id == id } }

    fun groupOf(id: String): Group? = groups.firstOrNull { g -> g.proxies.any { it.id == id } }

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
        )

        private fun JSONArray?.objects(): List<JSONObject> =
            if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

        private fun group(o: JSONObject) = Group(
            id = o.optString("id"),
            name = o.optString("name"),
            proxies = o.optJSONArray("proxies").objects().mapNotNull(::proxy),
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
                    )
                )
                else -> return null
            }
            val c = o.optJSONObject("check")?.let {
                Check(it.optBoolean("ok"), it.optInt("ms"), it.optString("exit_ip"), it.optString("country"), it.optString("at"))
            }
            return Proxy(o.optString("id"), o.optString("name"), kind, c, o.optBoolean("no_udp"))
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
            "proxy" -> Target.Via(t.optString("id"))
            else -> Target.Default
        }

        private fun targetJson(t: Target): JSONObject = when (t) {
            Target.Default -> JSONObject().put("via", "default")
            Target.Direct -> JSONObject().put("via", "direct")
            Target.Block -> JSONObject().put("via", "block")
            is Target.Via -> JSONObject().put("via", "proxy").put("id", t.proxyId)
        }

        private fun groupJson(g: Group) = JSONObject().apply {
            put("id", g.id)
            put("name", g.name)
            put("proxies", JSONArray().apply { g.proxies.forEach { put(proxyJson(it)) } })
        }

        fun proxyJson(p: Proxy) = JSONObject().apply {
            put("id", p.id)
            if (p.name.isNotEmpty()) put("name", p.name)
            put("kind", kindJson(p.kind))
            if (p.noUdp) put("no_udp", true)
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
            }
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
