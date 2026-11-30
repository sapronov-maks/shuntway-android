package io.github.sapronov_maks.shuntway

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.provider.Settings as AndroidSettings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import org.json.JSONObject

/* Разделы окна — по макету (артефакт Design 29.11). */

private const val PAGE_PAD = 20

private fun MainActivity.page(block: LinearLayout.() -> Unit): View = scroll(vbox(14) {
    pad(PAGE_PAD, 20, PAGE_PAD, 24)
    block()
})

private fun MainActivity.title(s: String): View = text(s, 26f, bold = true)

// ---------- общие подписи ----------

internal fun MainActivity.proxyLine(p: Proxy): String {
    val c = p.check
    return when {
        c == null -> when {
            p.kind.core -> "через Xray · не проверялся"
            p.name.isEmpty() -> "не проверялся"
            else -> "${p.kind.address}:${p.kind.port} · не проверялся"
        }
        !c.ok -> "не ответил · ${c.at}"
        else -> listOf(c.ip, c.country, "${c.ms} мс").filter { it.isNotEmpty() }.joinToString(" · ")
    }
}

internal fun proxyDot(p: Proxy): Int = when {
    p.check == null -> C.GREY_DOT
    p.check.ok -> C.ACCENT
    else -> C.BAD
}

internal fun MainActivity.targetLabel(t: Target): String = when (t) {
    Target.Default -> if (settings.mode.viaVpn) "как все" else "не в VPN"
    Target.Direct -> "Напрямую"
    Target.Block -> "Блок"
    is Target.Via -> settings.proxy(t.proxyId)?.title ?: "удалён"
}

internal fun MainActivity.targetPill(t: Target): View = when (t) {
    is Target.Via -> pill(targetLabel(t), C.OK_TEXT, C.OK_BG, 12f)
    Target.Block -> pill("Блок", C.WARN, C.WARN_BG, 12f)
    else -> pill(targetLabel(t), C.CHIP_TEXT, C.CHIP, 12f)
}

// ---------- Главная ----------

