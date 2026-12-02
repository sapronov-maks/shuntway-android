package io.github.sapronov_maks.shuntway

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout

/* Выдвижные панели и форма прокси — по макету. */

/** Кружок выбора. */
private fun MainActivity.radio(on: Boolean): View = FrameLayout(this).apply {
    background = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setStroke(dp(2), if (on) C.ACCENT else C.RING_OFF)
    }
    if (on) addView(View(context).apply {
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(C.ACCENT) }
    }, FrameLayout.LayoutParams(dp(10), dp(10), Gravity.CENTER))
    layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
}

/** Строка выбора выхода. */
internal fun MainActivity.option(title: String, note: String, warn: Boolean, on: Boolean, pick: () -> Unit): View =
    hbox(12) {
        pad(14, 6)
        minimumHeight = dp(48)
        background = pressable(ColorDrawable(0), 0)
        addView(radio(on))
        addView(vbox(2) {
            addView(text(title, 15f, bold = true, lines = 1))
            addView(text(note, 12f, if (warn) C.WARN else C.MUTED, lines = 1))
        }, lp(0, WRAP_CONTENT, 1f))
        setOnClickListener { pick() }
    }

private fun MainActivity.groupHead(s: String): View = text(s, 12f, C.MUTED, bold = true).apply {
    setBackgroundColor(C.SURFACE2)
    setPadding(dp(14), dp(10), dp(14), dp(6))
}

/** Как в списке «Выходов»: тип · IP · страна · отклик; у HTTP и с выключенным UDP — «без UDP» (п. 20 отзыва 02.12). */
private fun MainActivity.proxyNote(p: Proxy): String {
    val c = p.check
    val state = when {
        c == null -> "не проверялся"
        !c.ok -> "не ответил в ${c.at}"
        else -> listOf(c.ip, Checker.country(c.country), "${c.ms} мс").filter { it.isNotEmpty() }.joinToString(" · ")
    }
    return listOf(p.kind.typeName, state).joinToString(" · ") + if (!p.udp) " · без UDP" else ""
}

/**
 * Выбор выхода. withDefault — «По умолчанию» (для приложений), proxiesOnly — только прокси (выход VPN),
 * иначе ещё «Напрямую» и «Блок». Прокси много — сверху поиск (имя, адрес, IP, страна) и группы,
 * текущий выход — первым: длинный список листать не нужно.
 */
