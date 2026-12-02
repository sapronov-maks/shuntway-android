package io.github.sapronov_maks.shuntway

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Обновление из выпусков GitHub (публичный репозиторий): проверка — раз в сутки при открытии окна
 * или кнопкой в «Настройках»; ставится только кнопкой «Обновить». В фоне ничего не делает.
 * Файл выпуска — `Shuntway-<версия>-<архитектура>.apk` (например `Shuntway-0.2-arm64-v8a.apk`);
 * номер версии — [versionKey], так же считается versionCode в сборке.
 * Окно приложения исключено из VPN — проверка и скачивание идут напрямую.
 */
object Updater {
    private const val REPO = "sapronov-maks/shuntway-android"
    private const val CHECK_EVERY_MS = 24 * 60 * 60 * 1000L
    private const val MAX_API_BODY = 1024 * 1024
    private val APK = Regex("""^Shuntway-(\d+(?:\.\d+){0,2})-([A-Za-z0-9_]+(?:-[A-Za-z0-9_]+)?)\.apk$""", RegexOption.IGNORE_CASE)

    data class Release(val code: Long, val name: String, val notes: String, val url: String)

    private val exec = Executors.newSingleThreadExecutor()
    private val installing = AtomicBoolean(false)
    private val main = Handler(Looper.getMainLooper())

    /** «1.2.3» → 1002003 — как versionCode в app/build.gradle.kts. */
    fun versionKey(v: String): Long {
        val p = v.split('.').map { it.toLongOrNull() ?: 0L } + listOf(0L, 0L, 0L)
        return p[0] * 1_000_000 + p[1] * 1_000 + p[2]
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("update", Context.MODE_PRIVATE)

    private fun abi(): String = Build.SUPPORTED_ABIS.firstOrNull { it == "arm64-v8a" || it == "x86_64" } ?: "arm64-v8a"

    fun current(ctx: Context): Long = ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode

    /** Найденная новая версия (если новее установленной). */
    fun pending(ctx: Context): Release? {
        val sp = prefs(ctx)
        val code = sp.getLong("code", 0)
        if (code <= current(ctx)) return null
        return Release(code, sp.getString("name", "").orEmpty(), sp.getString("notes", "").orEmpty(), sp.getString("url", "").orEmpty())
    }

    fun lastChecked(ctx: Context): Long = prefs(ctx).getLong("checked", 0)

    /** GET к API GitHub: тело ответа (не больше [MAX_API_BODY]). */
    private fun api(path: String): String {
        val c = URL("https://api.github.com/repos/$REPO/$path").openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 15_000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "Shuntway-Android")
        return try {
            if (c.responseCode != 200) throw IllegalStateException("GitHub ответил ${c.responseCode}")
            c.inputStream.use { inp ->
                val b = inp.readNBytes(MAX_API_BODY + 1)
                if (b.size > MAX_API_BODY) throw IllegalStateException("ответ слишком большой")
                b.toString(Charsets.UTF_8)
            }
        } finally {
            c.disconnect()
        }
    }

    /** Файл выпуска для этой архитектуры (черновики и предварительные — нет). */
    private fun pick(rel: JSONObject, want: String): Release? {
        if (rel.optBoolean("draft") || rel.optBoolean("prerelease")) return null
        val assets = rel.optJSONArray("assets") ?: return null
        var best: Release? = null
        for (j in 0 until assets.length()) {
            val a = assets.getJSONObject(j)
            val m = APK.find(a.optString("name")) ?: continue
            if (!m.groupValues[2].equals(want, ignoreCase = true)) continue
            val code = versionKey(m.groupValues[1])
            if (best == null || code > best.code) best = Release(code,
                rel.optString("name").ifBlank { rel.optString("tag_name") }.ifBlank { m.groupValues[1] },
                rel.optString("body"), a.optString("browser_download_url"))
        }
        return best
    }

    /**
     * Запрос к GitHub (в фоновом потоке): сначала «последний выпуск» (`releases/latest`) — он обновляется сразу;
     * нет в нём файла для этой архитектуры или он не ответил — список последних 10 (его GitHub порой обновляет с
     * задержкой, 02.12 — больше часа), из него — большая версия.
     */
    private fun check(ctx: Context): Release? {
        val want = abi()
        var err: Exception? = null
        val latest = try { pick(JSONObject(api("releases/latest")), want) } catch (e: Exception) { err = e; null }
        var best = latest
        if (latest == null) {
            try {
                val list = JSONArray(api("releases?per_page=10"))
                for (i in 0 until list.length()) {
                    val r = pick(list.getJSONObject(i), want) ?: continue
                    if (best == null || r.code > best.code) best = r
                }
            } catch (e: Exception) {
                throw err ?: e
            }
        }
        val sp = prefs(ctx).edit().putLong("checked", System.currentTimeMillis())
        if (best != null) sp.putLong("code", best.code).putString("name", best.name).putString("notes", best.notes)
            .putString("url", best.url)
        sp.apply()
        return pending(ctx)
    }