internal fun MainActivity.homeView(): View {
    val st = Status.read(this)
    val on = st.state == Status.State.ON
    val s = settings
    val failing = control.state()?.optJSONArray("failing")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
    // Выход или приложения не выбраны: VPN работает, но всё идёт напрямую — сказать под кнопкой.
    val directNote = when {
        !on -> null
        s.mode.viaVpn && s.proxy(s.vpn) == null -> "Выход не выбран — пока всё идёт напрямую"
        s.mode == Mode.SELECTED && s.sites.isEmpty() && s.apps.none { it.target is Target.Via || it.target == Target.Block } ->
            "Приложения не выбраны — пока всё идёт напрямую"
        else -> null
    }
    val ruleApps = s.apps.filter { it.target != Target.Default }
    val mainExit = if (s.mode.viaVpn) s.proxy(s.vpn) else null
    val badExit = when {
        !on -> null
        mainExit != null && mainExit.title in failing -> mainExit.title
        s.mode == Mode.SELECTED -> failing.firstOrNull()
        else -> null
    }

    return page {
        Updater.pending(this@homeView)?.let { upd ->
            addView(row({ open(MainActivity.Tab.SETTINGS) }) {
                background = pressable(shape(0xFF10221A.toInt(), 14, C.ACCENT_LINE), 14)
                addView(text("Доступна версия ${upd.name} — обновить в «Настройках»", 14f, C.ACCENT, bold = true), lp(0, WRAP_CONTENT, 1f))
                addView(icon(R.drawable.ic_chevron, C.ACCENT, 18))
            })
        }
        addView(hbox {
            addView(text(getString(R.string.app_name), 15f, C.MUTED, bold = true), lp(0, WRAP_CONTENT, 1f))
            addView(text(when (s.mode) {
                Mode.ALL_VPN -> "Весь телефон в VPN"
                Mode.ALL -> "Весь телефон в VPN · исключений: ${ruleApps.size}"
                Mode.SELECTED -> "Приложений в VPN: ${ruleApps.count { it.target != Target.Direct }}"
            }, 13f, C.MUTED))
        })

        // Кнопка и состояние
        addView(card(24) {
            gravity = Gravity.CENTER_HORIZONTAL
            pad(20, 28, 20, 24)
            val (ring, fill, fg) = when {
                badExit != null -> Triple(C.WARN, C.WARN_BG, C.WARN)
                on -> Triple(C.ACCENT, 0xFF10221A.toInt(), C.ACCENT)
                else -> Triple(0xFF3A3E45.toInt(), 0xFF141619.toInt(), C.MUTED)
            }
            addView(FrameLayout(context).apply {
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(fill); setStroke(dp(2), ring) }
                contentDescription = if (on) "Выключить VPN" else "Включить VPN"
                addView(icon(R.drawable.ic_power, fg, 52), FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER))
                setOnClickListener { if (on) stopVpn() else startVpn() }
            }, LinearLayout.LayoutParams(dp(132), dp(132)).apply { gravity = Gravity.CENTER_HORIZONTAL })
            addView(View(context), lp(MATCH_PARENT, dp(16)))
            val head = when {
                badExit != null -> "Прокси не отвечает"
                on -> "Включено"
                st.state == Status.State.ERROR -> "Не включилось"
                else -> "Выключено"
            }
            addView(text(head, if (badExit != null) 22f else 24f, bold = true).apply { gravity = Gravity.CENTER }, lp())
            val sub = when {
                badExit != null -> "$badExit не отвечает.\nПриложения через него — без интернета, само ничего не переключается."
                directNote != null -> directNote
                on && s.mode.viaVpn -> "Весь телефон через ${mainExit?.title ?: "—"}"
                on -> "Только выбранные приложения"
                st.state == Status.State.ERROR -> st.text
                else -> "Всё идёт напрямую"
            }
            addView(text(sub, 14f, when {
                badExit != null || st.state == Status.State.ERROR -> C.CHIP_TEXT
                directNote != null -> C.WARN_SOFT
                else -> C.MUTED
            })
                .apply { gravity = Gravity.CENTER }, lp().apply { topMargin = dp(4) })
            if (badExit != null) {
                addView(hbox(8) {
                    addView(plain("Проверить") { open(MainActivity.Tab.PROXIES); checkAll() }, lp(0, WRAP_CONTENT, 1f))
                    addView(text("Сменить выход", 14f, 0xFF241806.toInt(), bold = true).apply {
                        gravity = Gravity.CENTER
                        minHeight = dp(44)
                        background = pressable(shape(C.WARN, 12), 12)
                        setOnClickListener {
                            if (s.mode.viaVpn) exitPicker("Выход для всего телефона", s.vpn?.let { Target.Via(it) }, proxiesOnly = true) { t ->
                                save(settings.copy(vpn = (t as Target.Via).proxyId)); render()
                            } else { rulesSites = false; open(MainActivity.Tab.RULES) }
                        }
                    }, lp(0, WRAP_CONTENT, 1f))
                }, lp().apply { topMargin = dp(16) })
            }
        })

        addView(modePicker())

        if (s.proxies.isEmpty()) {
            addView(card {
                addView(row({ open(MainActivity.Tab.PROXIES) }) {
                    addView(vbox(3) {
                        addView(text("Прокси ещё нет", 16f, bold = true))
                        addView(text("Добавьте свои прокси: вставьте список или введите вручную", 13f, C.MUTED))
                    }, lp(0, WRAP_CONTENT, 1f))
                    addView(icon(R.drawable.ic_chevron, 0xFF6E747C.toInt(), 20))
                })
            })
        } else if (s.mode.viaVpn) {
            addView(card {
                addView(row({ exitPicker("Выход для всего телефона", s.vpn?.let { Target.Via(it) }, proxiesOnly = true) { t ->
                    save(settings.copy(vpn = (t as Target.Via).proxyId)); render()
                } }) {
                    addView(vbox(3) {
                        addView(text("Выход для всего телефона", 12f, C.MUTED))
                        if (mainExit == null) addView(text("Не выбран — нажмите", 16f, C.WARN, bold = true))
                        else {
                            addView(hbox(8) {
                                addView(text(mainExit.title, 16f, bold = true))
                                addView(pill(mainExit.kind.typeName))
                            })
                            addView(text(proxyLine(mainExit), 12f, if (badExit != null) C.WARN else C.MUTED, mono = true))
                        }
                    }, lp(0, WRAP_CONTENT, 1f))
                    addView(icon(R.drawable.ic_chevron, 0xFF6E747C.toInt(), 20))
                })
            })
        }

        // Правила по приложениям — кратко («Всё через VPN» — правила не действуют, но сохранены)
        val shown = if (s.mode == Mode.ALL) ruleApps else ruleApps.filter { it.target != Target.Direct }
        if (!s.mode.rules) addView(text("В режиме «${s.mode.title}» правила приложений и сайтов не действуют — " +
            "они сохранены и заработают в других режимах.", 12f, C.MUTED))
        else addView(card {
            addView(row({ rulesSites = false; open(MainActivity.Tab.RULES) }) {
                addView(vbox(6) {
                    addView(text(if (s.mode == Mode.ALL) "Исключения" else "Через VPN", 12f, C.MUTED))
                    if (shown.isEmpty()) addView(text(
                        if (s.mode == Mode.ALL) "Нет — все приложения через выход VPN" else "Нет — выберите приложения в «Правилах»",
                        14f, C.MUTED))
                    shown.take(3).forEach { a ->
                        addView(text("${Apps.label(this@homeView, a.pkg)}  →  ${targetLabel(a.target)}", 14f))
                    }
                    if (shown.size > 3) addView(text("и ещё ${shown.size - 3} — все в «Правилах»", 14f, C.MUTED))
                    if (s.sites.isNotEmpty()) addView(text("Правил сайтов: ${s.sites.size}", 14f, C.MUTED))
                }, lp(0, WRAP_CONTENT, 1f))
                addView(icon(R.drawable.ic_chevron, 0xFF6E747C.toInt(), 20))
            })
        })

        if (s.mode == Mode.SELECTED && s.sites.isEmpty() && directNote == null)
            addView(text("Остальные приложения идут напрямую, мимо VPN, — батарея на них не тратится.", 12f, C.MUTED))
        if (s.sites.isNotEmpty() && s.mode.rules)
            addView(text("Есть правила сайтов — через VPN идёт весь телефон, «напрямую» делает само приложение.", 12f, C.MUTED))
        if (on && st.text.isNotEmpty()) addView(text(st.text, 12f, C.WARN_SOFT))
    }
}

