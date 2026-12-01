package io.github.sapronov_maks.shuntway

import android.content.pm.PackageManager

/**
 * Что включить в VPN по настройкам: какие приложения в VPN или мимо, таблица выходов для C,
 * правила сайтов, uid → выход, нужен ли Xray.
 *
 * Номер выхода: 0..62 — строки таблицы в C; [DIRECT] — «напрямую» (встроенный сервер в C); -1 — блок.
 *
 * Без правил сайтов «напрямую» — мимо VPN средствами Android (ноль затрат). С правилами сайтов в VPN
 * все приложения (решение пользователя 29.11: правила сайтов — для всех приложений), а «напрямую»
 * делает C.
 */
class Plan private constructor(
    val mode: Mode,
    /** Не пусто — только эти приложения в VPN. */
    val allowed: List<String>,
    /** Эти приложения мимо VPN (своё приложение — всегда), если [allowed] пуст. */
    val disallowed: List<String>,
    val exits: List<Exit>,
    val sites: List<Pair<String, Int>>,
    val core: List<Core.Inbound>,
    val direct: Boolean,
    val table: Router.Table,
    /** Все соединения без правила сайта — в один выход: Android не спрашиваем. -1 — спрашивать. */
    val single: Int,
    val warnings: List<String>,
    /** Всё, от чего зависит пересылка (без имён прокси и портов Xray): совпал — перезапускать VPN незачем. */
    val key: String,
) {
    /** Строка таблицы выходов для C. */
    class Exit(val type: Int, val address: String, val port: Int, val user: String, val pass: String, val label: String)

    companion object {
        const val BLOCK = -1
        const val DIRECT = 63
        private const val MAX = 63

        private fun socksType(p: Proxy) = if (p.noUdp) Native.EXIT_SOCKS5_TCP else Native.EXIT_SOCKS5

        /**
         * План всегда есть: включённый VPN работает, пока его не выключит пользователь. Не выбран выход
         * или приложения — всё идёт напрямую через приложение (VPN поднят, значок на месте), пока их не выберут.
         */
        fun build(s: Settings, pm: PackageManager, self: String): Plan {
            val exits = mutableListOf<Exit>()
            val ids = mutableMapOf<String, Int>()
            val coreProxies = mutableListOf<Proxy>()
            val coreIds = mutableListOf<Int>()
            val warnings = mutableListOf<String>()

            fun exitOf(p: Proxy): Int = ids.getOrPut(p.id) {
                if (exits.size >= MAX) return BLOCK.also { warnings += "Слишком много разных выходов (больше $MAX)" }
                val k = p.kind
                exits += when (k) {
                    is ProxyKind.Http -> Exit(Native.EXIT_HTTP, k.server.address, k.server.port, k.server.user, k.server.pass, p.title)
                    is ProxyKind.Socks -> Exit(socksType(p), k.server.address, k.server.port, k.server.user, k.server.pass, p.title)
                    // Адрес входа Xray — ниже, когда известны свободные порты.
                    is ProxyKind.VlessKind, is ProxyKind.XrayRaw -> Exit(socksType(p), "", 0, "", "", p.title)
                }
                if (k.core) {
                    coreProxies += p
                    coreIds += exits.size - 1
                }
                exits.size - 1
            }

            fun targetExit(t: Target, default: Int?): Int? = when (t) {
                Target.Default -> default
                Target.Direct -> DIRECT
                Target.Block -> BLOCK
                is Target.Via -> s.proxy(t.proxyId)?.let(::exitOf) ?: BLOCK.also {
                    warnings += "Правило ведёт на удалённый прокси — блок"
                }
            }

            fun uid(pkg: String): Int? = runCatching { pm.getPackageUid(pkg, 0) }.getOrNull()

            // «Всё через VPN» — без правил: ни сайтов, ни приложений.
            val siteRules = if (!s.mode.rules) emptyList()
                else s.sites.mapNotNull { r -> targetExit(r.target, null)?.let { r.pattern to it } }
            val hasSites = siteRules.isNotEmpty()
            val uids = mutableMapOf<Int, Int>()
            val allowed = mutableListOf<String>()
            val disallowed = mutableListOf(self)
            val fallback: Int

            when (s.mode) {
                Mode.ALL_VPN -> fallback = s.proxy(s.vpn)?.let(::exitOf) ?: DIRECT
                Mode.ALL -> {
                    val vpn = s.proxy(s.vpn)?.let(::exitOf)
                    fallback = vpn ?: DIRECT
                    for (a in s.apps) {
                        if (a.pkg == self) continue
                        val e = targetExit(a.target, vpn) ?: continue
                        when {
                            e == fallback -> {}
                            e == DIRECT && !hasSites -> disallowed += a.pkg
                            else -> uid(a.pkg)?.let { uids[it] = e }
                        }
                    }
                }
                Mode.SELECTED -> {
                    for (a in s.apps) {
                        if (a.pkg == self || a.target == Target.Default || a.target == Target.Direct) continue
                        val e = targetExit(a.target, null) ?: continue
                        val u = uid(a.pkg) ?: continue
                        uids[u] = e
                        allowed += a.pkg
                    }
                    // Ни одного приложения — VPN не выключаем: в нём весь телефон, всё напрямую, пока их не выберут.
                    val none = allowed.isEmpty() && !hasSites
                    // С правилами сайтов в VPN весь телефон: невыбранные приложения — «напрямую» через C.
                    fallback = if (hasSites || none) DIRECT else BLOCK
                    if (hasSites) allowed.clear()
                }
            }

            // Всё, что не попало под правило сайта, — в один выход: спрашивать Android не о чем.
            // C проверяет: правило сайта → этот выход → вопрос «чьё соединение».
            val single = when {
                // Весь телефон или с правилами сайтов: исключений по приложениям нет — всё в общий выход.
                s.mode.viaVpn || hasSites || allowed.isEmpty() -> if (uids.isEmpty()) fallback else -1
                // Только выбранные (в VPN только они): у всех один и тот же выход.
                else -> uids.values.toSet().singleOrNull()?.takeIf { it != BLOCK } ?: -1
            }

            val direct = fallback == DIRECT || DIRECT in uids.values || siteRules.any { it.second == DIRECT }
            // До выбора портов Xray: у выходов VLESS адрес ещё пустой, вместо него — их ссылка целиком.
            val key = buildString {
                append(s.mode).append('|').append(allowed.distinct()).append('|').append(disallowed.distinct()).append('|')
                exits.forEach { e -> append(e.type).append(',').append(e.address).append(',').append(e.port).append(',')
                    .append(e.user).append(',').append(e.pass).append(';') }
                append('|')
                coreProxies.forEach { append(Settings.kindJson(it.kind)).append(';') }
                append('|').append(siteRules).append('|').append(uids.toSortedMap()).append('|')
                append(fallback).append('|').append(single).append('|').append(direct)
            }

            // Свободные порты для входов Xray и их адреса в таблице выходов.
            val inbounds = Core.allocate(coreProxies)
            inbounds.forEachIndexed { i, b ->
                val id = coreIds[i]
                exits[id] = Exit(exits[id].type, "127.0.0.1", b.port, b.user, b.pass, exits[id].label)
            }

            val labels = exits.mapIndexed { i, e -> i to e.label }.toMap()
            return Plan(
                s.mode, allowed.distinct(), disallowed.distinct(), exits, siteRules, inbounds, direct,
                Router.Table(uids, fallback, labels), single, warnings.distinct(), key,
            )
        }
    }
}
