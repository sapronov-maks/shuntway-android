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
    val s = settings.copy(mode = draftModeNow, vpn = draftVpnNow)
    draftMode = null
    draftVpn = null
    save(s)
    if (s.mode.viaVpn) Usage.add(this, s.vpn)
    checkActive()
    render()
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
        Target.Vpn -> if (mode.viaVpn) null else vpn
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

/** «весь телефон», «Telegram, Claude», «сайт example.org»; больше трёх — «и ещё N». */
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
 */
internal fun MainActivity.checkActive(onlyUnchecked: Boolean = false) {
    val list = settings.usedProxies().filter { !onlyUnchecked || it.check == null }
    if (list.isEmpty()) return
    // После проверки — у групп с «Авто» лучший сервер в начало; VPN перечитает и сменит сервер на ходу, туннель
    // не пересобирается (кроме случая, когда сменился сам набор кандидатов).
    checkProxies(list, quiet = true) {
        val used = settings.uses().keys
        var changed = false
        val groups = settings.groups.map { g ->
            if (!g.auto || g.autoId !in used) return@map g
            val best = g.copy(autoPick = "").autoCandidates().firstOrNull { it.check?.ok == true }?.id ?: return@map g
            if (best == g.autoPick) g else { changed = true; g.copy(autoPick = best) }
        }
        if (changed) save(settings.copy(groups = groups))
    }
}

/** Строка проверки прокси: IP · страна · отклик / не отвечает / не проверялся. */
internal fun MainActivity.checkLine(p: Proxy): String {
    if (p.id in checking) return "проверка…"
    val c = p.check
    return when {
        c == null -> if (p.kind.core) "через Xray · не проверялся" else "${p.kind.address}:${p.kind.port} · не проверялся"
        !c.ok -> "не отвечает · ${c.at}"
        else -> listOf(c.ip, Checker.country(c.country), "${c.ms} мс").filter { it.isNotEmpty() }.joinToString(" · ")
    }
}

private fun Proxy.matches(q: String): Boolean {
    if (q.isEmpty()) return true
    val c = check
    return listOf(title, kind.address, kind.typeName, c?.ip.orEmpty(), c?.country.orEmpty(),
        Checker.country(c?.country.orEmpty())).any { it.lowercase().contains(q) }
}

/** Фильтр «Все / Отвечают / Не отвечают». */
private fun Proxy.passes(filter: Int): Boolean = when (filter) {
    1 -> check?.ok == true
    2 -> check?.ok == false
    else -> true
}

