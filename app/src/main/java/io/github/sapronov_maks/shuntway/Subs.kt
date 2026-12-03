package io.github.sapronov_maks.shuntway

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Подписки — как на ПК (`shuntway/src/subscription.rs`): ссылка провайдера → разделы с серверами. Скачивание
 * с ID устройства (так панели вроде Remnawave считают лимит устройств), разбор ответа (полный JSON для Xray —
 * массив конфигов, как отдают Happ; или список ссылок, base64 или текстом) и сведения из заголовков.
 * Обновление — при открытии окна, когда подошёл срок, и кнопкой; в фоне ничего не делается.
 * Окно приложения исключено из VPN — подписка скачивается напрямую.
 */
object Subs {
    private const val MAX_BODY = 8 * 1024 * 1024

    /** Не серверы: служебные выходы конфига провайдера. */
    private val NOT_SERVERS = setOf("freedom", "blackhole", "dns", "loopback", "block")

    val CLIENTS = listOf("happ" to "Happ", "incy" to "INCY", "shuntway" to "Shuntway", "custom" to "Свой")

    fun userAgent(s: Subscription): String = when (s.client) {
        "incy" -> "INCY/1.0"
        "shuntway" -> "Shuntway/${BuildConfig.VERSION_NAME}"
        "custom" -> s.userAgent.trim()
        else -> "Happ/3.7.0"
    }

    /**
     * ID устройства по умолчанию — из ID телефона (ANDROID_ID) через sha256, как на ПК из MachineGuid: сам ID
     * провайдеру не уходит, после переустановки Shuntway он тот же (лишний слот устройства не тратится).
     */
    @SuppressLint("HardwareIds")
    fun defaultHwid(ctx: Context): String {
        val seed = android.provider.Settings.Secure.getString(ctx.contentResolver, android.provider.Settings.Secure.ANDROID_ID)
            ?: System.nanoTime().toString()
        return hex(sha256("shuntway-hwid:$seed").copyOf(8))
    }

    /** Id сервера подписки: постоянный для «подписка + раздел + место в разделе» (как `proxy_id` на ПК). */
    fun proxyId(subId: String, section: String, key: String): String = "s" + hex(sha256("$subId\n$section\n$key").copyOf(5))

    private fun sha256(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    class Server(val key: String, val kind: ProxyKind)
    class Section(val name: String, val servers: List<Server>, var dupOf: Int? = null, val balancer: Boolean = false)
    class Fetched(val sections: List<Section>, val info: SubInfo, val skipped: Int)

    /** Скачать и разобрать (не в главном потоке). Ошибка — исключение с текстом для пользователя. */
    fun fetch(s: Subscription): Fetched {
        val url = s.url.trim()
        require(url.startsWith("https://") || url.startsWith("http://")) { "ссылка должна начинаться с https://" }
        val ua = userAgent(s).ifEmpty { "Shuntway" }
        val hwid = s.hwid.trim()
        var u = URL(url)
        repeat(5) {
            val c = u.openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 30_000
            c.readTimeout = 30_000
            c.setRequestProperty("User-Agent", ua)
            if (hwid.isNotEmpty()) {
                c.setRequestProperty("x-hwid", hwid)
                c.setRequestProperty("x-device-os", "Android")
                c.setRequestProperty("x-ver-os", Build.VERSION.RELEASE ?: "")
                c.setRequestProperty("x-device-model", "Shuntway")
            }
            try {
                val code = try { c.responseCode } catch (e: Exception) { throw IllegalStateException("нет связи: ${e.message}") }
                when (code) {
                    301, 302, 303, 307, 308 -> {
                        val loc = c.getHeaderField("Location")?.trim().orEmpty()
                        if (loc.isEmpty()) throw IllegalStateException("провайдер ответил $code")
                        val next = URL(u, loc)
                        if (u.protocol.equals("https", true) && next.protocol.equals("http", true)) {
                            throw IllegalStateException("провайдер перенаправил на http://")
                        }
                        if (!next.protocol.equals("https", true) && !next.protocol.equals("http", true)) {
                            throw IllegalStateException("неподдерживаемая переадресация: ${next.protocol}")
                        }
                        u = next
                        return@repeat
                    }
                    in 200..299 -> {
                        val headers = c.headerFields.filterKeys { it != null }.mapKeys { it.key.lowercase() }
                            .mapValues { it.value.firstOrNull().orEmpty() }
                        val body = c.inputStream.use { inp ->
                            val out = java.io.ByteArrayOutputStream()
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = inp.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                if (out.size() > MAX_BODY) throw IllegalStateException("ответ слишком большой")
                            }
                            out.toString(Charsets.UTF_8.name())
                        }
                        val got = parse(body, headers)
                        if (got.sections.all { it.servers.isEmpty() }) {
                            fun h(n: String) = headers[n] == "true"
                            throw IllegalStateException(when {
                                h("x-hwid-limit") || h("x-hwid-max-devices-reached") ->
                                    "провайдер не дал серверов: исчерпан лимит устройств (освободите место в боте провайдера или впишите уже занятый ID устройства)"
                                h("x-hwid-not-supported") || hwid.isEmpty() -> "провайдер не дал серверов: нужен ID устройства"
                                else -> "провайдер не дал ни одного сервера"
                            })
                        }
                        return got
                    }
                    else -> throw IllegalStateException("провайдер ответил $code")
                }
            } finally {
                c.disconnect()
            }
        }
        throw IllegalStateException("слишком много переадресаций")
    }

