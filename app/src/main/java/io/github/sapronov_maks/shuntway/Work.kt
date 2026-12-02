package io.github.sapronov_maks.shuntway

import android.content.Context
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Работа по сроку без окна (В19 отзыва 02.12): обновление подписок (с проверкой после обновления) и проверки «Авто»
 * — в службе VPN, только пока VPN включён. Окно открыто — всё это делает оно само (и показывает ход); служба в это
 * время настройки не пишет. Пробуждений ради этого нет: служба ставит одно отложенное событие на ближайший срок
 * ([nextDue]); «Проверять и во сне» выключено — оно ждёт, пока телефон проснётся сам.
 */
object Work {
    /**
     * Проверить серверы (не в главном потоке). light — лёгкая (только подключение), иначе полная (HTTP/SOCKS5 —
     * напрямую, через Xray — в `:check`). Одинаковый сервер в нескольких разделах — один раз, итог — всем копиям.
     */
    fun check(ctx: Context, list: List<Proxy>, light: Boolean): Map<String, Check> {
        val todo = list.filter { !it.gone }.distinctBy { it.id }
        if (todo.isEmpty()) return emptyMap()
        val copies = todo.groupBy { serverKey(it.kind) }
        val reps = copies.values.map { it.first() }
        val got = ConcurrentHashMap<String, Check>()
        val (viaXray, plain) = reps.partition { it.kind.core && !(light && Checker.lightable(it)) }
        val pool = Executors.newFixedThreadPool(8)
        plain.forEach { p -> pool.execute { got[p.id] = if (light) Checker.light(p) else Checker.check(ctx, p) } }
        pool.shutdown()
        for (chunk in viaXray.chunked(40)) CheckService.checkMany(ctx, chunk) { p, c -> got[p.id] = c }
        pool.awaitTermination(3, TimeUnit.MINUTES)
        val out = HashMap<String, Check>()
        for (same in copies.values) {
            val c = got[same.first().id] ?: continue
            same.forEach { out[it.id] = c }
        }
        return out
    }

    /** Проверить группы и выбрать «Авто» по итогам (у групп с включённым «Авто»). */
    fun checkGroups(ctx: Context, s: Settings, groups: List<Group>, light: Boolean, now: Long): Settings {
        val res = check(ctx, groups.flatMap { it.proxies }, light)
        var out = s
        res.forEach { (id, c) -> out = out.withCheck(id, c) }
        val ids = groups.map { it.id }.toSet()
        // Итогов по группе нет (проверку не дали запустить, `:check` закрыт) — решение «Авто» не трогать: иначе
        // служба вернула бы «Авто» на первого кандидата, даже если ушла с него как с мёртвого (критика 02.12, №6).
        // Срок сдвигается — повтор в следующий раз, а не каждую минуту.
        return out.copy(groups = out.groups.map { g ->
            when {
                g.id !in ids || !g.auto -> g
                g.proxies.none { it.id in res } -> g.copy(autoChecked = now)
                else -> g.afterCheck(now)
            }
        })
    }

    /** Итог работы по сроку: новые настройки (если что-то изменилось) и серверы, о которых спросить (В17). */
    class Result(val settings: Settings, val changed: Boolean, val gone: List<String>)

    /** Всё, что подошло по сроку: подписки (и проверка после обновления), затем используемые «Авто». */
    fun runDue(ctx: Context, start: Settings, now: Long): Result {
        var s = start
        var changed = false
        val gone = mutableListOf<String>()
        for (sub in start.subs) {
            val due = sub.due() ?: continue
            if (due > now) continue
            changed = true
            runCatching { Subs.fetch(sub) }.onSuccess { f ->
                val (next, m) = Subs.merge(s, sub.id, f, now)
                s = next
                gone += m.newlyGone
                Journal.add(ctx, false, "Подписка «${sub.title}» обновлена: серверов ${m.servers}" +
                    (if (m.added > 0) ", новых ${m.added}" else "") + (if (m.changed > 0) ", изменилось ${m.changed}" else "") +
                    (if (m.gone > 0) ", пропало (оставлены — на них правила) ${m.gone}" else ""))
                // Только разделы, чьё «Авто» выбрано (решение пользователя 02.12), — не все серверы подписки.
                val used = s.usedAutos().filter { it.sub == sub.id }
                if (sub.checkAfter && used.isNotEmpty()) s = checkGroups(ctx, s, used, sub.autoCfg.light, now)
            }.onFailure { e ->
                val err = e.message ?: e.javaClass.simpleName
                s = s.copy(subs = s.subs.map { if (it.id == sub.id) it.copy(tried = now, error = err) else it })
                Journal.add(ctx, true, "Подписка «${sub.title}»: $err")
            }
        }
        for (g in s.usedAutos()) {
            val due = g.autoDue() ?: continue
            if (due > now) continue
            val cur = s.groups.firstOrNull { it.id == g.id } ?: continue
            s = checkGroups(ctx, s, listOf(cur), cur.autoCfg.light, now)
            changed = true
        }
        return Result(s, changed, gone)
    }

    /** Ближайший срок (unix, с): подписки и используемые «Авто» (autos); null — ждать нечего. */
    fun nextDue(s: Settings, autos: Boolean = true): Long? =
        (s.subs.mapNotNull { it.due() } + (if (autos) s.usedAutos().mapNotNull { it.autoDue() } else emptyList())).minOrNull()
}

/**
 * Пропавшие из подписки серверы, на которых были правила (В17): о каждом спросить пользователя, что делать. Список
 * в файле — его пополняет и служба (обновление в фоне), окно спрашивает при открытии.
 */
object GoneAsk {
    private fun file(ctx: Context) = File(ctx.filesDir, "gone_ask")

    @Synchronized
    fun add(ctx: Context, ids: List<String>) {
        if (ids.isEmpty()) return
        val all = (list(ctx) + ids).distinct()
        runCatching { file(ctx).writeText(all.joinToString("\n")) }
    }

    @Synchronized
    fun list(ctx: Context): List<String> =
        runCatching { file(ctx).readText().lines().filter { it.isNotEmpty() } }.getOrDefault(emptyList())

    @Synchronized
    fun remove(ctx: Context, id: String) {
        val rest = list(ctx).filter { it != id }
        runCatching { if (rest.isEmpty()) file(ctx).delete() else file(ctx).writeText(rest.joinToString("\n")) }
    }
}
