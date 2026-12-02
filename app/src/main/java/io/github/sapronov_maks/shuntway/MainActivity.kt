package io.github.sapronov_maks.shuntway

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.ColorDrawable
import android.net.VpnService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast

/**
 * Единственное окно: пять разделов внизу (Главная, Прокси, Правила, Соединения, Настройки),
 * формы — поверх раздела или выдвижными панелями. Пока окно закрыто, его процесс не нужен.
 */
class MainActivity : Activity() {
    enum class Tab(val title: String, val icon: Int) {
        HOME("Выходы", R.drawable.ic_server),
        RULES("Правила", R.drawable.ic_grid),
        CONNECTIONS("Соединения", R.drawable.ic_activity),
        SETTINGS("Настройки", R.drawable.ic_sliders),
    }

    internal lateinit var settings: Settings
    internal var tab = Tab.HOME
    internal val ui = Handler(Looper.getMainLooper())
    internal lateinit var control: Control
    /** Открытая поверх раздела форма (изменить прокси, журнал); null — раздел. */
    internal var form: (() -> View)? = null

    // Состояние разделов (не теряется при перерисовке).
    internal var proxyGroup: String? = null
    /** «Выходы»: поиск, фильтр (0 все, 1 отвечают, 2 не отвечают), выбранные до «Переключить» режим и выход. */
    internal var homeQuery = ""
    internal var homeFilter = 0
    internal var draftMode: Mode? = null
    internal var draftVpn: String? = null
    /** Подписки, которые сейчас скачиваются. */
    internal val subsUpdating = HashSet<String>()
    /** «Авто»: id выхода «Авто» → какой прокси сейчас (у службы VPN). */
    internal var autoNow: Map<String, String> = emptyMap()
    /** Итог «Проверить» / ход установки обновления (до закрытия окна). */
    internal var updateStatus: String? = null
    internal var rulesSites = false
    internal var appsAll = false
    internal var appsQuery = ""
    internal var connPaused = false
    internal val connRows = ArrayList<org.json.JSONObject>()
    /** Последний номер строки журнала соединений, уже показанной в окне. */
    internal var connSeq = 0L
    internal val checking = HashSet<String>()
    /** Строки прокси и «Авто» на «Выходах» — ход проверки обновляет их на месте (без пересборки экрана). */
    internal val rowRefs = HashMap<String, MutableList<RowRef>>()
    internal val autoRefs = HashMap<String, MutableList<Pair<android.widget.TextView, Boolean>>>()
    /** Закреплённая часть раздела над прокруткой (на «Выходах» — режим и кнопка); задаёт сам раздел при отрисовке. */
    internal var pinned: View? = null

    private lateinit var content: FrameLayout
    private lateinit var topBar: LinearLayout
    private lateinit var nav: LinearLayout
    private var pendingStart = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Store.load(this)
        control = Control(this) { ui.post { if (tab == Tab.HOME && form == null) render() } }
        window.setBackgroundDrawable(ColorDrawable(C.BG))