/** Выбор режима — три строки с пояснением (в три кнопки в ряд названия не помещаются). */
private fun MainActivity.modePicker(): View = card {
    Mode.entries.forEachIndexed { i, m ->
        if (i > 0) addView(divider())
        val on = settings.mode == m
        addView(row({ if (!on) { save(settings.copy(mode = m)); render() } }) {
            addView(FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setStroke(dp(2), if (on) C.ACCENT else C.RING_OFF)
                }
                if (on) addView(View(context).apply {
                    background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(C.ACCENT) }
                }, FrameLayout.LayoutParams(dp(10), dp(10), Gravity.CENTER))
            }, LinearLayout.LayoutParams(dp(20), dp(20)))
            addView(vbox(2) {
                addView(text(m.title, 15f, if (on) C.TEXT else C.CHIP_TEXT, bold = on))
                addView(text(m.note, 12f, C.MUTED))
            }, lp(0, WRAP_CONTENT, 1f))
            contentDescription = "Режим: ${m.title}"
        })
    }
}

// ---------- Прокси ----------

internal fun MainActivity.proxiesView(): View {
    val s = settings
    val group = s.groups.firstOrNull { it.id == proxyGroup } ?: s.groups.firstOrNull()
    proxyGroup = group?.id
    return page {
        addView(hbox(8) {
            addView(title("Прокси"), lp(0, WRAP_CONTENT, 1f))
            addView(hbox(8) {
                background = pressable(shape(C.SURFACE, 12, C.BORDER), 12)
                pad(14, 0)
                minimumHeight = dp(44)
                addView(icon(R.drawable.ic_paste, C.TEXT, 18))
                addView(text("Вставить", 14f, bold = true))
                setOnClickListener { pasteSheet() }
            }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(44)))
            addView(iconButton(R.drawable.ic_plus, "Добавить прокси вручную") { form = { proxyEditView(null) }; render() })
        })

        addView(android.widget.HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(hbox(8) {
                s.groups.forEach { g ->
                    addView(chip("${g.name} · ${g.proxies.size}", g.id == group?.id) { proxyGroup = g.id; render() }.apply {
                        setOnLongClickListener { groupMenu(g); true }
                    })
                }
                addView(chip("+", false) {
                    ask("Новая группа", "", "Создать") { name ->
                        if (name.isNotEmpty()) {
                            val g = Group("g" + Ids.next(), name, emptyList())
                            save(settings.copy(groups = settings.groups + g), reload = false)
                            proxyGroup = g.id
                            render()
                        }
                    }
                }.apply { contentDescription = "Новая группа" })
            })
        })

        if (group == null || group.proxies.isEmpty()) {
            addView(text(
                if (group == null) "Прокси ещё нет. «Вставить» — список строк или ссылок, «+» — ввести вручную."
                else "В группе «${group.name}» пока нет прокси.", 14f, C.MUTED))
            return@page
        }

        addView(soft("Проверить все", R.drawable.ic_refresh) { checkAll() })

        // Много прокси — поиск по имени, адресу, IP, стране; список перестраивается на месте (поле не теряет фокус).
        val listBox = vbox()
        val many = group.proxies.size > 8
        if (many) addView(field(proxyQuery, "Поиск: имя, адрес, IP, страна").apply {
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0)
            compoundDrawablePadding = dp(10)
            compoundDrawableTintList = android.content.res.ColorStateList.valueOf(C.MUTED)
            background = shape(C.SURFACE, 12, C.BORDER)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(e: Editable?) { proxyQuery = e.toString(); proxyRows(group, listBox) }
            })
        })
        addView(card { addView(listBox) })
        proxyRows(group, listBox)
        addView(text("Нажмите на прокси, чтобы включить его для всего телефона или приложения. " +
            "Проверка — только кнопкой: отклик, выходной IP и страна; сами по себе прокси не проверяются.", 12f, C.MUTED))
    }
}