internal fun MainActivity.homeView(): View {
    val st = Status.read(this)
    val on = st.state == Status.State.ON
    val s = settings
    val pend = hasDraft()
    val state = control.state()
    if (state != null && state.has("always_on")) AlwaysOn.set(this, state.optBoolean("always_on"), state.optBoolean("lockdown"))
    val failing = state?.optJSONArray("failing")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
    val autosDown = state?.optJSONArray("autos_down")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
    autoNow = state?.optJSONObject("autos")?.let { o -> o.keys().asSequence().associateWith { o.optString(it) } } ?: emptyMap()
    val mainExit = if (s.mode.viaVpn) s.proxy(s.vpn) else null
    val mainAuto = if (s.mode.viaVpn) s.autoGroup(s.vpn) else null
    val badExit = when {
        !on || pend -> null
        mainExit != null && mainExit.title in failing -> mainExit.title
        mainAuto != null && mainAuto.autoId in autosDown -> "«Авто — ${mainAuto.name}»: ни один сервер"
        s.mode == Mode.SELECTED -> failing.firstOrNull()
            ?: autosDown.firstNotNullOfOrNull { id -> s.autoGroup(id)?.let { "«Авто — ${it.name}»: ни один сервер" } }
        else -> null
    }
    val error = st.state == Status.State.ERROR

    // Шапка закреплена над прокруткой (п. 10 отзыва 02.12): режим, кнопка и что сейчас — видны всегда.
    pinned = vbox(10) {
        addView(hbox(8) {
            addView(modeButton(on), lp(0, dp(48), 1f))
            addView(powerButton(on, pend, error), LinearLayout.LayoutParams(WRAP_CONTENT, dp(48)))
        })
        homeStatus(this, s, st, on, pend, error, badExit, mainExit, mainAuto)
    }

    return page {
        Updater.pending(this@homeView)?.let { upd ->
            addView(row({ open(MainActivity.Tab.SETTINGS) }) {
                background = pressable(shape(C.ACCENT_BG, 14, C.ACCENT_LINE), 14)
                addView(text("Доступна версия ${upd.name} — обновить в «Настройках»", 14f, C.ACCENT, bold = true), lp(0, WRAP_CONTENT, 1f))
                addView(icon(R.drawable.ic_chevron, C.ACCENT, 18))
            })
        }

        // Пока «Постоянный VPN» выключен, Android может закрыть VPN сам — подсказать и дать дорогу к переключателю.
        if (on && AlwaysOn.known(this@homeView) == false) addView(row({ openVpnSettings() }) {
            background = pressable(shape(C.WARN_BG, 12, C.WARN_LINE), 12)
            addView(vbox(2) {
                addView(text("«Постоянный VPN» выключен", 14f, C.WARN, bold = true))
                addView(text("С ним Android включает VPN сам, и после перезагрузки: ⚙ у Shuntway → «Постоянный VPN»", 12f, C.WARN_SOFT))
            }, lp(0, WRAP_CONTENT, 1f))
            addView(icon(R.drawable.ic_external, C.WARN, 18))
        })
        if (draftModeNow == Mode.SELECTED) addView(selectedAppsCard())

        // Прокси
        addView(hbox(8) {
            addView(soft("Добавить прокси", R.drawable.ic_plus) { pasteSheet() }, lp(0, WRAP_CONTENT, 1f))
            if (s.proxies.isNotEmpty()) addView(soft("Проверить все", R.drawable.ic_refresh) {
                checkProxies(s.proxies.filter { it.matches(homeQuery.trim().lowercase()) && it.passes(homeFilter) })
            }, lp(0, WRAP_CONTENT, 1f))
        })
        if (s.proxies.isEmpty()) {
            addView(text("Прокси ещё нет. «Добавить прокси» — вставить список ссылок или ввести вручную.", 14f, C.MUTED))
            return@page
        }
        val listBox = vbox()
        if (s.proxies.size > 8) addView(field(homeQuery, "Поиск: имя, адрес, IP, страна").apply {
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0)
            compoundDrawablePadding = dp(10)
            compoundDrawableTintList = android.content.res.ColorStateList.valueOf(C.MUTED)
            background = shape(C.SURFACE, 12, C.BORDER)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(e: Editable?) { homeQuery = e.toString(); exitRows(listBox, on) }
            })
        })
        val ok = s.proxies.count { it.check?.ok == true }
        val bad = s.proxies.count { it.check?.ok == false }
        addView(segmented(listOf("Все ${s.proxies.size}", "Отвечают $ok", "Не отвечают $bad"), homeFilter) { i ->
            homeFilter = i; render()
        })
        addView(card { addView(listBox) })
        exitRows(listBox, on)
        addView(text(
            "Нажмите на прокси — он станет общим выходом (весь телефон в режимах «Всё через VPN…», приложения и сайты " +
                "«Через VPN» — в «Правилах»), применится кнопкой вверху. Долгое нажатие — проверить, изменить, удалить, одно " +
                "приложение через него. Сами по себе прокси не проверяются: только кнопкой и при включении.",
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

/** «Всё напрямую, кроме…»: какие приложения идут через VPN — кратко, правка в «Правилах». */
private fun MainActivity.selectedAppsCard(): View = card {
    val via = settings.apps.filter { it.target is Target.Via || it.target == Target.Block || it.target == Target.Vpn }
    addView(row({ rulesSites = false; open(MainActivity.Tab.RULES) }) {
        addView(vbox(4) {
            addView(text("Через VPN — только эти", 12f, C.MUTED))
            if (via.isEmpty()) addView(text("Нет — выберите приложения в «Правилах»", 14f, C.MUTED))
            via.take(3).forEach { a -> addView(text("${Apps.label(this@selectedAppsCard, a.pkg)}  →  ${targetLabel(a.target)}", 14f)) }
            if (via.size > 3) addView(text("и ещё ${via.size - 3}", 14f, C.MUTED))
            if (settings.sites.isNotEmpty()) addView(text("Правил сайтов: ${settings.sites.size}", 14f, C.MUTED))
        }, lp(0, WRAP_CONTENT, 1f))
        addView(icon(R.drawable.ic_chevron, 0xFF6E747C.toInt(), 20))
    })
}

/**
 * Список: «Часто используемые», «Назначенные» (через что идёт трафик в применённом режиме), затем группы; над
 * разделами подписки — её строка (срок, трафик, обновить, настройки; нажатие — свернуть/развернуть все её разделы).
 * Группы сворачиваются нажатием на заголовок (только вид; по умолчанию свёрнуты большие — больше 10 прокси — и
 * повторы разделов подписки); при поиске найденное показывается развёрнутым. Не больше 200 строк прокси сразу.
 * Строки запоминаются ([MainActivity.rowRefs]): ход проверки обновляет их на месте, экран не пересобирается.
 */
private fun MainActivity.exitRows(box: LinearLayout, on: Boolean): Unit = with(box) {
    removeAllViews()
    rowRefs.clear()
    autoRefs.clear()
    val s = settings
    val q = homeQuery.trim().lowercase()
    val filtering = q.isNotEmpty() || homeFilter != 0
    val uses = s.uses()
    fun shown(p: Proxy) = p.matches(q) && p.passes(homeFilter)
    var count = 0
    var found = 0
    fun section(title: String, foldId: String, group: Group?, list: List<Proxy>, note: String = "", total: Int = list.size,
                check: (() -> Unit)? = null, body: (() -> Unit)? = null) {
        found += list.size
        if (count >= LIMIT) return
        val folded = !filtering && Fold.folded(this@exitRows, foldId, group?.proxies?.size ?: total, group?.sameAs.orEmpty().isNotEmpty())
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
                if (!filtering) { Fold.set(this@exitRows, foldId, !folded); exitRows(box, on) }
            }
            // ↻ — проверить только этот раздел (п. 5 отзыва 02.12).
            if (check != null) addView(headButton("Проверить «$title»") {
                addView(icon(R.drawable.ic_refresh, C.MUTED, 16), FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
                setOnClickListener { check() }
            }, LinearLayout.LayoutParams(dp(44), dp(40)))
            if (group != null) addView(headButton("Группа «${group.name}»: действия") {
                addView(text("⋯", 18f, C.MUTED).apply { gravity = Gravity.CENTER }, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER))
                setOnClickListener { groupMenu(group) }
            }, LinearLayout.LayoutParams(dp(44), dp(40)))
        })
        // Свёрнута — только заголовок (и «Авто» группы тоже прячется — п. 7 отзыва 02.12).
        if (folded) return
        body?.invoke()
        if (group != null && group.auto && group.autoId !in uses && !filtering) {
            addView(divider())
            addView(autoRow(group, on, null))
        }
        for (p in list) {
            if (count >= LIMIT) return
            addView(divider())
            addView(exitRow(p, on, uses[p.id]))
            count++
        }
    }
    // Часто используемые — топ-3 выходов за 30 дней: применённые кнопкой и выбранные для приложений и сайтов.
    if (!filtering) {
        // Без тех, что уже в «Назначенных», — один прокси не стоит на экране дважды.
        val often = Usage.top(this@exitRows).filter { s.exitExists(it) && it !in uses }.take(3)
        if (often.isNotEmpty()) section("Часто используемые", "often", null, emptyList(), total = often.size,
            check = { checkIds(often) }) {
            often.forEach { id ->
                addView(divider())
                val g = s.autoGroup(id)
                addView(if (g != null) autoRow(g, on, uses[id], outside = true) else exitRow(s.proxy(id)!!, on, uses[id]))
            }
        }
    }
    val top = uses.keys.mapNotNull { s.proxy(it) }.filter { shown(it) }
    val topAuto = if (filtering) emptyList() else uses.keys.mapNotNull { s.autoGroup(it) }
    if (top.isNotEmpty() || topAuto.isNotEmpty()) {
        section("Назначенные", "assigned", null, top, total = top.size + topAuto.size, check = { checkIds(uses.keys) }) {
            topAuto.forEach { g ->
                addView(divider())
                addView(autoRow(g, on, uses[g.autoId], outside = true))
            }
        }
    }
    val headed = HashSet<String>()
    for (g in s.groups) {
        if (g.sub.isNotEmpty() && headed.add(g.sub)) s.subs.firstOrNull { it.id == g.sub }?.let { sub ->
            if (childCount > 0) addView(divider())
            addView(subRow(sub) { exitRows(box, on) })
        }
        val list = g.proxies.filter { it.id !in uses && shown(it) }
        if (list.isEmpty() && filtering) continue
        section(g.name, g.id, g, list, if (g.sameAs.isNotEmpty()) "те же серверы, что «${s.groups.firstOrNull { it.sub == g.sub && it.section == g.sameAs }?.name ?: g.sameAs}»" else "",
            check = { checkProxies(g.proxies) })
    }
    // Подписка без групп (ещё не скачалась или ошибка) — её строка всё равно видна.
    for (sub in s.subs) if (sub.id !in headed) {
        if (childCount > 0) addView(divider())
        addView(subRow(sub) { exitRows(box, on) })
    }
    if (found == 0 && filtering) addView(text("Ничего не найдено", 14f, C.MUTED).apply { pad(14, 14) })
    if (found > count && filtering) addView(text("Показаны $count из $found — уточните поиск", 13f, C.MUTED).apply { pad(14, 14) })
}

