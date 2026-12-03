package io.github.sapronov_maks.shuntway

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.ColorDrawable
import android.net.VpnService
import android.os.Build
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
    /*
     * Ссылки на части экрана, которые меняются сами (ход проверки, обновления, состояние VPN): их правят на месте,
     * экран целиком не пересобирается (п. 4, 8 отзыва 02.12 — для всего приложения).
     */
    internal var homeList: LinearLayout? = null
    internal var homeSeg: LinearLayout? = null
    /** Что «Выходы» показывали о состоянии VPN при отрисовке — перерисовка, только если оно изменилось. */
    internal var homeSig: String = ""
    /** То же для «Настроек» (Xray запущен, «Постоянный VPN»): В6 — раньше показывало «не запущен», пока не было связи со службой. */
    internal var settingsSig: String = ""
    /** Строки выходов (id выхода → строки): подсветка выбранного до «Переключить» — на месте. */
    internal val rowBoxes = HashMap<String, MutableList<View>>()
    /** Строка состояния подписки («обновление…», срок) — по id подписки. */
    internal val subLines = HashMap<String, android.widget.TextView>()
    /** «Настройки» → «Обновление»: строка хода проверки и скачивания. */
    internal var updLine: android.widget.TextView? = null

    private lateinit var content: FrameLayout
    private lateinit var topBar: LinearLayout
    private lateinit var nav: LinearLayout
    private var pendingStart = false
    private var imeShown = false
    /** Пропавшие серверы, о которых уже спросили за этот запуск окна, и открыт ли вопрос (В17). */
    internal val goneAsked = HashSet<String>()
    /** Когда прокси проверяли в этом запуске окна (мс): «Включить» свежее не перепроверяет. */
    internal val checkedAt = HashMap<String, Long>()
    internal var goneOpen = false
    /** Срок подписок и «Авто», пока окно открыто (закрыто — служба VPN). */
    private val dueTick = Runnable { runDue() }
    /** Окно не на экране (между onPause и onResume). */
    private var paused = true
    /** Когда файл настроек записан этим окном (или прочитан) — чтобы заметить запись службы VPN. */
    private var storeStamp = 0L
    private var downX = 0f
    private var downY = 0f

    /**
     * Нажатие мимо поля ввода снимает с него фокус и прячет клавиатуру (В13 отзыва 02.12) — после того, как нажатие
     * обработано (строка, на которую нажали, успевает сработать). Прокрутка пальцем — не нажатие.
     */
    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        val handled = super.dispatchTouchEvent(ev)
        when (ev.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> { downX = ev.rawX; downY = ev.rawY }
            android.view.MotionEvent.ACTION_UP -> {
                val f = currentFocus as? android.widget.EditText
                val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
                if (f != null && Math.abs(ev.rawX - downX) < slop && Math.abs(ev.rawY - downY) < slop) {
                    val r = android.graphics.Rect()
                    f.getGlobalVisibleRect(r)
                    if (!r.contains(ev.rawX.toInt(), ev.rawY.toInt())) ui.post { if (currentFocus === f) hideKeyboard() }
                }
            }
        }
        return handled
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Store.load(this)
        storeStamp = Store.stamp(this)
        // Отметка «VPN включил пользователь» ведётся с этой версии: включён сейчас — отметить (обновление с прежней).
        if (vpnOn()) { Status.wantKnown(this); Status.want(this, true) }
        // Связь со службой появилась или пропала — «Выходы» перерисовываются, только если что-то изменилось.
        control = Control(this) { ui.post { refreshState() } }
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
        val navLine = View(this).apply { setBackgroundColor(0xFF23262B.toInt()) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(C.BG)
            // Снятый с поля фокус уходит сюда, а не на первое поле экрана (иначе поиск тут же получает его снова).
            isFocusable = true
            isFocusableInTouchMode = true
            addView(topBar, LinearLayout.LayoutParams(MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(content, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(navLine, LinearLayout.LayoutParams(MATCH_PARENT, 1))
            addView(nav, LinearLayout.LayoutParams(MATCH_PARENT, dp(68)))
        }
        // Отступы под системные полосы (Android 15+ рисует окно под ними).
        root.setOnApplyWindowInsetsListener { v, ins ->
            val bars = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
            v.setPadding(0, bars.top, 0, bars.bottom)
            // Клавиатура открыта — нижнего меню нет (В11 отзыва 02.12: оно стояло над клавиатурой и отнимало место).
            // Закрылась («Назад», свайп) — фокус с поля уходит (В13: иначе поиск так и остаётся в фокусе).
            val ime = ins.isVisible(WindowInsets.Type.ime())
            nav.visibility = if (ime) View.GONE else View.VISIBLE
            navLine.visibility = nav.visibility
            if (imeShown && !ime) (currentFocus as? android.widget.EditText)?.clearFocus()
            imeShown = ime
            ins
        }
        setContentView(root)
        // Фокус на поле появился или ушёл — «Назад» сначала снимает его (В13), и на «Выходах» тоже.
        root.viewTreeObserver.addOnGlobalFocusChangeListener { _, _ -> syncBack() }

        if (savedInstanceState == null && FirstRun.needed(this)) form = { firstRunView() }
        render()
        Apps.warm(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        paused = false
        control.bind()
        // Пока окно было закрыто, служба VPN могла обновить подписку или проверить «Авто» (В19) — взять её итоги.
        if (Store.stamp(this) != storeStamp) {
            settings = Store.load(this)
            storeStamp = Store.stamp(this)
        }
        checkDown()
        // Первое открытие после обновления (03.12): HyperOS без «Автозапуска» не пропустил сигнал «приложение
        // обновлено» — VPN был включён до установки, а сейчас нет. Прежнее состояние: включить. Был выключен — нет.
        if (Status.justUpdated(this) && Status.wanted(this) && !vpnOn() && VpnService.prepare(this) == null) {
            Journal.add(this, false, "Приложение обновлено — VPN включён снова (при открытии)")
            startVpn()
        }
        if (form == null) render()
        if (intent?.action == ACTION_TURN_ON) {
            intent = Intent(this, MainActivity::class.java)
            if (!vpnOn()) startVpn()
        }
        // Раз в сутки, только пока окно открыто: нашлась новая версия — показать.
        if (settings.updateCheck) Updater.maybeCheck(this) { if (form == null) render() }
        // Включённый прокси не бывает «не проверен».
        if (vpnOn()) checkActive(onlyUnchecked = true)
        // Подписки и «Авто» — когда подошёл срок (окно открыто — делает оно; закрыто — служба VPN).
        runDue()
        askGone()
        askLocalNetwork()
    }

    /** Подошедшее по сроку — сейчас, следующее — отложенным событием (только пока окно на экране). */
    private fun runDue() {
        ui.removeCallbacks(dueTick)
        updateDueSubs()
        checkDueAutos()
        val next = Work.nextDue(settings, autos = vpnOn()) ?: return
        val wait = (next - System.currentTimeMillis() / 1000).coerceAtLeast(60) * 1000
        ui.postDelayed(dueTick, wait)
    }

    override fun onPause() {
        super.onPause()
        paused = true
        ui.removeCallbacks(dueTick)
        stopConnections()
        control.unbind()
    }

    /*
     * «Назад» (Android 16+: только через OnBackInvokedCallback). Пока открыта форма или не главный
     * раздел — закрываем их; на главной обработчик снят, и «Назад» сворачивает окно как обычно.
     */
    private val back = android.window.OnBackInvokedCallback {
        if (currentFocus is android.widget.EditText) {
            hideKeyboard()
            syncBack()
        } else if (form != null) {
            form = null
            render()
        } else if (tab != Tab.HOME) {
            open(Tab.HOME)
        }
    }
    private var backOn = false

    private fun syncBack() {
        val want = form != null || tab != Tab.HOME || currentFocus is android.widget.EditText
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
        val oldSv = if (same) content.firstScroll() else null
        val oldScroll = oldSv?.scrollY ?: 0
        val focus = if (same) currentFocus as? android.widget.EditText else null
        val focusHint = focus?.hint?.toString()
        val focusSel = focus?.selectionStart ?: 0
        // Другой экран или форма — клавиатура от прошлого поля не остаётся висеть (п. 21 отзыва 02.12 — везде).
        if (!same) hideKeyboard()
        content.removeAllViews()
        pinned = null
        val v = form?.invoke() ?: when (tab) {
            Tab.HOME -> homeView()
            Tab.RULES -> rulesView()
            Tab.CONNECTIONS -> connectionsView()
            Tab.SETTINGS -> settingsView()
        }
        // Тот же экран — та же прокрутка: новое содержимое кладётся в прежний ScrollView, а не в новый с
        // восстановлением позиции. Новый ScrollView на телефоне (HyperOS) на кадр показывал начало — всё мерцало
        // при каждой перерисовке, на всех вкладках (п. 4, 8 отзыва 02.12; ход обновления — каждый процент).
        val newSv = v.firstScroll()
        if (oldSv != null && newSv != null) {
            val child = newSv.getChildAt(0)
            if (child != null) {
                newSv.removeView(child)
                oldSv.removeAllViews()
                (oldSv.parent as? android.view.ViewGroup)?.removeView(oldSv)
                val parent = newSv.parent as? android.view.ViewGroup
                if (parent == null) {
                    oldSv.addView(child)
                    content.addView(oldSv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                } else {
                    val i = parent.indexOfChild(newSv)
                    val lp = newSv.layoutParams
                    parent.removeView(newSv)
                    oldSv.addView(child)
                    parent.addView(oldSv, i, lp)
                    content.addView(v, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                }
            } else content.addView(v, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        } else content.addView(v, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        shown = what
        renderTop()
        // Подстраховка: если прокрутка всё же сбилась (поле ввода попросило показать себя) — вернуть до кадра.
        if (oldScroll > 0) content.firstScroll()?.let { sv ->
            sv.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    sv.viewTreeObserver.removeOnPreDrawListener(this)
                    if (sv.scrollY != oldScroll) sv.scrollTo(0, oldScroll)
                    return true
                }
            })
        }
        // Поле ввода могло переехать в закреплённую шапку — искать и там.
        if (focusHint != null) (content.findEditText(focusHint) ?: topBar.findEditText(focusHint))?.let { f ->
            f.requestFocus()
            f.setSelection(focusSel.coerceIn(0, f.text.length))
        }
        renderNav()
        syncBack()
    }

    /**
     * Связь со службой VPN появилась или пропала, служба сменила состояние: «Выходы» и «Настройки» перерисовываются,
     * только если то, что они показывают о VPN, правда изменилось (иначе — мерцание на каждое событие).
     */
    fun refreshState() {
        checkDown()
        if (form != null || isFinishing) return
        when (tab) {
            Tab.HOME -> refreshHomeState()
            Tab.SETTINGS -> if (settingsStateSig() != settingsSig) render()
            else -> {}
        }
    }

    /** Спрятать клавиатуру и снять фокус с поля ввода. */
    fun hideKeyboard() {
        currentFocus?.let { f ->
            getSystemService(android.view.inputmethod.InputMethodManager::class.java).hideSoftInputFromWindow(f.windowToken, 0)
            f.clearFocus()
        }
    }

    /** Перерисовать закреплённую шапку раздела (режим, кнопка, что сейчас) — без пересборки списка. */
    fun renderPinned() {
        if (form != null) return
        when (tab) {
            Tab.HOME -> pinned = homePinned()
            else -> return
        }
        renderTop()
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
        // Открытая форма не пересобирается — введённое не теряется; строки и так растягиваются под новую ширину.
        if (form == null) render()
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

    /** Сохранить настройки; reload — перечитать в службе VPN, если она работает; ecoToggle — явное выключение экономии. */
    fun save(s: Settings, reload: Boolean = true, ecoToggle: Boolean = false) {
        // Окно уже закрыто, а служба VPN за это время записала свои итоги (обновила подписку) — её настройки новее:
        // запоздалое (итог проверки из фона окна) не затирает их.
        if (paused && Store.stamp(this) != storeStamp) {
            settings = Store.load(this)
            storeStamp = Store.stamp(this)
            return
        }
        // Экономия батареи была включена, а одну из её настроек включили (где угодно) — она выключилась: сказать,
        // остальное остаётся экономным, возвращать прежнее уже нечего.
        var s = s
        // Экономия батареи или сроки работы в фоне поменялись — служба должна узнать, даже если для пересылки
        // ничего не изменилось (критика 02.12, №2: «Искать новую версию», расписание подписки).
        val dueChanged = Work.nextDue(settings) != Work.nextDue(s)
        val mustTell = settings.ecoOn != s.ecoOn || dueChanged
        if (settings.ecoOn && !s.ecoOn && !ecoToggle) {
            s = s.copy(ecoBack = null)
            toast("Экономия батареи выключена: вы включили ${s.ecoBreak()}")
        }
        settings = s
        // Выбранный, но не применённый выход удалили (прокси, группу, подписку) — черновик снять, а не показывать
        // «→ нет выхода».
        draftVpn?.let { id -> if (s.proxy(id) == null && s.autoGroup(id) == null) draftVpn = null }
        Store.save(this, s)
        storeStamp = Store.stamp(this)
        askLocalNetwork()
        // Сроки подписок / «Авто» изменились при открытом окне — перепланировать таймер окна без двойного запуска.
        if (dueChanged && !paused) {
            ui.removeCallbacks(dueTick)
            if (Work.nextDue(s, autos = vpnOn()) != null) ui.post(dueTick)
        }
        // Только что нажали «Включить», а служба ещё не записала «включено» (Xray стартует) — сказать ей тоже:
        // иначе итог проверки «сразу на лучший» до неё не дошёл бы (критика 02.12, №8).
        val starting = System.currentTimeMillis() - vpnStartAt < 30_000
        if ((reload || mustTell) && (Status.read(this).state == Status.State.ON || starting)) {
            // Служба перечитает сама и не тронет туннель, если для пересылки ничего не изменилось.
            TunnelService.start(this)
            ui.postDelayed({ refreshHomeState() }, 700)
        }
    }

    fun vpnOn(): Boolean = Status.read(this).state == Status.State.ON

    /**
     * Служба VPN погибла (Android закрыл, падение): Android 17 её сам не поднимет. Status.read это замечает и пишет
     * «выключено» с причиной под кнопкой; окно открыто — сторож с уведомлением уже не нужен.
     */
    private fun checkDown() {
        if (control.connected) return
        val st = Status.read(this)
        if (st.state == Status.State.OFF && st.text == Status.DOWN)
            runCatching { getSystemService(android.app.AlarmManager::class.java)?.cancel(TunnelService.downIntent(this)) }
    }

    fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    fun startVpn() {
        val ask = VpnService.prepare(this)
        if (ask != null) {
            pendingStart = true
            @Suppress("DEPRECATION")
            startActivityForResult(ask, REQ_VPN)
            return
        }
        vpnStartAt = System.currentTimeMillis()
        VpnTile.turnOn(this)
        if (settings.mode.viaVpn) Usage.add(this, settings.vpn)
        // «Включить»: VPN уже идёт на лучшем из прошлой проверки; по новой — все «Авто» сразу на лучший.
        checkActive(toBest = settings.uses().keys, quick = true)
        followStatus()
    }

    /** Когда нажали «Включить» (см. [save]). */
    private var vpnStartAt = 0L

    fun stopVpn() {
        vpnStartAt = 0
        VpnTile.turnOff(this)
        followStatus()
    }

    private var followToken = 0

    /**
     * После «Включить» / «Выключить»: экран — как только служба сменит состояние (Xray на холодную может
     * подниматься секунды), а не через угаданную задержку. Не дольше 10 с, только пока ждём.
     */
    internal fun followStatus() {
        val token = ++followToken
        val from = Status.read(this).state
        var left = 25
        fun tick() {
            if (token != followToken || isFinishing) return
            val now = Status.read(this).state
            if (now != from || --left <= 0) {
                if (form == null) { if (tab == Tab.HOME || tab == Tab.SETTINGS) refreshState() else render() }
                // VPN включился или выключился — сроки окна (проверки «Авто» — только при включённом) заново.
                if (now != from && !paused) runDue()
                return
            }
            ui.postDelayed({ tick() }, 400)
        }
        ui.postDelayed({ tick() }, 300)
    }

    /** Спрашивали ли за этот запуск окна разрешение на локальную сеть (не спрашивать по кругу). */
    private var localAsked = false

    /** Прокси или подписка в локальной сети, а разрешения нет (Android 17) — спросить один раз за запуск окна. */
    fun askLocalNetwork() {
        if (Build.VERSION.SDK_INT < 37 || localAsked) return
        if (checkSelfPermission(LocalNet.PERM) == PackageManager.PERMISSION_GRANTED || !LocalNet.needed(settings)) return
        localAsked = true
        requestPermissions(arrayOf(LocalNet.PERM), REQ_LOCAL)
    }

    @Deprecated("Activity без AndroidX")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        @Suppress("DEPRECATION")
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_LOCAL && grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED)
            toast("Без разрешения «Устройства поблизости» прокси и подписки в домашней сети (192.168.…, 10.…) не работают")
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
        // Прежнее значение выделено целиком: начали печатать — оно заменяется (не дописывается в конец).
        val f = field(value).apply { setSelectAllOnFocus(true); requestFocus() }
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
        const val REQ_LOCAL = 5
        const val REQ_EXPORT = 3
        const val REQ_IMPORT = 4
        /** Плитка в шторке не смогла включить сама (нет разрешения на VPN) — окно включает. */
        const val ACTION_TURN_ON = "io.github.sapronov_maks.shuntway.TURN_ON"
    }
}
