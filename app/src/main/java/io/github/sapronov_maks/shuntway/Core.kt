package io.github.sapronov_maks.shuntway

import android.content.Context
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import org.json.JSONArray
import org.json.JSONObject
import java.net.ServerSocket
import java.security.SecureRandom

/**
 * Xray — только для VLESS и т.п. Работает внутри процесса VPN без своего перехвата (tunFd = 0):
 * на каждый такой выход — вход SOCKS5 на 127.0.0.1 с логином и паролем (чужие приложения
 * не подключатся), пересылка на C ходит в него как в обычный SOCKS5. Запускается, только если
 * хотя бы одно правило ведёт в такой выход; выключили VPN — Xray остановлен.
 * Исходящие соединения Xray — мимо VPN (своё приложение исключено из VPN).
 */
object Core {
    /** Вход Xray для одного выхода. */
    data class Inbound(val proxy: Proxy, val port: Int, val user: String, val pass: String)

    @Volatile private var controller: CoreController? = null
    /** Входы, с которыми Xray реально запущен: нужны для перезапуска на тех же портах при смене сети. */
    private var started: List<Inbound> = emptyList()
    private var inited = false

    val running: Boolean get() = controller?.isRunning == true

    /** Xray должен работать (запущен или не поднялся при перезапуске — тогда следующий перезапуск попробует снова). */
    val wanted: Boolean get() = started.isNotEmpty()

    private fun init(ctx: Context) {
        if (inited) return
        // Гео-базы не нужны (правила — в пересылке на C): папка только для служебных файлов Xray.
        Libv2ray.initCoreEnv(ctx.filesDir.absolutePath, "")
        inited = true
    }

    /** Входы на свободных портах для выходов VLESS. */
    fun allocate(proxies: List<Proxy>): List<Inbound> {
        val rnd = SecureRandom()
        fun token() = ByteArray(12).also(rnd::nextBytes).joinToString("") { "%02x".format(it) }
        val loopback = java.net.InetAddress.getByName("127.0.0.1")
        val sockets = mutableListOf<ServerSocket>()
        return try {
            proxies.map { p ->
                val s = ServerSocket(0, 1, loopback)
                sockets += s
                Inbound(p, s.localPort, token(), token())
            }
        } finally {
            sockets.forEach { runCatching { it.close() } }
        }
    }

    fun start(ctx: Context, inbounds: List<Inbound>): String? {
        stop()
        if (inbounds.isEmpty()) return null
        return try {
            controller = launch(ctx, config(inbounds))
            started = inbounds.toList()
            null
        } catch (e: Exception) {
            "Xray не запустился: ${e.message}"
        }
    }

    /**
     * Перезапустить Xray на тех же входах (портах и логинах): сбрасывает пулы соединений к серверам
     * (XMUX, gRPC, mux), оставшиеся на старой сети, без пересборки пересылки на C. Не поднялся — ещё одна попытка
     * (порт мог не успеть освободиться); входы запоминаются и при неудаче: следующая смена сети попробует снова.
     */
    fun restart(ctx: Context): String? {
        val list = started
        if (list.isEmpty()) return null
        stop()
        started = list
        var err: String? = null
        for (attempt in 0..1) {
            if (attempt > 0) Thread.sleep(300)
            try {
                controller = launch(ctx, config(list))
                return null
            } catch (e: Exception) {
                err = e.message ?: e.javaClass.simpleName
            }
        }
        return err
    }

    /** Примет ли Xray этот сервер: запустить один его вход и сразу остановить. null — да, иначе — ошибка. */
    fun test(ctx: Context, inbound: Inbound): String? = try {
        launch(ctx, config(listOf(inbound))).stopLoop()
        null
    } catch (e: Exception) {
        e.message ?: e.javaClass.simpleName
    }

    /** Отдельный экземпляр Xray (своя служба VPN или проверка в `:check`); остановить — `stopLoop()`. */
    @Synchronized
    fun launch(ctx: Context, config: JSONObject): CoreController {
        init(ctx)
        val c = Libv2ray.newCoreController(object : CoreCallbackHandler {
            override fun startup(): Long = 0
            override fun shutdown(): Long = 0
            override fun onEmitStatus(p0: Long, p1: String?): Long = 0
        })
        c.startLoop(config.toString(), 0)
        return c
    }

    fun stop() {
        started = emptyList()
        val c = controller ?: return
        controller = null
        runCatching { c.stopLoop() }
    }

    fun config(inbounds: List<Inbound>): JSONObject {
        val ins = JSONArray()
        val outs = JSONArray()
        val rules = JSONArray()
        inbounds.forEachIndexed { i, b ->
            ins.put(JSONObject().apply {
                put("tag", "in$i")
                put("listen", "127.0.0.1")
                put("port", b.port)
                put("protocol", "socks")
                put("settings", JSONObject().put("auth", "password").put("udp", true)
                    .put("accounts", JSONArray().put(JSONObject().put("user", b.user).put("pass", b.pass))))
            })
            outs.put(outbound("out$i", b.proxy.kind))
            rules.put(JSONObject().put("type", "field").put("inboundTag", JSONArray().put("in$i")).put("outboundTag", "out$i"))
        }
        outs.put(JSONObject().put("tag", "block").put("protocol", "blackhole"))
        return JSONObject().apply {
            put("log", JSONObject().put("loglevel", "warning"))
            // Тихое соединение — 30 мин, как в пересылке (в Xray по умолчанию 5 мин: пуш и мессенджеры
            // переподключались бы каждые 5 мин).
            put("policy", JSONObject().put("levels", JSONObject().put("0", JSONObject().put("connIdle", TunnelService.IDLE_MS / 1000))))
            put("inbounds", ins)
            put("outbounds", outs)
            put("routing", JSONObject().put("domainStrategy", "AsIs").put("rules", rules))
        }
    }