internal fun MainActivity.exitPicker(title: String, current: Target?, withDefault: Boolean = false,
                                     proxiesOnly: Boolean = false, onPick: (Target) -> Unit) {
    var dialog: android.app.Dialog? = null
    fun pick(t: Target) { dialog?.dismiss(); onPick(t) }
    val all = settings.proxies
    val many = all.size > PICKER_SEARCH_FROM
    val cur = (current as? Target.Via)?.let { settings.proxy(it.proxyId) }
    var query = ""
    var groupId: String? = null
    val list = vbox {
        background = shape(C.BG, 14, C.BORDER)
        clipToOutline = true
    }

    fun proxyOption(p: Proxy) = option(p.title, proxyNote(p), p.kind is ProxyKind.Http || p.check?.ok == false,
        cur?.id == p.id) { pick(Target.Via(p.id)) }

    fun matches(p: Proxy, q: String): Boolean {
        if (q.isEmpty()) return true
        val c = p.check
        return listOf(p.title, p.kind.address, p.kind.typeName, c?.ip.orEmpty(), c?.country.orEmpty(),
            Checker.country(c?.country.orEmpty())).any { it.lowercase().contains(q) }
    }

    fun fill() {
        list.removeAllViews()
        fun add(v: View) {
            if (list.childCount > 0) list.addView(divider())
            list.addView(v)
        }
        val q = query.trim().lowercase()
        if (!proxiesOnly && q.isEmpty()) {
            if (withDefault) add(option("По умолчанию",
                if (settings.mode.viaVpn) "как весь телефон — ${settings.exitTitle(settings.vpn) ?: "выход VPN"}"
                else "не в VPN (режим «${Mode.SELECTED.title}»)", false, current == Target.Default) { pick(Target.Default) })
            // «Через VPN» — через общий выход, каким бы он ни был (решение пользователя 02.12).
            val vpnTitle = settings.exitTitle(settings.vpn)
            add(option("Через VPN", if (vpnTitle != null) "общий выход — $vpnTitle" else "общий выход не выбран — нажмите на прокси на «Выходах»",
                vpnTitle == null, current == Target.Vpn) { pick(Target.Vpn) })
            add(option("Напрямую", "мимо прокси", false, current == Target.Direct) { pick(Target.Direct) })
            add(option("Блок", "запретить интернет — работает, когда VPN включён", false, current == Target.Block) { pick(Target.Block) })
        }
        if (many && cur != null && q.isEmpty() && groupId == null) {
            add(groupHead("Сейчас"))
            list.addView(divider())
            list.addView(proxyOption(cur))
        }
        var shown = 0
        var found = 0
        for (g in settings.groups) {
            if (groupId != null && g.id != groupId) continue
            val ps = g.proxies.filter { matches(it, q) }
            if (ps.isEmpty()) continue
            found += ps.size
            if (shown >= PICKER_LIMIT) continue
            add(groupHead(if (many) "${g.name} · ${ps.size}" else g.name))
            if (g.auto && q.isEmpty()) {
                list.addView(divider())
                list.addView(option("Авто — лучший из группы", "сервер выбирается сам, при сбое — следующий", false,
                    (current as? Target.Via)?.proxyId == g.autoId) { pick(Target.Via(g.autoId)) })
            }
            for (p in ps) {
                if (shown >= PICKER_LIMIT) break
                list.addView(divider())
                list.addView(proxyOption(p))
                shown++
            }
        }
        when {
            all.isEmpty() && proxiesOnly ->
                list.addView(text("Сначала добавьте прокси в «Выходах».", 14f, C.MUTED).apply { pad(14) })
            all.isNotEmpty() && found == 0 && (q.isNotEmpty() || groupId != null) ->
                add(text("Ничего не найдено", 14f, C.MUTED).apply { pad(14) })
            found > shown ->
                add(text("Показаны $shown из $found — уточните поиск", 13f, C.MUTED).apply { pad(14) })
        }
    }

    val top = if (!many && settings.groups.size < 2) null else vbox(10) {
        if (many) addView(field("", "Поиск: имя, адрес, IP, страна").apply {
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0)
            compoundDrawablePadding = dp(10)
            compoundDrawableTintList = android.content.res.ColorStateList.valueOf(C.MUTED)
            background = shape(C.BG, 12, C.BORDER)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(e: Editable?) { query = e.toString(); fill() }
            })
        })
        if (settings.groups.size > 1) {
            val chips = hbox(8)
            fun chipsFill() {
                chips.removeAllViews()
                chips.addView(chip("Все · ${all.size}", groupId == null) { groupId = null; chipsFill(); fill() })
                settings.groups.filter { it.proxies.isNotEmpty() }.forEach { g ->
                    chips.addView(chip("${g.name} · ${g.proxies.size}", groupId == g.id) { groupId = g.id; chipsFill(); fill() })
                }
            }
            chipsFill()
            addView(android.widget.HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                addView(chips)
            })
        }
    }
    fill()
    dialog = sheet(title, list, top = top, tall = many)
}

/** С какого числа прокси в выборе выхода — поиск; больше скольких строк сразу не показывать. */
private const val PICKER_SEARCH_FROM = 8
private const val PICKER_LIMIT = 150

// ---------- Включить прокси ----------

/**
 * Что сделать с прокси — сразу, без хождения по разделам: весь телефон через него (VPN включается),
 * одно приложение через него, проверить, изменить. Открывается нажатием на прокси и после добавления.
 */