/** Строки прокси группы (с поиском [MainActivity.proxyQuery]); не больше 200 сразу. */
private fun MainActivity.proxyRows(group: Group, box: LinearLayout) = with(box) {
    removeAllViews()
    val s = settings
    val q = proxyQuery.trim().lowercase()
    val items = group.proxies.filter { p ->
        q.isEmpty() || listOf(p.title, p.kind.address, p.kind.typeName, p.check?.ip.orEmpty(), p.check?.country.orEmpty(),
            Checker.country(p.check?.country.orEmpty())).any { it.lowercase().contains(q) }
    }
    if (items.isEmpty()) addView(text("Ничего не найдено", 14f, C.MUTED).apply { pad(14, 14) })
    items.take(200).forEachIndexed { i, p ->
                if (i > 0) addView(divider())
                addView(hbox(4) {
                    pad(14, 6, 4, 6)
                    addView(hbox(12) {
                        minimumHeight = dp(44)
                        background = pressable(android.graphics.drawable.ColorDrawable(0), 0)
                        // Нажатие — включить (весь телефон / приложение), проверить, изменить; долгое — сразу изменить.
                        setOnClickListener { useSheet(p) }
                        setOnLongClickListener { form = { proxyEditView(p) }; render(); true }
                        addView(dot(if (p.id in checking) C.MUTED else proxyDot(p)))
                        addView(vbox(3) {
                            addView(hbox(8) {
                                addView(text(p.title, 15f, bold = true, lines = 1))
                                addView(pill(p.kind.typeName))
                                if (s.mode.viaVpn && s.vpn == p.id) addView(pill("выход", C.OK_TEXT, C.OK_BG))
                                if (!p.udp) addView(pill("без UDP", C.WARN, 0xFF2A2213.toInt()))
                            })
                            addView(text(if (p.id in checking) "проверка…" else proxyLine(p), 12f, C.MUTED, mono = true, lines = 1))
                        }, lp(0, WRAP_CONTENT, 1f))
                    }, lp(0, WRAP_CONTENT, 1f))
                    addView(FrameLayout(context).apply {
                        contentDescription = "Проверить ${p.title}"
                        background = pressable(android.graphics.drawable.ColorDrawable(0), 22)
                        addView(icon(R.drawable.ic_refresh, C.MUTED, 18), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
                        setOnClickListener { checkProxies(listOf(p)) }
                    }, LinearLayout.LayoutParams(dp(44), dp(44)))
                })
    }
    if (items.size > 200) addView(text("Показаны 200 из ${items.size} — уточните поиск", 13f, C.MUTED).apply { pad(14, 14) })
}

private fun MainActivity.groupMenu(g: Group) {
    android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
        .setTitle(g.name)
        .setItems(arrayOf("Переименовать", "Удалить группу")) { _, which ->
            if (which == 0) ask("Название группы", g.name, "Сохранить") { n ->
                if (n.isNotEmpty()) { save(settings.copy(groups = settings.groups.map { if (it.id == g.id) it.copy(name = n) else it }), reload = false); render() }
            } else confirm("Удалить «${g.name}»?", "Удалятся и прокси в ней (${g.proxies.size}); правила на них станут «по умолчанию».", "Удалить") {
                var s = settings
                g.proxies.forEach { s = s.withoutProxy(it.id) }
                save(s.copy(groups = s.groups.filter { it.id != g.id }))
                proxyGroup = null
                render()
            }
        }.show()
}

internal fun MainActivity.checkAll() {
    val g = settings.groups.firstOrNull { it.id == proxyGroup } ?: settings.groups.firstOrNull() ?: return
    checkProxies(g.proxies)
}

/** Проверка порциями по 8 — в фоне, только по кнопке. */
internal fun MainActivity.checkProxies(list: List<Proxy>) {
    val todo = list.filter { it.id !in checking }
    if (todo.isEmpty()) return
    checking += todo.map { it.id }
    render()
    val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
    todo.forEach { p ->
        pool.execute {
            val c = Checker.check(this, p)
            ui.post {
                checking -= p.id
                save(settings.withCheck(p.id, c), reload = false)
                if (!c.ok) Journal.add(this, true, "Проверка: ${p.title} (${p.kind.typeName}) не ответил")
                if (!isFinishing && form == null) render()
            }
        }
    }
    pool.shutdown()
}

// ---------- Правила ----------

internal fun MainActivity.rulesView(): View = page {
    val s = settings
    addView(title("Правила"))
    val appCount = s.apps.count { it.target != Target.Default }
    addView(segmented(listOf("Приложения · $appCount", "Сайты · ${s.sites.size}"), if (rulesSites) 1 else 0) { i ->
        rulesSites = i == 1; render()
    })
    if (rulesSites) sitesBlock(this) else appsBlock(this)
}

private fun MainActivity.appsBlock(box: LinearLayout) = with(box) {
    val s = settings
    val search = field(appsQuery, "Поиск").apply {
        setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0)
        compoundDrawablePadding = dp(10)
        compoundDrawableTintList = android.content.res.ColorStateList.valueOf(C.MUTED)
        background = shape(C.SURFACE, 12, C.BORDER)
    }
    addView(search)
    val ruled = s.apps.filter { it.target != Target.Default }
    addView(hbox(8) {
        addView(chip("С правилами · ${ruled.size}", !appsAll) { appsAll = false; render() })
        addView(chip("Все · ${Apps.all(this@appsBlock).size}", appsAll) { appsAll = true; render() })
    })
    val list = vbox()
    addView(card { addView(list) })
    fun fill() {
        list.removeAllViews()
        val q = appsQuery.trim().lowercase()
        val items = (if (appsAll || q.isNotEmpty()) Apps.all(this@appsBlock).map { it.pkg }
            else ruled.map { it.pkg }).let { pk ->
            (pk + if (q.isNotEmpty()) ruled.map { it.pkg } else emptyList()).distinct()
        }.map { it to Apps.label(this@appsBlock, it) }
            .filter { (pkg, label) -> q.isEmpty() || label.lowercase().contains(q) || pkg.contains(q) }
            .sortedWith(compareBy({ settings.appTarget(it.first) == Target.Default }, { it.second.lowercase() }))
        if (items.isEmpty()) {
            list.addView(text(if (appsAll || q.isNotEmpty()) "Ничего не найдено" else
                "Правил пока нет. Нажмите «Все» и выберите приложение.", 14f, C.MUTED).apply { pad(14, 14) })
            return
        }
        items.take(300).forEachIndexed { i, (pkg, label) ->
            if (i > 0) list.addView(divider())
            list.addView(row({ appExit(pkg, label) }) {
                addView(ImageView(context).apply {
                    Apps.icon(this@appsBlock, pkg)?.let(::setImageDrawable)
                }, LinearLayout.LayoutParams(dp(40), dp(40)))
                addView(vbox(2) {
                    addView(text(label, 15f, bold = true, lines = 1))
                    addView(text(pkg, 11f, C.FAINT, mono = true, lines = 1))
                }, lp(0, WRAP_CONTENT, 1f))
                addView(targetPill(settings.appTarget(pkg)))
            })
        }
    }
    fill()
    search.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(e: Editable?) { appsQuery = e.toString(); fill() }
    })
    addView(text(when (s.mode) {
        Mode.ALL_VPN -> "Режим «${s.mode.title}»: правила сейчас не действуют — весь телефон идёт через выход VPN."
        Mode.ALL -> "Остальные приложения — через ${s.proxy(s.vpn)?.title ?: "выход VPN"} (режим «${s.mode.title}»). " +
            "Правило сайта главнее правила приложения."
        Mode.SELECTED -> "Режим «${s.mode.title}»: в VPN только приложения с прокси. Правило сайта главнее правила приложения."
    }, 12f, if (s.mode.rules) C.MUTED else C.WARN_SOFT))
}

