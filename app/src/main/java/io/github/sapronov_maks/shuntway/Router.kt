package io.github.sapronov_maks.shuntway

import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Process
import java.net.InetAddress
import java.net.InetSocketAddress
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * Какой выход у соединения: правило сайта (решил C) или приложение-владелец (uid от Android) → правило.
 * Таблица собирается при включении VPN. Пока открыт экран «Соединения» или включена настройка «Вести журнал
 * соединений», каждое соединение ещё и записывается в список (только в памяти службы, последние 500, с номерами —
 * окно забирает новые с последнего номера).
 */
object Router {
    class Table(val byUid: Map<Int, Int>, val fallback: Int, val labels: Map<Int, String>)

    /** Строка экрана «Соединения». */
    data class Entry(val n: Long, val time: String, val app: String, val proto: String, val target: String, val exit: String,
                     val blocked: Boolean, val site: Boolean)

    @Volatile private var cm: ConnectivityManager? = null
    @Volatile private var pm: PackageManager? = null
    @Volatile private var table = Table(emptyMap(), -1, emptyMap())
    /** Журнал ведётся всё время, пока VPN включён (настройка). */
    @Volatile private var keep = false
    /** Открыт экран «Соединения». */
    @Volatile private var window = false
    val watching: Boolean get() = keep || window
    private var seq = 0L

    private val log = ArrayDeque<Entry>()
    private val names = HashMap<Int, String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.ROOT)

    fun setup(cm: ConnectivityManager, pm: PackageManager, table: Table) {
        this.cm = cm
        this.pm = pm
        this.table = table
        synchronized(log) { names.clear() }
    }

    fun watch(on: Boolean) {
        window = on
        if (!watching) synchronized(log) { log.clear() }
    }

    fun keep(on: Boolean) {
        keep = on
        if (!watching) synchronized(log) { log.clear() }
    }

    /** Номер последней строки (служба перезапущена — номера начались заново) и строки после [after]. */
    fun since(after: Long): Pair<Long, List<Entry>> = synchronized(log) { seq to log.filter { it.n > after } }

    fun route(proto: Int, src: ByteArray, srcPort: Int, dst: ByteArray, dstPort: Int, host: String?, site: Int): Int {
        val t = table
        val needUid = site == -2 || watching
        val uid = if (!needUid) Process.INVALID_UID else runCatching {
            cm?.getConnectionOwnerUid(
                proto,
                InetSocketAddress(InetAddress.getByAddress(src), srcPort),
                InetSocketAddress(InetAddress.getByAddress(dst), dstPort),
            ) ?: Process.INVALID_UID
        }.getOrDefault(Process.INVALID_UID)
        // Клон приложения (второе пространство, рабочий профиль) — другой пользователь, другой uid; Android пускает
        // его в VPN вместе с оригиналом, правило — тоже оригинала (uid по модулю 100 000 — номер приложения без пользователя).
        val id = if (site != -2) site
            else t.byUid[uid] ?: (if (uid >= 0) t.byUid[uid % 100_000] else null) ?: t.fallback
        if (watching) record(proto, uid, dst, dstPort, host, id, site != -2)
        return id
    }

    private fun record(proto: Int, uid: Int, dst: ByteArray, port: Int, host: String?, id: Int, site: Boolean) {
        val target = (host ?: runCatching { InetAddress.getByAddress(dst).hostAddress }.getOrDefault("?")) + ":" + port
        val exit = when (id) {
            Plan.BLOCK -> "блок"
            Plan.DIRECT -> "напрямую"
            else -> table.labels[id] ?: "?"
        }
        val time = fmt.format(Date())
        val app = appName(uid)
        synchronized(log) {
            log.addLast(Entry(++seq, time, app, if (proto == 17) "UDP" else "TCP", target, exit, id == Plan.BLOCK, site))
            while (log.size > 500) log.removeFirst()
        }
    }

    private fun appName(uid: Int): String {
        if (uid == Process.INVALID_UID) return "Неизвестно"
        synchronized(log) { names[uid]?.let { return it } }
        val p = pm
        val name = runCatching {
            val pkg = p!!.getPackagesForUid(uid)?.firstOrNull() ?: return@runCatching "uid $uid"
            p.getApplicationLabel(p.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault("uid $uid")
        synchronized(log) { names[uid] = name }
        return name
    }
}