private fun MainActivity.headButton(desc: String, block: FrameLayout.() -> Unit): FrameLayout = FrameLayout(this).apply {
    contentDescription = desc
    background = pressable(ColorDrawable(0), 18)
    block()
}

/** Проверить выходы по id: прокси — сами, «Авто» — его группу целиком. */
internal fun MainActivity.checkIds(ids: Collection<String>) {
    val s = settings
    checkProxies(ids.flatMap { id -> s.autoGroup(id)?.proxies ?: listOfNotNull(s.proxy(id)) })
}

/**
 * Строка подписки: название, срок и трафик / ошибка, «Обновить», «Настройки». Нажатие на строку — свернуть или
 * развернуть все её разделы разом (п. 19 отзыва 02.12; на ПК — так же в боковой панели).
 */
private fun MainActivity.subRow(sub: Subscription, redraw: () -> Unit): View = hbox(6) {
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
        addView(text(line, 12f, if (sub.error.isNotEmpty() && !busy) C.WARN else C.MUTED, lines = 2))
    }, lp(0, WRAP_CONTENT, 1f))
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
    if (form == null) render()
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
                Journal.add(this, false, "Подписка «${next.subs.first { it.id == id }.title}»: серверов ${m.servers}" +
                    (if (m.added > 0) ", новых ${m.added}" else "") + (if (m.changed > 0) ", изменилось ${m.changed}" else "") +
                    (if (m.gone > 0) ", пропало (оставлены — на них правила) ${m.gone}" else ""))
                if (manual) toast("Подписка обновлена: серверов ${m.servers}")
            }.onFailure { e ->
                val err = e.message ?: e.javaClass.simpleName
                save(cur.copy(subs = cur.subs.map { if (it.id == id) it.copy(tried = now, error = err) else it }), reload = false)
                Journal.add(this, true, "Подписка «${sub.title}»: $err")
                if (manual) toast("Подписка: $err")
            }
            if (!isFinishing && (form == null || manual)) render()
        }
    }.start()
}

