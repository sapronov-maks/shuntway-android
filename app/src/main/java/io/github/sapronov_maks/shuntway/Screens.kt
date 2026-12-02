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

internal fun MainActivity.page(block: LinearLayout.() -> Unit): View = scroll(vbox(14) {
    pad(PAGE_PAD, 6, PAGE_PAD, 24)
    block()
})

internal fun MainActivity.title(s: String): View = text(s, 26f, bold = true)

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
    Target.Vpn -> if (settings.exitTitle(settings.vpn) != null) "Через VPN" else "VPN: выход не выбран"
    is Target.Via -> settings.exitTitle(t.proxyId) ?: "удалён"
}

internal fun MainActivity.targetPill(t: Target): View = when (t) {
    is Target.Via -> pill(targetLabel(t), C.OK_TEXT, C.OK_BG, 12f)
    Target.Vpn -> if (settings.exitExists(settings.vpn)) pill(targetLabel(t), C.OK_TEXT, C.OK_BG, 12f) else pill(targetLabel(t), C.WARN, C.WARN_BG, 12f)
    Target.Block -> pill("Блок", C.WARN, C.WARN_BG, 12f)
    else -> pill(targetLabel(t), C.CHIP_TEXT, C.CHIP, 12f)
}

/**
 * Сервер «как есть» — для проверки: у подписки один и тот же сервер лежит в нескольких разделах (бывает 183 строки
 * на 77 серверов) под разными id; выход Xray — без тега.
 */
internal fun serverKey(k: ProxyKind): String = when (k) {
    is ProxyKind.XrayRaw -> runCatching { org.json.JSONObject(k.outbound).apply { remove("tag") }.toString() }.getOrDefault(k.outbound)
    else -> Settings.kindJson(k).toString()
}

/**
 * Проверка по кнопке (и используемых — при включении): HTTP/SOCKS5 — по 8 одновременно напрямую; серверы через
 * Xray (VLESS, подписки) — пачками по 40 одним временным Xray в `:check`, как «Проверить группу» на ПК.
 * Одинаковый сервер в разных разделах — один раз, итог — всем его копиям (п. 4 отзыва 02.12). Ход — на месте
 * (точки и строки, [refreshRows]), в конце — числа фильтра и шапка ([refreshAfterCheck]); экран целиком не
 * пересобирается ни на одной вкладке; итог — «Проверено N, отвечают M».
 */
internal fun MainActivity.checkProxies(list: List<Proxy>, quiet: Boolean = false, light: Boolean = false, then: (() -> Unit)? = null) {
    val todo = list.filter { it.id !in checking && !it.gone }.distinctBy { it.id }
    if (todo.isEmpty()) { then?.invoke(); return }
    val copies = todo.groupBy { serverKey(it.kind) }
    val reps = copies.values.map { it.first() }
    checking += todo.map { it.id }
    refreshRows()
    var left = reps.size
    var okCount = 0
    // Итоги копятся и сохраняются (файл + строки) не чаще раза в полсекунды, а не после каждого прокси.
    val done = LinkedHashMap<String, Check>()
    var flushAt = false
    // Промежуточные итоги — только в памяти (строки на экране); файл — один раз в конце: запись настроек большой
    // подписки в главном потоке дважды в секунду давала рывки (критика 02.12).
    fun flush(final: Boolean = false) {
        flushAt = false
        if (done.isNotEmpty()) {
            var s = settings
            done.forEach { (id, c) -> s = s.withCheck(id, c) }
            done.clear()
            if (final) save(s, reload = false) else settings = s
        } else if (final) save(settings, reload = false)
        if (!isFinishing) refreshRows()
    }
    // c == null — проверить не дали (окно ушло в фон): итога нет, «проверка…» снимается.
    fun result(p: Proxy, c: Check?) = ui.post {
        val same = copies[serverKey(p.kind)].orEmpty()
        same.forEach { cp ->
            checking -= cp.id
            if (c != null) { done[cp.id] = c; checkedAt[cp.id] = System.currentTimeMillis() }
        }
        if (c?.ok == true) okCount += same.size
        if (c != null && !c.ok && same.any { it.id in settings.uses() }) Journal.add(this, true, "Проверка: ${p.title} (${p.kind.typeName}) не ответил")
        if (--left == 0) {
            flush(final = true)
            refreshAfterCheck()
            if (!quiet && todo.size > 1 && !isFinishing) toast("Проверено ${todo.size}, отвечают $okCount")
            then?.invoke()
        } else if (!flushAt) {
            flushAt = true
            ui.postDelayed({ if (flushAt) flush() }, 500)
        }
    }
    // Лёгкая (по сроку «Авто», после обновления подписки) — только подключение к серверу, без Xray (В19).
    val (viaXray, plain) = reps.partition { it.kind.core && !(light && Checker.lightable(it)) }
    if (plain.isNotEmpty()) {
        val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
        plain.forEach { p -> pool.execute { result(p, if (light) Checker.light(p) else Checker.check(this, p)) } }
        pool.shutdown()
    }
    if (viaXray.isNotEmpty()) Thread {
        for (chunk in viaXray.chunked(40)) {
            val got = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            val started = CheckService.checkMany(this, chunk) { p, c -> got += p.id; result(p, c) }
            chunk.filter { it.id !in got }.forEach { result(it, if (started) Checker.failed() else null) }
        }
    }.start()
}