    /** Разбор ответа: заголовки (имена — в нижнем регистре) и тело. */
    fun parse(body0: String, headers: Map<String, String>): Fetched {
        val info = info(headers)
        val body = body0.trimStart('﻿').trim()
        val (sections, skipped) = if (body.startsWith("[") || body.startsWith("{")) parseJson(body)
            else parseLinks(decodeLinks(body), info.title.ifEmpty { "Подписка" })
        markDups(sections)
        return Fetched(sections, info, skipped)
    }

    private fun info(h: Map<String, String>): SubInfo {
        var up = 0L; var down = 0L; var total = 0L; var expire = 0L
        for (part in h["subscription-userinfo"].orEmpty().split(';')) {
            val k = part.substringBefore('=', "").trim()
            val v = part.substringAfter('=', "").trim().toLongOrNull() ?: 0
            when (k) { "upload" -> up = v; "download" -> down = v; "total" -> total = v; "expire" -> expire = v }
        }
        return SubInfo(
            title = b64Text(h["profile-title"].orEmpty()), upload = up, download = down, total = total, expire = expire,
            interval = h["profile-update-interval"]?.trim()?.toIntOrNull() ?: 0,
            announce = b64Text(h["announce"].orEmpty()), supportUrl = h["support-url"].orEmpty().trim(),
        )
    }

    /** `base64:…` → текст; иначе как есть. */
    private fun b64Text(s: String): String =
        if (s.startsWith("base64:")) b64(s.removePrefix("base64:"))?.toString(Charsets.UTF_8)?.trim().orEmpty() else s.trim()

    private fun b64(s: String): ByteArray? {
        val t = s.filterNot { it.isWhitespace() }
        return runCatching { Base64.decode(t, Base64.DEFAULT) }.getOrNull()
            ?: runCatching { Base64.decode(t, Base64.URL_SAFE) }.getOrNull()
    }

    /** Тело со ссылками: base64 целиком или уже текст. */
    private fun decodeLinks(body: String): String =
        if (body.contains("://")) body else b64(body)?.toString(Charsets.UTF_8).orEmpty()

    /** Заглушка провайдера вместо сервера: адрес 0.0.0.0 или порт 1 («приложение не поддерживается»). */
    private fun placeholder(address: String, port: Int) = address.isEmpty() || address == "0.0.0.0" || port <= 1