/** При открытии окна: подписки, у которых подошёл срок обновления (в фоне ничего не обновляется). */
internal fun MainActivity.updateDueSubs() {
    val now = System.currentTimeMillis() / 1000
    settings.subs.forEach { s -> s.due()?.let { if (it <= now) updateSub(s.id, manual = false) } }
}

private const val LIMIT = 200

/** Ссылки на строку прокси на экране: ход проверки меняет точку и строку проверки на месте. */
internal class RowRef(val dot: View, val line: TextView)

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

private fun MainActivity.exitRow(p: Proxy, on: Boolean, use: List<Use>?): View {
    val s = settings
    val live = on && use != null
    val general = use == null && s.vpn == p.id
    val isNext = hasDraft() && draftVpnNow == p.id && s.vpn != p.id
    return hbox(0) {
        setBackgroundColor(if (isNext) 0xFF2A2213.toInt() else 0)
        addView(activeBar(live))
        addView(hbox(12) {
            pad(11, 4, 0, 4)
            minimumHeight = dp(52)
            background = pressable(ColorDrawable(0), 0)
            val dot = dot(dotColor(p))
            addView(dot)
            val line = text(rowLine(p, general), 12f, if (p.gone || p.check?.ok == false) C.WARN else C.MUTED, mono = true, lines = 1)
            addView(vbox(3) {
                addView(hbox(6) {
                    addView(text(p.title, 15f, bold = true, lines = 1))
                    addView(pill(p.kind.typeName))
                    if (!p.udp) addView(pill("без UDP", C.WARN, C.WARN_BG))
                })
                addView(line)
                if (use != null) addView(useLine(use, live))
            }, lp(0, WRAP_CONTENT, 1f))
            rowRefs.getOrPut(p.id) { mutableListOf() } += RowRef(dot, line)
            contentDescription = "${p.title}, ${checkLine(p)}" + (use?.let { ", " + (if (live) "через него: " else "назначен: ") + useText(it) } ?: "")
            setOnClickListener { pickExit(p) }
            setOnLongClickListener { useSheet(p); true }
        }, lp(0, WRAP_CONTENT, 1f))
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
        }
    }
    for ((gid, lines) in autoRefs) s.groups.firstOrNull { it.id == gid }?.let { g ->
        val general = s.vpn == g.autoId && g.autoId !in used
        lines.forEach { (line, outside) -> line.text = autoStatus(g, general, outside) }
    }
}

