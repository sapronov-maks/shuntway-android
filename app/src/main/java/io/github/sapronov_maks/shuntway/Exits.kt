package io.github.sapronov_maks.shuntway

import android.graphics.drawable.ColorDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import android.view.ViewGroup.LayoutParams.MATCH_PARENT

/*
 * «Выходы» — главный раздел, как на ПК: сверху режим (выпадашка) и кнопка «Включено», ниже весь список прокси
 * с поиском, фильтром «Все / Отвечают / Не отвечают» и проверкой. Нажатие на прокси — выход для режимов
 * «Всё через VPN…». Нажатие и выбор режима ничего не меняют сами (решения пользователя 30.11 и 01.12): выбранное
 * применяется только кнопкой — «Переключить», если VPN включён, «Включить», если выключен.
 */

/** Выбранный, но ещё не применённый режим / выход (пока VPN включён); иначе — текущий. */
internal val MainActivity.draftModeNow: Mode get() = draftMode ?: settings.mode
internal val MainActivity.draftVpnNow: String? get() = draftVpn ?: settings.vpn

/** Есть выбранное, но не применённое (кнопкой «Переключить» / «Включить»). */
private fun MainActivity.hasDraft() = draftModeNow != settings.mode || draftVpnNow != settings.vpn

/** «Переключить»: применить выбранное — служба перечитает настройки, туннель не опускается. */
internal fun MainActivity.applyDraft() {
    val before = settings.uses().keys
    val s = settings.copy(mode = draftModeNow, vpn = draftVpnNow)
    draftMode = null
    draftVpn = null
    save(s)
    if (s.mode.viaVpn) Usage.add(this, s.vpn)
    // «Авто», выбранное только что, — сразу на лучший по проверке; прежнее — по обычной логике (не прыгать).
    checkActive(toBest = s.uses().keys - before)
    render()
    followStatus()
}

internal fun MainActivity.cancelDraft() {
    draftMode = null
    draftVpn = null
    render()
}

/** Где используется выход: весь телефон, приложение, сайт. */
internal sealed class Use {
    data object Phone : Use()
    data class App(val pkg: String) : Use()
    data class Site(val pattern: String) : Use()
}

/**
 * «Назначенные» (решение пользователя 02.12): через что трафик идёт в применённом режиме — общий выход в режимах
 * «Всё через VPN…» и выходы правил приложений и сайтов там, где правила действуют. Id выхода → где он используется.
 * Выбранное, но не применённое кнопкой — не здесь.
 */
internal fun Settings.uses(): Map<String, List<Use>> {
    val m = LinkedHashMap<String, MutableList<Use>>()
    fun add(id: String?, u: Use) {
        if (id != null && exitExists(id)) m.getOrPut(id) { mutableListOf() } += u
    }
    // «Через VPN» в режимах «Всё через VPN…» — тот же общий выход, что у всего телефона: отдельно не пишем.
    fun idOf(t: Target): String? = when (t) {
        is Target.Via -> t.proxyId
        Target.Vpn -> if (mode.viaVpn && exitExists(vpn)) null else vpnExitId()
        else -> null
    }
    if (mode.viaVpn) add(vpn, Use.Phone)
    if (mode.rules) {
        apps.forEach { a -> add(idOf(a.target), Use.App(a.pkg)) }
        sites.forEach { r -> add(idOf(r.target), Use.Site(r.pattern)) }
    }
    return m
}

/** Прокси, через которые сейчас идёт трафик (для проверки при включении); у «Авто» — кандидаты в работе (до 16, как в Plan). */
internal fun Settings.usedProxies(): List<Proxy> =
    uses().keys.flatMap { id -> autoGroup(id)?.autoCandidates()?.take(16) ?: listOfNotNull(proxy(id)) }.distinctBy { it.id }

/** На что ссылаются настройки — общий выход и правила, в любом режиме (чтобы не убрать молча то, что выбрано). */
internal fun Settings.referencedIds(): Set<String> = buildSet {
    vpn?.let { add(it) }
    apps.forEach { (it.target as? Target.Via)?.let { t -> add(t.proxyId) } }
    sites.forEach { (it.target as? Target.Via)?.let { t -> add(t.proxyId) } }
}

/** «весь телефон», «Telegram, Chrome», «сайт example.org»; больше трёх — «и ещё N». */
internal fun MainActivity.useText(list: List<Use>): String {
    val names = list.map {
        when (it) {
            Use.Phone -> "весь телефон"
            is Use.App -> Apps.label(this, it.pkg)
            is Use.Site -> "сайт ${it.pattern}"
        }
    }
    return names.take(3).joinToString(", ") + if (names.size > 3) " и ещё ${names.size - 3}" else ""
}

/**
 * Включённый прокси не бывает «не проверен»: при включении и «Переключить» — проверка (один запрос через
 * каждый), при открытии окна — тех, что ещё ни разу не проверялись. В фоне ничего не проверяется.
 * toBest — «Авто» (id выходов), которые после проверки сразу на лучший, даже если текущий отвечает (при «Включить» —
 * все; решение пользователя 02.12); остальные — по обычной логике. Экономия батареи — ничего не проверять.
 */
internal fun MainActivity.checkActive(onlyUnchecked: Boolean = false, toBest: Set<String> = emptySet(),
                                      quick: Boolean = false) {
    if (settings.ecoOn) return
    // quick («Включить», решение 02.12): проверенные меньше 10 мин назад — по прошлому итогу; остальные — лёгкой
    // проверкой (только подключение), без второго Xray в `:check`.
    val fresh = System.currentTimeMillis() - FRESH_MS
    val list = settings.usedProxies().filter {
        (!onlyUnchecked || it.check == null) && (!quick || it.check == null || (checkedAt[it.id] ?: 0) < fresh)
    }
    if (list.isEmpty() && toBest.isEmpty()) return
    // После проверки — у групп с «Авто» лучший сервер в начало; VPN перечитает и сменит сервер на ходу, туннель
    // не пересобирается (кроме случая, когда сменился сам набор кандидатов).
    checkProxies(list, quiet = true, light = quick) {
        // Проверены не все серверы группы — срок проверки «Авто» не сдвигается, выбор — по тем же правилам, что на ПК.
        val used = settings.uses().keys
        var changed = false
        val groups = settings.groups.map { g ->
            if (!g.auto || g.autoId !in used) return@map g
            val n = g.afterCheck(g.autoChecked, toBest = g.autoId in toBest)
            if (n.autoPick == g.autoPick) g else { changed = true; n }
        }
        if (changed) save(settings.copy(groups = groups))
    }
}

/** Сколько итог проверки считается свежим для «Включить». */
private const val FRESH_MS = 10 * 60_000L

/**
 * Проверить группы целиком и выбрать «Авто» по итогам (как «Проверить группу» на ПК): текущий не отвечает — на
 * лучший; «на более быстрый» — и на заметно более быстрый. Срок следующей проверки «Авто» считается от этой.
 */
internal fun MainActivity.checkGroups(ids: Collection<String>, light: Boolean = false, quiet: Boolean = false) {
    val set = ids.toSet()
    checkProxies(settings.groups.filter { it.id in set }.flatMap { it.proxies }, quiet, light) { autoAfterCheck(set) }
}

internal fun MainActivity.checkGroup(g: Group, light: Boolean = false, quiet: Boolean = false) = checkGroups(listOf(g.id), light, quiet)

/** Группы проверены: «Авто» запоминает время и при нужде меняет сервер (VPN перечитывает на ходу). */
internal fun MainActivity.autoAfterCheck(ids: Set<String>) {
    val now = System.currentTimeMillis() / 1000
    var changed = false
    var any = false
    val groups = settings.groups.map { g ->
        if (g.id !in ids || !g.auto) return@map g
        any = true
        g.afterCheck(now).also { if (it.autoPick != g.autoPick) changed = true }
    }
    if (!any) return
    // Перечитать и без смены выбора: служба вернёт «Авто» на выбранный, если пересылка ушла с него при сбое
    // (туннель не пересобирается — только порядок кандидатов).
    save(settings.copy(groups = groups), reload = true)
    if (changed) refreshAfterCheck()
}