// ---------- Правила ----------

/**
 * «Правила». Переключатель «Приложения / Сайты», поиск и фильтр закреплены сверху (как шапка «Выходов», п. 10 — для
 * всего приложения): длинный список листается, поиск всегда под рукой.
 */
internal fun MainActivity.rulesView(): View {
    val s = settings
    val appCount = s.apps.count { it.target != Target.Default }
    val list = vbox()
    pinned = vbox(10) {
        addView(segmented(listOf("Приложения · $appCount", "Сайты · ${s.sites.size}"), if (rulesSites) 1 else 0) { i ->
            rulesSites = i == 1; render()
        })
        if (rulesSites) addView(soft("Сайт или IP", R.drawable.ic_plus) { siteSheet(null) })
        else appsTop(this, list)
    }
    // Без заголовка «Правила»: закреплённая шапка над ним выглядела оторванной (раздел и так назван внизу).
    return page {
        if (rulesSites) sitesBlock(this) else {
            addView(card { addView(list) })
            addView(text(when (s.mode) {
                Mode.ALL_VPN -> "Режим «${s.mode.title}»: правила сейчас не действуют — весь телефон идёт через выход VPN."
                Mode.ALL -> "Остальные приложения — через ${s.exitTitle(s.vpn) ?: "выход VPN"} (режим «${s.mode.title}»). " +
                    "Правило сайта главнее правила приложения."
                Mode.SELECTED -> "Режим «${s.mode.title}»: в VPN только приложения с прокси или «Через VPN» (общий выход — " +
                    "${s.exitTitle(s.vpn) ?: "не выбран"}). Правило сайта главнее правила приложения."
            }, 12f, if (s.mode.rules) C.MUTED else C.WARN_SOFT))
        }
    }
}

/**
 * Три приложения, как только нажали на поиск (п. 12, В12 отзыва 02.12) — пусто не бывает: кому недавно меняли
 * правило → самые активные по журналу соединений (если он ведётся или вкладка была открыта) → недавно установленные
 * и обновлённые.
 */
private fun MainActivity.quickApps(): List<String> {
    val all = Apps.all(this)
    val out = LinkedHashSet<String>()
    RecentRules.top(this, 3).forEach { out += it }
    if (out.size < 3) {
        val byLabel = all.associate { it.label to it.pkg }
        val counts = HashMap<String, Int>()
        val rows = control.drain(0)?.optJSONArray("rows")
        if (rows != null) for (i in 0 until rows.length()) byLabel[rows.getJSONObject(i).optString("a")]?.let { counts.merge(it, 1, Int::plus) }
        connRows.forEach { r -> byLabel[r.optString("a")]?.let { counts.merge(it, 1, Int::plus) } }
        counts.entries.sortedByDescending { it.value }.forEach { if (out.size < 3) out += it.key }
    }
    if (out.size < 3) Apps.newest(this).forEach { if (out.size < 3) out += it }
    return out.take(3)
}