/**
 * Нажатие на прокси — отметить его общим выходом (в любом режиме: весь телефон в «Всё через VPN…», приложения и
 * сайты «Через VPN»); применяет только кнопка («Переключить» / «Включить»).
 */
private fun MainActivity.pickExit(p: Proxy) {
    if (p.gone) { toast("Этого сервера больше нет в подписке"); return }
    draftVpn = if (p.id == settings.vpn) null else p.id
    render()
}

internal fun MainActivity.groupMenu(g: Group) {
    if (g.sub.isNotEmpty()) { subGroupMenu(g); return }
    android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
        .setTitle(g.name)
        .setItems(arrayOf("Проверить группу", if (g.auto) "Автовыбор: выключить" else "Автовыбор: включить",
            "Переименовать", "Удалить группу")) { _, which ->
            when (which) {
                0 -> checkProxies(g.proxies)
                1 -> toggleAuto(g)
                2 -> ask("Название группы", g.name, "Сохранить") { n ->
                    if (n.isNotEmpty()) {
                        save(settings.copy(groups = settings.groups.map { if (it.id == g.id) it.copy(name = n) else it }), reload = false)
                        render()
                    }
                }
                else -> confirm("Удалить «${g.name}»?", "Удалятся и прокси в ней (${g.proxies.size}); правила на них станут «по умолчанию».", "Удалить") {
                    save(settings.withoutGroup(g))
                    render()
                }
            }
        }.show()
}

