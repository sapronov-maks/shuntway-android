package io.github.sapronov_maks.shuntway

import android.content.Context
import android.util.Base64
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Проверка прокси — только кнопкой (как в Shuntway для Windows): один запрос через прокси к
 * https://www.cloudflare.com/cdn-cgi/trace → отклик, выходной IP (`ip=`) и страна (`loc=`).
 * Окно исключено из VPN, поэтому проверка идёт напрямую к прокси и работает при выключенном VPN.
 * VLESS — тот же запрос через временный Xray в отдельном процессе (CheckService).
 */
object Checker {
    private const val HOST = "www.cloudflare.com"
    private const val TIMEOUT = 10_000

    fun check(ctx: Context, p: Proxy): Check = try {
        when (val k = p.kind) {
            // VLESS — в отдельном процессе `:check` (CheckService): Xray не остаётся в окне.
            is ProxyKind.VlessKind, is ProxyKind.XrayRaw -> CheckService.check(ctx, p) ?: failed()
            is ProxyKind.Http -> trace(k.server, http = true)
            is ProxyKind.Socks -> trace(k.server, http = false)
        }
    } catch (e: Exception) {
        failed()
    }

    /**
     * Лёгкая проверка (как на ПК для «Авто»): только подключиться к серверу и замерить время — без запроса через него.
     * В разы дешевле полной по батарее и трафику; сервер, который принимает подключение, но не пускает в интернет,
     * считается живым (от такого спасает переход при сбое). IP и страна — от прошлой полной проверки.
     */
    /**
     * Можно ли проверить лёгкой: сервер слушает TCP. Hysteria, WireGuard, KCP и QUIC — UDP: подключение по TCP ничего
     * не скажет, такие проверяются полной.
     */
    fun lightable(p: Proxy): Boolean {
        (p.kind as? ProxyKind.VlessKind)?.let { return it.v.network != "kcp" && it.v.network != "quic" }
        val k = p.kind as? ProxyKind.XrayRaw ?: return true
        if (k.protocol.startsWith("hysteria") || k.protocol == "wireguard") return false
        val net = runCatching { org.json.JSONObject(k.outbound).optJSONObject("streamSettings")?.optString("network") }.getOrNull()
        return net != "kcp" && net != "quic"
    }

    fun light(p: Proxy): Check {
        val k = p.kind
        if (k.address.isEmpty() || k.port <= 0) return failed()
        return try {
            java.net.Socket().use { s ->
                val t0 = System.nanoTime()
                s.connect(java.net.InetSocketAddress(k.address, k.port), 5000)
                val ms = ((System.nanoTime() - t0) / 1_000_000).toInt().coerceAtLeast(1)
                Check(true, ms, p.check?.ip.orEmpty(), p.check?.country.orEmpty(), now())
            }
        } catch (e: Exception) {
            failed()
        }
    }

    fun now(): String = SimpleDateFormat("HH:mm", Locale.ROOT).format(Date())

    fun failed() = Check(false, 0, "", "", now())

    /**
     * Отклик — как пинг через прокси: от запроса до первого байта ответа на уже готовом соединении
     * (один круг «телефон → прокси → Cloudflare → обратно»). Подключение к прокси, вход и TLS — несколько
     * таких кругов, в отклик не входят: иначе получались «1500 мс» при живом быстром прокси.
     */
    fun trace(s: ProxyServer, http: Boolean): Check {
        val at = now()
        Socket().use { sock ->
            sock.soTimeout = TIMEOUT
            sock.connect(InetSocketAddress(s.address, s.port), TIMEOUT)
            val inp = sock.getInputStream()
            val out = sock.getOutputStream()
            if (http) httpConnect(inp, out, s) else socksConnect(inp, out, s)
            val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(sock, HOST, 443, true) as SSLSocket
            tls.use {
                it.sslParameters = it.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                it.startHandshake()
                val t0 = System.nanoTime()
                it.outputStream.write("GET /cdn-cgi/trace HTTP/1.1\r\nHost: $HOST\r\nConnection: close\r\n\r\n".toByteArray())
                it.outputStream.flush()
                val first = it.inputStream.read()
                val ms = ((System.nanoTime() - t0) / 1_000_000).toInt()
                if (first < 0) throw IllegalStateException("нет ответа")
                val body = (byteArrayOf(first.toByte()) + it.inputStream.readNBytes(64 * 1024)).toString(Charsets.UTF_8)
                val ip = Regex("(?m)^ip=(.+)$").find(body)?.groupValues?.get(1)?.trim().orEmpty()
                val loc = Regex("(?m)^loc=(.+)$").find(body)?.groupValues?.get(1)?.trim().orEmpty()
                return Check(ip.isNotEmpty(), ms, ip, loc, at)
            }
        }
    }