private fun MainActivity.appExit(pkg: String, label: String) {
    exitPicker(label, settings.appTarget(pkg), withDefault = true) { t ->
        save(settings.withApp(pkg, t)); render()
    }
}

private fun MainActivity.sitesBlock(box: LinearLayout) = with(box) {
    val s = settings
    addView(soft("Сайт или IP", R.drawable.ic_plus) { siteSheet(null) })
    if (s.sites.isEmpty()) {
        addView(text("Правил сайтов нет. Пример: youtube.com → NL, gosuslugi.ru → напрямую.", 14f, C.MUTED))
    } else addView(card {
        s.sites.forEachIndexed { i, r ->
            if (i > 0) addView(divider())
            addView(row({ siteSheet(r) }) {
                addView(vbox(2) {
                    addView(text(r.pattern, 14f, mono = true, lines = 1))
                    addView(text(when {
                        r.pattern.contains('/') -> "подсеть"
                        Links.isIpv4(r.pattern) || r.pattern.contains(':') -> "адрес"
                        else -> "и поддомены"
                    }, 12f, C.FAINT))
                }, lp(0, WRAP_CONTENT, 1f))
                addView(targetPill(r.target))
            })
        }
    })
    addView(text("Действуют во всех приложениях и главнее их правил. Пока есть правила сайтов, через VPN идёт весь телефон.", 12f, C.MUTED))
    addView(text("Браузер с «Безопасным DNS» прячет имена сайтов — в нём работают только правила по IP.", 12f, C.WARN_SOFT))
}