/** Поиск и «С правилами / Все» (в закреплённой шапке) и наполнение списка приложений. */
private fun MainActivity.appsTop(box: LinearLayout, list: LinearLayout) = with(box) {
    val s = settings
    val ruled = s.apps.filter { it.target != Target.Default }
    lateinit var search: android.widget.EditText
    fun head(t: String) = text(t, 12f, C.MUTED, bold = true).apply {
        setBackgroundColor(C.SURFACE2)
        setPadding(dp(14), dp(10), dp(14), dp(6))
    }
    fun fill() {
        list.removeAllViews()
        val q = appsQuery.trim().lowercase()
        // Нажали на поиск, ещё ничего не ввели — сверху 3 приложения; обычный список — под ними, а не вместо
        // (В16: назначенные не пропадают из вида).
        val quick = if (q.isEmpty() && search.hasFocus()) quickApps() else emptyList()
        if (quick.isNotEmpty()) {
            list.addView(head("Недавние"))
            quick.forEach { pkg ->
                list.addView(divider())
                list.addView(appRow(pkg, Apps.label(this@appsTop, pkg)))
            }
            list.addView(divider())
            list.addView(head(if (appsAll) "Все" else "С правилами"))
        }
        val items = (if (appsAll || q.isNotEmpty()) Apps.all(this@appsTop).map { it.pkg }
            else ruled.map { it.pkg }).let { pk ->
            (pk + if (q.isNotEmpty()) ruled.map { it.pkg } else emptyList()).distinct()
        }.map { it to Apps.label(this@appsTop, it) }
            .filter { (pkg, label) -> q.isEmpty() || label.lowercase().contains(q) || pkg.contains(q) }
            .sortedWith(compareBy({ settings.appTarget(it.first) == Target.Default }, { it.second.lowercase() }))
        if (items.isEmpty()) {
            if (quick.isNotEmpty()) list.addView(divider())
            list.addView(text(if (appsAll || q.isNotEmpty()) "Ничего не найдено" else
                "Правил пока нет. Нажмите «Все» и выберите приложение.", 14f, C.MUTED).apply { pad(14, 14) })
            return
        }
        items.take(300).forEachIndexed { i, (pkg, label) ->
            if (i > 0 || quick.isNotEmpty()) list.addView(divider())
            list.addView(appRow(pkg, label))
        }
    }
    search = searchField(appsQuery, "Поиск приложения", onFocus = { fill() }) { appsQuery = it; fill() }
    addView(search)
    addView(hbox(8) {
        addView(chip("С правилами · ${ruled.size}", !appsAll) { appsAll = false; render() })
        addView(chip("Все · ${Apps.all(this@appsTop).size}", appsAll) { appsAll = true; render() })
    })
    fill()
}

private fun MainActivity.appRow(pkg: String, label: String): View = row({ appExit(pkg, label) }) {
    addView(ImageView(context).apply {
        Apps.iconInto(this@appRow, pkg, this)
    }, LinearLayout.LayoutParams(dp(40), dp(40)))
    addView(vbox(2) {
        addView(text(label, 15f, bold = true, lines = 1))
        addView(text(pkg, 11f, C.FAINT, mono = true, lines = 1))
    }, lp(0, WRAP_CONTENT, 1f))
    addView(targetPill(settings.appTarget(pkg)))
}

/** Выход приложения; после выбора поиск очищается, клавиатура прячется (п. 21 отзыва 02.12). */
private fun MainActivity.appExit(pkg: String, label: String) {
    val old = settings.appTarget(pkg)
    exitPicker(label, old, withDefault = true) { t ->
        save(settings.withApp(pkg, t))
        // В «Недавние» — только если правило правда поменялось (выбрали то же — нет).
        if (t != old) {
            RecentRules.add(this, pkg)
            Usage.addTarget(this, t)
        }
        appsQuery = ""
        hideKeyboard()
        render()
    }
}

