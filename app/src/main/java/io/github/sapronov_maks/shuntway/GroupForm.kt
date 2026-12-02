package io.github.sapronov_maks.shuntway

import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout

/*
 * Настройки группы (В19 отзыва 02.12, как страница группы на ПК): название, «Автовыбор» (в группе есть «Авто»; оно
 * уходит с упавшего сервера — с контрольной проверкой) и проверка по расписанию (по умолчанию «Не проверять» —
 * решение пользователя 02.12): раз в сколько (только пока VPN включён), лёгкая или полная, переходить ли на заметно
 * более быстрый. Раздел подписки с «Авто во всех разделах» — «Авто» как у подписки, здесь не меняется.
 */

/**
 * Проверка «Авто» по расписанию: «Не проверять» или частота, вид проверки и «на более быстрый» — и для группы, и для
 * подписки целиком. kindOnly — только вид проверки (у подписки без «Авто во всех разделах»: для проверки после
 * обновления); needKind — вид нужен и без расписания (у подписки — та же проверка после обновления).
 */
internal fun MainActivity.autoCfgBlock(box: LinearLayout, cfg: () -> AutoCfg, kindOnly: Boolean = false,
                                       needKind: Boolean = false, set: (AutoCfg) -> Unit) = with(box) {
    val list = vbox {
        background = shape(C.BG, 14, C.BORDER)
        clipToOutline = true
    }
    val kind = vbox(8)
    val faster = vbox()
    fun fill() {
        list.removeAllViews()
        list.addView(option("Не проверять", "по умолчанию: сервер меняется, только когда текущий перестал отвечать",
            false, !cfg().check) { set(cfg().copy(check = false)); fill() })
        AutoCfg.EVERY.forEach { m ->
            list.addView(divider())
            val note = if (m == 30) "чаще нельзя: бережём батарею" else ""
            list.addView(option(AutoCfg.everyText(m).replaceFirstChar { it.uppercase() }, note, false, cfg().check && cfg().every == m) {
                set(cfg().copy(check = true, every = m)); fill()
            })
        }
        kind.visibility = if (kindOnly || needKind || cfg().check) View.VISIBLE else View.GONE
        faster.visibility = if (cfg().check) View.VISIBLE else View.GONE
        kind.removeAllViews()
        kind.addView(text(if (kindOnly) "Как проверять после обновления" else "Как проверять", 12f, C.MUTED))
        kind.addView(segmented(listOf("Лёгкая", "Полная"), if (cfg().light) 0 else 1) { i -> set(cfg().copy(light = i == 0)); fill() })
        kind.addView(text(if (cfg().light) "Только подключение к серверу: в разы дешевле по батарее. Сервер, который " +
            "принимает подключение, но не пускает в интернет, будет считаться живым (от такого спасает уход с упавшего)."
            else "Настоящий запрос через сервер: точно видно, работает ли он. Дороже по батарее и трафику.", 12f, C.MUTED))
        faster.removeAllViews()
        faster.addView(checkRow("Переходить на заметно более быстрый",
            if (cfg().faster) "Сервер сменится, если другой быстрее на 30 % и хотя бы на 50 мс."
            else "Выключено: сервер меняется, только когда текущий перестал отвечать.", cfg().faster, warnOn = false) {
            set(cfg().copy(faster = !cfg().faster)); fill()
        })
    }
    if (!kindOnly) {
        addView(text("Проверять по расписанию (только пока VPN включён и «Авто» выбрано)", 12f, C.MUTED))
        addView(list)
    }
    addView(kind)
    if (!kindOnly) addView(faster)
    fill()
}

/** Что делает «Авто» (у группы и у подписки). */
internal const val AUTO_NOTE = "В группе есть «Авто»: лучший сервер группы, его можно выбрать выходом. Сервер трижды " +
    "подряд не ответил — одна контрольная проверка: мёртв — сразу следующий; жив — виноваты сайты, остаёмся, их ошибки " +
    "30 минут не считаются. Пока всё работает — ни запросов, ни таймеров."

internal fun MainActivity.groupFormView(g: Group): View {
    val sub = settings.subs.firstOrNull { it.id == g.sub }
    val locked = sub?.autoAll == true
    var auto = g.auto || locked
    var cfg = if (locked) sub!!.autoCfg else g.autoCfg
    val name = field(g.name, "Название")
    val body = vbox(14)
    fun fill() {
        body.removeAllViews()
        body.addView(labeled("Название группы", name.detached()))
        if (g.sub.isNotEmpty()) body.addView(text("Раздел подписки «${sub?.title ?: ""}» (у провайдера — «${g.section}»). " +
            "Обновление подписки название не трогает.", 12f, C.MUTED))
        if (locked) {
            body.addView(vbox(6) {
                background = shape(C.SURFACE, 12, C.BORDER)
                pad(12)
                addView(text("«Авто»: как у подписки", 15f, bold = true))
                addView(text("У подписки включено «Авто во всех разделах»; ${cfg.text.replaceFirstChar { it.lowercase() }}. " +
                    "Поменять — в настройках подписки.", 12f, C.MUTED))
                addView(text("Настройки подписки", 14f, C.ACCENT, bold = true).apply {
                    setPadding(0, dp(6), 0, dp(2))
                    setOnClickListener { form = { subFormView(sub) }; render() }
                })
            })
        } else {
            body.addView(checkRow("Автовыбор", if (auto) AUTO_NOTE
                else "Включите — в группе появится «Авто»: лучший сервер группы, уходит с упавшего сам.", auto, warnOn = false) {
                auto = !auto; fill()
            })
            if (auto) body.addView(vbox(8).also { box -> autoCfgBlock(box, { cfg }) { cfg = it } })
        }
    }
    fill()
    return vbox(12) {
        pad(20, 8, 20, 16)
        addView(hbox(8) {
            addView(FrameLayout(context).apply {
                contentDescription = "Назад"
                background = pressable(ColorDrawable(0), 22)
                addView(icon(R.drawable.ic_back, C.TEXT, 22), FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
                setOnClickListener { form = null; render() }
            }, LinearLayout.LayoutParams(dp(44), dp(44)))
            addView(text("Группа «${g.name}»", 22f, bold = true, lines = 1), lp(0, WRAP_CONTENT, 1f))
        })
        addView(scroll(body), lp(MATCH_PARENT, 0, 1f))
        addView(primary("Сохранить") {
            val n = name.text.toString().trim().ifEmpty { g.name }
            fun apply(s0: Settings) {
                var s = s0.copy(groups = s0.groups.map {
                    if (it.id == g.id) it.copy(name = n, auto = if (locked) true else auto, autoCfg = if (locked) it.autoCfg else cfg) else it
                })
                if (!auto && g.auto && !locked) s = s.withoutProxy(g.autoId)
                save(s)
                if (draftVpn == g.autoId && !auto) draftVpn = null
                form = null
                render()
            }
            // Выключили «Авто», а оно выбрано — правила на него станут «Без правила»: спросить.
            if (!locked && g.auto && !auto && g.autoId in settings.referencedIds())
                confirm("Выключить «Авто» группы «${g.name}»?", "Оно сейчас выбрано: правила на него станут «Без правила».", "Выключить") { apply(settings) }
            else apply(settings)
        }, lp())
    }
}