    private fun parseJson(body: String): Pair<List<Section>, Int> {
        val v = runCatching { JSONArray(body) }.getOrNull()
            ?: runCatching { JSONArray().put(JSONObject(body)) }.getOrElse { throw IllegalStateException("ответ — неверный JSON") }
        val out = mutableListOf<Section>()
        val names = mutableListOf<String>()
        val skipped = 0
        for (n in 0 until v.length()) {
            val c = v.optJSONObject(n) ?: continue
            val base = c.optString("remarks").trim().ifEmpty { "Раздел ${n + 1}" }
            // Одинаковые названия разделов — с номером, иначе их серверы смешались бы в одной группе.
            var name = base
            var k = 2
            while (name in names) name = "$base (${k++})"
            names += name
            val servers = mutableListOf<Server>()
            val keys = mutableListOf<String>()
            val outs = c.optJSONArray("outbounds") ?: JSONArray()
            for (i in 0 until outs.length()) {
                val o = outs.optJSONObject(i) ?: continue
                val proto = o.optString("protocol")
                if (proto.isEmpty() || proto in NOT_SERVERS) continue
                // Тег и цепочки через другие выходы провайдера убираем — у нас их нет; остальное как есть.
                val x = JSONObject(o.toString())
                x.remove("tag")
                x.remove("proxySettings")
                x.optJSONObject("streamSettings")?.optJSONObject("sockopt")?.remove("dialerProxy")
                val kind = ProxyKind.XrayRaw(x.toString())
                if (placeholder(kind.host, kind.hostPort)) continue
                var key = o.optString("tag")
                if (key.isEmpty() || key in keys) key = "$key#${servers.size + 1}"
                keys += key
                servers += Server(key, kind)
            }
            val balancer = (c.optJSONObject("routing")?.optJSONArray("balancers")?.length() ?: 0) > 0 && servers.size >= 2
            out += Section(name, servers, balancer = balancer)
        }
        return out to skipped
    }