    /** При открытии окна: не чаще раза в сутки; нашлась новая версия — done() на главном потоке. */
    fun maybeCheck(ctx: Context, done: () -> Unit) {
        val app = ctx.applicationContext
        if (System.currentTimeMillis() - lastChecked(app) < CHECK_EVERY_MS) return
        exec.execute {
            val r = runCatching { check(app) }.getOrNull()
            if (r != null) main.post(done)
        }
    }

    /** Кнопка «Проверить»: итог текстом на главном потоке. */
    fun checkNow(ctx: Context, done: (String) -> Unit) {
        val app = ctx.applicationContext
        exec.execute {
            val msg = try {
                val r = check(app)
                if (r == null) "Установлена последняя версия" else "Доступна версия ${r.name}"
            } catch (e: Exception) {
                "Не удалось проверить: ${e.message ?: e.javaClass.simpleName}"
            }
            main.post { done(msg) }
        }
    }

    fun busy(): Boolean = installing.get()

    /**
     * Скачать и поставить поверх. Первый раз Android попросит разрешить установку из этого приложения,
     * затем — подтвердить обновление. Настройки и прокси сохраняются (тот же id и ключ подписи).
     */
    fun install(activity: Activity, r: Release, status: (String) -> Unit) {
        val app = activity.applicationContext
        if (!app.packageManager.canRequestPackageInstalls()) {
            status("Разрешите установку из этого приложения и нажмите «Обновить» ещё раз")
            runCatching {
                activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}")))
            }
            return
        }
        if (!installing.compareAndSet(false, true)) return
        status("Скачивание ${r.name}…")
        exec.execute {
            val apk = File(app.cacheDir, "update.apk")
            try {
                download(r.url, apk) { pct -> main.post { status("Скачивание ${r.name}… $pct%") } }
                main.post { status("Установка…") }
                val installer = app.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                val id = installer.createSession(params)
                try {
                    installer.openSession(id).use { s ->
                        s.openWrite("base.apk", 0, apk.length()).use { out ->
                            apk.inputStream().use { it.copyTo(out) }
                            s.fsync(out)
                        }
                        val pi = PendingIntent.getBroadcast(app, id, Intent(app, InstallReceiver::class.java),
                            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                        s.commit(pi.intentSender)
                    }
                } catch (e: Exception) {
                    runCatching { installer.abandonSession(id) }
                    throw e
                }
                apk.delete()
                // Если Android так и не ответил (окно подтверждения закрыли) — через 3 мин можно снова.
                main.postDelayed({ installing.set(false) }, 3 * 60 * 1000L)
            } catch (e: Exception) {
                apk.delete()
                installing.set(false)
                Journal.add(app, true, "Обновление не установилось: ${e.message ?: e.javaClass.simpleName}")
                main.post { status("Не удалось: ${e.message ?: e.javaClass.simpleName}") }
            }
        }
    }

    internal fun done() = installing.set(false)

    private fun download(url: String, to: File, progress: (Int) -> Unit) {
        var u = URL(url)
        // GitHub отдаёт файл через переадресацию на другой адрес.
        repeat(5) {
            val c = u.openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 15_000
            c.readTimeout = 30_000
            c.setRequestProperty("User-Agent", "Shuntway-Android")
            try {
                when (c.responseCode) {
                    301, 302, 303, 307, 308 -> {
                        val loc = c.getHeaderField("Location")?.trim().orEmpty()
                        if (loc.isEmpty()) throw IllegalStateException("сервер ответил ${c.responseCode}")
                        val next = URL(u, loc)
                        if (u.protocol.equals("https", true) && next.protocol.equals("http", true)) {
                            throw IllegalStateException("переадресация с https на http запрещена")
                        }
                        if (!next.protocol.equals("https", true) && !next.protocol.equals("http", true)) {
                            throw IllegalStateException("неподдерживаемая переадресация: ${next.protocol}")
                        }
                        u = next
                        return@repeat
                    }
                    200 -> {
                        val total = c.contentLengthLong
                        var done = 0L
                        var last = -1
                        c.inputStream.use { inp ->
                            to.outputStream().use { out ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val n = inp.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                    done += n
                                    val pct = if (total > 0) (done * 100 / total).toInt() else -1
                                    if (pct >= 0 && pct != last) { last = pct; progress(pct) }
                                }
                            }
                        }
                        if (total > 0 && done != total) throw IllegalStateException("файл скачался не полностью")
                        return
                    }
                    else -> throw IllegalStateException("сервер ответил ${c.responseCode}")
                }
            } finally {
                c.disconnect()
            }
        }
        throw IllegalStateException("слишком много переадресаций")
    }
}

/** Ответ Android на установку: нужно подтверждение — показываем системное окно. */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                val ok = confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)?.let { runCatching { context.startActivity(it) }.isSuccess } ?: false
                if (!ok) Updater.done()
            }
            PackageInstaller.STATUS_SUCCESS -> Updater.done()
            else -> {
                Updater.done()
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                if (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, 0) != PackageInstaller.STATUS_FAILURE_ABORTED)
                    Journal.add(context, true, "Обновление не установилось${if (msg.isNotEmpty()) ": $msg" else ""}")
            }
        }
    }
}