/** Раздел подписки: проверить, переименовать (обновление имя не трогает), не брать раздел. */
private fun MainActivity.subGroupMenu(g: Group) {
    android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
        .setTitle(g.name)
        .setItems(arrayOf("Проверить группу", if (g.auto) "Автовыбор: выключить" else "Автовыбор: включить",
            "Переименовать", "Обновить подписку", "Не брать этот раздел")) { _, which ->
            when (which) {
                0 -> checkProxies(g.proxies)
                1 -> toggleAuto(g)
                2 -> ask("Название группы", g.name, "Сохранить") { n ->
                    if (n.isNotEmpty()) {
                        save(settings.copy(groups = settings.groups.map { if (it.id == g.id) it.copy(name = n) else it }), reload = false)
                        render()
                    }
                }
                3 -> updateSub(g.sub, manual = true)
                else -> confirm("Не брать «${g.name}»?", "Раздел уберётся и не вернётся при обновлении (вернуть — в настройках " +
                    "подписки). Правила на его серверы станут «по умолчанию».", "Убрать") {
                    var s = settings.withoutGroup(g)
                    s = s.copy(subs = s.subs.map { if (it.id == g.sub) it.copy(off = (it.off + g.section).distinct()) else it })
                    save(s)
                    render()
                }
            }
        }.show()
}

/**
 * Название «Авто» вне своей группы: по имени группы; если в нём уже есть «Авто» (так называют разделы подписки) —
 * без повтора. Имя группы можно сменить: «⋯» → «Переименовать» (обновление подписки его не трогает).
 */
private fun autoTitle(g: Group): String = if (g.name.contains("авто", ignoreCase = true)) g.name else "Авто — ${g.name}"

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
        else -> "сейчас ${now.title} · проверится при включении"
    }
}

/**
 * «Авто — лучший из группы»: сейчас (у службы) / лучший по последней проверке. Выбор — как прокси: до кнопки.
 * Вне своей группы («Назначенные», «Часто используемые») — с именем группы, иначе непонятно, откуда (п. 18).
 */
private fun MainActivity.autoRow(g: Group, on: Boolean, use: List<Use>?, outside: Boolean = false): View {
    val s = settings
    val live = on && use != null
    val general = use == null && s.vpn == g.autoId
    val isNext = hasDraft() && draftVpnNow == g.autoId && s.vpn != g.autoId
    val title = if (outside) autoTitle(g) else "Авто — лучший из группы"
    val line = text(autoStatus(g, general, outside), 12f, C.MUTED, lines = 1)
    autoRefs.getOrPut(g.id) { mutableListOf() } += line to outside
    return hbox(0) {
        setBackgroundColor(if (isNext) 0xFF2A2213.toInt() else 0)
        addView(activeBar(live))
        addView(hbox(12) {
            pad(11, 6, 14, 6)
            minimumHeight = dp(52)
            background = pressable(ColorDrawable(0), 0)
            addView(icon(R.drawable.ic_refresh, C.ACCENT, 16))
            addView(vbox(3) {
                addView(text(title, 15f, bold = true, lines = 1))
                addView(line)
                if (use != null) addView(useLine(use, live))
            }, lp(0, WRAP_CONTENT, 1f))
            contentDescription = "Авто — лучший из группы «${g.name}», ${line.text}"
            setOnClickListener {
                draftVpn = if (g.autoId == settings.vpn) null else g.autoId
                render()
            }
        }, lp(0, WRAP_CONTENT, 1f))
    }
}

/** Включить / выключить «Автовыбор» у группы (выключение убирает её «Авто» из правил — они станут «по умолчанию»). */
private fun MainActivity.toggleAuto(g: Group) {
    if (!g.auto) {
        save(settings.copy(groups = settings.groups.map { if (it.id == g.id) it.copy(auto = true) else it }), reload = false)
        render()
        return
    }
    val used = g.autoId in settings.referencedIds()
    fun off() {
        val s = settings.withoutProxy(g.autoId)
        save(s.copy(groups = s.groups.map { if (it.id == g.id) it.copy(auto = false) else it }))
        if (draftVpn == g.autoId) draftVpn = null
        render()
    }
    if (used) confirm("Выключить «Авто» группы «${g.name}»?", "Оно сейчас выбрано: правила на него станут «по умолчанию».", "Выключить") { off() }
    else off()
}

/** Настройки VPN Android: оттуда «⚙ у Shuntway → Постоянный VPN» (на сам переключатель Android приложение не пускает). */
internal fun MainActivity.openVpnSettings() {
    runCatching { startActivity(android.content.Intent(android.provider.Settings.ACTION_VPN_SETTINGS)) }
        .onFailure { toast("Откройте: Настройки → Сеть → VPN") }
}