    /**
     * Контрольная проверка «Авто» (сервер жив или виноваты сайты): через прокси — к двум надёжным адресам по очереди,
     * хватит ответа одного. Ответ — любой ответ HTTP по TLS: значит, сервер пускает в интернет.
     */
    fun alive(s: ProxyServer, http: Boolean): Boolean =
        CONTROL.any { (host, path) -> runCatching { reach(s, http, host, path) }.getOrDefault(false) }

    private val CONTROL = listOf(HOST to "/cdn-cgi/trace", "www.gstatic.com" to "/generate_204")

    private fun reach(s: ProxyServer, http: Boolean, host: String, path: String): Boolean {
        Socket().use { sock ->
            sock.soTimeout = TIMEOUT
            sock.connect(InetSocketAddress(s.address, s.port), TIMEOUT)
            val inp = sock.getInputStream()
            val out = sock.getOutputStream()
            if (http) httpConnect(inp, out, s, host) else socksConnect(inp, out, s, host)
            val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(sock, host, 443, true) as SSLSocket
            tls.use {
                it.sslParameters = it.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                it.startHandshake()
                it.outputStream.write("GET $path HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n".toByteArray())
                it.outputStream.flush()
                val head = it.inputStream.readNBytes(5)
                return head.size == 5 && String(head, Charsets.US_ASCII) == "HTTP/"
            }
        }
    }

    private fun httpConnect(inp: InputStream, out: OutputStream, s: ProxyServer, host: String = HOST) {
        val auth = if (s.user.isNotEmpty()) {
            val b = Base64.encodeToString("${s.user}:${s.pass}".toByteArray(), Base64.NO_WRAP)
            "Proxy-Authorization: Basic $b\r\n"
        } else ""
        out.write("CONNECT $host:443 HTTP/1.1\r\nHost: $host:443\r\n$auth\r\n".toByteArray())
        out.flush()
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val c = inp.read()
            if (c < 0 || head.length > 4096) throw IllegalStateException("нет ответа")
            head.append(c.toChar())
        }
        val code = head.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
        if (code !in 200..299) throw IllegalStateException("отказ $code")
    }

    private fun socksConnect(inp: InputStream, out: OutputStream, s: ProxyServer, host: String = HOST) {
        val withAuth = s.user.isNotEmpty()
        out.write(if (withAuth) byteArrayOf(5, 1, 2) else byteArrayOf(5, 1, 0))
        out.flush()
        val m = readN(inp, 2)
        if (m[0].toInt() != 5) throw IllegalStateException("не SOCKS5")
        when (m[1].toInt() and 0xff) {
            0 -> {}
            2 -> {
                val u = s.user.toByteArray()
                val p = s.pass.toByteArray()
                // В SOCKS5 длина — один байт: длиннее 255 — честная ошибка, а не обрезанная длина.
                if (u.size > 255 || p.size > 255) throw IllegalStateException("логин или пароль длиннее 255 байт")
                out.write(byteArrayOf(1, u.size.toByte()) + u + byteArrayOf(p.size.toByte()) + p)
                out.flush()
                if (readN(inp, 2)[1].toInt() != 0) throw IllegalStateException("неверный логин")
            }
            else -> throw IllegalStateException("способ входа не подходит")
        }
        val h = host.toByteArray()
        out.write(byteArrayOf(5, 1, 0, 3, h.size.toByte()) + h + byteArrayOf(1, 0xBB.toByte()))
        out.flush()
        val r = readN(inp, 4)
        if (r[1].toInt() != 0) throw IllegalStateException("отказ ${r[1]}")
        when (r[3].toInt()) {
            1 -> readN(inp, 4 + 2)
            4 -> readN(inp, 16 + 2)
            3 -> readN(inp, (inp.read() and 0xff) + 2)
        }
    }

    private fun readN(inp: InputStream, n: Int): ByteArray {
        val b = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = inp.read(b, off, n - off)
            if (r < 0) throw IllegalStateException("оборвано")
            off += r
        }
        return b
    }

    /** Название страны по коду (NL → Нидерланды). */
    fun country(code: String): String =
        if (code.length == 2) Locale.Builder().setRegion(code).build().getDisplayCountry(Locale.forLanguageTag("ru"))
            .ifEmpty { code } else code
}
