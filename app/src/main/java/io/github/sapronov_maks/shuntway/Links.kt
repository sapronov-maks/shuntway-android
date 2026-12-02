package io.github.sapronov_maks.shuntway

import android.util.Base64
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URLDecoder

/**
 * Разбор вставленного списка прокси — как в Shuntway для Windows (`import.rs`, `links.rs`):
 * `http://`, `https://`, `socks5://` (`socks5h`, `socks`), `vless://`, `логин:пароль@хост:порт`,
 * `хост:порт:логин:пароль`, `хост:порт`. Строки без схемы не говорят, HTTP это или SOCKS5, —
 * тип выбирает пользователь (один на весь список). Повторы не добавляются.
 */
object Links {
    /** Строка без схемы: тип ещё не выбран. */
    data class Parsed(val name: String, val kind: ProxyKind?, val address: String, val port: Int,
                      val user: String, val pass: String) {
        fun resolve(socks: Boolean): ProxyKind = kind ?: ProxyServer(address, port, user, pass).let {
            if (socks) ProxyKind.Socks(it) else ProxyKind.Http(it)
        }
    }

    data class Result(val items: List<Parsed>, val errors: List<Pair<Int, String>>) {
        val untyped: Int get() = items.count { it.kind == null }
        val core: Int get() = items.count { it.kind is ProxyKind.VlessKind }
    }

    fun parseList(text: String): Result {
        val out = mutableListOf<Parsed>()
        val errors = mutableListOf<Pair<Int, String>>()
        val seen = HashSet<String>()
        text.lines().forEachIndexed { i, raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
            try {
                val p = parseLine(line)
                val v = (p.kind as? ProxyKind.VlessKind)?.v
                val extra = if (v != null) "|${v.network}|${v.security}|${v.sni}|${v.path}|${v.host}" else ""
                val key = "${p.kind?.typeName}|${p.address.lowercase()}|${p.port}|${p.user}|${v?.id}$extra"
                if (seen.add(key)) out += p
            } catch (e: IllegalArgumentException) {
                errors += (i + 1) to (e.message ?: "не разобрать")
            }
        }
        return Result(out, errors)
    }

    private fun bad(msg: String): Nothing = throw IllegalArgumentException(msg)

    private fun dec(s: String): String = try {
        URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
    } catch (e: Exception) {
        s
    }

    fun parseLine(line: String): Parsed {
        val sep = line.indexOf("://")
        if (sep > 0 && line.substring(0, sep).let { s -> s[0].isLetter() && s.all { it.isLetterOrDigit() || it in "+-." } }) {
            val scheme = line.substring(0, sep).lowercase()
            val rest = line.substring(sep + 3)
            return when (scheme) {
                "vless" -> parseVless(rest)
                "http", "https" -> parseUrl(rest, socks = false, tls = scheme == "https")
                "socks5", "socks5h", "socks" -> parseUrl(rest, socks = true, tls = false)
                else -> if (scheme.startsWith("happ")) bad("зашифрованные ссылки Happ не читаются")
                else bad("протокол «$scheme» не поддерживается")
            }
        }
        val at = line.lastIndexOf('@')
        if (at > 0) {
            val hp = runCatching { hostPort(line.substring(at + 1)) }
            if (hp.isSuccess) {
                val left = line.substring(0, at)
                val c = left.indexOf(':')
                if (c <= 0) bad("ожидается логин:пароль@хост:порт")
                val (a, p) = hp.getOrThrow()
                return Parsed("", null, a, p, left.substring(0, c), left.substring(c + 1))
            }
            // В «хост:порт:логин:пароль» «@» может быть внутри пароля.
            return runCatching { hostPortCred(line) }.getOrElse { throw hp.exceptionOrNull()!! }
        }
        return hostPortCred(line)
    }

    private fun splitTail(rest: String): Triple<String, String?, String> {
        val hash = rest.indexOf('#')
        val (main0, name) = if (hash >= 0) rest.substring(0, hash) to dec(rest.substring(hash + 1)).trim() else rest to ""
        val q = main0.indexOf('?')
        return if (q >= 0) Triple(main0.substring(0, q), main0.substring(q + 1), name) else Triple(main0, null, name)
    }