    /** Выход: сервер подписки — как есть (с нашим тегом); VLESS — как `vless_outbound` в Windows-версии. */
    private fun outbound(tag: String, k: ProxyKind): JSONObject {
        if (k is ProxyKind.XrayRaw) return JSONObject(k.outbound).also { flattenSettings(it); nativeMultiplex(it) }.put("tag", tag)
        val v = (k as ProxyKind.VlessKind).v
        val network = v.network.ifEmpty { "tcp" }.let { if (it == "raw") "tcp" else it }
        // Сервер — прямо в `settings`: запись через `vnext` Xray 26.12.22 не принимает.
        val settings = JSONObject().put("address", v.address).put("port", v.port)
            .put("id", v.id).put("encryption", v.encryption.ifEmpty { "none" })
        if (v.flow.isNotEmpty()) settings.put("flow", v.flow)
        val stream = JSONObject().put("network", network).put("security", v.security.ifEmpty { "none" })
        when (v.security) {
            "reality" -> stream.put("realitySettings", JSONObject().put("serverName", v.sni)
                .put("fingerprint", v.fingerprint.ifEmpty { "chrome" }).put("publicKey", v.publicKey)
                .put("shortId", v.shortId).put("spiderX", v.spiderX).apply {
                    if (v.pqv.isNotEmpty()) put("mldsa65Verify", v.pqv)
                })
            "tls" -> stream.put("tlsSettings", JSONObject().put("serverName", v.sni).apply {
                if (v.fingerprint.isNotEmpty()) put("fingerprint", v.fingerprint)
                if (v.alpn.isNotEmpty()) {
                    val alpn = v.alpn.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                    if (alpn.isNotEmpty()) put("alpn", JSONArray(alpn))
                }
                if (v.ech.isNotEmpty()) put("echConfigList", v.ech)
                if (v.pcs.isNotEmpty()) put("pinnedPeerCertSha256", v.pcs)
                if (v.vcn.isNotEmpty()) put("verifyPeerCertByName", v.vcn)
            })
        }
        when (network) {
            "xhttp" -> stream.put("xhttpSettings", JSONObject().put("path", v.path.ifEmpty { "/" }).apply {
                if (v.host.isNotEmpty()) put("host", v.host)
                if (v.mode.isNotEmpty()) put("mode", v.mode)
                // Как в ссылке: XMUX и прочее — из extra, путь, host и режим — снаружи.
                if (v.extra.isNotEmpty()) put("extra", JSONObject(v.extra))
            })
            "ws" -> stream.put("wsSettings", JSONObject().put("path", v.path).put("host", v.host))
            "httpupgrade" -> stream.put("httpupgradeSettings", JSONObject().put("path", v.path).put("host", v.host))
            "grpc" -> stream.put("grpcSettings", JSONObject().put("serviceName", v.path).apply {
                if (v.authority.isNotEmpty()) put("authority", v.authority)
                if (v.mode == "multi") put("multiMode", true)
            })
        }
        return JSONObject().apply {
            put("tag", tag)
            put("protocol", "vless")
            put("settings", settings)
            put("streamSettings", stream)
        }
    }

    /**
     * Прежняя запись сервера (`settings.vnext[0].users[0]`, `settings.servers[0]`) → нынешняя, прямо в `settings`
     * (как `flatten_settings` в Windows-версии): Xray 26.12.22 прежнюю не принимает, а подписки присылают обе.
     * Серверов или пользователей не ровно один — не трогаем: Xray сам назовёт ошибку.
     */
    private fun flattenSettings(o: JSONObject) {
        val settings = o.optJSONObject("settings") ?: return
        for (key in listOf("vnext", "servers")) {
            val server = settings.optJSONArray(key)?.takeIf { it.length() == 1 }?.optJSONObject(0) ?: continue
            var user: JSONObject? = null
            if (!server.isNull("users")) {
                val users = server.optJSONArray("users") ?: continue
                if (users.length() > 1) continue
                if (users.length() == 1) user = users.optJSONObject(0) ?: continue
            }
            settings.remove(key)
            for (k in server.keys()) if (k != "users") settings.put(k, server.get(k))
            user?.let { u -> for (k in u.keys()) settings.put(k, u.get(k)) }
        }
    }

    /**
     * `mux` из подписки → `settings.multiplex` (как `native_multiplex` в Windows-версии): Xray 26.12.22 прежний `mux`
     * молча пропускает. Только VLESS и VMess; с Vision (`flow`) не переводим.
     */
    private fun nativeMultiplex(o: JSONObject) {
        if (o.optString("protocol") !in setOf("vless", "vmess")) return
        val mux = o.optJSONObject("mux")?.takeIf { it.optBoolean("enabled") } ?: return
        val settings = o.optJSONObject("settings") ?: return
        if (settings.has("multiplex") || (!settings.isNull("flow") && settings.optString("flow").isNotEmpty())) return
        // Прежний `concurrency`: 0 или нет — 8, меньше нуля — TCP без Mux.
        val tcp = mux.optInt("concurrency").let { if (it == 0) 8 else it.coerceIn(0, 128) }
        val udp = mux.optInt("xudpConcurrency").coerceIn(0, 1024)
        if (tcp == 0 && udp == 0) return
        val m = JSONObject().put("maxInnerConns", tcp).put("xudpMaxInnerConns", udp)
        val mode = if (mux.isNull("xudpProxyUDP443")) "" else mux.optString("xudpProxyUDP443")
        if (mode.isNotEmpty()) m.put("xudpProxyUDP443", mode)
        settings.put("multiplex", m)
    }
}
