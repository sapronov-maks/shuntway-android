package io.github.sapronov_maks.shuntway

import android.content.Context
import java.io.File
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

    @Synchronized
    fun add(ctx: Context, warn: Boolean, text: String) {
        val t = SimpleDateFormat("dd.MM HH:mm", Locale.ROOT).format(Date())
        val line = "$t\t${if (warn) "!" else "-"}\t${text.replace('\n', ' ')}"
        runCatching {
            val f = file(ctx)
            val lines = if (f.exists()) f.readLines() else emptyList()
            f.writeText((lines + line).takeLast(MAX).joinToString("\n", postfix = "\n"))
        }
    }

    /** Новые сверху. */
    fun read(ctx: Context): List<Line> = runCatching {
        file(ctx).readLines().mapNotNull {
            val p = it.split('\t', limit = 3)
            if (p.size == 3) Line(p[0], p[1] == "!", p[2]) else null
        }.reversed()
    }.getOrDefault(emptyList())

    fun clear(ctx: Context) {
        file(ctx).delete()
    }
}
