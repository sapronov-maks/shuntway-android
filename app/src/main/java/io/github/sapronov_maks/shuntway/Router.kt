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
 * Таблица собирается при включении VPN. Пока открыт экран «Соединения», каждое соединение ещё и
 * записывается в короткий список (только в памяти, 300 строк).
 */
object Router {
    class Table(val byUid: Map<Int, Int>, val fallback: Int, val labels: Map<Int, String>)

    /** Строка экрана «Соединения». */
    data class Entry(val time: String, val app: String, val proto: String, val target: String, val exit: String,
                     val blocked: Boolean, val site: Boolean)

    @Volatile private var cm: ConnectivityManager? = null
    @Volatile private var pm: PackageManager? = null
    @Volatile private var table = Table(emptyMap(), -1, emptyMap())
    @Volatile var watching = false
        private set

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
        watching = on
        if (!on) synchronized(log) { log.clear() }
    }

    /** Новые строки с последнего вызова. */
    fun drain(): List<Entry> = synchronized(log) { log.toList().also { log.clear() } }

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
        val id = if (site != -2) site else t.byUid[uid] ?: t.fallback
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
        val e = Entry(fmt.format(Date()), appName(uid), if (proto == 17) "UDP" else "TCP", target, exit,
            id == Plan.BLOCK, site)
        synchronized(log) {
            log.addLast(e)
            while (log.size > 300) log.removeFirst()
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