/** Подошёл срок проверки «Авто» (только пока VPN включён): окно открыто — проверяет оно, закрыто — служба VPN. */
internal fun MainActivity.checkDueAutos() {
    if (!vpnOn()) return
    val now = System.currentTimeMillis() / 1000
    settings.usedAutos().filter { (it.autoDue() ?: Long.MAX_VALUE) <= now && it.proxies.none { p -> p.id in checking } }
        .forEach { checkGroup(it, light = it.autoCfg.light, quiet = true) }
}

/** Флаг (региональные индикаторы Unicode) + код страны («🇺🇸 US»); не две латинские буквы — без флага. */
private fun countryTag(code: String): String {
    val c = code.trim().uppercase(java.util.Locale.ROOT)
    if (c.isEmpty()) return ""
    if (c.length == 2 && c[0] in 'A'..'Z' && c[1] in 'A'..'Z') {
        val a = Character.toChars(0x1F1E6 + (c[0] - 'A'))
        val b = Character.toChars(0x1F1E6 + (c[1] - 'A'))
        return "${String(a)}${String(b)} $c"
    }
    return c
}

/** Строка проверки прокси: отклик · флаг код · IP / не отвечает / не проверялся. */
internal fun MainActivity.checkLine(p: Proxy): String {
    if (p.id in checking) return "проверка…"
    val c = p.check
    return when {
        c == null -> if (p.kind.core) "через Xray · не проверялся" else "${p.kind.address}:${p.kind.port} · не проверялся"
        !c.ok -> "не отвечает · ${c.at}"
        else -> listOf(if (c.ms > 0) "${c.ms} мс" else "", countryTag(c.country), c.ip.trim())
            .filter { it.isNotEmpty() }.joinToString(" · ")
    }
}

private fun Proxy.matches(q: String): Boolean {
    if (q.isEmpty()) return true
    val c = check
    return listOf(title, kind.address, kind.typeName, c?.ip.orEmpty(), c?.country.orEmpty(),
        Checker.country(c?.country.orEmpty())).any { it.lowercase().contains(q) }
}

/** Подписи фильтра с числами — и при отрисовке, и на месте после проверки. */
private fun filterLabels(s: Settings) = listOf("Все ${s.proxies.size}", "Отвечают ${s.proxies.count { it.check?.ok == true }}",
    "Не отвечают ${s.proxies.count { it.check?.ok == false }}")

/** Числа фильтра — на месте. */
private fun MainActivity.refreshFilterLabels() {
    homeSeg?.let { seg -> filterLabels(settings).forEachIndexed { i, l -> (seg.getChildAt(i) as? TextView)?.text = l } }
}

/**
 * Проверка закончилась: на «Выходах» — числа фильтра, шапка («сейчас …» у «Авто») и строки на месте; список
 * пересобирается, только если включён фильтр «Отвечают / Не отвечают» (состав поменялся). Другие вкладки не трогаются.
 */
internal fun MainActivity.refreshAfterCheck() {
    if (tab != MainActivity.Tab.HOME || form != null || isFinishing) return
    refreshFilterLabels()
    if (homeFilter != 0) homeList?.let { exitRows(it, vpnOn()) } else refreshRows()
    renderPinned()
}

/** Фильтр «Все / Отвечают / Не отвечают». */
private fun Proxy.passes(filter: Int): Boolean = when (filter) {
    1 -> check?.ok == true
    2 -> check?.ok == false
    else -> true
}

/** Что «Выходы» показывают о состоянии VPN: изменилось — нужна перерисовка, нет — ничего не трогать. */
internal fun MainActivity.homeStateSig(): String {
    val st = Status.read(this)
    return "${st.state}|${st.text}|${control.state()}|${AlwaysOn.known(this)}"
}

/**
 * Состояние VPN могло измениться (служба, сохранение, «Включить»): «Выходы» перерисовываются, только если то, что
 * они показывают, правда другое, — иначе экран не трогается (раньше — каждый раз целиком, «мерцание»).
 */
internal fun MainActivity.refreshHomeState() {
    if (tab != MainActivity.Tab.HOME || form != null || isFinishing) return
    if (homeStateSig() != homeSig) render()
}

internal fun MainActivity.homeView(): View {
    val on = Status.read(this).state == Status.State.ON
    val s = settings
    pinned = homePinned()
    homeSig = homeStateSig()
    return homeBody(on, s)
}

/** Закреплённая шапка «Выходов» (п. 10 отзыва 02.12): режим, кнопка и что сейчас — видны всегда. */
internal fun MainActivity.homePinned(): View {
    val st = Status.read(this)
    val on = st.state == Status.State.ON
    val s = settings
    val pend = hasDraft()
    val state = control.state()
    if (state != null && state.has("always_on")) AlwaysOn.set(this, state.optBoolean("always_on"))
    val failing = state?.optJSONArray("failing")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
    val autosDown = state?.optJSONArray("autos_down")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
    autoNow = state?.optJSONObject("autos")?.let { o -> o.keys().asSequence().associateWith { o.optString(it) } } ?: emptyMap()
    val mainExit = if (s.mode.viaVpn) s.proxy(s.vpn) else null
    val mainAuto = if (s.mode.viaVpn) s.autoGroup(s.vpn) else null
    val badExit = when {
        !on || pend -> null
        mainExit != null && mainExit.title in failing -> mainExit.title
        mainAuto != null && mainAuto.autoId in autosDown -> "«${mainAuto.autoTitle}»: ни один сервер"
        s.mode == Mode.SELECTED -> failing.firstOrNull()
            ?: autosDown.firstNotNullOfOrNull { id -> s.autoGroup(id)?.let { "«${it.autoTitle}»: ни один сервер" } }
        else -> null
    }
    val error = st.state == Status.State.ERROR

    return vbox(10) {
        addView(hbox(8) {
            addView(modeButton(on), lp(0, dp(48), 1f))
            addView(powerButton(on, pend, error), LinearLayout.LayoutParams(WRAP_CONTENT, dp(48)))
        })
        homeStatus(this, s, st, on, pend, error, badExit, mainExit, mainAuto)
    }
}

private fun MainActivity.homeBody(on: Boolean, s: Settings): View {
    homeList = null
    homeSeg = null
    return page {
        Updater.pending(this@homeBody)?.let { upd ->
            addView(row({ open(MainActivity.Tab.SETTINGS) }) {
                background = pressable(shape(C.ACCENT_BG, 14, C.ACCENT_LINE), 14)
                addView(text("Доступна версия ${upd.name} — обновить в «Настройках»", 14f, C.ACCENT, bold = true), lp(0, WRAP_CONTENT, 1f))
                addView(icon(R.drawable.ic_chevron, C.ACCENT, 18))
            })
        }

        // Пока «Постоянный VPN» выключен, Android может закрыть VPN сам — одной строкой (п. 26 отзыва 02.12): нажатие —
        // настройка Android, «Скрыть» — больше не показывать здесь (состояние и дорога к ней — в «Настройках»).
        val plaque = if (on && AlwaysOn.known(this@homeBody) == false && !AlwaysOn.hintHidden(this@homeBody)) row({ openVpnSettings() }) {
            background = pressable(shape(C.WARN_BG, 12, C.WARN_LINE), 12)
            pad(12, 0, 4, 0)
            minimumHeight = dp(44)
            contentDescription = "Включите «Постоянный VPN» — тогда VPN включится сам после обновления. Открыть настройку Android"
            addView(text("Включите «Постоянный VPN»", 13f, C.WARN, bold = true, lines = 1), lp(0, WRAP_CONTENT, 1f))
            addView(icon(R.drawable.ic_external, C.WARN, 16))
            addView(text("Скрыть", 13f, C.WARN_SOFT, bold = true).apply {
                gravity = Gravity.CENTER
                minHeight = dp(40)
                pad(10, 0)
                background = pressable(ColorDrawable(0), 10)
                setOnClickListener { AlwaysOn.hideHint(this@homeBody); render() }
            })
        }.also { addView(it) } else null

        if (s.proxies.isEmpty()) {
            addView(soft("Добавить прокси", R.drawable.ic_plus) { pasteSheet() })
            addView(text("Прокси ещё нет. «Добавить прокси» — вставить список ссылок или ввести вручную.", 14f, C.MUTED))
            return@page
        }
        // Поиск, «Проверить все» и «Добавить прокси» — одной строкой; пока ищут — поле на всю строку (п. 26).
        val listBox = vbox()
        val actions = mutableListOf<View>()
        fun searching(has: Boolean) {
            val on2 = has || homeQuery.isNotEmpty()
            actions.forEach { it.visibility = if (on2) View.GONE else View.VISIBLE }
            plaque?.visibility = if (on2) View.GONE else View.VISIBLE
        }
        addView(hbox(6) {
            val field = searchField(homeQuery, "Имя, IP, страна", onFocus = { searching(it) }) {
                if (it != homeQuery) { homeQuery = it; exitRows(listBox, on) }
            }
            addView(field, lp(0, dp(44), 1f))
            actions += iconAction(R.drawable.ic_refresh, "Проверить все") {
                val q = homeQuery.trim().lowercase()
                val list = settings.proxies.filter { it.matches(q) && it.passes(homeFilter) }
                val checked = list.map { it.id }.toSet()
                val autos = settings.groups.filter { it.auto && it.proxies.any { p -> !p.gone && p.id in checked } }.map { it.id }.toSet()
                checkProxies(list) { if (autos.isNotEmpty()) autoAfterCheck(autos) }
            }
            actions += iconAction(R.drawable.ic_plus, "Добавить прокси") { pasteSheet() }
            actions.forEach { addView(it, LinearLayout.LayoutParams(dp(44), dp(44))) }
        })
        searching(false)
        addView(segmented(filterLabels(s), homeFilter) { i ->
            homeFilter = i; render()
        }.also { homeSeg = it })
        addView(card { addView(listBox) })
        homeList = listBox
        exitRows(listBox, on)
        addView(text(
            "Нажмите на прокси — он станет общим выходом (весь телефон в режимах «Всё через VPN…», приложения и сайты " +
                "«Через VPN» — в «Правилах»), применится кнопкой вверху. Долгое нажатие — проверить, изменить, удалить, одно " +
                "приложение через него. Прокси проверяются кнопкой и при включении. «Авто» (⋯ у группы → «Автовыбор») — лучший " +
                "сервер группы, с упавшего уходит сам; проверку по расписанию можно включить там же.",
            12f, C.MUTED))
    }
}