    private fun parseLinks(text: String, title: String): Pair<List<Section>, Int> {
        val servers = mutableListOf<Server>()
        var skipped = 0
        for (line in text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }) {
            val p = runCatching { Links.parseLine(line) }.getOrNull()
            val kind = p?.kind
            if (p == null || kind == null) { skipped++; continue }
            if (placeholder(kind.address, kind.port)) continue
            val base = p.name.ifEmpty { kind.address }
            var key = base
            var k = 2
            while (servers.any { it.key == key }) key = "$base (${k++})"
            servers += Server(key, kind)
        }
        return listOf(Section(title, servers)) to skipped
    }

    /** Разделы с тем же набором серверов, что у раздела выше (у провайдера «Резервные» и т. п.). */
    private fun markDups(sections: List<Section>) {
        val sets = sections.map { s -> s.servers.map { "${it.kind.address}:${it.kind.port}" }.sorted() }
        for (i in sections.indices) {
            if (sets[i].isEmpty()) continue
            sections[i].dupOf = (0 until i).firstOrNull { j -> sets[j] == sets[i] && sections[j].dupOf == null }
        }
    }

    /** Что изменилось при обновлении — для журнала. */
    class Merged(val servers: Int, val added: Int, val changed: Int, val gone: Int,
                 /** Пропали только что (раньше были в подписке), а на них правила или общий выход — спросить, что делать (В17). */
                 val newlyGone: List<String> = emptyList())

    /**
     * Разложить ответ по группам подписки. Сервер узнаётся по разделу и месту в нём ([proxyId]): сменил провайдер
     * адрес «Германии» — правила остаются на ней. Пропал сервер с правилами — остаётся серым (gone).
     */
    fun merge(s: Settings, subId: String, f: Fetched, now: Long): Pair<Settings, Merged> {
        val sub = s.subs.firstOrNull { it.id == subId } ?: return s to Merged(0, 0, 0, 0)
        val eco = s.ecoOn
        val newlyGone = mutableListOf<String>()
        val names = f.sections.map { it.name }
        val off = sub.off.filter { it in names }
        val first = s.groups.indexOfFirst { it.sub == subId }.let { if (it < 0) s.groups.size else it }
        val old = s.groups.filter { it.sub == subId }
        val rest = s.groups.filter { it.sub != subId }
        val oldProxy = old.flatMap { it.proxies }.associateBy { it.id }
        val used = buildSet {
            s.vpn?.let { add(it) }
            s.apps.forEach { (it.target as? Target.Via)?.let { t -> add(t.proxyId) } }
            s.sites.forEach { (it.target as? Target.Via)?.let { t -> add(t.proxyId) } }
        }
        var added = 0; var changed = 0; var count = 0; var gone = 0
        val fresh = mutableListOf<Group>()
        val ids = HashSet<String>()
        for (sec in f.sections) {
            if (sec.name in off || sec.servers.isEmpty()) continue
            val prev = old.firstOrNull { it.section == sec.name }
            val gid = prev?.id ?: run {
                val taken = (rest + old + fresh).map { it.id }.toSet()
                generateSequence(1) { it + 1 }.map { n -> if (n == 1) "g-sub" else "g-sub-$n" }.first { it !in taken }
            }
            // Свои имена серверов из загруженной копии настроек (В17) — накладываются один раз.
            val pending = prev?.pendingNames.orEmpty()
            val proxies = sec.servers.map { srv ->
                val id = proxyId(subId, sec.name, srv.key)
                ids += id
                count++
                val o = oldProxy[id]
                if (o == null) { added++; Proxy(id, pending[id].orEmpty(), srv.kind) }
                else {
                    if (o.kind != srv.kind || o.gone) changed++
                    o.copy(name = o.name.ifEmpty { pending[id].orEmpty() }, kind = srv.kind,
                        check = if (o.kind == srv.kind) o.check else null, gone = false)
                }
            }
            val name = prev?.name ?: sec.name
            // «Авто» во всех разделах — включено у каждого, и у нового, с расписанием проверки как у подписки (В19). Иначе —
            // как было; новый раздел: провайдер даёт автовыбор — «Авто» сразу включён (кроме экономии батареи).
            fresh += Group(gid, name, proxies, sub = subId, section = sec.name,
                sameAs = sec.dupOf?.let { f.sections[it].name }.orEmpty(),
                auto = sub.autoAll || (prev?.auto ?: (sec.balancer && !eco)), autoPick = prev?.autoPick.orEmpty(),
                autoName = prev?.autoName.orEmpty(), autoCfg = if (sub.autoAll) sub.autoCfg else prev?.autoCfg ?: AutoCfg(),
                autoChecked = prev?.autoChecked ?: 0, autoDecided = prev?.autoDecided ?: 0)
        }
        // Пропал целый раздел, а на его «Авто» правила или общий выход (критика 02.12, №11): не удалять молча —
        // раздел остаётся серым (все серверы «нет в подписке», «Авто» — блок, а не напрямую), пользователя спрашивают.
        for (og in old) {
            if (og.autoId !in used || fresh.any { it.id == og.id }) continue
            gone++
            if (!og.proxies.all { it.gone }) newlyGone += og.autoId
            fresh += og.copy(proxies = og.proxies.map { it.copy(gone = true) }, auto = true)
        }
        // Пропавшие серверы с правилами — серыми в своей группе (или в прежней, если пропал раздел).
        for (og in old) for (p in og.proxies) {
            if (p.id in ids || p.id !in used) continue
            if (fresh.any { g -> g.id == og.id && g.proxies.any { it.id == p.id } }) continue
            gone++
            if (!p.gone) newlyGone += p.id
            val kept = p.copy(gone = true)
            val i = fresh.indexOfFirst { it.id == og.id }
            if (i >= 0) fresh[i] = fresh[i].copy(proxies = fresh[i].proxies + kept)
            else fresh += og.copy(proxies = listOf(kept), auto = false)
        }
        val at = s.groups.take(first).count { it.sub != subId }
        val groups = rest.toMutableList().apply { addAll(at, fresh) }
        val newSub = sub.copy(sections = names, off = off, info = f.info, updated = now, tried = now, error = "")
        return s.copy(groups = groups, subs = s.subs.map { if (it.id == subId) newSub else it }) to
            Merged(count, added, changed, gone, newlyGone)
    }

    /** Убрать подписку и её группы; правила на её серверы станут «по умолчанию». */
    fun remove(s: Settings, subId: String): Settings {
        var out = s
        s.groups.filter { it.sub == subId }.forEach { out = out.withoutGroup(it) }
        return out.copy(subs = out.subs.filter { it.id != subId })
    }
}