internal fun MainActivity.useSheet(p: Proxy, added: Boolean = false) {
    var dialog: android.app.Dialog? = null
    val whole = settings.mode.viaVpn && settings.vpn == p.id
    val apps = settings.apps.filter { (it.target as? Target.Via)?.proxyId == p.id }
    val sites = settings.sites.filter { (it.target as? Target.Via)?.proxyId == p.id }
    val fromSub = settings.groupOf(p.id)?.sub.orEmpty().isNotEmpty()
    fun act(title: String, note: String, accent: Boolean, danger: Boolean = false, action: () -> Unit) = hbox(12) {
        pad(14, 8)
        minimumHeight = dp(52)
        background = pressable(ColorDrawable(0), 0)
        addView(vbox(2) {
            addView(text(title, 15f, if (danger) C.DANGER else if (accent) C.ACCENT else C.TEXT, bold = true, lines = 1))
            if (note.isNotEmpty()) addView(text(note, 12f, C.MUTED, lines = 2))
        }, lp(0, WRAP_CONTENT, 1f))
        addView(icon(R.drawable.ic_chevron, 0xFF6E747C.toInt(), 18))
        setOnClickListener { dialog?.dismiss(); action() }
    }
    val box = vbox(12) {
        addView(hbox(8) {
            addView(dot(proxyDot(p)))
            addView(text(proxyLine(p), 13f, C.MUTED, mono = true, lines = 1), lp(0, WRAP_CONTENT, 1f))
        })
        addView(vbox {
            background = shape(C.BG, 14, C.BORDER)
            clipToOutline = true
            addView(act(if (whole) "Весь телефон — уже через него" else "Весь телефон через него",
                if (whole) "" else "Выход для всего телефона, VPN включится сам", !whole) { useForPhone(p) })
            addView(divider())
            addView(act("Одно приложение через него",
                if (apps.isEmpty()) "Выбрать приложение — остальные как сейчас"
                else "Сейчас: " + apps.joinToString(", ") { Apps.label(this@useSheet, it.pkg) }, false) { appChooser(p) })
            addView(divider())
            addView(act("Проверить", "Отклик, выходной IP и страна", false) { checkProxies(listOf(p)) })
            addView(divider())
            // Убрать из «Назначенных»: правила приложений и сайтов на него — «по умолчанию» / удаляются (п. 2 отзыва 02.12).
            if (apps.isNotEmpty() || sites.isNotEmpty()) {
                addView(act("Убрать из правил",
                    listOfNotNull(
                        apps.takeIf { it.isNotEmpty() }?.let { a -> "приложения: " + a.joinToString(", ") { Apps.label(this@useSheet, it.pkg) } + " — станут «по умолчанию»" },
                        sites.takeIf { it.isNotEmpty() }?.let { "правил сайтов: ${it.size} — удалятся" },
                    ).joinToString("; "), false) {
                    confirm("Убрать «${p.title}» из правил?", listOfNotNull(
                        apps.takeIf { it.isNotEmpty() }?.let { a ->
                            a.joinToString(", ") { Apps.label(this@useSheet, it.pkg) } + (if (a.size == 1) " станет" else " станут") + " «по умолчанию»."
                        },
                        sites.takeIf { it.isNotEmpty() }?.let { "Правила сайтов на него удалятся: " + it.joinToString(", ") { s -> s.pattern } + "." },
                    ).joinToString(" "), "Убрать") {
                        save(settings.copy(apps = settings.apps - apps.toSet(), sites = settings.sites - sites.toSet()))
                        render()
                    }
                })
                addView(divider())
            }
            // Сервер подписки меняет только её обновление (как на ПК); здесь — лишь «Блокировать UDP».
            if (fromSub) addView(act(
                if (p.noUdp) "UDP заблокирован — разрешить" else "Блокировать UDP",
                "Для серверов без UDP или если оператор режет UDP к прокси", false) {
                save(settings.copy(groups = settings.groups.map { g ->
                    g.copy(proxies = g.proxies.map { if (it.id == p.id) it.copy(noUdp = !it.noUdp) else it })
                }))
                render()
            })
            else addView(act("Изменить", "Адрес, логин, UDP, группа", false) { form = { proxyEditView(p) }; render() })
            // Удалить — прямо отсюда, как «Удалить» в меню прокси на ПК (п. 3 отзыва 02.12). Сервер подписки — только
            // если пропал из неё: остальные возвращает обновление.
            if (!fromSub || p.gone) {
                addView(divider())
                addView(act("Удалить", if (whole) "Сейчас это общий выход — сначала выберите другой" else
                    "Правила на него станут «по умолчанию», правила сайтов на него удалятся", false, danger = true) {
                    if (whole && vpnOn()) { toast("Это общий выход — сначала выберите другой и «Переключить»"); return@act }
                    confirm("Удалить «${p.title}»?", "Правила на этот прокси станут «по умолчанию», правила сайтов на него удалятся.", "Удалить") {
                        save(settings.withoutProxy(p.id)); render()
                    }
                })
            }
        })
    }
    dialog = sheet(if (added) "Добавлен: ${p.title}" else p.title, box)
}

/** Весь телефон через прокси и включить VPN (если выключен). */
internal fun MainActivity.useForPhone(p: Proxy) {
    draftMode = null
    draftVpn = null
    // Из «Всё напрямую, кроме…» — в «Всё через VPN, кроме…» (правила сохраняются); иначе режим не трогаем.
    save(settings.copy(mode = if (settings.mode == Mode.SELECTED) Mode.ALL else settings.mode, vpn = p.id))
    if (!vpnOn()) startVpn() else Usage.add(this, p.id)
    toast("Весь телефон через ${p.title}")
    open(MainActivity.Tab.HOME)
}