/** Под кнопкой: что будет после «Переключить» / что не так / через что идёт. */
private fun MainActivity.homeStatus(box: LinearLayout, s: Settings, st: Status.Info, on: Boolean, pend: Boolean, error: Boolean,
                                    badExit: String?, mainExit: Proxy?, mainAuto: Group?) = with(box) {
    // Что будет после «Переключить» / что не так / через что идёт.
    when {
        pend -> addView(hbox(10) {
            addView(vbox(2) {
                if (draftModeNow != s.mode) addView(text("${s.mode.title} → ${draftModeNow.title}", 13f, C.WARN, bold = true))
                if (draftVpnNow != s.vpn) addView(text("${s.exitTitle(s.vpn) ?: "нет выхода"} → ${s.exitTitle(draftVpnNow) ?: "нет выхода"}",
                    13f, C.WARN, bold = true))
                addView(text(if (on) "Применится, когда нажмёте «Переключить»" else "Применится, когда нажмёте «Включить»",
                    12f, C.MUTED))
            }, lp(0, WRAP_CONTENT, 1f))
            addView(plain("Отменить", C.MUTED) { cancelDraft() })
        })
        badExit != null -> addView(text(
            if (s.mode.viaVpn) "$badExit не отвечает — приложения через него без интернета. Нажмите на другой прокси ниже и «Переключить»."
            else "$badExit не отвечает — приложения через него без интернета. Выход приложения меняется в «Правилах».",
            13f, C.WARN))
        error -> addView(text(st.text, 13f, C.CHIP_TEXT))
        on && s.mode.viaVpn && mainExit == null && mainAuto == null -> addView(text("Выход не выбран — пока всё идёт напрямую. Нажмите на прокси ниже.", 13f, C.WARN_SOFT))
        on && s.mode == Mode.SELECTED && s.sites.isEmpty() && s.apps.none { it.target is Target.Via || it.target == Target.Block || it.target == Target.Vpn } ->
            addView(text("Приложения не выбраны — пока всё идёт напрямую. Выберите их в «Правилах».", 13f, C.WARN_SOFT))
        on && s.mode.viaVpn -> addView(text("Весь телефон через ${s.exitTitle(s.vpn)}" +
            (mainAuto?.let { g -> autoNow[g.autoId]?.let { s.proxy(it)?.title }?.let { " (сейчас $it)" } } ?: "") +
            if (s.mode == Mode.ALL) ", кроме исключений в «Правилах»" else "", 13f, C.MUTED))
        on -> addView(text("Через VPN — только приложения и сайты из «Правил»", 13f, C.MUTED))
        // Выключил не пользователь (VPN забрало другое приложение) — почему, до следующего включения.
        st.text.isNotEmpty() -> addView(text(st.text, 13f, C.WARN))
        else -> addView(text("Выключено — всё идёт напрямую", 13f, C.MUTED))
    }
    if (on && !pend && !error && st.text.isNotEmpty()) addView(text(st.text, 12f, C.WARN_SOFT))
}

/** Режим — выпадашка (название выбранного; список — с пояснениями, как меню режима на ПК). */
private fun MainActivity.modeButton(on: Boolean): View = hbox(8) {
    pad(14, 0)
    gravity = Gravity.CENTER_VERTICAL
    background = pressable(shape(C.SURFACE, 12, C.BORDER), 12)
    contentDescription = "Режим: ${draftModeNow.title}"
    addView(text(draftModeNow.title, 14f, bold = true, lines = 1), lp(0, WRAP_CONTENT, 1f))
    addView(icon(R.drawable.ic_down, C.MUTED, 18))
    setOnClickListener { modeMenu(this, on) }
}

private fun MainActivity.modeMenu(anchor: View, on: Boolean) {
    val pw = PopupWindow(this)
    val box = vbox(2) {
        pad(6)
        background = shape(0xFF1E2125.toInt(), 14, 0xFF2E3238.toInt())
    }
    Mode.entries.forEach { m ->
        val sel = m == draftModeNow
        box.addView(hbox(10) {
            pad(12, 8)
            minimumHeight = dp(56)
            background = pressable(shape(if (sel) C.SEG_ON else 0, 10), 10)
            addView(vbox(2) {
                addView(text(m.title, 15f, bold = true))
                addView(text(m.note, 12f, C.MUTED))
            }, lp(0, WRAP_CONTENT, 1f))
            if (sel) addView(icon(R.drawable.ic_check, C.ACCENT, 18))
            setOnClickListener {
                pw.dismiss()
                draftMode = if (m == settings.mode) null else m
                render()
            }
        })
    }
    pw.contentView = box
    pw.width = resources.displayMetrics.widthPixels - dp(40)
    pw.height = WRAP_CONTENT
    pw.isFocusable = true
    pw.isOutsideTouchable = true
    pw.setBackgroundDrawable(ColorDrawable(0))
    pw.elevation = dp(12).toFloat()
    pw.showAsDropDown(anchor, 0, dp(6))
}

/** «Выключено» / «Включено» / «Переключить» / «Ошибка — включить» — как кнопка справа вверху на ПК. */
private fun MainActivity.powerButton(on: Boolean, pend: Boolean, error: Boolean): View = hbox(8) {
    pad(14, 0)
    gravity = Gravity.CENTER
    val (bg, fg, label) = when {
        pend && on -> Triple(C.WARN, 0xFF241806.toInt(), "Переключить")
        pend -> Triple(C.ACCENT, C.ON_ACCENT, "Включить")
        on -> Triple(C.ACCENT, C.ON_ACCENT, "Включено")
        error -> Triple(0xFFA8432B.toInt(), C.TEXT, "Ошибка — включить")
        else -> Triple(C.SURFACE, C.CHIP_TEXT, "Выключено")
    }
    background = pressable(if (pend || on || error) shape(bg, 12) else shape(bg, 12, C.BORDER), 12)
    contentDescription = when {
        pend && on -> "Переключить"
        pend -> "Включить"
        on -> "Включено. Нажмите, чтобы выключить VPN"
        else -> "Выключено. Нажмите, чтобы включить VPN"
    }
    addView(icon(if (pend && on) R.drawable.ic_swap else R.drawable.ic_power, fg, 18))
    addView(text(label, 14f, fg, bold = true))
    setOnClickListener {
        when {
            pend && on -> applyDraft()
            on -> stopVpn()
            else -> {
                // «Включить»: сначала выбранное (если есть), потом VPN.
                if (pend) {
                    val s = settings.copy(mode = draftModeNow, vpn = draftVpnNow)
                    draftMode = null
                    draftVpn = null
                    save(s)
                }
                startVpn()
                render()
            }
        }
    }
}