// ---------- Соединения ----------

private val connTick = object : Runnable {
    var act: MainActivity? = null
    override fun run() {
        val a = act ?: return
        if (a.tab != MainActivity.Tab.CONNECTIONS || a.form != null) return
        if (!a.connPaused) {
            val fresh = a.control.drain()
            if (fresh.length() > 0) {
                for (i in 0 until fresh.length()) a.connRows.add(0, fresh.getJSONObject(i))
                while (a.connRows.size > 200) a.connRows.removeAt(a.connRows.size - 1)
                a.render()
            }
        }
        a.ui.postDelayed(this, 1000)
    }
}

internal fun MainActivity.stopConnections() {
    ui.removeCallbacks(connTick)
    connTick.act = null
    control.watch(false)
}

internal fun MainActivity.connectionsView(): View {
    val on = vpnOn()
    if (on && connTick.act == null) {
        // Собираем, только пока открыт этот экран.
        control.watch(true)
        connTick.act = this
        ui.postDelayed(connTick, 1000)
    }
    return page {
        addView(hbox(8) {
            addView(title("Соединения"), lp(0, WRAP_CONTENT, 1f))
            addView(iconButton(if (connPaused) R.drawable.ic_play else R.drawable.ic_pause, if (connPaused) "Продолжить" else "Пауза") {
                connPaused = !connPaused; render()
            })
        })
        addView(hbox(8) {
            addView(dot(if (on && !connPaused) C.ACCENT else C.GREY_DOT, 8))
            addView(text(if (on) "Собираются, только пока экран открыт · нажмите — правило для сайта"
                else "VPN выключен — соединений нет", 12f, C.MUTED), lp(0, WRAP_CONTENT, 1f))
        })
        if (connRows.isEmpty() && on) addView(text("Пока ничего. Откройте любое приложение, которое идёт через VPN.", 14f, C.MUTED))
        connRows.forEach { r -> addView(connRow(r)) }
    }
}

private fun MainActivity.connRow(r: JSONObject): View = vbox(4) {
    background = pressable(shape(C.SURFACE, 12, C.BORDER), 12)
    pad(12, 10)
    val blocked = r.optBoolean("b")
    addView(hbox(8) {
        addView(text(r.optString("a"), 14f, bold = true, lines = 1), lp(0, WRAP_CONTENT, 1f))
        addView(pill(r.optString("p")))
        addView(text(r.optString("e") + if (r.optBoolean("s")) " · сайт" else "", 12f,
            if (blocked) C.WARN else if (r.optString("e") == "напрямую") C.CHIP_TEXT else C.OK_TEXT, bold = true))
    })
    addView(hbox(8) {
        addView(text(r.optString("h"), 12f, C.MUTED, mono = true, lines = 1), lp(0, WRAP_CONTENT, 1f))
        addView(text(r.optString("t"), 11f, C.FAINT, mono = true))
    })
    setOnClickListener {
        val host = r.optString("h").substringBeforeLast(':').trim('[', ']')
        siteSheet(null, Links.siteAddress(host) ?: host)
    }
}

// ---------- Настройки ----------

