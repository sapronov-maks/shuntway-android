package io.github.sapronov_maks.shuntway

/*
 * Мост к пересылке на C (native/hev-socks5-tunnel, файлы sw-*.c и hev-jni.c).
 * Библиотека грузится только в процессе службы VPN (":vpn") — окно её не трогает.
 */
object Native {
    init {
        System.loadLibrary("hev-socks5-tunnel")
    }

    /** Вид выхода — как SwExitType в sw-exits.h. */
    const val EXIT_BLOCK = 0
    const val EXIT_SOCKS5 = 1
    const val EXIT_HTTP = 2
    /** SOCKS5 без UDP (UDP — блок). */
    const val EXIT_SOCKS5_TCP = 3
    /** «Авто» — указатель на группу кандидатов ([setAuto]); при сбоях — подозрение ([suspect]), переход — по итогу. */
    const val EXIT_AUTO = 4
    /** Флаг к виду: выход — вход Xray (отвечает на рукопожатие сразу; «отвечает ли» — по ответу сервера). */
    const val EXIT_LATE = 0x100
    /** setSingle: всё без правила сайта — в блок (C: SW_SINGLE_BLOCK). */
    const val SINGLE_BLOCK = -3

    @JvmStatic external fun start(config: String, tunFd: Int): Boolean
    @JvmStatic external fun stop(): Boolean
    @JvmStatic external fun isRunning(): Boolean

    /** Таблица выходов и правила — только при остановленном туннеле. */
    @JvmStatic external fun clearExits()
    /** «Авто»: строка [id] — группа [idx] с кандидатами [ids] (строки таблицы, лучший первым). */
    @JvmStatic external fun setAuto(id: Int, idx: Int, ids: IntArray): Boolean
    /** «Авто» на ходу (и при работающем туннеле): новый порядок того же набора кандидатов, первый — текущий. */
    @JvmStatic external fun reorderAuto(idx: Int, ids: IntArray): Boolean
    /** В группе «Авто» не ответил ни один сервер (C перебрал всех подряд). */
    @JvmStatic external fun autoDown(idx: Int): Boolean
    /** Текущий кандидат группы «Авто» (строка таблицы) или -1. */
    @JvmStatic external fun autoCurrent(idx: Int): Int
    @JvmStatic external fun setExit(id: Int, type: Int, addr: String?, port: Int, user: String?, pass: String?): Boolean

    /** Всё без правила сайта — в один выход: Android о владельце соединения не спрашиваем. -1 — спрашивать. */
    @JvmStatic external fun setSingle(id: Int)

    /** Нужен выход «напрямую» внутри туннеля (номер [Plan.DIRECT]). */
    @JvmStatic external fun setDirect(on: Boolean)

    /** Правило сайта: домен (с поддоменами) или IP / подсеть → выход (-1 — блок). */
    @JvmStatic external fun addSite(pattern: String, id: Int): Boolean

    /** Экран «Соединения» открыт: каждое соединение — через [route] (для списка). */
    @JvmStatic external fun setWatch(on: Boolean)

    /** Уход «Авто» с упавшего сервера (с контрольной проверкой) — вкл/выкл. */
    @JvmStatic external fun autoFailover(idx: Int, on: Boolean)
    /** Экономия батареи: пересылка не ведёт счёт неудач (и меток сайтов) — только передаёт трафик. */
    @JvmStatic external fun setEco(on: Boolean)
    /** Итог контрольной проверки сервера [id] группы [idx]: dead — дальше по списку, иначе сайты «прощены». */
    @JvmStatic external fun autoVerdict(idx: Int, id: Int, dead: Boolean)
    /** Закрыть соединения: через выход [id] (у «Авто» — сервер) или все (-1, сменилась сеть). */
    @JvmStatic external fun drop(id: Int)

    /** Из C (поток «sw-event»): у «Авто» группы [idx] три неудачи подряд на сервере [id] — проверить его. */
    @JvmStatic
    fun suspect(idx: Int, id: Int) {
        TunnelService.current?.suspect(idx, id) ?: autoVerdict(idx, id, false)
    }

    /** Неудачи подряд по каждому выходу (сбрасываются успешным подключением). */
    @JvmStatic external fun fails(): IntArray

    /** Из C (поток «sw-route»). site — выход по правилу сайта, -2 — правила нет. */
    @JvmStatic
    fun route(proto: Int, src: ByteArray, srcPort: Int, dst: ByteArray, dstPort: Int, host: String?, site: Int): Int =
        Router.route(proto, src, srcPort, dst, dstPort, host, site)
}