/**
 * Список: «Часто используемые», «Назначенные» (через что идёт трафик в применённом режиме), затем группы; над
 * разделами подписки — её строка (срок, трафик, обновить, настройки; нажатие — свернуть/развернуть все её разделы).
 * Группы сворачиваются нажатием на заголовок (только вид; по умолчанию свёрнуты большие — больше 10 прокси — и
 * повторы разделов подписки); при поиске найденное показывается развёрнутым. Не больше 200 строк прокси сразу.
 * Строки запоминаются ([MainActivity.rowRefs]): ход проверки обновляет их на месте, экран не пересобирается.
 */
private fun MainActivity.exitRows(box: LinearLayout, on: Boolean, pm: PickMode? = null): Unit = with(box) {
    removeAllViews()
    // Ссылки на строки — только у «Выходов» (их ход проверки обновляет на месте); окно выбора их не трогает.
    if (pm == null) {
        rowRefs.clear()
        autoRefs.clear()
        rowBoxes.clear()
        subLines.clear()
    }
    val s = settings
    val q = (pm?.query ?: homeQuery).trim().lowercase()
    val filter = if (pm != null) 0 else homeFilter
    val filtering = q.isNotEmpty() || filter != 0
    // Окно выбора: выбрана одна группа (прокрутка групп сверху) — только она, развёрнутая.
    val only = pm?.group
    val open = filtering || only != null
    val uses = s.uses()
    fun shown(p: Proxy) = p.matches(q) && p.passes(filter)
    fun redraw() = exitRows(box, on, pm)
    var count = 0
    var found = 0
    // Не показано из-за предела строк (не из-за свёрнутых групп) — сказать и без поиска (критика 02.12).
    var cut = 0
    fun section(title: String, foldId: String, group: Group?, list: List<Proxy>, note: String = "", total: Int = list.size,
                check: (() -> Unit)? = null, body: (() -> Unit)? = null) {
        found += list.size
        if (count >= LIMIT) { cut += list.size; return }
        val folded = !open && Fold.folded(this@exitRows, foldId, group?.proxies?.size ?: total, group?.sameAs.orEmpty().isNotEmpty())
        if (childCount > 0) addView(divider())
        addView(hbox(4) {
            pad(10, 2, 4, 2)
            minimumHeight = dp(44)
            gravity = Gravity.CENTER_VERTICAL
            background = pressable(ColorDrawable(C.SURFACE2), 0)
            contentDescription = "$title, $total, " + if (folded) "свёрнута" else "развёрнута"
            addView(icon(R.drawable.ic_chevron, C.MUTED, 16).apply { rotation = if (folded) 0f else 90f })
            addView(vbox(1) {
                pad(4, 0, 0, 0)
                addView(text("$title · $total", 13f, C.CHIP_TEXT, bold = true, lines = 1))
                if (note.isNotEmpty()) addView(text(note, 11f, C.FAINT, lines = 1))
            }, lp(0, WRAP_CONTENT, 1f))
            setOnClickListener {
                if (!open) { Fold.set(this@exitRows, foldId, !folded); redraw() }
            }
            // ↻ — проверить только этот раздел (п. 5 отзыва 02.12). В окне выбора — без кнопок действий.
            if (check != null && pm == null) addView(headButton("Проверить «$title»") {
                addView(icon(R.drawable.ic_refresh, C.MUTED, 16), FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
                setOnClickListener { check() }
            }, LinearLayout.LayoutParams(dp(44), dp(40)))
            if (group != null && pm == null) addView(headButton("Группа «${group.name}»: действия") {
                addView(text("⋯", 18f, C.MUTED).apply { gravity = Gravity.CENTER }, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER))
                setOnClickListener { groupMenu(group) }
            }, LinearLayout.LayoutParams(dp(44), dp(40)))
        })
        // Свёрнута — только заголовок (и «Авто» группы тоже прячется — п. 7 отзыва 02.12).
        if (folded) return
        body?.invoke()
        if (group != null && group.auto && group.autoId !in uses && !filtering) {
            addView(divider())
            addView(autoRow(group, on, null, pm = pm))
        }
        for ((i, p) in list.withIndex()) {
            if (count >= LIMIT) { cut += list.size - i; return }
            addView(divider())
            addView(exitRow(p, on, uses[p.id], pm))
            count++
        }
    }
    // Окно выбора: текущий выход приложения или сайта, если его нет в «Назначенных» (правила сейчас не действуют).
    val cur = pm?.current?.takeIf { s.exitExists(it) && it !in uses }
    if (cur != null && !filtering && only == null) section("Сейчас", "pick-now", null, emptyList(), total = 1) {
        addView(divider())
        val g = s.autoGroup(cur)
        addView(if (g != null) autoRow(g, on, null, outside = true, pm = pm) else exitRow(s.proxy(cur)!!, on, null, pm))
    }
    // Часто используемые — топ-3 выходов за 30 дней: применённые кнопкой и выбранные для приложений и сайтов.
    if (!filtering && only == null) {
        // Без тех, что уже в «Назначенных», — один прокси не стоит на экране дважды.
        val often = Usage.top(this@exitRows).filter { s.exitExists(it) && it !in uses }.take(3)
        if (often.isNotEmpty()) section("Часто используемые", "often", null, emptyList(), total = often.size,
            check = { checkIds(often) }) {
            often.forEach { id ->
                addView(divider())
                val g = s.autoGroup(id)
                addView(if (g != null) autoRow(g, on, uses[id], outside = true, pm = pm) else exitRow(s.proxy(id)!!, on, uses[id], pm))
            }
        }
    }
    val top = uses.keys.mapNotNull { s.proxy(it) }.filter { shown(it) }
    val topAuto = if (filtering) emptyList() else uses.keys.mapNotNull { s.autoGroup(it) }
    if (only == null && (top.isNotEmpty() || topAuto.isNotEmpty())) {
        section("Назначенные", "assigned", null, top, total = top.size + topAuto.size, check = { checkIds(uses.keys) }) {
            topAuto.forEach { g ->
                addView(divider())
                addView(autoRow(g, on, uses[g.autoId], outside = true, pm = pm))
            }
        }
    }
    val headed = HashSet<String>()
    for (g in s.groups) {
        if (only != null && g.id != only) continue
        if (g.sub.isNotEmpty() && headed.add(g.sub)) s.subs.firstOrNull { it.id == g.sub }?.let { sub ->
            if (childCount > 0) addView(divider())
            addView(subRow(sub, pm) { redraw() })
        }
        // Назначенные стоят выше — в группе их нет (одна группа в окне выбора — все её серверы).
        val list = g.proxies.filter { (only != null || it.id !in uses) && shown(it) }
        if (list.isEmpty() && filtering) continue
        // Под названием группы — «Авто» и его расписание проверки (В19: «где пометка у группы, что авто включено?»).
        val note = listOfNotNull(
            if (g.sameAs.isNotEmpty()) "те же серверы, что «${s.groups.firstOrNull { it.sub == g.sub && it.section == g.sameAs }?.name ?: g.sameAs}»" else null,
            if (!g.auto) null else "Авто · " + g.autoCfg.text.replaceFirstChar { it.lowercase() }).joinToString(" · ")
        section(g.name, g.id, g, list, note, check = { checkGroup(g) })
    }
    // Подписка без групп (ещё не скачалась или ошибка) — её строка всё равно видна (в окне выбора — незачем).
    if (pm == null) for (sub in s.subs) if (sub.id !in headed) {
        if (childCount > 0) addView(divider())
        addView(subRow(sub, null) { redraw() })
    }
    if (found == 0 && filtering) addView(text("Ничего не найдено", 14f, C.MUTED).apply { pad(14, 14) })
    if (cut > 0) addView(text(if (filtering) "Показаны $count из ${count + cut} — уточните поиск"
        else "Показаны первые $count — ещё $cut не влезли, найдите их поиском", 13f, C.MUTED).apply { pad(14, 14) })
}