internal fun MainActivity.settingsView(): View = page {
    addView(title("Настройки"))
    val xrayOn = control.state()?.optBoolean("xray") == true

    addView(section("Защита от утечек"))
    addView(card {
        addView(row({
            runCatching { startActivity(Intent(AndroidSettings.ACTION_VPN_SETTINGS)) }
                .onFailure { toast("Откройте: Настройки → Сеть → VPN") }
        }) {
            addView(vbox(3) {
                addView(text("Постоянный VPN", 15f, bold = true))
                addView(text("Откроет настройки Android: «Постоянный VPN» и «Блокировать без VPN». Включено — без приложения интернета нет.",
                    12f, C.MUTED))
            }, lp(0, WRAP_CONTENT, 1f))
            addView(icon(R.drawable.ic_external, 0xFF6E747C.toInt(), 18))
        })
    })

    addView(section("Ядро для VLESS и т.п."))
    addView(card {
        addView(row(null) {
            addView(vbox(2) {
                addView(text("Xray", 15f, bold = true))
                addView(text("Запускается, только пока нужен VLESS", 12f, C.MUTED))
            }, lp(0, WRAP_CONTENT, 1f))
            addView(pill(if (xrayOn) "запущен" else "не запущен", if (xrayOn) C.OK_TEXT else C.CHIP_TEXT,
                if (xrayOn) C.OK_BG else C.CHIP, 12f))
        })
        addView(divider())
        addView(row(null) {
            addView(text("Версия", 14f, C.MUTED), lp(0, WRAP_CONTENT, 1f))
            addView(text(BuildConfig.XRAY_VERSION, 13f, mono = true))
        })
    })

    addView(section("Приложение"))
    addView(card {
        val warns = Journal.read(this@settingsView).count { it.warn }
        addView(row({ form = { logView() }; render() }) {
            addView(text("Журнал", 15f), lp(0, WRAP_CONTENT, 1f))
            if (warns > 0) addView(text("предупреждений: $warns", 12f, C.MUTED))
            addView(icon(R.drawable.ic_chevron, 0xFF6E747C.toInt(), 18))
        })
        addView(divider())
        addView(row({ backupMenu() }) {
            addView(text("Копия настроек", 15f), lp(0, WRAP_CONTENT, 1f))
            addView(text("в файл / из файла", 12f, C.MUTED))
            addView(icon(R.drawable.ic_chevron, 0xFF6E747C.toInt(), 18))
        })
    })

    addView(section("Обновление"))
    addView(card {
        val upd = Updater.pending(this@settingsView)
        addView(row(null) {
            addView(vbox(2) {
                addView(text("Версия ${BuildConfig.VERSION_NAME}", 15f))
                addView(text(updateStatus ?: lastCheckText(), 12f, C.MUTED))
            }, lp(0, WRAP_CONTENT, 1f))
            addView(plain("Проверить") {
                updateStatus = "Проверка…"
                render()
                Updater.checkNow(this@settingsView) { msg -> updateStatus = msg; render() }
            })
        })
        if (upd != null) {
            addView(divider())
            addView(row(null) {
                addView(vbox(2) {
                    addView(text("Доступна версия ${upd.name}", 15f, C.ACCENT, bold = true))
                    if (upd.notes.isNotBlank()) addView(text(upd.notes.trim(), 12f, C.MUTED, lines = 4))
                }, lp(0, WRAP_CONTENT, 1f))
                addView(primary("Обновить") {
                    Updater.install(this@settingsView, upd) { msg -> updateStatus = msg; render() }
                }.apply { setPadding(dp(16), 0, dp(16), 0) }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(44)))
            })
        }
    })
    addView(text("Новая версия ищется раз в сутки, когда открываете приложение, или кнопкой «Проверить». " +
        "Ставится только кнопкой «Обновить», прокси и настройки сохраняются. Других фоновых дел нет: " +
        "прокси сами не проверяются, соединения не держатся, пока нет трафика.", 12f, C.MUTED))
}

private fun MainActivity.lastCheckText(): String {
    val t = Updater.lastChecked(this)
    if (t == 0L) return "Ещё не проверялось"
    return "Проверено " + java.text.SimpleDateFormat("d MMM, HH:mm", java.util.Locale.forLanguageTag("ru")).format(java.util.Date(t))
}

private fun MainActivity.backupMenu() {
    android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
        .setTitle("Копия настроек")
        .setMessage("В файле — прокси с паролями открытым текстом. Храните его как пароль.")
        .setPositiveButton("Сохранить в файл") { _, _ ->
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/json").putExtra(Intent.EXTRA_TITLE, "shuntway-настройки.json"), MainActivity.REQ_EXPORT)
        }
        .setNeutralButton("Загрузить из файла") { _, _ ->
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*"), MainActivity.REQ_IMPORT)
        }
        .setNegativeButton("Отмена", null)
        .show()
}

// ---------- Журнал ----------