    private fun parseUrl(rest: String, socks: Boolean, tls: Boolean): Parsed {
        if (tls) bad("HTTPS-прокси (TLS) пока не поддерживается")
        val (main, _, name) = splitTail(rest)
        val at = main.lastIndexOf('@')
        val (cred, hpRaw) = if (at >= 0) main.substring(0, at) to main.substring(at + 1) else null to main
        val (address, port) = hostPort(hpRaw.trimEnd('/'))
        var user = ""
        var pass = ""
        if (cred != null) {
            // socks:// иногда даёт «логин:пароль» в base64
            val c = if (!cred.contains(':')) runCatching {
                String(Base64.decode(dec(cred), Base64.DEFAULT), Charsets.UTF_8)
            }.getOrDefault(cred) else cred
            val i = c.indexOf(':')
            user = dec(if (i >= 0) c.substring(0, i) else c)
            pass = dec(if (i >= 0) c.substring(i + 1) else "")
            if (user.isEmpty()) bad("пустой логин")
        }
        val server = ProxyServer(address, port, user, pass)
        return Parsed(name, if (socks) ProxyKind.Socks(server) else ProxyKind.Http(server), address, port, user, pass)
    }

    private fun parseVless(rest: String): Parsed {
        val (main, query, name) = splitTail(rest)
        val at = main.indexOf('@')
        if (at <= 0) bad("нет id пользователя")
        val id = dec(main.substring(0, at))
        val (address, port) = hostPort(main.substring(at + 1).trimEnd('/'))
        var v = Vless(address, port, id)
        var extra = ""
        query?.split('&')?.filter { it.isNotEmpty() }?.forEach { pair ->
            val e = pair.indexOf('=')
            val k = if (e >= 0) pair.substring(0, e) else pair
            val value = dec(if (e >= 0) pair.substring(e + 1) else "")
            v = when (k) {
                "type" -> v.copy(network = if (value == "raw") "tcp" else value)
                "security" -> v.copy(security = value)
                "encryption" -> v.copy(encryption = value)
                "pqv" -> v.copy(pqv = value)
                "ech" -> v.copy(ech = value)
                "pcs" -> v.copy(pcs = value)
                "vcn" -> v.copy(vcn = value)
                "authority" -> v.copy(authority = value)
                "flow" -> v.copy(flow = value)
                "sni", "serverName" -> v.copy(sni = value)
                "fp" -> v.copy(fingerprint = value)
                "pbk" -> v.copy(publicKey = value)
                "sid" -> v.copy(shortId = value)
                "spx" -> v.copy(spiderX = value)
                // gRPC: serviceName; пустое значение не затирает уже найденный путь (как на ПК).
                "path", "serviceName" -> if (value.isNotEmpty() || v.path.isEmpty()) v.copy(path = value) else v
                "host" -> v.copy(host = value)
                "mode" -> v.copy(mode = value)
                "alpn" -> v.copy(alpn = value)
                "extra" -> { extra = value; v }
                else -> v
            }
        }
        if (v.id.isEmpty()) bad("пустой id")
        // extra — объект JSON с настройками XHTTP (лимиты XMUX и пр.), как в Shuntway для Windows; для других транспортов не нужен.
        if (v.network == "xhttp" && extra.isNotBlank()) {
            val x = runCatching { org.json.JSONTokener(extra).nextValue() }.getOrNull()
            if (x !is org.json.JSONObject) bad("параметр extra — не объект JSON")
            v = v.copy(extra = x.toString())
        }
        if (v.security == "reality" && v.publicKey.isEmpty()) bad("Reality без ключа (pbk)")
        if ((v.security == "reality" || v.security == "tls") && v.sni.isEmpty()) bad("нет имени сервера (sni)")
        return Parsed(name, ProxyKind.VlessKind(v), address, port, "", "")
    }