/** Выбор приложения, которое пойдёт через прокси (поиск по названию). */
internal fun MainActivity.appChooser(p: Proxy) {
    var dialog: android.app.Dialog? = null
    var query = ""
    val list = vbox {
        background = shape(C.BG, 14, C.BORDER)
        clipToOutline = true
    }
    fun fill() {
        list.removeAllViews()
        val q = query.trim().lowercase()
        val items = Apps.all(this).filter { q.isEmpty() || it.label.lowercase().contains(q) || it.pkg.contains(q) }
            .sortedWith(compareBy({ settings.appTarget(it.pkg) == Target.Default }, { it.label.lowercase() }))
        if (items.isEmpty()) list.addView(text("Ничего не найдено", 14f, C.MUTED).apply { pad(14) })
        items.take(200).forEachIndexed { i, a ->
            if (i > 0) list.addView(divider())
            list.addView(row({
                dialog?.dismiss()
                save(settings.withApp(a.pkg, Target.Via(p.id)))
                RecentRules.add(this, a.pkg)
                Usage.add(this, p.id)
                if (!vpnOn()) startVpn()
                toast("${a.label} через ${p.title}")
                render()
            }) {
                addView(android.widget.ImageView(context).apply { Apps.iconInto(this@appChooser, a.pkg, this) },
                    LinearLayout.LayoutParams(dp(36), dp(36)))
                addView(text(a.label, 15f, bold = true, lines = 1), lp(0, WRAP_CONTENT, 1f))
                addView(targetPill(settings.appTarget(a.pkg)))
            })
        }
    }
    val search = field("", "Поиск приложения").apply {
        setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0)
        compoundDrawablePadding = dp(10)
        compoundDrawableTintList = android.content.res.ColorStateList.valueOf(C.MUTED)
        background = shape(C.BG, 12, C.BORDER)
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(e: Editable?) { query = e.toString(); fill() }
        })
    }
    fill()
    dialog = sheet("Через ${p.title}", list, top = search, tall = true)
}

/** Выбор группы — списком (без прокрутки вбок) и «Новая группа». */
internal fun MainActivity.groupChooser(selected: String?, onPick: (String) -> Unit): View = vbox {
    background = shape(C.BG, 14, C.BORDER)
    clipToOutline = true
    // Разделы подписки — не сюда: их содержимое меняет только обновление подписки.
    settings.groups.filter { it.sub.isEmpty() }.forEachIndexed { i, g ->
        if (i > 0) addView(divider())
        addView(option(g.name, "прокси: ${g.proxies.size}", false, g.id == selected) { onPick(g.id) })
    }
    if (childCount > 0) addView(divider())
    addView(hbox(12) {
        pad(14, 6)
        minimumHeight = dp(48)
        background = pressable(ColorDrawable(0), 0)
        addView(icon(R.drawable.ic_plus, C.ACCENT, 18))
        addView(text("Новая группа", 15f, C.ACCENT, bold = true))
        setOnClickListener {
            ask("Новая группа", "", "Создать") { name ->
                if (name.isNotEmpty()) {
                    val g = Group("g" + Ids.next(), name, emptyList())
                    save(settings.copy(groups = settings.groups + g), reload = false)
                    onPick(g.id)
                }
            }
        }
    })
}

