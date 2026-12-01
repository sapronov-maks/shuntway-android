package io.github.sapronov_maks.shuntway

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Журнал — только ошибки и события (включение, выключение, проверки), последние 500 строк.
 * Пишется в файл при событии (окно и служба VPN — разные процессы), без таймеров.
 */
object Journal {
    data class Line(val time: String, val warn: Boolean, val text: String)

    private const val MAX = 500
    private fun file(ctx: Context) = File(ctx.filesDir, "journal.txt")
    private fun lockFile(ctx: Context) = File(ctx.filesDir, "journal.lock")

    @Synchronized
    private fun withLock(ctx: Context, block: () -> Unit) {
        RandomAccessFile(lockFile(ctx), "rw").use { raf ->
            val ch: FileChannel = raf.channel
            val lock = ch.lock()
            try {
                block()
            } finally {
                runCatching { lock.release() }
            }
        }
    }

    @Synchronized
    fun add(ctx: Context, warn: Boolean, text: String) {
        val t = SimpleDateFormat("dd.MM HH:mm", Locale.ROOT).format(Date())
        val line = "$t\t${if (warn) "!" else "-"}\t${text.replace('\n', ' ')}"
        runCatching {
            withLock(ctx) {
                val f = file(ctx)
                val lines = if (f.exists()) f.readLines() else emptyList()
                val tmp = File(ctx.filesDir, "journal.txt.tmp")
                tmp.writeText((lines + line).takeLast(MAX).joinToString("\n", postfix = "\n"))
                if (!tmp.renameTo(f)) { f.writeText(tmp.readText()); tmp.delete() }
            }
        }
    }

    /** Новые сверху. */
    fun read(ctx: Context): List<Line> = runCatching {
        file(ctx).readLines().mapNotNull {
            val p = it.split('\t', limit = 3)
            if (p.size == 3) Line(p[0], p[1] == "!", p[2]) else null
        }.reversed()
    }.getOrDefault(emptyList())

    @Synchronized
    fun clear(ctx: Context) {
        runCatching {
            withLock(ctx) { file(ctx).delete() }
        }
    }
}