    private fun hostPortCred(s: String): Parsed {
        val address: String
        val after: String
        if (s.startsWith("[")) {
            val end = s.indexOf(']')
            if (end < 0) bad("незакрытая скобка IPv6")
            address = v6(s.substring(1, end))
            if (end + 1 >= s.length || s[end + 1] != ':') bad("нет порта")
            after = s.substring(end + 2)
        } else {
            val c = s.indexOf(':')
            if (c < 0) bad("нет порта")
            address = host(s.substring(0, c))
            after = s.substring(c + 1)
        }
        val c = after.indexOf(':')
        if (c < 0) return Parsed("", null, address, port(after), "", "")
        val cred = after.substring(c + 1)
        val c2 = cred.indexOf(':')
        if (c2 < 0) bad("ожидается хост:порт:логин:пароль")
        val user = cred.substring(0, c2)
        if (user.isEmpty()) bad("пустой логин")
        return Parsed("", null, address, port(after.substring(0, c)), user, cred.substring(c2 + 1))
    }

    fun hostPort(s: String): Pair<String, Int> {
        if (s.startsWith("[")) {
            val i = s.indexOf("]:")
            if (i < 0) bad("неверный адрес [IPv6]:порт")
            return v6(s.substring(1, i)) to port(s.substring(i + 2))
        }
        val c = s.lastIndexOf(':')
        if (c < 0) bad("нет порта")
        return host(s.substring(0, c)) to port(s.substring(c + 1))
    }

    private fun v6(s: String): String = try {
        (InetAddress.getByName(s) as? Inet6Address)?.hostAddress ?: bad("неверный адрес IPv6 «$s»")
    } catch (e: Exception) {
        bad("неверный адрес IPv6 «$s»")
    }

    private fun host(h: String): String {
        if (h.isEmpty()) bad("пустой адрес")
        if (isIpv4(h) || isDomain(h)) return h
        bad("неверный хост «$h»")
    }

    fun isIpv4(h: String): Boolean {
        val p = h.split('.')
        return p.size == 4 && p.all { it.isNotEmpty() && it.length <= 3 && it.all(Char::isDigit) && it.toInt() <= 255 }
    }

    fun isDomain(h: String): Boolean {
        if (h.length > 253) return false
        val labels = h.split('.')
        if (labels.any { it.isEmpty() || it.length > 63 || it.startsWith("-") || it.endsWith("-") }) return false
        if (!labels.all { l -> l.all { it.isLetterOrDigit() && it.code < 128 || it == '-' } }) return false
        // Отсекает битые IP вроде 999.999.999.999 и 192.168.1.
        return labels.last().any { it.isLetter() }
    }

    private fun port(s: String): Int {
        val p = s.toIntOrNull() ?: bad("неверный порт «$s»")
        if (p !in 1..65535) bad("порт должен быть от 1 до 65535")
        return p
    }

    /**
     * Адрес правила сайта: домен (www. отрезается, с поддоменами) или IP / подсеть. null — не адрес.
     * Как `parse_address` в Shuntway для Windows; путь и схема (https://…/path) отбрасываются.
     */
    fun siteAddress(text: String): String? {
        var t = text.trim().lowercase()
        t.indexOf("://").takeIf { it >= 0 }?.let { t = t.substring(it + 3) }
        t = t.substringBefore('?').substringBefore('#')
        val first = t.substringBefore('/').trimEnd('.')
        val after = t.substringAfter('/', "")
        // «ip/число» — подсеть; иначе после «/» путь URL, он не учитывается.
        val bits = after.takeIf { it.isNotEmpty() && it.length <= 3 && it.all(Char::isDigit) }?.toInt()
        if (first.isEmpty()) return null
        if (isIpv4(first)) return when {
            bits == null -> first
            bits <= 32 -> "$first/$bits"
            else -> null
        }
        val v6 = first.removePrefix("[").substringBefore("]")
        if (v6.count { it == ':' } >= 2) {
            val a = runCatching { (InetAddress.getByName(v6) as? Inet6Address)?.hostAddress }.getOrNull() ?: return null
            return when {
                bits == null -> a
                bits <= 128 -> "$a/$bits"
                else -> null
            }
        }
        val host = first.substringBefore(':').removePrefix("www.")
        return if (isDomain(host)) host else null
    }
}
