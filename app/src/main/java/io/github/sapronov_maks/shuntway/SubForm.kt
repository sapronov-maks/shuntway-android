package io.github.sapronov_maks.shuntway

import android.graphics.drawable.ColorDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout

/*
 * Подписка — форма, те же поля, что в Windows-версии: ссылка, «Представляться как» (Happ — по умолчанию / INCY /
 * Shuntway / свой User-Agent), ID устройства, как часто обновлять, какие разделы брать.
 */

private val EVERY = listOf(
    Every("provider") to "Как просит провайдер",
    Every("hours", 3) to "Раз в 3 часа",
    Every("hours", 6) to "Раз в 6 часов",
    Every("hours", 12) to "Раз в 12 часов",
    Every("hours", 24) to "Раз в сутки",
    Every("manual") to "Только вручную",
)

internal fun MainActivity.subFormView(sub: Subscription?): View {
    var client = sub?.client ?: "happ"
    // Новая подписка при экономии батареи — только вручную и без проверки после обновления (иначе экономия выключится).
    val eco = sub == null && settings.ecoOn
    var every = sub?.every ?: if (eco) Every("manual") else Every()
    val off = (sub?.off ?: emptyList()).toMutableSet()
    // «Авто» по разделам (п. 6 отзыва 02.12; на ПК — «Выход «Авто» во всех разделах» и переключатель у раздела).
    val subGroups = settings.groups.filter { sub != null && it.sub == sub.id }
    val autoOn = subGroups.filter { it.auto }.map { it.section }.toMutableSet()
    val refs = settings.referencedIds()
    val usedAuto = subGroups.filter { it.autoId in refs }.map { it.section }.toSet()
    // «Авто» во всех разделах (с расписанием проверки) и проверка после обновления (В19).
    var autoAll = sub?.autoAll ?: false
    var cfg = sub?.autoCfg ?: AutoCfg()
    var checkAfter = sub?.checkAfter ?: !eco
    val url = field(sub?.url.orEmpty(), "https://…", mono = true).apply {
        isSingleLine = false
        minLines = 2
        maxLines = 4
        gravity = Gravity.TOP
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            InputType.TYPE_TEXT_VARIATION_URI
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }
    val ua = field(sub?.userAgent.orEmpty(), "например, v2rayN/7.0", mono = true)
    val hwid = field(sub?.hwid ?: Subs.defaultHwid(this), "", mono = true)
    val err = text("", 13f, C.BAD)
    val body = vbox(14)
    val autoBox = vbox(8)
    val taken = subGroups.map { it.section }.toSet()
    fun hasAuto(): Boolean = autoAll || sub?.sections.orEmpty().any { it in taken && it !in off && it in autoOn }
    lateinit var fill: () -> Unit

    fun fillAuto() {
        val anyAuto = hasAuto()
        autoBox.removeAllViews()
        autoBox.addView(text("Проверка серверов и «Авто»", 12f, C.MUTED))
        autoBox.addView(vbox {
            background = shape(C.BG, 14, C.BORDER)
            clipToOutline = true
            if (anyAuto) {
                addView(checkRow("Проверять «Авто» после обновления",
                    "Сразу после обновления — проверка разделов, чьё «Авто» выбрано (только они, не все серверы): «Авто» " +
                        "берёт лучший из нового списка. Засчитывается как проверка по расписанию.", checkAfter, warnOn = false) {
                    checkAfter = !checkAfter; fillAuto()
                }.apply { pad(14, 10) })
                addView(divider())
            }
            addView(checkRow("«Авто» во всех разделах",
                if (autoAll) "У всех разделов, и у новых, есть «Авто» (уходит с упавшего сервера сам), проверка по " +
                    "расписанию — как ниже. В разделе его не выключить."
                else "Выключено — «Авто» у каждого раздела своё (столбец «Автовыбор» ниже, настройки — у группы).",
                autoAll, warnOn = false) {
                autoAll = !autoAll
                if (!autoAll) {
                    cfg = cfg.copy(check = false)
                    autoOn.clear()
                    autoOn += usedAuto
                }
                fill()
            }.apply { pad(14, 10) })
        })
        if (autoAll || (anyAuto && checkAfter)) autoBox.addView(vbox(8).also { box ->
            autoCfgBlock(box, { cfg }, kindOnly = !autoAll, needKind = anyAuto && checkAfter) { cfg = it }
        })
    }

    fill = {
        body.removeAllViews()
        if (sub == null) body.addView(addTabs(2))
        body.addView(labeled("Ссылка подписки", url.detached()))
        body.addView(text("Ссылка — секрет: по ней любой получит ваши серверы. Хранится только в настройках приложения.",
            12f, C.MUTED))
        // Какие форматы понимает (п. 25 отзыва 02.12).
        body.addView(text("Понимает: готовые настройки серверов для Xray (так отдают Happ и INCY) и списки ссылок vless://, " +
            "socks5://, http:// — текстом или в base64. Не понимает: vmess, trojan, shadowsocks, hysteria, зашифрованные " +
            "ссылки happ://, форматы Clash и sing-box.", 12f, C.MUTED))

        body.addView(vbox(8) {
            addView(text("Представляться как", 12f, C.MUTED))
            addView(segmented(Subs.CLIENTS.map { it.second }, Subs.CLIENTS.indexOfFirst { it.first == client }.coerceAtLeast(0)) { i ->
                client = Subs.CLIENTS[i].first; fill()
            })
            if (client == "custom") addView(labeled("User-Agent", ua.detached()))
            addView(text("От этого зависит, что отдаёт провайдер: Happ и INCY — готовые настройки серверов целиком (лучше), " +
                "остальные — ссылки. Если провайдер пишет «приложение не поддерживается» — оставьте Happ.", 12f, C.MUTED))
        })

        body.addView(labeled("ID устройства", hwid.detached()))
        body.addView(text("По нему провайдер считает лимит устройств: новый ID — ещё одно устройство. По умолчанию — из ID " +
            "телефона. Чтобы не занимать новое место, впишите уже занятый ID (например, из Shuntway на ПК: подписка → " +
            "«ID устройства»). Пусто — без ID (многие провайдеры тогда не дают серверов).", 12f, C.MUTED))

        body.addView(vbox(8) {
            addView(text("Обновление подписки (всей сразу)", 12f, C.MUTED))
            addView(vbox {
                background = shape(C.BG, 14, C.BORDER)
                clipToOutline = true
                EVERY.forEachIndexed { i, (e, label) ->
                    if (i > 0) addView(divider())
                    val note = if (e.how == "provider") (sub?.info?.interval?.takeIf { it > 0 }?.let { "сейчас — раз в $it ч" }
                        ?: "не просит — раз в сутки") else ""
                    addView(option(label, note, false, e == every) { every = e; fill() })
                }
            })
            addView(text("Обновляется по сроку, только пока VPN включён (или когда вы открываете приложение, а срок " +
                "подошёл), и кнопкой ⟳.", 12f, C.MUTED))
        })

        fillAuto()
        body.addView(autoBox.detached())

        val sections = sub?.sections.orEmpty()
        if (sections.isNotEmpty()) body.addView(sectionsTable(sections, subGroups, off, autoOn, usedAuto, { autoAll }) { fillAuto() })
        if (sub != null && sub.info.title.isNotEmpty()) body.addView(vbox(4) {
            background = shape(C.SURFACE, 12, C.BORDER)
            pad(12)
            addView(text(sub.info.title, 14f, bold = true))
            val line = subLine(sub)
            if (line.isNotEmpty()) addView(text(line, 12f, C.MUTED))
            if (sub.info.announce.isNotEmpty()) addView(text(sub.info.announce, 12f, C.CHIP_TEXT))
            if (sub.error.isNotEmpty()) addView(text("Ошибка: ${sub.error}", 12f, C.WARN))
        })
        body.addView(err.detached())
    }
    fill()

    fun build(): Subscription? {
        val u = url.text.toString().trim()
        if (!(u.startsWith("https://") || u.startsWith("http://"))) { err.text = "Ссылка должна начинаться с https://"; return null }
        if (client == "custom" && ua.text.isBlank()) { err.text = "Впишите User-Agent"; return null }
        val cur = sub?.let { settings.subs.firstOrNull { x -> x.id == it.id } }
        val base = cur ?: sub ?: Subscription(id = "sub" + Ids.next(), url = u)
        return base.copy(url = u, client = client, userAgent = ua.text.toString().trim(), hwid = hwid.text.toString().trim(),
            every = every, off = off.toList(), autoAll = autoAll, autoCfg = if (autoAll) cfg else cfg.copy(check = false),
            checkAfter = if (hasAuto()) checkAfter else false)
    }

    return vbox(12) {
        pad(20, 8, 20, 16)
        addView(hbox(8) {
            addView(FrameLayout(context).apply {
                contentDescription = "Назад"
                background = pressable(ColorDrawable(0), 22)
                addView(icon(R.drawable.ic_back, C.TEXT, 22), FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
                setOnClickListener { form = null; render() }
            }, LinearLayout.LayoutParams(dp(44), dp(44)))
            addView(text(sub?.let { "Подписка «${it.title}»" } ?: "Новая подписка", 22f, bold = true, lines = 1), lp(0, WRAP_CONTENT, 1f))
        })
        addView(scroll(body), lp(MATCH_PARENT, 0, 1f))
        addView(hbox(10) {
            if (sub != null) addView(text("Удалить", 15f, C.DANGER, bold = true).apply {
                gravity = Gravity.CENTER
                minHeight = dp(50)
                background = pressable(shape(0, 14, C.DANGER_LINE), 14)
                setOnClickListener {
                    confirm("Удалить подписку «${sub.title}»?", "Уберутся все её группы; правила на её серверы станут «Без правила».", "Удалить") {
                        save(Subs.remove(settings, sub.id)); form = null; render()
                    }
                }
            }, LinearLayout.LayoutParams(dp(120), WRAP_CONTENT))
            addView(primary("Сохранить") {
                val s = build() ?: return@primary
                val knownIds = subGroups.map { it.id }.toSet()
                fun commit() {
                    val cur = sub?.let { settings.subs.firstOrNull { x -> x.id == it.id } } ?: sub
                    val curGroups = if (sub == null) emptyList() else settings.groups.filter { it.sub == sub.id }
                    val offChanged = cur != null && s.off.toSet() != cur.off.toSet()
                    val needFetch = cur == null || cur.updated == 0L ||
                        s.url != cur.url || s.client != cur.client ||
                        (s.client == "custom" && s.userAgent != cur.userAgent) ||
                        s.hwid != cur.hwid || cur.off.any { it !in s.off }
                    var next = settings.copy(subs = if (sub == null) settings.subs + s else settings.subs.map { if (it.id == s.id) s else it })
                    // «Авто» во всех разделах — у всех загруженных разделов (новые получат при обновлении).
                    if (s.autoAll) autoOn += curGroups.map { it.section }
                    // «Авто» разделов: выключенное — убрать из правил и общего выхода (станут «Без правила»).
                    val autoChanged = curGroups.any { g ->
                        val target = if (s.autoAll) true else if (g.id in knownIds) g.section in autoOn else g.auto
                        g.auto != target
                    }
                    curGroups.filter { g -> g.auto && !s.autoAll && g.id in knownIds && g.section !in autoOn }
                        .forEach { g -> next = next.withoutProxy(g.autoId) }
                    next = next.copy(groups = next.groups.map { g ->
                        if (g.sub == s.id && (s.autoAll || g.id in knownIds)) {
                            val on = s.autoAll || g.section in autoOn
                            g.copy(auto = on, autoCfg = if (on) g.autoCfg else g.autoCfg.copy(check = false))
                        } else g
                    })
                    // Снятые галочки — разделы уходят сразу (как «Не брать этот раздел»); отмеченные вернутся при обновлении.
                    if (offChanged) next.groups.filter { it.sub == s.id && it.section in s.off }.forEach { g -> next = next.withoutGroup(g) }
                    next = next.withSubAuto(s.id)
                    save(next, reload = offChanged || autoChanged)
                    form = null
                    render()
                    if (needFetch) updateSub(s.id, manual = true) else toast("Сохранено")
                }
                // Снятие «Показывать» или «Автовыбор» убирает выходы с правилами или общим выходом — сначала спросить.
                val cur = sub?.let { settings.subs.firstOrNull { x -> x.id == it.id } } ?: sub
                val curGroups = if (sub == null) emptyList() else settings.groups.filter { it.sub == sub.id }
                val offChanged = cur != null && s.off.toSet() != cur.off.toSet()
                val droppedGroups = if (offChanged) curGroups.filter { it.section in s.off } else emptyList()
                val droppedAutos = curGroups.filter { g -> g.auto && !s.autoAll && g.id in knownIds && g.section !in autoOn && g.section !in s.off }
                val droppedIds = buildSet {
                    droppedAutos.forEach { add(it.autoId) }
                    droppedGroups.forEach { g -> g.proxies.forEach { add(it.id) }; add(g.autoId) }
                }
                val affected = if (droppedIds.isEmpty()) emptyList() else buildList {
                    if (settings.vpn in droppedIds) add(Use.Phone)
                    settings.apps.filter { (it.target as? Target.Via)?.proxyId in droppedIds }.forEach { add(Use.App(it.pkg)) }
                    settings.sites.filter { (it.target as? Target.Via)?.proxyId in droppedIds }.forEach { add(Use.Site(it.pattern)) }
                }
                if (affected.isNotEmpty()) {
                    val refsNow = settings.referencedIds()
                    val hitGroups = droppedGroups.filter { g -> g.autoId in refsNow || g.proxies.any { it.id in refsNow } }
                    val hitAutos = droppedAutos.filter { it.autoId in refsNow }
                    val askTitle = when {
                        hitGroups.isEmpty() && hitAutos.size == 1 -> "Выключить «Авто» раздела «${hitAutos[0].name}»?"
                        hitGroups.isEmpty() -> "Выключить «Авто» выбранных разделов?"
                        hitAutos.isEmpty() && hitGroups.size == 1 -> "Выключить раздел «${hitGroups[0].name}»?"
                        hitAutos.isEmpty() -> "Выключить выбранные разделы?"
                        else -> "Выключить выбранные разделы и «Авто»?"
                    }
                    confirm(askTitle, "Сейчас выбрано: ${useText(affected)}. Правила станут «Без правила».", "Сохранить") { commit() }
                } else commit()
            }, lp(0, WRAP_CONTENT, 1f))
        })
    }
}

/**
 * Разделы подписки — одна таблица (В1 отзыва 02.12, вместо двух одинаковых списков подряд): «Показывать» — раздел
 * есть на «Выходах» своей группой; «Автовыбор» — у раздела есть «Авто» (лучший сервер раздела). Не путать с
 * обновлением — оно у подписки целиком, выше. Строка «Все разделы» — весь столбец разом. Отметки меняются на месте.
 */
private fun MainActivity.sectionsTable(sections: List<String>, subGroups: List<Group>, off: MutableSet<String>,
                                       autoOn: MutableSet<String>, usedAuto: Set<String>, autoAll: () -> Boolean,
                                       onChange: () -> Unit): View = vbox(8) {
    val taken = subGroups.map { it.section }.toSet()
    val refresh = mutableListOf<() -> Unit>()
    fun refreshAll() = refresh.forEach { it() }
    // Ячейка с отметкой: null — нельзя (раздел не показывается или ещё не загружен).
    // locked — задано подпиской («Авто» во всех разделах): отметка бледнее, в разделе не меняется.
    fun cell(state: () -> Boolean?, desc: String, locked: () -> Boolean = { false }, click: () -> Unit): FrameLayout = FrameLayout(this@sectionsTable).apply {
        background = pressable(ColorDrawable(0), 10)
        fun draw() {
            removeAllViews()
            val on = state()
            alpha = if (locked()) 0.45f else 1f
            addView(FrameLayout(context).apply {
                background = when (on) {
                    true -> shape(C.ACCENT, 6)
                    false -> shape(0, 6, C.RING_OFF, 2)
                    null -> shape(0, 6, C.DIVIDER, 2)
                }
                if (on == true) addView(icon(R.drawable.ic_check, C.ON_ACCENT, 16), FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
            }, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
            contentDescription = desc + when (on) { true -> ", включено"; false -> ", выключено"; null -> ", недоступно" }
        }
        draw()
        refresh += { draw() }
        setOnClickListener { click() }
    }
    fun row(title: String, note: () -> String, show: () -> Boolean?, auto: () -> Boolean?, onShow: () -> Unit, onAuto: () -> Unit,
            head: Boolean = false) = hbox(0) {
        pad(14, 4, 4, 4)
        minimumHeight = dp(48)
        gravity = Gravity.CENTER_VERTICAL
        if (head) setBackgroundColor(C.SURFACE2)
        addView(vbox(2) {
            addView(text(title, 14f, bold = true, lines = 2))
            val n = text(note(), 11f, C.MUTED, lines = 2)
            fun upd() { n.text = note(); n.visibility = if (n.text.isEmpty()) View.GONE else View.VISIBLE }
            upd()
            refresh += { upd() }
            addView(n)
        }, lp(0, WRAP_CONTENT, 1f))
        addView(cell(show, "$title: показывать", click = onShow), LinearLayout.LayoutParams(dp(COL), dp(44)))
        addView(cell(auto, "$title: автовыбор", autoAll, onAuto), LinearLayout.LayoutParams(dp(COL), dp(44)))
    }
    addView(text("Разделы подписки: каждый будет своей группой на «Выходах»", 12f, C.MUTED))
    addView(vbox {
        background = shape(C.BG, 14, C.BORDER)
        clipToOutline = true
        addView(hbox(0) {
            pad(14, 8, 4, 8)
            setBackgroundColor(C.SURFACE2)
            addView(View(context), lp(0, 1, 1f))
            addView(text("Показывать", 12f, C.MUTED, bold = true).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(dp(COL), WRAP_CONTENT))
            addView(text("Автовыбор", 12f, C.MUTED, bold = true).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(dp(COL), WRAP_CONTENT))
        })
        addView(divider())
        // «Все разделы»: весь столбец разом.
        val autoAble = { sections.filter { it in taken && it !in off } }
        addView(row("Все разделы", { "" },
            show = { sections.none { it in off } },
            auto = {
                val a = autoAble()
                if (a.isEmpty()) null else if (autoAll()) true else a.all { it in autoOn }
            },
            onShow = { if (sections.none { it in off }) off += sections else off.clear(); refreshAll(); onChange() },
            onAuto = {
                val a = autoAble()
                when {
                    a.isEmpty() -> toast("Нет загруженных разделов для автовыбора")
                    autoAll() -> toast("«Авто» во всех разделах — как у подписки (переключатель выше)")
                    else -> {
                        if (a.all { it in autoOn }) autoOn -= a.toSet() else autoOn += a
                        refreshAll()
                        onChange()
                    }
                }
            }, head = true))
        sections.forEach { name ->
            addView(divider())
            // Переименованный раздел — под своим именем, исходное — в подписи.
            val shown = subGroups.firstOrNull { it.section == name }?.name ?: name
            addView(row(shown, {
                listOfNotNull(
                    if (shown != name) "раздел «$name»" else null,
                    if (name !in taken && name !in off) "появится после сохранения" else null,
                    if (!autoAll() && name in usedAuto && name in autoOn && name !in off) "выбрано в правилах" else null,
                ).joinToString(" · ")
            },
                show = { name !in off },
                auto = { if (name in off || name !in taken) null else autoAll() || name in autoOn },
                onShow = { if (name in off) off -= name else off += name; refreshAll(); onChange() },
                onAuto = {
                    when {
                        autoAll() && name !in off && name in taken -> toast("«Авто» во всех разделах — как у подписки (переключатель выше)")
                        name in off -> toast("Раздел не показывается: автовыбор ему не нужен")
                        name !in taken -> toast("Раздел ещё не загружен: автовыбор можно будет включить после сохранения")
                        else -> { if (name in autoOn) autoOn -= name else autoOn += name; refreshAll(); onChange() }
                    }
                }))
        }
    })
    addView(text("Автовыбор: в разделе есть строка «Авто» — лучший сервер раздела, с упавшего уходит сам. Проверка по " +
        "расписанию — в настройках группы (⋯ у раздела) или выше, если «Авто» во всех разделах. Выключенный автовыбор, " +
        "выбранный в правилах, станет «Без правила».", 12f, C.MUTED))
}

/** Ширина столбца отметок в таблице разделов. */
private const val COL = 84
