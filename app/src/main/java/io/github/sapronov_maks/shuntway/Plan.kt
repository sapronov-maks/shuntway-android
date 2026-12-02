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
/**
 * Куда идёт правило «Через VPN» (решение пользователя 02.12): общий выход; не выбран — выход, на который ведёт
 * больше всего правил; правил нет — самый быстрый отвечавший прокси; нет и его — null (блок). Напрямую — никогда.
 */
internal fun Settings.vpnExitId(): String? {
    vpn?.takeIf { exitExists(it) }?.let { return it }
    val viaRules = (apps.map { it.target } + sites.map { it.target }).filterIsInstance<Target.Via>()
        .map { it.proxyId }.filter { exitExists(it) }
    viaRules.groupingBy { it }.eachCount().maxByOrNull { it.value }?.let { return it.key }
    return proxies.filter { !it.gone && it.check?.ok == true }.minByOrNull { it.check!!.ms }?.id
}

class Plan private constructor(
    val mode: Mode,
    /** Не пусто — только эти приложения в VPN. */
    val allowed: List<String>,
    /** Эти приложения мимо VPN (своё приложение — всегда), если [allowed] пуст. */
    val disallowed: List<String>,
    val exits: List<Exit>,
    val sites: List<Pair<String, Int>>,
    /** Входы Xray — после [withPorts]; до того пусто. */
    val core: List<Core.Inbound>,
    val direct: Boolean,
    val table: Router.Table,
    /** Все соединения без правила сайта — в один выход: Android не спрашиваем. -1 — спрашивать. */
    val single: Int,
    val autos: List<Auto>,
    val warnings: List<String>,
    /** Всё, от чего зависит пересылка (без имён прокси и портов Xray): совпал — перезапускать VPN незачем. */
    val key: String,
    private val coreProxies: List<Proxy>,
    private val coreIds: List<Int>,
) {
    /**
     * Свободные порты для входов Xray и их адреса в таблице выходов. Отдельно от [build]: если ключ не изменился,
     * туннель не трогается и порты не нужны.
     */
    fun withPorts(): Plan {
        if (coreProxies.isEmpty()) return this
        val inbounds = Core.allocate(coreProxies)
        val ex = exits.toMutableList()
        inbounds.forEachIndexed { i, b ->
            val id = coreIds[i]
            ex[id] = Exit(ex[id].type, "127.0.0.1", b.port, b.user, b.pass, ex[id].label, ex[id].proxyId)
        }
        return Plan(mode, allowed, disallowed, ex, sites, inbounds, direct, table, single, autos, warnings, key,
            coreProxies, coreIds)
    }

    /** Тот же туннель, новый порядок кандидатов «Авто» и имена (ключ совпал). */
    fun withAutos(newAutos: List<Auto>, newTable: Router.Table, newWarnings: List<String>): Plan =
        Plan(mode, allowed, disallowed, exits, sites, core, direct, newTable, single, newAutos, newWarnings, key,
            coreProxies, coreIds)

    /** Строка таблицы выходов для C. proxyId — какой прокси (для «Авто» — id выхода «Авто»). */
    class Exit(val type: Int, val address: String, val port: Int, val user: String, val pass: String, val label: String,
               val proxyId: String = "")

    /**
     * «Авто»: строка таблицы [exit] — группа [idx] C с кандидатами [cands] (строки таблицы, лучший первым).
     * failover — уход с упавшего сервера с контрольной проверкой: у «Авто» всегда, кроме экономии батареи — при ней
     * «Авто» замирает на текущем сервере (решение пользователя 02.12).
     */
    class Auto(val exit: Int, val idx: Int, val cands: IntArray, val autoId: String, val failover: Boolean,
               val decided: Long = 0)

    companion object {
        const val BLOCK = -1
        const val DIRECT = 63
        private const val MAX = 63

        /** SOCKS5 с UDP или без; вход Xray — с флагом [Native.EXIT_LATE]. */
        private fun socksType(p: Proxy) = (if (p.noUdp) Native.EXIT_SOCKS5_TCP else Native.EXIT_SOCKS5) or
            (if (p.kind.core) Native.EXIT_LATE else 0)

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
                    is ProxyKind.Http -> Exit(Native.EXIT_HTTP, k.server.address, k.server.port, k.server.user, k.server.pass, p.title, p.id)
                    is ProxyKind.Socks -> Exit(socksType(p), k.server.address, k.server.port, k.server.user, k.server.pass, p.title, p.id)
                    // Адрес входа Xray — ниже, когда известны свободные порты.
                    is ProxyKind.VlessKind, is ProxyKind.XrayRaw -> Exit(socksType(p), "", 0, "", "", p.title, p.id)
                }
                if (k.core) {
                    coreProxies += p
                    coreIds += exits.size - 1
                }
                exits.size - 1
            }

            val autos = mutableListOf<Auto>()

            /**
             * «Авто — лучший из группы»: кандидаты (до 16, лучший первым) — обычные строки таблицы, сверху —
             * строка-указатель. Переход на следующего при сбоях делает C, без проверок в фоне.
             * Строки кандидатов — в порядке группы, а не по качеству: новый лучший сервер того же набора
             * не меняет таблицу — служба меняет только порядок на ходу, туннель не пересобирается.
             */
            fun autoOf(g: Group): Int = ids.getOrPut(g.autoId) {
                if (autos.size >= 8) return BLOCK.also { warnings += "Слишком много «Авто» (больше 8)" }
                // Экономия батареи: «Авто» замирает на текущем — остальные кандидаты не нужны (и входы Xray под них).
                val chosen = g.autoCandidates().take(if (s.ecoOn) 1 else 16)
                if (chosen.isEmpty()) return BLOCK.also { warnings += "«${g.autoTitle}»: в группе нет серверов" }
                // Места в таблице — на новых кандидатов и строку «Авто» разом, иначе не добавлять никого.
                val fresh = chosen.count { it.id !in ids }
                if (exits.size + fresh + 1 > MAX) return BLOCK.also { warnings += "Слишком много разных выходов (больше $MAX)" }
                val chosenIds = chosen.map { it.id }.toSet()
                g.proxies.filter { it.id in chosenIds }.forEach { exitOf(it) }
                val cands = chosen.mapNotNull { ids[it.id] }.filter { it != BLOCK }.distinct()
                if (cands.isEmpty()) return BLOCK.also { warnings += "«${g.autoTitle}»: в группе нет серверов" }
                exits += Exit(Native.EXIT_AUTO, "", autos.size, "", "", g.autoTitle, g.autoId)
                autos += Auto(exits.size - 1, autos.size, cands.toIntArray(), g.autoId, !s.ecoOn, g.autoDecided)
                exits.size - 1
            }

            /** Выход по id: прокси или «Авто» группы; нет такого — null. */
            fun exitOfId(id: String?): Int? = s.autoGroup(id)?.let(::autoOf) ?: s.proxy(id)?.let(::exitOf)

            fun targetExit(t: Target, default: Int?): Int? = when (t) {
                Target.Default -> default
                Target.Direct -> DIRECT
                Target.Block -> BLOCK
                // «Через VPN» — общий выход; не выбран — самый частый выход правил или самый быстрый; нет ни одного — блок.
                Target.Vpn -> {
                    val id = s.vpnExitId()
                    if (id != null && id != s.vpn) warnings += "«Через VPN»: общий выход не выбран — через «${s.exitTitle(id)}»"
                    id?.let(::exitOfId) ?: BLOCK.also { warnings += "«Через VPN»: нет ни одного выхода — блок" }
                }
                is Target.Via -> exitOfId(t.proxyId) ?: BLOCK.also {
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
                Mode.ALL_VPN -> fallback = exitOfId(s.vpn) ?: DIRECT
                Mode.ALL -> {
                    val vpn = exitOfId(s.vpn)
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
            // Блок кодируется отдельно (-1 у C — «спросить»): все выбранные в «Блок» — Java о каждом не спрашиваем.
            fun one(e: Int) = if (e == BLOCK) Native.SINGLE_BLOCK else e
            val single = when {
                // Весь телефон или с правилами сайтов: исключений по приложениям нет — всё в общий выход.
                s.mode.viaVpn || hasSites || allowed.isEmpty() -> if (uids.isEmpty()) one(fallback) else -1
                // Только выбранные (в VPN только они): у всех один и тот же выход.
                else -> uids.values.toSet().singleOrNull()?.let(::one) ?: -1
            }

            val direct = fallback == DIRECT || DIRECT in uids.values || siteRules.any { it.second == DIRECT }
            // До выбора портов Xray: у выходов VLESS адрес ещё пустой, вместо него — их ссылка целиком.
            val key = buildString {
                append(s.mode).append('|').append(allowed.distinct()).append('|').append(disallowed.distinct()).append('|')
                exits.forEach { e -> append(e.type).append(',').append(e.address).append(',').append(e.port).append(',')
                    .append(e.user).append(',').append(e.pass).append(';') }
                append('|')
                coreProxies.forEach { append(Settings.kindJson(it.kind)).append(';') }
                // Набор кандидатов, без порядка: порядок служба меняет на ходу (Native.reorderAuto).
                autos.forEach { a -> append("auto").append(a.exit).append(':').append(a.cands.sorted().joinToString(",")).append(';') }
                append('|').append(siteRules).append('|').append(uids.toSortedMap()).append('|')
                append(fallback).append('|').append(single).append('|').append(direct)
            }

            val labels = exits.mapIndexed { i, e -> i to e.label }.toMap()
            return Plan(
                s.mode, allowed.distinct(), disallowed.distinct(), exits, siteRules, emptyList(), direct,
                Router.Table(uids, fallback, labels), single, autos, warnings.distinct(), key,
                coreProxies.toList(), coreIds.toList(),
            )
        }
    }
}