private fun MainActivity.sitesBlock(box: LinearLayout) = with(box) {
    val s = settings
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

private const val CONN_LIST = "conn-list"
private const val CONN_MAX = 500

private val connTick = object : Runnable {
    var act: MainActivity? = null
    override fun run() {
        val a = act ?: return
        // Ушли с экрана, открыли форму или пауза — сбор останавливается (служба больше не спрашивает Android
        // о каждом соединении); вернутся на экран — начнётся снова.
        // VPN выключен — спрашивать службу каждую секунду незачем; включат — экран начнёт сбор заново.
        if (a.tab != MainActivity.Tab.CONNECTIONS || a.form != null || a.connPaused || !a.vpnOn()) {
            a.stopConnections()
            return
        }
        val got = a.control.drain(a.connSeq)
        val top = got?.optLong("top") ?: a.connSeq
        // Служба VPN перезапускалась — номера начались заново: показанное остаётся, берём всё новое.
        if (got != null && top < a.connSeq) a.connSeq = 0
        val fresh = got?.optJSONArray("rows") ?: org.json.JSONArray()
        if (fresh.length() > 0) a.connSeq = fresh.getJSONObject(fresh.length() - 1).optLong("n", a.connSeq)
        if (fresh.length() > 0) {
            val list = a.window.decorView.findViewWithTag<android.widget.LinearLayout>(CONN_LIST)
            val wasEmpty = a.connRows.isEmpty()
            for (i in 0 until fresh.length()) a.connRows.add(0, fresh.getJSONObject(i))
            while (a.connRows.size > CONN_MAX) a.connRows.removeAt(a.connRows.size - 1)
            if (list == null || wasEmpty) a.render()
            else {
                // Только новые строки сверху (а не весь экран заново): 200 карточек раз в секунду — дорого.
                // Пролистали вниз — то, что читаете, не уезжает: прокрутка сдвигается на высоту новых строк.
                val sv = generateSequence(list.parent) { it.parent }.filterIsInstance<android.widget.ScrollView>().firstOrNull()
                val before = list.height
                for (i in fresh.length() - 1 downTo 0) list.addView(a.connRow(fresh.getJSONObject(i)), 0)
                while (list.childCount > CONN_MAX) list.removeViewAt(list.childCount - 1)
                if (sv != null && sv.scrollY > 0) {
                    val y = sv.scrollY
                    sv.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                        override fun onPreDraw(): Boolean {
                            sv.viewTreeObserver.removeOnPreDrawListener(this)
                            sv.scrollTo(0, y + (list.height - before).coerceAtLeast(0))
                            return true
                        }
                    })
                }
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
    if (on && !connPaused && connTick.act == null) {
        // Собираем, только пока открыт этот экран.
        control.watch(true)
        connTick.act = this
        // Журнал ведётся — накопленное показать сразу, а не через секунду «Пока ничего».
        ui.postDelayed(connTick, if (settings.connLog) 0 else 1000)
    }
    // Название, пауза и что собирается — закреплены сверху (как шапка «Выходов»), листается только список.
    pinned = vbox(6) {
        addView(hbox(8) {
            addView(title("Соединения"), lp(0, WRAP_CONTENT, 1f))
            addView(iconButton(if (connPaused) R.drawable.ic_play else R.drawable.ic_pause, if (connPaused) "Продолжить" else "Пауза") {
                connPaused = !connPaused
                if (connPaused) stopConnections()
                render()
            })
        })
        addView(hbox(8) {
            addView(dot(if (on && !connPaused) C.ACCENT else C.GREY_DOT, 8))
            addView(text(when {
                !on -> "VPN выключен — соединений нет"
                settings.connLog -> "Журнал ведётся всё время, пока VPN включён · нажмите — правило для сайта"
                else -> "Собираются, только пока экран открыт. Чтобы видеть всё — «Настройки» → «Журнал соединений»"
            }, 12f, C.MUTED), lp(0, WRAP_CONTENT, 1f))
        })
    }
    return page {
        if (connRows.isEmpty() && on) addView(text("Пока ничего. Откройте любое приложение, которое идёт через VPN.", 14f, C.MUTED))
        addView(vbox(8) {
            tag = CONN_LIST
            connRows.forEach { r -> addView(connRow(r)) }
        })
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

/**
 * Ход проверки и скачивания обновления — только строка под версией (раньше каждый процент пересобирал весь экран —
 * «мерцает на каждом проценте», отзыв 02.12). Найденная версия и так видна зелёной строкой — её не повторять.
 */
internal fun MainActivity.setUpdateStatus(msg: String) {
    updateStatus = msg
    val line = updLine ?: return
    if (!line.isAttachedToWindow) return
    val pending = Updater.pending(this) != null
    line.text = if (pending && msg.startsWith("Доступна версия")) lastCheckText() else msg
}

/** Что «Настройки» показывают о службе VPN: Xray (запущен / нет / ещё не известно), «Постоянный VPN» и блокировка без VPN. */
internal fun MainActivity.settingsStateSig(): String =
    control.state().let { st ->
        "${vpnOn()}|${st?.let { if (it.has("xray")) it.optBoolean("xray") else null }}|${AlwaysOn.known(this)}|" +
            "${st?.optBoolean("always_on")}|${st?.optBoolean("lockdown")}"
    }

/** «?» у экономии батареи: что перестанет работать само и что работает как обычно. */
private fun MainActivity.ecoHelp() {
    var dialog: android.app.Dialog? = null
    val box = vbox(8) {
        addView(text("Само приложение ничего не делает: работает только VPN и то, что вы нажимаете.", 14f, C.TEXT))
        addView(text("Перестанет работать само", 12f, C.MUTED, bold = true).apply { setPadding(0, dp(4), 0, 0) })
        listOf("обновление подписок — только кнопкой ⟳", "проверка серверов после обновления подписки",
            "«Авто»: замирает на текущем сервере — без проверок (и при включении VPN) и без ухода с упавшего",
            "подсказка «прокси не отвечает» — узнать можно ⟳",
            "«Проверять и во сне»", "уведомление «VPN выключился»",
            "журнал соединений", "поиск новой версии — только кнопкой «Проверить»").forEach { s ->
            addView(hbox(8) {
                addView(text("—", 14f, C.WARN))
                addView(text(s, 14f, C.TEXT), lp(0, WRAP_CONTENT, 1f))
            })
        }
        addView(text("Работает как обычно", 12f, C.MUTED, bold = true).apply { setPadding(0, dp(4), 0, 0) })
        addView(text("VPN и правила; всё, что нажимаете сами (⟳, «Проверить все»): упал сервер «Авто» — ⟳ у группы " +
            "выберет живой.", 14f, C.TEXT))
        addView(text("Выключите экономию — вернутся прежние настройки. Включите одну из них сами — экономия выключится.", 13f, C.MUTED))
    }
    dialog = sheet("Экономия батареи", box, bottom = primary("Понятно") { dialog?.dismiss() })
}

/** Включить / выключить экономию батареи — с подтверждением. */
private fun MainActivity.ecoToggle() {
    if (settings.ecoOn) confirm("Выключить экономию батареи?", "Вернутся настройки, что были до экономии: обновление " +
        "подписок, проверка «Авто» по расписанию, уведомление «VPN выключился» и остальное.", "Выключить") {
        save(settings.withoutEco())
        render()
    } else confirm("Включить экономию батареи?", "Подписки будут обновляться только кнопкой ⟳; «Авто» замрёт на " +
        "текущем сервере — без проверок и без ухода с упавшего; не будет уведомления «VPN выключился» и журнала " +
        "соединений. VPN и правила работают как обычно.", "Включить") {
        save(settings.withEco())
        render()
    }
}

/** Настройки тихого уведомления VPN в Android (канала ещё нет — VPN не включали — уведомления приложения целиком). */
private fun MainActivity.openNotifySettings() {
    val nm = getSystemService(android.app.NotificationManager::class.java)
    val i = if (nm.getNotificationChannel(TunnelService.CHANNEL_QUIET) != null)
        android.content.Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID, TunnelService.CHANNEL_QUIET)
    else android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
    runCatching { startActivity(i.putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName)) }
        .onFailure { toast("Откройте: Настройки → Уведомления → Shuntway") }
}

internal fun MainActivity.settingsView(): View = page {
    addView(title("Настройки"))
    val st = control.state()
    if (st != null && st.has("always_on")) AlwaysOn.set(this@settingsView, st.optBoolean("always_on"), st.optBoolean("lockdown"))
    settingsSig = settingsStateSig()
    // VPN включён, а связи со службой ещё нет — не «не запущен», а «узнаю…» (В6: Xray работал, а написано «не запущен»).
    val xray: Boolean? = when {
        !vpnOn() -> false
        st == null || !st.has("xray") -> null
        else -> st.optBoolean("xray")
    }

    // Экономия батареи (02.12): только здесь; включена — пока все её настройки экономные.
    val eco = settings.ecoOn
    val ecoTag = if (eco) " Выключено экономией батареи." else ""
    addView(section("Экономия батареи"))
    addView(card {
        addView(hbox(12) {
            gravity = Gravity.TOP
            pad(14, 12)
            background = pressable(if (eco) shape(C.OK_BG, 0) else android.graphics.drawable.ColorDrawable(0), 0)
            contentDescription = "Экономия батареи, " + if (eco) "включена" else "выключена"
            addView(vbox(3) {
                addView(hbox(8) {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(text("Экономия батареи", 15f, bold = true))
                    addView(text("?", 12f, C.MUTED, bold = true).apply {
                        gravity = Gravity.CENTER
                        background = shape(0, 11, C.RING_OFF, 2)
                        contentDescription = "Что делает экономия батареи"
                        setOnClickListener { ecoHelp() }
                    }, LinearLayout.LayoutParams(dp(22), dp(22)))
                })
                addView(text(if (eco) "Включена: подписки — только кнопкой ⟳, «Авто» замерло на текущем сервере, без уведомления " +
                    "«VPN выключился», журнала соединений и поиска новой версии. VPN и правила — как обычно."
                    else "Приложение не будет делать ничего само, кроме VPN. Нажмите — спросит подтверждение.", 12f, C.MUTED))
            }, lp(0, WRAP_CONTENT, 1f))
            addView(FrameLayout(context).apply {
                background = if (eco) shape(C.ACCENT, 6) else shape(0, 6, C.RING_OFF, 2)
                if (eco) addView(icon(R.drawable.ic_check, C.ON_ACCENT, 16), FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
            }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { topMargin = dp(1) })
            setOnClickListener { ecoToggle() }
        })
    })

    addView(section("Защита от утечек"))
    addView(card {
        val always = AlwaysOn.known(this@settingsView)
        addView(row({ openVpnSettings() }) {
            addView(vbox(3) {
                addView(hbox(8) {
                    addView(text("Настройка Android «Постоянный VPN»", 15f, bold = true), lp(0, WRAP_CONTENT, 1f))
                    addView(when (always) {
                        true -> pill("включена", C.OK_TEXT, C.OK_BG, 12f)
                        false -> pill("не включена", C.WARN, C.WARN_BG, 12f)
                        null -> pill("узнаем при включении VPN", C.CHIP_TEXT, C.CHIP, 12f)
                    })
                })
                addView(text(when (always) {
                    true -> "Android включает VPN сам, и после перезагрузки телефона."
                    else -> "С ним Android включает VPN сам, и после перезагрузки. Нажмите → ⚙ у Shuntway → «Постоянный VPN»."
                }, 12f, C.MUTED))
            }, lp(0, WRAP_CONTENT, 1f))
            addView(icon(R.drawable.ic_external, 0xFF6E747C.toInt(), 18))
        })
        addView(divider())
        // Меняет только Android (приложению эту настройку менять нельзя): отметка — как там сейчас, нажатие — туда.
        addView(checkRow("Блокировать соединения без VPN",
            if (always != true) "Настройка Android, включается после «Постоянного VPN». С ней, если VPN выключится, " +
                "напрямую не уйдёт ничего — но и интернета не будет, пока не включите. Нажмите → ⚙ у Shuntway."
            else "Настройка Android. VPN выключился — напрямую не уйдёт ничего, но и интернета не будет, пока не " +
                "включите. Happ при ней не включится. Нажмите → ⚙ у Shuntway.",
            always == true && AlwaysOn.lockdown(this@settingsView), warnOn = false) { openVpnSettings() }.apply { pad(14, 10) })
        addView(divider())
        addView(checkRow("Сообщать, если VPN выключился сам",
            "Если Android закроет VPN (сам он его не включит), придёт уведомление — нажатие включит снова. Смотрит раз в " +
                "15 минут, пока телефон не спит, без пробуждений.$ecoTag",
            settings.notifyDown, warnOn = false) {
            // save сам скажет службе (сторож включится или снимется).
            save(settings.copy(notifyDown = !settings.notifyDown))
            render()
        }.apply { pad(14, 10) })
    })

    addView(section("Значок"))
    addView(card {
        addView(checkRow("Значок VPN в шторке",
            if (settings.notifyIcon) "Уведомление «VPN включён» со значком в строке состояния."
            else "Тихое уведомление внизу шторки. Убрать его приложение не может: Android требует его у работающего VPN.",
            settings.notifyIcon) {
            // Служба перевыпускает уведомление сразу (save → перечитать настройки), выключать VPN не нужно.
            val on = !settings.notifyIcon
            if (on) askNotifications()
            save(settings.copy(notifyIcon = on))
            render()
        }.apply { pad(14, 10) })
        // В2 отзыва 02.12: «эту шторку нельзя отключить» — совсем скрыть можно только в Android, туда и ведём.
        if (!settings.notifyIcon) {
            addView(divider())
            addView(row({ openNotifySettings() }) {
                addView(vbox(2) {
                    addView(text("Скрыть уведомление совсем", 15f, bold = true))
                    addView(text("Откроются настройки уведомления в Android: выключите его там. VPN продолжит работать.", 12f, C.MUTED))
                }, lp(0, WRAP_CONTENT, 1f))
                addView(icon(R.drawable.ic_external, 0xFF6E747C.toInt(), 18))
            })
        }
    })

    addView(section("Соединения"))
    addView(card {
        addView(checkRow("Вести журнал соединений",
            "Пока VPN включён, запоминаются последние 500 соединений: какое приложение, куда, через какой выход — видно в " +
                "«Соединениях», даже если экран был закрыт. Выключено — собираются, только пока экран открыт. " +
                "Немного расходует батарею.$ecoTag",
            settings.connLog, warnOn = false) {
            save(settings.copy(connLog = !settings.connLog))
            render()
        }.apply { pad(14, 10) })
    })

    // В19: проверки «Авто» и обновление подписок идут только пока VPN включён; во сне — только если разрешено.
    addView(section("Проверки и подписки"))
    addView(card {
        addView(checkRow("Проверять и во сне",
            if (settings.sleepWork) "Android будит телефон к сроку проверки «Авто» или обновления подписки (не чаще " +
                "примерно раза в 15 минут). Немного расходует батарею."
            else "Пока телефон спит, проверки и обновления ждут: сделаются, когда он проснётся сам (экран, звонок). " +
                "Лишних пробуждений нет. Упавший сервер «Авто» сменит и во сне — при первой же неудачной попытке соединения.$ecoTag",
            settings.sleepWork, warnOn = false) {
            save(settings.copy(sleepWork = !settings.sleepWork))
            render()
        }.apply { pad(14, 10) })
    })

    addView(section("Ядро для VLESS и т.п."))
    addView(card {
        addView(row(null) {
            addView(vbox(2) {
                addView(text("Xray", 15f, bold = true))
                addView(text("Запускается, только пока нужен VLESS", 12f, C.MUTED))
            }, lp(0, WRAP_CONTENT, 1f))
            addView(when (xray) {
                true -> pill("запущен", C.OK_TEXT, C.OK_BG, 12f)
                false -> pill("не запущен", C.CHIP_TEXT, C.CHIP, 12f)
                null -> pill("узнаю…", C.CHIP_TEXT, C.CHIP, 12f)
            })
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
                // Найденная версия и так видна строкой ниже (зелёным, с «Обновить») — здесь не повторять.
                val status = updateStatus?.takeUnless { upd != null && it.startsWith("Доступна версия") }
                addView(text(status ?: lastCheckText(), 12f, C.MUTED).also { updLine = it })
            }, lp(0, WRAP_CONTENT, 1f))
            addView(plain("Проверить") {
                setUpdateStatus("Проверка…")
                Updater.checkNow(this@settingsView) { msg ->
                    // Нашлась новая версия или пропала — появляется/уходит строка «Обновить»: перерисовка один раз.
                    if ((Updater.pending(this@settingsView) != null) != (upd != null)) { updateStatus = msg; render() }
                    else setUpdateStatus(msg)
                }
            })
        })
        addView(divider())
        addView(checkRow("Искать новую версию", "Раз в сутки, когда открываете приложение. Кнопка «Проверить» — всегда.$ecoTag",
            settings.updateCheck, warnOn = false) {
            save(settings.copy(updateCheck = !settings.updateCheck), reload = false)
            render()
        }.apply { pad(14, 10) })
        if (upd != null) {
            addView(divider())
            addView(row(null) {
                addView(vbox(2) {
                    addView(text("Доступна версия ${upd.name}", 15f, C.ACCENT, bold = true))
                    if (upd.notes.isNotBlank()) addView(text(upd.notes.trim(), 12f, C.MUTED, lines = 4))
                }, lp(0, WRAP_CONTENT, 1f))
                addView(primary("Обновить") {
                    Updater.install(this@settingsView, upd) { msg -> setUpdateStatus(msg) }
                }.apply { setPadding(dp(16), 0, dp(16), 0) }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(44)))
            })
        }
    })
    addView(text("Новая версия ставится только кнопкой «Обновить», прокси и настройки сохраняются. Других фоновых дел " +
        "нет, кроме тех, что заданы у подписок и «Авто» групп (только пока VPN включён); соединения не держатся, " +
        "пока нет трафика.", 12f, C.MUTED))

    // Как на ПК: «Поддержать» и нижняя строка с версией и ссылкой на GitHub.
    // Как на ПК: «Поддержать проект» — текст и кнопка «Поддержать…» (страница в браузере).
    addView(section("Поддержать проект"))
    addView(card {
        addView(vbox(12) {
            pad(14, 12, 14, 14)
            addView(text("Shuntway бесплатная, без рекламы и телеметрии. Если она вам пригодилась, можно поддержать её " +
                "развитие картой или криптовалютой.", 14f, C.TEXT))
            addView(primary("Поддержать…") { openLink(SUPPORT_URL) }, lp())
        })
    })
    addView(section("Проект"))
    addView(card {
        addView(row({ openLink(REPO_URL) }) {
            addView(text("Исходный код — GitHub", 15f), lp(0, WRAP_CONTENT, 1f))
            addView(icon(R.drawable.ic_external, 0xFF6E747C.toInt(), 18))
        })
    })
    addView(text("Shuntway ${BuildConfig.VERSION_NAME} · © 2026 Sapronov-Maks", 12f, C.FAINT).apply { gravity = Gravity.CENTER },
        lp().apply { topMargin = dp(4) })
}