/** Галочка с пояснением (как флажок в окне на ПК). */
/** [warnOn] — включённое подсвечивается как предупреждение (UDP, разделы); для обычных настроек — нет. */
internal fun MainActivity.checkRow(title: String, note: String, on: Boolean, warnOn: Boolean = true, toggle: () -> Unit): View = hbox(12) {
    gravity = Gravity.TOP
    pad(0, 6)
    background = pressable(ColorDrawable(0), 10)
    contentDescription = title + if (on) ", включено" else ", выключено"
    addView(FrameLayout(context).apply {
        background = if (on) shape(C.ACCENT, 6) else shape(0, 6, C.RING_OFF, 2)
        if (on) addView(icon(R.drawable.ic_check, C.ON_ACCENT, 16), FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
    }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { topMargin = dp(1) })
    addView(vbox(3) {
        addView(text(title, 15f, bold = true))
        addView(text(note, 12f, if (on && warnOn) C.WARN_SOFT else C.MUTED))
    }, lp(0, WRAP_CONTENT, 1f))
    setOnClickListener { toggle() }
}

// ---------- Вставить список ----------

internal fun MainActivity.pasteSheet() {
    var socks = true
    var groupId = settings.groups.firstOrNull { it.sub.isEmpty() }?.id
    val clip = getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
    val input = EditText(this).apply {
        setText(if (Links.parseList(clip).items.isNotEmpty()) clip else "")
        hint = "socks5://логин:пароль@1.2.3.4:1080\n1.2.3.4:8000:логин:пароль\nvless://…"
        setHintTextColor(C.FAINT)
        setTextColor(C.TEXT)
        textSize = 12f
        typeface = android.graphics.Typeface.MONOSPACE
        gravity = Gravity.TOP
        minLines = 6
        maxLines = 10
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        background = shape(C.BG, 12, C.SEG_ON)
        setPadding(dp(12), dp(12), dp(12), dp(12))
    }
    val summary = vbox(6) { background = shape(C.BG, 12, C.BORDER); pad(12) }
    val typeBox = vbox(8)
    val groupBox = vbox(8)
    val add = primary("Добавить") {}
    var dialog: android.app.Dialog? = null

    fun refresh() {
        val r = Links.parseList(input.text.toString())
        summary.removeAllViews()
        summary.addView(text("Распознано ${r.items.size}", 13f, bold = true))
        val typed = r.items.size - r.untyped - r.core
        val parts = listOfNotNull(
            if (typed > 0) "$typed — тип в ссылке" else null,
            if (r.core > 0) "${r.core} — VLESS, через Xray" else null,
        )
        if (parts.isNotEmpty()) summary.addView(text(parts.joinToString(" · "), 13f, C.MUTED))
        if (r.untyped > 0) summary.addView(text("строк без типа: ${r.untyped} — выберите ниже", 13f, C.WARN))
        r.errors.take(3).forEach { (line, e) -> summary.addView(text("строка $line: $e", 13f, C.BAD)) }
        if (r.errors.size > 3) summary.addView(text("и ещё ошибок: ${r.errors.size - 3}", 13f, C.BAD))

        typeBox.removeAllViews()
        if (r.untyped > 0) {
            typeBox.addView(text("Строки вида ip:порт:логин:пароль — это", 12f, C.MUTED))
            typeBox.addView(segmented(listOf("HTTP", "SOCKS5"), if (socks) 1 else 0) { i -> socks = i == 1; refresh() })
        }
        groupBox.removeAllViews()
        groupBox.addView(text("В группу", 12f, C.MUTED))
        groupBox.addView(groupChooser(groupId?.takeIf { id -> settings.groups.any { it.id == id && it.sub.isEmpty() } }
            ?: settings.groups.firstOrNull { it.sub.isEmpty() }?.id) { id ->
            groupId = id; refresh()
        })
        add.text = if (r.items.isEmpty()) "Добавить" else "Добавить ${r.items.size}"
        add.alpha = if (r.items.isEmpty()) 0.5f else 1f
        add.setOnClickListener {
            if (r.items.isEmpty()) return@setOnClickListener
            var s = settings
            if (s.groups.none { it.sub.isEmpty() }) s = s.copy(groups = s.groups + Group("g" + Ids.next(), "Мои", emptyList()))
            val gid = groupId?.takeIf { id -> s.groups.any { it.id == id && it.sub.isEmpty() } } ?: s.groups.first { it.sub.isEmpty() }.id
            // Повторы (тот же тип, адрес, порт, логин) с уже добавленными не добавляются.
            val have = s.proxies.map { key(it.kind) }.toHashSet()
            var added = 0
            var lastAdded: Proxy? = null
            for (it in r.items) {
                val kind = it.resolve(socks)
                if (!have.add(key(kind))) continue
                val np = Proxy("p" + Ids.next(), it.name, kind)
                s = s.withProxy(gid, np)
                lastAdded = np
                added++
            }
            save(s, reload = false)
            proxyGroup = gid
            Journal.add(this, false, "Добавлено прокси: $added" + if (added < r.items.size) " (повторов: ${r.items.size - added})" else "")
            dialog?.dismiss()
            render()
            // Один новый — сразу предложить включить; много — выбрать нужный нажатием в списке.
            if (added == 1) lastAdded?.let { pr -> useSheet(pr, added = true) }
            else if (added > 1) toast("Добавлено: $added. Нажмите на прокси, чтобы включить его")
        }
    }

    input.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(e: Editable?) = refresh()
    })
    refresh()
    dialog = sheet("Добавить прокси", vbox(14) {
        addView(addTabs(0) { dialog?.dismiss() })
        addView(text("Ссылки или строки, по одной в строке: http://, socks5://, vless://, ip:порт:логин:пароль. Повторы не добавляются.",
            12f, C.MUTED))
        addView(input, lp())
        addView(summary, lp())
        addView(typeBox, lp())
        addView(groupBox, lp())
    }, add)
}