        content = FrameLayout(this)
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(C.BG)
        }
        nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(C.NAV)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(C.BG)
            addView(topBar, LinearLayout.LayoutParams(MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(content, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(View(context).apply { setBackgroundColor(0xFF23262B.toInt()) }, LinearLayout.LayoutParams(MATCH_PARENT, 1))
            addView(nav, LinearLayout.LayoutParams(MATCH_PARENT, dp(68)))
        }
        // Отступы под системные полосы (Android 15+ рисует окно под ними).
        root.setOnApplyWindowInsetsListener { v, ins ->
            val bars = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
            v.setPadding(0, bars.top, 0, bars.bottom)
            ins
        }
        setContentView(root)

        if (savedInstanceState == null && FirstRun.needed(this)) form = { firstRunView() }
        render()
        Apps.warm(this)
    }

    override fun onResume() {
        super.onResume()
        control.bind()
        render()
        // Раз в сутки, только пока окно открыто: нашлась новая версия — показать.
        Updater.maybeCheck(this) { if (form == null) render() }
        // Включённый прокси не бывает «не проверен».
        if (vpnOn()) checkActive(onlyUnchecked = true)
        // Подписки — когда подошёл срок (только пока окно открыто).
        updateDueSubs()
    }

    override fun onPause() {
        super.onPause()
        stopConnections()
        control.unbind()
    }

    /*
     * «Назад» (Android 16+: только через OnBackInvokedCallback). Пока открыта форма или не главный
     * раздел — закрываем их; на главной обработчик снят, и «Назад» сворачивает окно как обычно.
     */
    private val back = android.window.OnBackInvokedCallback {
        if (form != null) {
            form = null
            render()
        } else if (tab != Tab.HOME) {
            open(Tab.HOME)
        }
    }
    private var backOn = false

    private fun syncBack() {
        val want = form != null || tab != Tab.HOME
        if (want == backOn) return
        if (want) onBackInvokedDispatcher.registerOnBackInvokedCallback(
            android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, back)
        else onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back)
        backOn = want
    }

    fun open(t: Tab) {
        if (tab == Tab.CONNECTIONS && t != Tab.CONNECTIONS) stopConnections()
        tab = t
        form = null
        render()
    }

    /** Что было на экране при прошлой отрисовке: тот же раздел / форма — прокрутка и поле ввода сохраняются. */
    private var shown: Any? = null

    fun render() {
        val what: Any = form ?: tab
        val same = what == shown
        val oldScroll = if (same) content.firstScroll()?.scrollY ?: 0 else 0
        val focus = if (same) currentFocus as? android.widget.EditText else null
        val focusHint = focus?.hint?.toString()
        val focusSel = focus?.selectionStart ?: 0
        content.removeAllViews()
        pinned = null
        val v = form?.invoke() ?: when (tab) {
            Tab.HOME -> homeView()
            Tab.RULES -> rulesView()
            Tab.CONNECTIONS -> connectionsView()
            Tab.SETTINGS -> settingsView()
        }
        content.addView(v, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        shown = what
        renderTop()
        // Перерисовка (итог проверки, «Соединения») не сбрасывает прокрутку и не уводит из поиска. Прокрутка — до
        // первого кадра (раньше — после него: экран на миг вставал в начало и прыгал обратно — «мерцание», 02.12).
        if (oldScroll > 0) v.firstScroll()?.let { sv ->
            sv.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    sv.viewTreeObserver.removeOnPreDrawListener(this)
                    sv.scrollTo(0, oldScroll)
                    return true
                }
            })
        }
        if (focusHint != null) v.findEditText(focusHint)?.let { f ->
            f.requestFocus()
            f.setSelection(focusSel.coerceIn(0, f.text.length))
        }
        renderNav()
        syncBack()
    }

    /**
     * Над разделом — всегда (п. 15 отзыва 02.12): название и «♡ Поддержать», как строка окна на ПК; под ними —
     * закреплённая часть раздела ([pinned]). В формах — нет: у них своя шапка с «Назад».
     */
    private fun renderTop() {
        topBar.removeAllViews()
        if (form != null) { topBar.visibility = View.GONE; return }
        topBar.visibility = View.VISIBLE
        topBar.setPadding(dp(20), dp(6), dp(20), dp(8))
        topBar.addView(hbox(8) {
            gravity = Gravity.CENTER_VERTICAL
            addView(text(getString(R.string.app_name), 15f, C.MUTED, bold = true), lp(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(hbox(6) {
                gravity = Gravity.CENTER_VERTICAL
                pad(11, 0, 13, 0)
                minimumHeight = dp(32)
                background = pressable(shape(0, 18, C.BORDER), 18)
                contentDescription = "Поддержать проект"
                addView(icon(R.drawable.ic_heart, 0xFFD77A8E.toInt(), 15))
                addView(text("Поддержать", 13f, C.MUTED))
                setOnClickListener { openLink(SUPPORT_URL) }
            }, LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)))
        })
        pinned?.let { topBar.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }) }
    }

    private fun View.firstScroll(): android.widget.ScrollView? = when (this) {
        is android.widget.ScrollView -> this
        is android.view.ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).firstScroll() }
        else -> null
    }

    private fun View.findEditText(hint: String): android.widget.EditText? = when {
        this is android.widget.EditText -> takeIf { it.hint?.toString() == hint }
        this is android.view.ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).findEditText(hint) }
        else -> null
    }

    /** Поворот экрана и прочие смены конфигурации — без пересоздания окна (черновик, форма, проверки не теряются). */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        render()
    }

    private fun renderNav() {
        nav.removeAllViews()
        for (t in Tab.entries) {
            val on = t == tab && form == null
            nav.addView(vbox(4) {
                gravity = Gravity.CENTER
                background = pressable(ColorDrawable(C.NAV), 0)
                addView(icon(t.icon, if (on) C.ACCENT else C.MUTED, 22).apply {
                    (layoutParams as LinearLayout.LayoutParams).gravity = Gravity.CENTER_HORIZONTAL
                })
                addView(text(if (t == Tab.SETTINGS && Updater.pending(this@MainActivity) != null) t.title + " •" else t.title,
                    11f, if (on) C.ACCENT else C.MUTED, bold = on).apply {
                    gravity = Gravity.CENTER
                    maxLines = 1
                })
                contentDescription = t.title
                setOnClickListener { open(t) }
            }, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        }
    }

    /** Сохранить настройки; reload — перечитать в службе VPN, если она работает. */
    fun save(s: Settings, reload: Boolean = true) {
        settings = s
        Store.save(this, s)
        if (reload && Status.read(this).state == Status.State.ON) {
            // Служба перечитает сама и не тронет туннель, если для пересылки ничего не изменилось.
            TunnelService.start(this)
            ui.postDelayed({ if (tab == Tab.HOME && form == null) render() }, 700)
        }
    }

    fun vpnOn(): Boolean = Status.read(this).state == Status.State.ON

    fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    fun startVpn() {
        val ask = VpnService.prepare(this)
        if (ask != null) {
            pendingStart = true
            @Suppress("DEPRECATION")
            startActivityForResult(ask, REQ_VPN)
            return
        }
        Status.write(this, Status.State.OFF, "")
        TunnelService.start(this)
        if (settings.mode.viaVpn) Usage.add(this, settings.vpn)
        checkActive()
        followStatus()
    }

    fun stopVpn() {
        TunnelService.stop(this)
        followStatus()
    }

    private var followToken = 0

    /**
     * После «Включить» / «Выключить»: экран — как только служба сменит состояние (Xray на холодную может
     * подниматься секунды), а не через угаданную задержку. Не дольше 10 с, только пока ждём.
     */
    private fun followStatus() {
        val token = ++followToken
        val from = Status.read(this).state
        var left = 25
        fun tick() {
            if (token != followToken || isFinishing) return
            val now = Status.read(this).state
            if (now != from || --left <= 0) {
                if (form == null) render()
                return
            }
            ui.postDelayed({ tick() }, 400)
        }
        ui.postDelayed({ tick() }, 300)
    }

    fun askNotifications() {
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFY)
    }

    @Deprecated("Activity без AndroidX")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_VPN -> {
                if (resultCode == RESULT_OK) {
                    if (pendingStart) startVpn()
                } else toast("Без разрешения VPN приложение не работает")
                pendingStart = false
                FirstRun.done(this)
                render()
            }
            REQ_EXPORT -> if (resultCode == RESULT_OK) data?.data?.let { Backup.export(this, it) }
            REQ_IMPORT -> if (resultCode == RESULT_OK) data?.data?.let { Backup.import(this, it) }
        }
    }

    fun confirm(title: String, msg: String, yes: String, action: () -> Unit) {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title).setMessage(msg)
            .setPositiveButton(yes) { _, _ -> action() }
            .setNegativeButton("Отмена", null)
            .show()
    }

    fun ask(title: String, value: String, ok: String, action: (String) -> Unit) {
        val f = field(value)
        val box = FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(f) }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title).setView(box)
            .setPositiveButton(ok) { _, _ -> action(f.text.toString().trim()) }
            .setNegativeButton("Отмена", null)
            .show()
    }

    companion object {
        const val REQ_VPN = 1
        const val REQ_NOTIFY = 2
        const val REQ_EXPORT = 3
        const val REQ_IMPORT = 4
    }
}