internal const val SUPPORT_URL = "https://sapronov-maks.github.io/shuntway/support.html"
private const val REPO_URL = "https://github.com/sapronov-maks/shuntway-android"

internal fun MainActivity.openLink(url: String) {
    runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
        .onFailure { toast("Не открылось: $url") }
}

private fun MainActivity.lastCheckText(): String {
    val t = Updater.lastChecked(this)
    if (t == 0L) return "Ещё не проверялось"
    return "Проверено " + java.text.SimpleDateFormat("d MMM, HH:mm", java.util.Locale.forLanguageTag("ru")).format(java.util.Date(t))
}

private fun MainActivity.backupMenu() {
    android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
        .setTitle("Копия настроек")
        .setMessage("В файле — прокси с паролями и ссылки подписок открытым текстом: храните его как пароль. Серверы подписок " +
                "в файл не пишутся — после загрузки скачаются заново, свои названия групп и «Авто» сохранятся.")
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
        addView(step("2", false, "Добавить прокси", "«Выходы» → «Добавить прокси»: ссылки или строки, по одной в строке."))
        addView(step("3", false, "Включить", "Нажмите на прокси — он станет выходом, — затем «Выключено» вверху, чтобы включить."))
    }), lp(MATCH_PARENT, 0, 1f))
    addView(vbox(8) {
        pad(24, 8, 24, 20)
        // Подсказка про второй VPN — над кнопкой, всегда на виду (в прокрутке она уходила под кнопку и срезалась).
        addView(text("Одновременно на Android работает один VPN: пока включён ${getString(R.string.app_name)}, другой (например, Happ) " +
            "выключается. Удалять его не нужно.", 13f, C.WARN_SOFT).apply { background = shape(C.WARN_BG, 12, C.WARN_LINE); pad(14, 10) })
        addView(primary("Разрешить VPN") {
            form = null
            val ask = android.net.VpnService.prepare(this@firstRunView)
            if (ask != null) {
                @Suppress("DEPRECATION")
                startActivityForResult(ask, MainActivity.REQ_VPN)
            } else {
                FirstRun.done(this@firstRunView)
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