internal fun MainActivity.logView(): View = vbox(14) {
    pad(PAGE_PAD, 12, PAGE_PAD, 0)
    val lines = Journal.read(this@logView)
    addView(hbox(8) {
        addView(FrameLayout(context).apply {
            contentDescription = "Назад"
            addView(icon(R.drawable.ic_back, C.TEXT, 22), FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
            setOnClickListener { form = null; render() }
        }, LinearLayout.LayoutParams(dp(44), dp(44)))
        addView(text("Журнал", 22f, bold = true), lp(0, WRAP_CONTENT, 1f))
        addView(plain("Копировать") {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(
                ClipData.newPlainText("журнал", lines.joinToString("\n") { "${it.time}  ${it.text}" }))
            toast("Журнал скопирован")
        })
        addView(plain("Очистить", C.MUTED) { Journal.clear(this@logView); render() })
    })
    addView(text("Только ошибки и события, последние 500 строк.", 12f, C.MUTED))
    addView(scroll(vbox(14) {
        if (lines.isEmpty()) addView(text("Пусто.", 14f, C.MUTED))
        else addView(card(14) {
            lines.forEachIndexed { i, l ->
                if (i > 0) addView(divider())
                addView(hbox(10) {
                    pad(12, 10)
                    gravity = Gravity.TOP
                    addView(text(l.time, 12f, C.FAINT, mono = true))
                    addView(dot(if (l.warn) C.WARN else C.GREY_DOT, 8).apply {
                        (layoutParams as LinearLayout.LayoutParams).topMargin = dp(5)
                    })
                    addView(text(l.text, 13f, if (l.warn) C.WARN_SOFT else C.CHIP_TEXT), lp(0, WRAP_CONTENT, 1f))
                })
            }
        })
        pad(0, 0, 0, 24)
    }), lp(MATCH_PARENT, 0, 1f))
}

// ---------- Первый запуск ----------

internal fun MainActivity.firstRunView(): View = vbox {
    // Текст — в прокрутке, кнопка — всегда внизу на виду (на телефоне с крупным шрифтом она не уезжает за экран).
    addView(scroll(vbox(16) {
        pad(24, 40, 24, 16)
        addView(hbox(14) {
            addView(FrameLayout(context).apply {
                background = shape(0xFF10221A.toInt(), 16, C.ACCENT_LINE)
                addView(icon(R.drawable.ic_power, C.ACCENT, 26), FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))
            }, LinearLayout.LayoutParams(dp(52), dp(52)))
            addView(vbox(2) {
                addView(text(getString(R.string.app_name), 24f, bold = true))
                addView(text("Свой выход для каждого приложения", 14f, C.MUTED))
            }, lp(0, WRAP_CONTENT, 1f))
        })
        addView(text("Приложения и сайты идут через ваши прокси или напрямую — как вы решите.", 15f, C.CHIP_TEXT))
        addView(text("Как начать", 12f, C.MUTED, bold = true))
        fun step(n: String, on: Boolean, head: String, body: String) = hbox(12) {
            gravity = Gravity.TOP
            background = shape(C.SURFACE, 14, if (on) C.ACCENT_LINE else C.BORDER)
            pad(14, 12)
            addView(text(n, 13f, if (on) C.ON_ACCENT else C.TEXT, bold = true).apply {
                gravity = Gravity.CENTER
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(if (on) C.ACCENT else C.SEG_ON) }
            }, LinearLayout.LayoutParams(dp(26), dp(26)))
            addView(vbox(3) {
                addView(text(head, 15f, bold = true))
                addView(text(body, 13f, C.MUTED))
            }, lp(0, WRAP_CONTENT, 1f))
        }
        addView(step("1", true, "Разрешить VPN", "Кнопка внизу. Android спросит «Запрос на подключение» — нажмите «OK». Один раз."))
        addView(step("2", false, "Добавить прокси", "Раздел «Прокси» → «Вставить»: ссылки или строки, по одной в строке."))
        addView(step("3", false, "Включить", "Нажмите на прокси → «Весь телефон через него». Или выберите приложения."))
        addView(text("Одновременно на Android работает один VPN: пока включён ${getString(R.string.app_name)}, другой (например, Happ) " +
            "выключается. Удалять его не нужно.", 13f, C.WARN_SOFT).apply { background = shape(C.WARN_BG, 12, C.WARN_LINE); pad(14, 12) })
    }), lp(MATCH_PARENT, 0, 1f))
    addView(vbox(6) {
        pad(24, 8, 24, 20)
        addView(primary("Разрешить VPN") {
            form = null
            val ask = android.net.VpnService.prepare(this@firstRunView)
            if (ask != null) {
                @Suppress("DEPRECATION")
                startActivityForResult(ask, MainActivity.REQ_VPN)
            } else {
                FirstRun.done(this@firstRunView)
                askNotifications()
                render()
            }
        })
        addView(text("Позже", 14f, C.MUTED).apply {
            gravity = Gravity.CENTER
            minHeight = dp(40)
            setOnClickListener { FirstRun.done(this@firstRunView); form = null; render() }
        }, lp())
    })
}