/**
 * «Вставить / Вручную / Подписка» — один и тот же переключатель в окне вставки и в формах «Вручную» и «Подписка»:
 * способ можно сменить, не закрывая добавление (п. 23 отзыва 02.12).
 */
internal fun MainActivity.addTabs(selected: Int, close: () -> Unit = {}): View =
    segmented(listOf("Вставить", "Вручную", "Подписка"), selected) { i ->
        close()
        when (i) {
            0 -> { form = null; render(); pasteSheet() }
            1 -> { form = { proxyEditView(null) }; render() }
            else -> { form = { subFormView(null) }; render() }
        }
    }

private fun key(k: ProxyKind): String = when (k) {
    is ProxyKind.Http -> "h|${k.server.address.lowercase()}|${k.server.port}|${k.server.user}"
    is ProxyKind.Socks -> "s|${k.server.address.lowercase()}|${k.server.port}|${k.server.user}"
    is ProxyKind.VlessKind -> "v|${k.v.address.lowercase()}|${k.v.port}|${k.v.id}|${k.v.network}|${k.v.security}|${k.v.sni}|${k.v.path}|${k.v.host}"
    is ProxyKind.XrayRaw -> "x|${k.outbound}"
}

// ---------- Правило сайта ----------

internal fun MainActivity.siteSheet(rule: SiteRule?, prefill: String = "") {
    var target: Target = rule?.target ?: settings.proxy(settings.vpn)?.let { Target.Via(it.id) }
        ?: settings.proxies.firstOrNull()?.let { Target.Via(it.id) } ?: Target.Direct
    val input = field(rule?.pattern ?: prefill, "youtube.com или 1.2.3.0/24", mono = true)
    val err = text("", 12f, C.BAD)
    val listBox = vbox()
    var dialog: android.app.Dialog? = null

    // Выход — тем же окном выбора, что у приложений: поиск по сотням серверов, группы, «Авто».
    fun fill() {
        listBox.removeAllViews()
        listBox.addView(vbox {
            background = shape(C.BG, 14, C.BORDER)
            clipToOutline = true
            addView(option(targetLabel(target), "нажмите — выбрать другой выход", false, true) {
                exitPicker("Куда пускать сайт", target) { t -> target = t; fill() }
            })
        }, lp())
    }
    fill()

    val bottom = hbox(10) {
        if (rule != null) addView(text("Удалить", 15f, C.DANGER, bold = true).apply {
            gravity = Gravity.CENTER
            minHeight = dp(50)
            background = pressable(shape(0, 14, C.DANGER_LINE), 14)
            setOnClickListener {
                save(settings.copy(sites = settings.sites.filter { it != rule }))
                dialog?.dismiss(); render()
            }
        }, LinearLayout.LayoutParams(dp(110), WRAP_CONTENT))
        addView(primary(if (rule == null) "Добавить" else "Сохранить") {
            val a = Links.siteAddress(input.text.toString())
            if (a == null) { err.text = "Не похоже на домен или IP"; return@primary }
            val others = settings.sites.filter { it != rule && it.pattern != a }
            val list = if (rule == null) others + SiteRule(a, target)
                else settings.sites.map { if (it == rule) SiteRule(a, target) else it }.filter { it == SiteRule(a, target) || it.pattern != a }
            save(settings.copy(sites = list))
            Usage.addTarget(this@siteSheet, target)
            rulesSites = true
            dialog?.dismiss()
            render()
        }, lp(0, WRAP_CONTENT, 1f))
    }
    dialog = sheet("Сайт или IP", vbox(12) {
        addView(labeled("Адрес", input))
        addView(err)
        addView(text("Домен — вместе с поддоменами (www, m, api…). Ещё можно IP или подсеть: 1.2.3.4, 1.2.3.0/24. " +
            "Путь вроде /watch не учитывается — HTTPS его прячет.", 12f, C.MUTED))
        addView(text("Куда пускать", 12f, C.MUTED, bold = true))
        addView(listBox, lp())
    }, bottom)
}

// ---------- Форма прокси ----------