/**
 * Окно выбора выхода (В15 отзыва 02.12): тот же список, что на «Выходах» (часто используемые, назначенные, подписки,
 * группы с «Авто», сворачивание, проверка), но нажатие — выбрать; кнопок действий нет. current — выбранный сейчас.
 */
internal class PickMode(val current: String?, val query: String, val group: String?, val pick: (String) -> Unit)

/** Список выходов для окна выбора. */
internal fun MainActivity.pickRows(box: LinearLayout, pm: PickMode) = exitRows(box, vpnOn(), pm)

/** Кнопка-значок 44×44 в строке поиска «Выходов» (как «Добавить прокси» — акцентная рамка). */
private fun MainActivity.iconAction(res: Int, desc: String, onClick: () -> Unit): View = FrameLayout(this).apply {
    background = pressable(shape(C.ACCENT_BG, 12, C.ACCENT_LINE), 12)
    contentDescription = desc
    addView(icon(res, C.ACCENT, 18), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
    setOnClickListener { onClick() }
}

private fun MainActivity.headButton(desc: String, block: FrameLayout.() -> Unit): FrameLayout = FrameLayout(this).apply {
    contentDescription = desc
    background = pressable(ColorDrawable(0), 18)
    block()
}

/** Проверить выходы по id: прокси — сами, «Авто» — его группу целиком. */
internal fun MainActivity.checkIds(ids: Collection<String>) {
    val s = settings
    val autos = ids.mapNotNull { s.autoGroup(it)?.id }.toSet()
    checkProxies(ids.flatMap { id -> s.autoGroup(id)?.proxies ?: listOfNotNull(s.proxy(id)) }) { autoAfterCheck(autos) }
}

/**
 * Строка подписки: название, срок и трафик / ошибка, «Обновить», «Настройки». Нажатие на строку — свернуть или
 * развернуть все её разделы разом (п. 19 отзыва 02.12; на ПК — так же в боковой панели).
 */
private fun MainActivity.subRow(sub: Subscription, pm: PickMode?, redraw: () -> Unit): View = hbox(6) {
    val groups = settings.groups.filter { it.sub == sub.id }
    val allFolded = groups.isNotEmpty() && groups.all { Fold.folded(this@subRow, it.id, it.proxies.size, it.sameAs.isNotEmpty()) }
    pad(10, 8, 4, 8)
    gravity = Gravity.CENTER_VERTICAL
    background = pressable(ColorDrawable(C.ACCENT_BG), 0)
    if (groups.isNotEmpty()) {
        addView(icon(R.drawable.ic_chevron, C.MUTED, 16).apply { rotation = if (allFolded) 0f else 90f })
        contentDescription = "Подписка «${sub.title}», " + if (allFolded) "свёрнута" else "развёрнута"
        setOnClickListener {
            groups.forEach { Fold.set(this@subRow, it.id, !allFolded) }
            redraw()
        }
    }
    addView(vbox(2) {
        pad(4, 0, 0, 0)
        addView(text("Подписка «${sub.title}»", 14f, C.TEXT, bold = true, lines = 1))
        val busy = sub.id in subsUpdating
        val line = when {
            busy -> "обновление…"
            sub.error.isNotEmpty() -> sub.error
            sub.updated == 0L -> "ещё не загружена"
            else -> subLine(sub)
        }
        addView(text(line, 12f, if (sub.error.isNotEmpty() && !busy) C.WARN else C.MUTED, lines = 2).also { if (pm == null) subLines[sub.id] = it })
        // Явная кнопка (В9 отзыва 02.12: нажатие на строку подписки никто не находит).
        if (groups.isNotEmpty()) addView(text(if (allFolded) "Развернуть все разделы" else "Свернуть все разделы", 13f, C.ACCENT, bold = true).apply {
            setPadding(0, dp(6), dp(12), dp(4))
            setOnClickListener {
                groups.forEach { Fold.set(this@subRow, it.id, !allFolded) }
                redraw()
            }
        })
    }, lp(0, WRAP_CONTENT, 1f))
    if (pm != null) return@hbox
    addView(FrameLayout(context).apply {
        contentDescription = "Обновить подписку"
        background = pressable(ColorDrawable(0), 22)
        addView(icon(R.drawable.ic_refresh, C.ACCENT, 18), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
        setOnClickListener { updateSub(sub.id, manual = true) }
    }, LinearLayout.LayoutParams(dp(44), dp(44)))
    addView(FrameLayout(context).apply {
        contentDescription = "Настройки подписки"
        background = pressable(ColorDrawable(0), 22)
        addView(icon(R.drawable.ic_sliders, C.MUTED, 18), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
        setOnClickListener { form = { subFormView(sub) }; render() }
    }, LinearLayout.LayoutParams(dp(44), dp(44)))
}

/** «до 23.03.2027 · 431 ГБ из ∞ · обновлено 12:40». */
internal fun subLine(sub: Subscription): String {
    val parts = mutableListOf<String>()
    if (sub.info.expire > 0) parts += "до " + java.text.SimpleDateFormat("dd.MM.yyyy", java.util.Locale.ROOT)
        .format(java.util.Date(sub.info.expire * 1000))
    val used = sub.info.upload + sub.info.download
    if (used > 0 || sub.info.total > 0) parts += gb(used) + if (sub.info.total > 0) " из ${gb(sub.info.total)}" else ""
    if (sub.updated > 0) parts += "обновлено " + java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.ROOT)
        .format(java.util.Date(sub.updated * 1000))
    return parts.joinToString(" · ")
}

private fun gb(b: Long): String = if (b >= 1L shl 30) "%.0f ГБ".format(b / 1073741824.0) else "%.0f МБ".format(b / 1048576.0)

/** Обновить подписку (не в главном потоке); ошибка — старые серверы остаются, у подписки видна ошибка. */
internal fun MainActivity.updateSub(id: String, manual: Boolean) {
    if (id in subsUpdating) return
    val sub = settings.subs.firstOrNull { it.id == id } ?: return
    subsUpdating += id
    // «обновление…» — на месте, в строке подписки (экран не пересобирается; на других вкладках — ничего).
    subLines[id]?.let { it.text = "обновление…"; it.setTextColor(C.MUTED) }
    Thread {
        val now = System.currentTimeMillis() / 1000
        val res = runCatching { Subs.fetch(sub) }
        ui.post {
            subsUpdating -= id
            val cur = settings
            if (cur.subs.none { it.id == id }) return@post
            res.onSuccess { f ->
                val (next, m) = Subs.merge(cur, id, f, now)
                // Перечитать в VPN: сменил провайдер сервер выхода — туннель переподнимется; иначе не трогается.
                save(next)
                GoneAsk.add(this, m.newlyGone)
                Journal.add(this, false, "Подписка «${next.subs.first { it.id == id }.title}»: серверов ${m.servers}" +
                    (if (m.added > 0) ", новых ${m.added}" else "") + (if (m.changed > 0) ", изменилось ${m.changed}" else "") +
                    (if (m.gone > 0) ", пропало (оставлены — на них правила) ${m.gone}" else ""))
                if (manual) toast("Подписка обновлена: серверов ${m.servers}")
                // Проверка после обновления (В19): только разделы, чьё «Авто» выбрано (решение пользователя 02.12: не
                // все серверы подписки); засчитывается им как проверка по расписанию.
                val ns = next.subs.first { it.id == id }
                val used = next.usedAutos().filter { it.sub == id }.map { it.id }
                if (ns.checkAfter && used.isNotEmpty()) checkGroups(used, light = ns.autoCfg.light, quiet = true)
                if (m.newlyGone.isNotEmpty()) askGone()
            }.onFailure { e ->
                val err = e.message ?: e.javaClass.simpleName
                save(cur.copy(subs = cur.subs.map { if (it.id == id) it.copy(tried = now, error = err) else it }), reload = false)
                Journal.add(this, true, "Подписка «${sub.title}»: $err")
                if (manual) toast("Подписка: $err")
            }
            // Серверы могли смениться: на «Выходах» — только список (прокрутка и шапка на месте); открыты настройки
            // этой подписки — они; другие вкладки не трогаются.
            if (isFinishing) return@post
            when {
                form != null -> if (manual) render()
                tab == MainActivity.Tab.HOME -> {
                    refreshFilterLabels()
                    homeList?.let { exitRows(it, vpnOn()) } ?: render()
                    renderPinned()
                }
            }
        }
    }.start()
}

/** Окно открыто: подписки, у которых подошёл срок (закрыто — их обновляет служба VPN, пока VPN включён). */
internal fun MainActivity.updateDueSubs() {
    val now = System.currentTimeMillis() / 1000
    settings.subs.forEach { s -> s.due()?.let { if (it <= now) updateSub(s.id, manual = false) } }
}

private const val LIMIT = 200

/** Ссылки на строку прокси на экране: ход проверки меняет точку и строку проверки на месте. */
/** row и tail — строка целиком и хвост её описания для TalkBack: описание обновляется вместе с текстом. */
internal class RowRef(val dot: View, val line: TextView, val row: View, val tail: String)

/** Цвет точки прокси: проверяется / не проверялся / отвечает / нет. */
private fun MainActivity.dotColor(p: Proxy): Int = when {
    p.id in checking -> C.MUTED
    p.check == null -> C.GREY_DOT
    p.check.ok -> C.ACCENT
    else -> C.BAD
}

/** Строка под названием: проверка (общий выход — с пометкой). */
private fun MainActivity.rowLine(p: Proxy, general: Boolean): String =
    if (p.gone) "нет в подписке — выберите другой" else (if (general) "общий выход · " else "") + checkLine(p)

/**
 * Где используется выход (п. 2 отзыва 02.12, «чтобы чётко понимать, откуда ты ходишь в интернет»): VPN включён —
 * зелёная полоса слева и «● через него: …» зелёным; выключен — «назначен: …» серым.
 */
private fun MainActivity.useLine(use: List<Use>, live: Boolean): TextView =
    text((if (live) "● через него: " else "назначен: ") + useText(use), 12f, if (live) C.ACCENT else C.MUTED, bold = live, lines = 1)

private fun MainActivity.activeBar(live: Boolean): View = View(this).apply {
    setBackgroundColor(if (live) C.ACCENT else 0)
    layoutParams = LinearLayout.LayoutParams(dp(3), MATCH_PARENT)
}

private fun MainActivity.exitRow(p: Proxy, on: Boolean, use: List<Use>?, pm: PickMode? = null): View {
    val s = settings
    val live = on && use != null
    val general = use == null && s.vpn == p.id
    val isNext = pm == null && hasDraft() && draftVpnNow == p.id && s.vpn != p.id
    return hbox(0) {
        setBackgroundColor(if (isNext) NEXT_BG else 0)
        if (pm == null) rowBoxes.getOrPut(p.id) { mutableListOf() } += this
        addView(activeBar(live))
        addView(hbox(12) {
            pad(11, 4, 0, 4)
            minimumHeight = dp(52)
            background = pressable(ColorDrawable(0), 0)
            val dot = dot(dotColor(p))
            addView(dot)
            val line = text(rowLine(p, general), 12f, if (p.gone || p.check?.ok == false) C.WARN else C.MUTED, lines = 1)
            addView(vbox(3) {
                addView(hbox(6) {
                    addView(text(p.title, 15f, bold = true, lines = 1))
                    addView(pill(p.kind.typeName))
                    if (!p.udp) addView(pill("без UDP", C.WARN, C.WARN_BG))
                })
                addView(line)
                if (use != null) addView(useLine(use, live))
            }, lp(0, WRAP_CONTENT, 1f))
            val tail = use?.let { ", " + (if (live) "через него: " else "назначен: ") + useText(it) } ?: ""
            if (pm == null) rowRefs.getOrPut(p.id) { mutableListOf() } += RowRef(dot, line, this, tail)
            contentDescription = "${p.title}, ${checkLine(p)}$tail"
            if (pm != null) setOnClickListener { if (p.gone) toast("Этого сервера больше нет в подписке") else pm.pick(p.id) }
            else {
                setOnClickListener { pickExit(p) }
                setOnLongClickListener { useSheet(p); true }
            }
        }, lp(0, WRAP_CONTENT, 1f))
        if (pm != null) { pickMark(this, pm.current == p.id); return@hbox }
        addView(FrameLayout(context).apply {
            contentDescription = "Проверить ${p.title}"
            background = pressable(ColorDrawable(0), 22)
            addView(icon(R.drawable.ic_refresh, C.MUTED, 18), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
            setOnClickListener { checkProxies(listOf(p)) }
        }, LinearLayout.LayoutParams(dp(44), dp(44)).apply { gravity = Gravity.CENTER_VERTICAL; marginEnd = dp(4) })
    }
}

/** Ход проверки — на месте: точки и строки проверки у видимых строк, без пересборки экрана. */
internal fun MainActivity.refreshRows() {
    if (tab != MainActivity.Tab.HOME || form != null) return
    val s = settings
    val used = s.uses()
    for ((id, refs) in rowRefs) {
        val p = s.proxy(id) ?: continue
        val general = s.vpn == id && id !in used
        for (r in refs) {
            ((r.dot.background) as? android.graphics.drawable.GradientDrawable)?.setColor(dotColor(p))
            r.line.text = rowLine(p, general)
            r.line.setTextColor(if (p.gone || p.check?.ok == false) C.WARN else C.MUTED)
            r.row.contentDescription = "${p.title}, ${checkLine(p)}${r.tail}"
        }
    }
    for ((gid, lines) in autoRefs) s.groups.firstOrNull { it.id == gid }?.let { g ->
        val general = s.vpn == g.autoId && g.autoId !in used
        lines.forEach { (line, outside) ->
            line.text = autoStatus(g, general, outside)
            // Описание строки «Авто» (TalkBack) — вместе с текстом: строка → vbox → нажимаемая часть.
            (line.parent?.parent as? View)?.contentDescription = "${g.autoTitle}: лучший из группы «${g.name}», ${line.text}"
        }
    }
}

/**
 * Нажатие на прокси — отметить его общим выходом (в любом режиме: весь телефон в «Всё через VPN…», приложения и
 * сайты «Через VPN»); применяет только кнопка («Переключить» / «Включить»).
 */
private fun MainActivity.pickExit(p: Proxy) {
    if (p.gone) { goneDialog(p); return }
    pickDraft(p.id)
}

/**
 * Серверы, пропавшие из подписки, а на них правила или общий выход (В17): спросить, что с ними делать — один раз
 * за запуск окна; не решили — сервер остаётся серым «нет в подписке», нажатие на него спросит снова.
 */
internal fun MainActivity.askGone() {
    val s = settings
    val refs = s.referencedIds()
    GoneAsk.list(this).forEach { id -> if (!s.isGone(id) || id !in refs) GoneAsk.remove(this, id) }
    if (goneOpen) return
    val id = GoneAsk.list(this).firstOrNull { it !in goneAsked } ?: return
    goneAsked += id
    s.proxy(id)?.let { goneDialog(it) } ?: s.autoGroup(id)?.let { goneSectionDialog(it) }
}

/** Пропал из подписки: сервер — «нет в подписке»; «Авто» — весь его раздел пропал. */
private fun Settings.isGone(id: String): Boolean =
    proxy(id)?.gone ?: autoGroup(id)?.let { g -> g.sub.isNotEmpty() && g.proxies.isNotEmpty() && g.proxies.all { it.gone } } ?: false

/** Раздел подписки пропал целиком, а на его «Авто» правила (критика 02.12, №11): другой выход или «Без правила». */
internal fun MainActivity.goneSectionDialog(g: Group) {
    val s = settings
    val uses = buildList {
        if (s.vpn == g.autoId) add(Use.Phone)
        s.apps.filter { (it.target as? Target.Via)?.proxyId == g.autoId }.forEach { add(Use.App(it.pkg)) }
        s.sites.filter { (it.target as? Target.Via)?.proxyId == g.autoId }.forEach { add(Use.Site(it.pattern)) }
    }
    var dialog: android.app.Dialog? = null
    fun done(to: String?) {
        save(settings.moveExit(g.autoId, to).let { n -> n.groups.firstOrNull { it.id == g.id }?.let(n::withoutGroup) ?: n })
        GoneAsk.remove(this, g.autoId)
        if (GoneAsk.list(this).isEmpty()) runCatching {
            getSystemService(android.app.NotificationManager::class.java).cancel(TunnelService.NOTE_GONE)
        }
        render()
        ui.post { askGone() }
    }
    val box = vbox(12) {
        addView(text("Раздела «${g.name}» больше нет в подписке «${s.subs.firstOrNull { it.id == g.sub }?.title ?: ""}». " +
            "Через его «Авто»: ${if (uses.isEmpty()) "ничего" else useText(uses)}. Пока не решите, эти приложения без " +
            "интернета (серверов нет), напрямую ничего не идёт.", 13f, C.MUTED))
        addView(vbox {
            background = shape(C.BG, 14, C.BORDER)
            clipToOutline = true
            addView(goneAct("Выбрать другой выход", "прокси, сервер или «Авто» любой группы", { dialog }) {
                exitPicker("Вместо «${g.autoTitle}»", null, proxiesOnly = true) { t ->
                    val to = (t as? Target.Via)?.proxyId
                    if (to != null) done(to)
                }
            })
            addView(divider())
            addView(goneAct("Без правила", "приложения пойдут как остальные; правила сайтов удалятся; общий выход — не выбран", { dialog }) { done(null) })
        })
    }
    goneOpen = true
    dialog = sheet("Раздел «${g.name}» пропал из подписки", box).apply { setOnDismissListener { goneOpen = false } }
}

private fun MainActivity.goneAct(title: String, note: String, dialog: () -> android.app.Dialog?, action: () -> Unit) = hbox(12) {
    pad(14, 8)
    minimumHeight = dp(52)
    background = pressable(ColorDrawable(0), 0)
    addView(vbox(2) {
        addView(text(title, 15f, bold = true, lines = 2))
        if (note.isNotEmpty()) addView(text(note, 12f, C.MUTED, lines = 2))
    }, lp(0, WRAP_CONTENT, 1f))
    addView(icon(R.drawable.ic_chevron, 0xFF6E747C.toInt(), 18))
    setOnClickListener { dialog()?.dismiss(); action() }
}

/** Что делать с правилами на пропавший сервер: «Авто» его раздела, другой выход или «Без правила». */
internal fun MainActivity.goneDialog(p: Proxy) {
    val s = settings
    val g = s.groupOf(p.id)
    val uses = buildList {
        if (s.vpn == p.id) add(Use.Phone)
        s.apps.filter { (it.target as? Target.Via)?.proxyId == p.id }.forEach { add(Use.App(it.pkg)) }
        s.sites.filter { (it.target as? Target.Via)?.proxyId == p.id }.forEach { add(Use.Site(it.pattern)) }
    }
    var dialog: android.app.Dialog? = null
    fun done(to: String?, base: Settings = settings) {
        var n = base.moveExit(p.id, to)
        n = n.withoutProxy(p.id)
        save(n)
        GoneAsk.remove(this, p.id)
        if (GoneAsk.list(this).isEmpty()) runCatching {
            getSystemService(android.app.NotificationManager::class.java).cancel(TunnelService.NOTE_GONE)
        }
        if (draftVpn == p.id) draftVpn = null
        render()
        ui.post { askGone() }
    }
    fun act(title: String, note: String, action: () -> Unit) = hbox(12) {
        pad(14, 8)
        minimumHeight = dp(52)
        background = pressable(ColorDrawable(0), 0)
        addView(vbox(2) {
            addView(text(title, 15f, bold = true, lines = 2))
            if (note.isNotEmpty()) addView(text(note, 12f, C.MUTED, lines = 2))
        }, lp(0, WRAP_CONTENT, 1f))
        addView(icon(R.drawable.ic_chevron, 0xFF6E747C.toInt(), 18))
        setOnClickListener { dialog?.dismiss(); action() }
    }
    val live = g?.proxies?.any { !it.gone } == true
    val box = vbox(12) {
        addView(text("Его больше нет в подписке «${s.subs.firstOrNull { it.id == g?.sub }?.title ?: ""}». " +
            "Через него: ${if (uses.isEmpty()) "ничего" else useText(uses)}. Пока не решите, правила остаются на нём " +
            "(серый, «нет в подписке»), а он, скорее всего, уже не работает.", 13f, C.MUTED))
        addView(vbox {
            background = shape(C.BG, 14, C.BORDER)
            clipToOutline = true
            if (g != null && live) {
                addView(act("На «Авто» раздела «${g.name}»", if (g.auto) "лучший сервер раздела" else "включит «Авто» в разделе") {
                    val base = settings.copy(groups = settings.groups.map { if (it.id == g.id) it.copy(auto = true) else it })
                    done(g.autoId, base)
                })
                addView(divider())
            }
            addView(act("Выбрать другой выход", "прокси, сервер или «Авто» любой группы") {
                exitPicker("Вместо «${p.title}»", null, proxiesOnly = true) { t ->
                    val to = (t as? Target.Via)?.proxyId
                    if (to != null) done(to)
                }
            })
            addView(divider())
            addView(act("Без правила", "приложения пойдут как остальные; правила сайтов удалятся; общий выход — не выбран") { done(null) })
        })
    }
    goneOpen = true
    dialog = sheet("«${p.title}» пропал из подписки", box).apply { setOnDismissListener { goneOpen = false } }
}

/** Цвет строки выхода, выбранного до «Переключить». */
private const val NEXT_BG = 0xFF2A2213.toInt()

/**
 * Выбор выхода до кнопки — на месте (п. 8 отзыва 02.12: раньше экран собирался заново и всё мерцало): подсветка
 * строк и шапка. Выбрали из поиска — поиск очищается, клавиатура прячется (п. 21 — как в «Правилах»).
 */
internal fun MainActivity.pickDraft(id: String) {
    draftVpn = if (id == settings.vpn) null else id
    hideKeyboard()
    if (homeQuery.isNotEmpty()) {
        homeQuery = ""
        render()
        return
    }
    val s = settings
    val pend = hasDraft()
    for ((rid, boxes) in rowBoxes) {
        val next = pend && draftVpnNow == rid && s.vpn != rid
        boxes.forEach { it.setBackgroundColor(if (next) NEXT_BG else 0) }
    }
    renderPinned()
}

internal fun MainActivity.groupMenu(g: Group) {
    if (g.sub.isNotEmpty()) { subGroupMenu(g); return }
    android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
        .setTitle(g.name)
        .setItems(arrayOf("Проверить группу", "Настройки группы и «Авто»", if (g.auto) "Автовыбор: выключить" else "Автовыбор: включить",
            "Переименовать", "Удалить группу")) { _, which ->
            when (which) {
                0 -> checkGroup(g)
                1 -> { form = { groupFormView(g) }; render() }
                2 -> toggleAuto(g)
                3 -> ask("Название группы", g.name, "Сохранить") { n ->
                    if (n.isNotEmpty()) {
                        save(settings.copy(groups = settings.groups.map { if (it.id == g.id) it.copy(name = n) else it }))
                        render()
                    }
                }
                else -> confirm("Удалить «${g.name}»?", "Удалятся и прокси в ней (${g.proxies.size}); правила на них станут «Без правила».", "Удалить") {
                    save(settings.withoutGroup(g))
                    render()
                }
            }
        }.show()
}

/** Раздел подписки: проверить, переименовать (обновление имя не трогает), не брать раздел. */
private fun MainActivity.subGroupMenu(g: Group) {
    val autoLocked = g.auto && settings.subs.any { it.id == g.sub && it.autoAll }
    val items = listOf(
        "Проверить группу" to "",
        "Настройки группы и «Авто»" to "",
        (if (g.auto) "Автовыбор: выключить" else "Автовыбор: включить") to
            if (autoLocked) "задано подпиской: «Авто» во всех разделах" else "",
        "Переименовать" to "",
        "Обновить подписку" to "",
        "Не брать этот раздел" to "",
    )
    val adapter = object : android.widget.BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(i: Int) = items[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, convertView: View?, parent: android.view.ViewGroup?): View {
            val (title, note) = items[i]
            val dim = i == 2 && autoLocked
            return vbox(2) {
                pad(24, 12, 24, 12)
                minimumHeight = dp(48)
                gravity = Gravity.CENTER_VERTICAL
                alpha = if (dim) 0.45f else 1f
                addView(text(title, 15f, C.TEXT))
                if (note.isNotEmpty()) addView(text(note, 12f, C.MUTED))
            }
        }
    }
    android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
        .setTitle(g.name)
        .setAdapter(adapter) { _, which ->
            when (which) {
                0 -> checkGroup(g)
                1 -> { form = { groupFormView(g) }; render() }
                2 -> if (autoLocked) toast("У подписки «Авто» во всех разделах — выключается в настройках подписки")
                    else toggleAuto(g)
                3 -> ask("Название группы", g.name, "Сохранить") { n ->
                    if (n.isNotEmpty()) {
                        save(settings.copy(groups = settings.groups.map { if (it.id == g.id) it.copy(name = n) else it }))
                        render()
                    }
                }
                4 -> updateSub(g.sub, manual = true)
                else -> confirm("Не брать «${g.name}»?", "Раздел уберётся и не вернётся при обновлении (вернуть — в настройках " +
                    "подписки). Правила на его серверы станут «Без правила».", "Убрать") {
                    var s = settings.withoutGroup(g)
                    s = s.copy(subs = s.subs.map { if (it.id == g.sub) it.copy(off = (it.off + g.section).distinct()) else it })
                    save(s)
                    render()
                }
            }
        }.show()
}

/** Строка под «Авто»: [общий выход ·] [подписка, если вне группы ·] сейчас … */
private fun MainActivity.autoStatus(g: Group, general: Boolean, outside: Boolean): String {
    val from = if (outside && g.sub.isNotEmpty()) settings.subs.firstOrNull { it.id == g.sub }?.title?.takeIf { it.isNotEmpty() } else null
    return listOfNotNull(if (general) "общий выход" else null, from, autoLine(g)).joinToString(" · ")
}

/** «сейчас Германия-3 · 120 мс» / «проверка группы…». */
private fun MainActivity.autoLine(g: Group): String {
    val s = settings
    val nowId = autoNow[g.autoId] ?: g.autoCandidates().firstOrNull()?.id
    val now = s.proxy(nowId)
    return when {
        g.proxies.any { it.id in checking } -> "проверка группы…"
        now == null -> "в группе нет серверов"
        now.check?.ok == true -> "сейчас ${now.title} · ${now.check.ms} мс"
        now.check != null -> "сейчас ${now.title} · не ответил при проверке"
        else -> "сейчас ${now.title} · проверится при включении"
    }
}

/**
 * «Авто — лучший из группы»: сейчас (у службы) / лучший по последней проверке. Выбор — как прокси: до кнопки.
 * Вне своей группы («Назначенные», «Часто используемые») — с именем группы, иначе непонятно, откуда (п. 18).
 */
private fun MainActivity.autoRow(g: Group, on: Boolean, use: List<Use>?, outside: Boolean = false, pm: PickMode? = null): View {
    val s = settings
    // Раздел пропал из подписки — через это «Авто» блок (E5 03.12: в «Назначенных» было зелёное «● через него»).
    val gone = s.isGone(g.autoId)
    val live = on && use != null && !gone
    val general = use == null && s.vpn == g.autoId
    val isNext = pm == null && hasDraft() && draftVpnNow == g.autoId && s.vpn != g.autoId
    val title = if (outside || g.autoName.isNotEmpty()) g.autoTitle else "Авто — лучший из группы"
    val line = if (gone) text("нет в подписке — выберите другой", 12f, C.WARN, lines = 1)
        else text(autoStatus(g, general, outside), 12f, C.MUTED, lines = 1)
    if (pm == null && !gone) autoRefs.getOrPut(g.id) { mutableListOf() } += line to outside
    return hbox(0) {
        setBackgroundColor(if (isNext) NEXT_BG else 0)
        if (pm == null) rowBoxes.getOrPut(g.autoId) { mutableListOf() } += this
        addView(activeBar(live))
        // ⟳ слева — кнопка «проверить группу» (В10: «как обновить «Авто»?» — оно выбирает по последней проверке).
        addView(FrameLayout(context).apply {
            contentDescription = "Проверить группу «${g.name}»"
            if (pm == null) {
                background = pressable(ColorDrawable(0), 22)
                setOnClickListener { checkGroup(g) }
            }
            addView(icon(R.drawable.ic_refresh, C.ACCENT, 18), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
        }, LinearLayout.LayoutParams(dp(44), dp(52)).apply { gravity = Gravity.CENTER_VERTICAL })
        addView(hbox(12) {
            pad(0, 6, 14, 6)
            minimumHeight = dp(52)
            background = pressable(ColorDrawable(0), 0)
            addView(vbox(3) {
                addView(text(title, 15f, bold = true, lines = 1))
                addView(line)
                if (use != null) addView(if (gone && on) text("блок: " + useText(use), 12f, C.WARN, lines = 1) else useLine(use, live))
            }, lp(0, WRAP_CONTENT, 1f))
            contentDescription = "${g.autoTitle}: лучший из группы «${g.name}», ${line.text}"
            if (pm != null) setOnClickListener { if (gone || settings.isGone(g.autoId)) toast("Этого раздела больше нет в подписке") else pm.pick(g.autoId) }
            else {
                setOnClickListener { if (settings.isGone(g.autoId)) goneSectionDialog(g) else pickDraft(g.autoId) }
                // Долгое нажатие — где бы «Авто» ни стояло (группа, «Часто используемые», «Назначенные»): В7.
                setOnLongClickListener { autoMenu(g); true }
            }
        }, lp(0, WRAP_CONTENT, 1f))
        if (pm != null) pickMark(this, pm.current == g.autoId)
    }
}

/** Окно выбора: у выбранного сейчас — галочка справа. */
private fun MainActivity.pickMark(row: LinearLayout, on: Boolean) {
    row.addView(FrameLayout(this).apply {
        if (on) addView(icon(R.drawable.ic_check, C.ACCENT, 18), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
    }, LinearLayout.LayoutParams(dp(40), dp(44)).apply { gravity = Gravity.CENTER_VERTICAL; marginEnd = dp(4) })
}

/** Долгое нажатие на «Авто»: переименовать именно его и проверить группу (В7, В10 отзыва 02.12). */
internal fun MainActivity.autoMenu(g: Group) {
    android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
        .setTitle(g.autoTitle)
        .setItems(arrayOf("Переименовать", "Проверить группу «${g.name}»", g.autoCfg.text)) { _, which ->
            when (which) {
                0 -> ask("Название «Авто» (пусто — по группе)", g.autoName.ifEmpty { g.autoTitle }, "Сохранить") { n ->
                    val name = if (n == g.copy(autoName = "").autoTitle) "" else n
                    save(settings.copy(groups = settings.groups.map { if (it.id == g.id) it.copy(autoName = name) else it }))
                    render()
                }
                1 -> checkGroup(g)
                else -> { form = { groupFormView(g) }; render() }
            }
        }.show()
}

/** Включить / выключить «Автовыбор» у группы (выключение убирает её «Авто» из правил — они станут «Без правила»). */
private fun MainActivity.toggleAuto(g: Group) {
    if (!g.auto) {
        save(settings.copy(groups = settings.groups.map { if (it.id == g.id) it.copy(auto = true) else it }), reload = false)
        render()
        return
    }
    val used = g.autoId in settings.referencedIds()
    fun off() {
        val s = settings.withoutProxy(g.autoId)
        save(s.copy(groups = s.groups.map { if (it.id == g.id) it.copy(auto = false, autoCfg = it.autoCfg.copy(check = false)) else it }))
        if (draftVpn == g.autoId) draftVpn = null
        render()
    }
    if (used) confirm("Выключить «Авто» группы «${g.name}»?", "Оно сейчас выбрано: правила на него станут «Без правила».", "Выключить") { off() }
    else off()
}

/** Настройки VPN Android: оттуда «⚙ у Shuntway → Постоянный VPN» (на сам переключатель Android приложение не пускает). */
internal fun MainActivity.openVpnSettings() {
    runCatching { startActivity(android.content.Intent(android.provider.Settings.ACTION_VPN_SETTINGS)) }
        .onFailure { toast("Откройте: Настройки → Сеть → VPN") }
}
