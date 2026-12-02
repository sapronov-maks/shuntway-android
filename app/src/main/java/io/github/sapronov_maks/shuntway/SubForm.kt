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
    var every = sub?.every ?: Every()
    val off = (sub?.off ?: emptyList()).toMutableSet()
    // «Авто» по разделам (п. 6 отзыва 02.12; на ПК — «Выход «Авто» во всех разделах» и переключатель у раздела).
    val subGroups = settings.groups.filter { sub != null && it.sub == sub.id }
    val autoOn = subGroups.filter { it.auto }.map { it.section }.toMutableSet()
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

    fun fill() {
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
            addView(text("Обновлять", 12f, C.MUTED))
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
            addView(text("Обновляется, когда вы открываете приложение и срок подошёл, и кнопкой ⟳. В фоне — ничего.",
                12f, C.MUTED))
        })

        val sections = sub?.sections.orEmpty()
        if (sections.isNotEmpty()) body.addView(vbox(8) {
            addView(text("Какие разделы брать (каждый — своя группа)", 12f, C.MUTED))
            sections.forEach { name ->
                val shown = subGroups.firstOrNull { it.section == name }?.name ?: name
                addView(checkRow(shown, (if (name in off) "не берётся" else "берётся") + if (shown != name) " · раздел «$name»" else "", name !in off) {
                    if (name in off) off -= name else off += name
                    fill()
                })
            }
        })
        val taken = subGroups.map { it.section }.distinct()
        if (taken.isNotEmpty()) body.addView(vbox(8) {
            addView(text("«Авто» — лучший сервер раздела", 12f, C.MUTED))
            val all = taken.all { it in autoOn }
            addView(checkRow("Во всех разделах", if (all) "у каждого раздела есть «Авто»" else "включить «Авто» у всех разделов сразу", all, warnOn = false) {
                if (all) autoOn.clear() else autoOn += taken
                fill()
            })
            taken.forEach { name ->
                // Переименованный раздел — под своим именем, исходное — в подписи.
                val shown = subGroups.firstOrNull { it.section == name }?.name ?: name
                val note = (if (name in autoOn) "есть «Авто»" else "без «Авто»") + if (shown != name) " · раздел «$name»" else ""
                addView(checkRow(shown, note, name in autoOn, warnOn = false) {
                    if (name in autoOn) autoOn -= name else autoOn += name
                    fill()
                })
            }
            addView(text("«Авто» сам выбирает сервер раздела по последней проверке, при сбое переходит на следующий. В фоне " +
                "ничего не проверяется. Выключенное «Авто», выбранное в правилах, станет «по умолчанию».", 12f, C.MUTED))
        })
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
        val base = sub ?: Subscription(id = "sub" + Ids.next(), url = u)
        return base.copy(url = u, client = client, userAgent = ua.text.toString().trim(), hwid = hwid.text.toString().trim(),
            every = every, off = off.toList())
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
                    confirm("Удалить подписку «${sub.title}»?", "Уберутся все её группы; правила на её серверы станут «по умолчанию».", "Удалить") {
                        save(Subs.remove(settings, sub.id)); form = null; render()
                    }
                }
            }, LinearLayout.LayoutParams(dp(120), WRAP_CONTENT))
            addView(primary("Сохранить и обновить") {
                val s = build() ?: return@primary
                val offChanged = sub != null && s.off.toSet() != sub.off.toSet()
                var next = settings.copy(subs = if (sub == null) settings.subs + s else settings.subs.map { if (it.id == s.id) s else it })
                // «Авто» разделов: выключенное — убрать из правил и общего выхода (станут «по умолчанию»).
                val autoChanged = subGroups.any { it.auto != (it.section in autoOn) }
                subGroups.filter { it.auto && it.section !in autoOn }.forEach { g -> next = next.withoutProxy(g.autoId) }
                next = next.copy(groups = next.groups.map { g -> if (g.sub == s.id && subGroups.any { it.id == g.id }) g.copy(auto = g.section in autoOn) else g })
                // Снятые галочки — разделы уходят сразу (как «Не брать этот раздел»); отмеченные вернутся при обновлении.
                if (offChanged) next.groups.filter { it.sub == s.id && it.section in s.off }.forEach { g -> next = next.withoutGroup(g) }
                save(next, reload = offChanged || autoChanged)
                form = null
                render()
                updateSub(s.id, manual = true)
            }, lp(0, WRAP_CONTENT, 1f))
        })
    }
}