internal fun MainActivity.proxyEditView(p: Proxy?): View {
    val kind = p?.kind
    var type = when (kind) {
        is ProxyKind.Http -> 0
        is ProxyKind.VlessKind -> 2
        else -> 1
    }
    var groupId = p?.let { settings.groupOf(it.id)?.id } ?: proxyGroup?.takeIf { id -> settings.groups.any { it.id == id && it.sub.isEmpty() } } ?: settings.groups.firstOrNull { it.sub.isEmpty() }?.id
    val srv = (kind as? ProxyKind.Http)?.server ?: (kind as? ProxyKind.Socks)?.server
    val name = field(p?.name.orEmpty(), "необязательно")
    val addr = field(srv?.address.orEmpty(), "1.2.3.4", mono = true)
    val port = field(srv?.port?.toString().orEmpty(), "8000", mono = true, number = true)
    val user = field(srv?.user.orEmpty(), "необязательно", mono = true)
    val pass = field(srv?.pass.orEmpty(), "", mono = true, password = true)
    val link = field("", if (kind is ProxyKind.VlessKind) "вставьте новую ссылку, чтобы заменить" else "vless://…", mono = true).apply {
        isSingleLine = false
        minLines = 3
        gravity = Gravity.TOP
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }
    val err = text("", 13f, C.BAD)
    val body = vbox(14)
    val checkLine = text(p?.let { proxyLine(it) } ?: "не проверялся", 12f, C.CHIP_TEXT, mono = true, lines = 1)
    var noUdp = p?.noUdp ?: false

    fun build(): Proxy? {
        val id = p?.id ?: ("p" + Ids.next())
        val k: ProxyKind = if (type == 2) {
            val t = link.text.toString().trim()
            if (t.isEmpty()) {
                if (kind is ProxyKind.VlessKind) kind else { err.text = "Вставьте ссылку vless://"; return null }
            } else try {
                Links.parseLine(t).kind?.takeIf { it is ProxyKind.VlessKind } ?: run { err.text = "Нужна ссылка vless://"; return null }
            } catch (e: IllegalArgumentException) {
                err.text = e.message; return null
            }
        } else {
            val a = addr.text.toString().trim().removePrefix("[").removeSuffix("]")
            val v6 = a.contains(':') && android.net.InetAddresses.isNumericAddress(a)
            if (!(Links.isIpv4(a) || Links.isDomain(a) || v6)) { err.text = "Неверный адрес"; return null }
            val pt = port.text.toString().toIntOrNull()
            if (pt == null || pt !in 1..65535) { err.text = "Порт — от 1 до 65535"; return null }
            val s = ProxyServer(a, pt, user.text.toString().trim(), pass.text.toString())
            if (type == 0) ProxyKind.Http(s) else ProxyKind.Socks(s)
        }
        val keepCheck = p?.check?.takeIf { kind == k }
        return Proxy(id, name.text.toString().trim(), k, keepCheck, noUdp && k !is ProxyKind.Http)
    }

    fun fill() {
        body.removeAllViews()
        if (p == null) body.addView(addTabs(1))
        body.addView(segmented(listOf("HTTP", "SOCKS5", "Ссылка"), type) { i -> type = i; err.text = ""; fill() })
        body.addView(labeled("Название", name))
        if (type == 2) {
            if (kind is ProxyKind.VlessKind) {
                val v = kind.v
                // Лимит соединений XMUX из extra — числом (у некоторых серверов он обязателен), прочие настройки — просто «есть».
                val xmux = runCatching { org.json.JSONObject(v.extra).optJSONObject("xmux") }.getOrNull()
                val extra = when {
                    v.extra.isEmpty() -> ""
                    xmux?.has("maxConnections") == true -> " · XMUX ≤${xmux.opt("maxConnections")}"
                    else -> " · доп. настройки"
                }
                body.addView(text("Сейчас: VLESS ${v.address}:${v.port} · ${v.network} · ${v.security}$extra", 13f, C.MUTED))
            }
            body.addView(labeled("Ссылка", link))
        } else {
            body.addView(hbox(10) {
                addView(labeled("Адрес", addr), lp(0, WRAP_CONTENT, 1f))
                addView(labeled("Порт", port), LinearLayout.LayoutParams(dp(96), WRAP_CONTENT))
            })
            body.addView(labeled("Логин", user))
            body.addView(labeled("Пароль", hbox {
                background = shape(C.SURFACE, 10, C.SEG_ON)
                pass.background = null
                addView(pass.detached(), lp(0, WRAP_CONTENT, 1f))
                addView(FrameLayout(context).apply {
                    contentDescription = "Показать пароль"
                    addView(icon(R.drawable.ic_eye, C.MUTED, 18), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
                    setOnClickListener {
                        val shown = pass.inputType and InputType.TYPE_TEXT_VARIATION_PASSWORD == 0
                        pass.inputType = InputType.TYPE_CLASS_TEXT or
                            if (shown) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                        pass.setSelection(pass.text.length)
                    }
                }, LinearLayout.LayoutParams(dp(44), dp(44)))
            }))
            if (type == 0) body.addView(text("HTTP-прокси возит только TCP: звонки и игры (UDP) через него не пойдут.", 12f, C.WARN))
        }
        if (type != 0) body.addView(checkRow("Блокировать UDP",
            "Для серверов без UDP и если оператор режет UDP к прокси: UDP блокируется сразу и не уходит напрямую, " +
                "браузеры и YouTube сразу идут по TCP. Звонки и игры через этот прокси не работают.", noUdp) { noUdp = !noUdp; fill() })
        body.addView(vbox(8) {
            addView(text("Группа", 12f, C.MUTED))
            addView(groupChooser(groupId) { id -> groupId = id; fill() })
        })
        body.addView(hbox(10) {
            background = shape(C.SURFACE, 12, C.BORDER)
            pad(12, 8)
            addView(dot(p?.let(::proxyDot) ?: C.GREY_DOT))
            addView(checkLine.detached(), lp(0, WRAP_CONTENT, 1f))
            addView(soft("Проверить") {
                val pr = build() ?: return@soft
                checkLine.text = "проверка…"
                Thread {
                    val c = Checker.check(this@proxyEditView, pr)
                    ui.post { checkLine.text = proxyLine(pr.copy(check = c)) }
                }.start()
            })
        })
        body.addView(err.detached())
    }
    fill()

    return vbox(12) {
        pad(20, 8, 20, 16)
        addView(hbox(8) {
            addView(FrameLayout(context).apply {
                contentDescription = "Назад"
                addView(icon(R.drawable.ic_back, C.TEXT, 22), FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
                setOnClickListener { form = null; render() }
            }, LinearLayout.LayoutParams(dp(44), dp(44)))
            addView(text(p?.title ?: "Новый прокси", 22f, bold = true, lines = 1), lp(0, WRAP_CONTENT, 1f))
            if (p != null && (p.kind is ProxyKind.Http || p.kind is ProxyKind.Socks)) addView(iconButton(R.drawable.ic_copy, "Копировать как ссылку") {
                val s = (p.kind as? ProxyKind.Http)?.server ?: (p.kind as ProxyKind.Socks).server
                val scheme = if (p.kind is ProxyKind.Http) "http" else "socks5"
                val cred = if (s.user.isNotEmpty()) "${enc(s.user)}:${enc(s.pass)}@" else ""
                getSystemService(ClipboardManager::class.java).setPrimaryClip(
                    ClipData.newPlainText("прокси", "$scheme://$cred${if (s.address.contains(':')) "[${s.address}]" else s.address}:${s.port}"))
                toast("Скопировано (с паролем)")
            })
        })
        addView(scroll(body), lp(MATCH_PARENT, 0, 1f))
        addView(hbox(10) {
            if (p != null) addView(text("Удалить", 15f, C.DANGER, bold = true).apply {
                gravity = Gravity.CENTER
                minHeight = dp(50)
                background = pressable(shape(0, 14, C.DANGER_LINE), 14)
                setOnClickListener {
                    confirm("Удалить «${p.title}»?", "Правила на этот прокси станут «по умолчанию», правила сайтов на него удалятся.", "Удалить") {
                        save(settings.withoutProxy(p.id)); form = null; render()
                    }
                }
            }, LinearLayout.LayoutParams(dp(120), WRAP_CONTENT))
            addView(primary("Сохранить") {
                val pr = build() ?: return@primary
                var s = settings
                if (s.groups.none { it.sub.isEmpty() }) s = s.copy(groups = s.groups + Group("g" + Ids.next(), "Мои", emptyList()))
                val gid = groupId?.takeIf { id -> s.groups.any { it.id == id && it.sub.isEmpty() } } ?: s.groups.first { it.sub.isEmpty() }.id
                save(s.withProxy(gid, pr))
                proxyGroup = gid
                form = null
                render()
                if (p == null) useSheet(pr, added = true)
            }, lp(0, WRAP_CONTENT, 1f))
        })
    }
}

private fun enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")
