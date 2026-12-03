package io.github.sapronov_maks.shuntway

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Элементы интерфейса по макету (артефакт Design, 29.11): тёмная тема, один акцент.
 * Только встроенные View Android — без AndroidX и Compose (память).
 */
object C {
    const val BG = 0xFF0E0F11.toInt()
    const val SURFACE = 0xFF17191C.toInt()
    const val SURFACE2 = 0xFF131518.toInt()
    const val BORDER = 0xFF24272C.toInt()
    const val DIVIDER = 0xFF202328.toInt()
    const val NAV = 0xFF121417.toInt()
    const val TEXT = 0xFFE8E9EB.toInt()
    const val MUTED = 0xFF9BA1A8.toInt()
    const val FAINT = 0xFF8D939A.toInt()
    const val ACCENT = 0xFF3DDC97.toInt()
    const val ON_ACCENT = 0xFF0B1F16.toInt()
    const val ACCENT_BG = 0xFF12201A.toInt()
    const val ACCENT_LINE = 0xFF2E3A34.toInt()
    const val OK_TEXT = 0xFF7FE3B6.toInt()
    const val OK_BG = 0xFF12241B.toInt()
    const val WARN = 0xFFF5B451.toInt()
    const val WARN_SOFT = 0xFFF5D49A.toInt()
    const val WARN_BG = 0xFF241C0E.toInt()
    const val WARN_LINE = 0xFF4A3818.toInt()
    const val BAD = 0xFFF06A6A.toInt()
    const val DANGER = 0xFFF08A8A.toInt()
    const val DANGER_LINE = 0xFF4A2A2A.toInt()
    const val CHIP = 0xFF24282E.toInt()
    const val CHIP_TEXT = 0xFFC5CAD0.toInt()
    const val SEG_ON = 0xFF2A2E34.toInt()
    const val RING_OFF = 0xFF4A4F57.toInt()
    const val GREY_DOT = 0xFF5C626A.toInt()
}

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
fun Context.dpf(v: Float): Float = v * resources.displayMetrics.density

fun Context.shape(fill: Int, radius: Int, stroke: Int = 0, strokeW: Int = 1): GradientDrawable =
    GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dpf(radius.toFloat())
        if (stroke != 0) setStroke(dp(strokeW), stroke)
    }

/** Фон с откликом на нажатие. */
fun Context.pressable(base: Drawable, radius: Int): Drawable =
    RippleDrawable(ColorStateList.valueOf(0x22FFFFFF), base, shape(Color.WHITE, radius))

fun Context.text(s: CharSequence, size: Float = 15f, color: Int = C.TEXT, bold: Boolean = false,
                 mono: Boolean = false, lines: Int = 0): TextView = TextView(this).apply {
    text = s
    textSize = size
    setTextColor(color)
    typeface = when {
        mono -> Typeface.MONOSPACE
        bold -> Typeface.create("sans-serif-medium", Typeface.BOLD)
        else -> Typeface.create("sans-serif", Typeface.NORMAL)
    }
    if (lines > 0) {
        maxLines = lines
        ellipsize = TextUtils.TruncateAt.END
    }
    setLineSpacing(0f, 1.15f)
}

fun Context.vbox(gap: Int = 0, block: LinearLayout.() -> Unit = {}): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    if (gap > 0) {
        showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
        dividerDrawable = GradientDrawable().apply { setSize(1, dp(gap)); setColor(Color.TRANSPARENT) }
    }
    block()
}

fun Context.hbox(gap: Int = 0, block: LinearLayout.() -> Unit = {}): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    if (gap > 0) {
        showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
        dividerDrawable = GradientDrawable().apply { setSize(dp(gap), 1); setColor(Color.TRANSPARENT) }
    }
    block()
}

fun lp(w: Int = MATCH_PARENT, h: Int = WRAP_CONTENT, weight: Float = 0f) =
    LinearLayout.LayoutParams(w, h, weight)

fun View.pad(l: Int, t: Int = l, r: Int = l, b: Int = t): View {
    val c = context
    setPadding(c.dp(l), c.dp(t), c.dp(r), c.dp(b))
    return this
}

fun Context.icon(res: Int, color: Int = C.TEXT, size: Int = 22): ImageView = ImageView(this).apply {
    setImageResource(res)
    imageTintList = ColorStateList.valueOf(color)
    layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
}

/** Карточка: фон поверхности, рамка, скругление 16. */
fun Context.card(radius: Int = 16, block: LinearLayout.() -> Unit): LinearLayout = vbox {
    background = shape(C.SURFACE, radius, C.BORDER)
    clipToOutline = true
    block()
}

/** Главная кнопка (акцент). */
fun Context.primary(label: String, onClick: () -> Unit): TextView = text(label, 16f, C.ON_ACCENT, bold = true).apply {
    gravity = Gravity.CENTER
    background = pressable(shape(C.ACCENT, 14), 14)
    minHeight = dp(50)
    setOnClickListener { onClick() }
}

/** Вторичная кнопка (акцентная рамка). */
fun Context.soft(label: String, iconRes: Int = 0, onClick: () -> Unit): View = hbox(8) {
    gravity = Gravity.CENTER
    background = pressable(shape(C.ACCENT_BG, 12, C.ACCENT_LINE), 12)
    minimumHeight = dp(44)
    pad(14, 0)
    if (iconRes != 0) addView(icon(iconRes, C.ACCENT, 18))
    addView(text(label, 14f, C.ACCENT, bold = true))
    setOnClickListener { onClick() }
}

/** Обычная кнопка (серая рамка). */
fun Context.plain(label: String, color: Int = C.TEXT, line: Int = C.BORDER, onClick: () -> Unit): TextView =
    text(label, 14f, color, bold = true).apply {
        gravity = Gravity.CENTER
        background = pressable(shape(C.SURFACE, 12, line), 12)
        minHeight = dp(44)
        setPadding(dp(14), 0, dp(14), 0)
        setOnClickListener { onClick() }
    }

/** Квадратная кнопка со значком. */
fun Context.iconButton(res: Int, desc: String, onClick: () -> Unit): View = FrameLayout(this).apply {
    background = pressable(shape(C.SURFACE, 12, C.BORDER), 12)
    contentDescription = desc
    addView(icon(res, C.TEXT, 20), FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
    layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
    setOnClickListener { onClick() }
}

/** Метка (тип прокси, «без UDP», выход). */
fun Context.pill(s: String, fg: Int = C.CHIP_TEXT, bg: Int = C.CHIP, size: Float = 11f): TextView =
    text(s, size, fg, bold = true).apply {
        background = shape(bg, 7)
        setPadding(dp(6), dp(2), dp(6), dp(2))
        maxLines = 1
    }

fun Context.dot(color: Int, size: Int = 10): View = View(this).apply {
    background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
    layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
}

/** Переключатель из нескольких вариантов. */
fun Context.segmented(options: List<String>, selected: Int, onSelect: (Int) -> Unit): LinearLayout = hbox(4) {
    background = shape(C.SURFACE, 14, C.BORDER)
    pad(4)
    options.forEachIndexed { i, o ->
        val on = i == selected
        addView(text(o, 14f, if (on) C.TEXT else C.MUTED, bold = on).apply {
            gravity = Gravity.CENTER
            minHeight = dp(42)
            background = if (on) shape(C.SEG_ON, 10) else pressable(ColorDrawable(Color.TRANSPARENT), 10)
            setOnClickListener { if (!on) onSelect(i) }
        }, lp(0, WRAP_CONTENT, 1f))
    }
}

/** Фильтр-кнопка (группы прокси). */
fun Context.chip(s: String, on: Boolean, onClick: () -> Unit): TextView = text(s, 13f, if (on) C.TEXT else C.MUTED, bold = on).apply {
    gravity = Gravity.CENTER
    minHeight = dp(36)
    setPadding(dp(14), 0, dp(14), 0)
    background = if (on) shape(C.SEG_ON, 18) else pressable(shape(Color.TRANSPARENT, 18, C.SEG_ON), 18)
    setOnClickListener { onClick() }
}

/** Строка списка внутри карточки. */
fun Context.row(onClick: (() -> Unit)?, block: LinearLayout.() -> Unit): LinearLayout = hbox(12) {
    pad(14, 10)
    minimumHeight = dp(52)
    if (onClick != null) {
        background = pressable(ColorDrawable(Color.TRANSPARENT), 0)
        setOnClickListener { onClick() }
    }
    block()
}

fun Context.divider(): View = View(this).apply {
    setBackgroundColor(C.DIVIDER)
    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 1)
}

fun Context.field(value: String, hint: String = "", mono: Boolean = false, password: Boolean = false,
                  number: Boolean = false): EditText = EditText(this).apply {
    setText(value)
    this.hint = hint
    setHintTextColor(C.FAINT)
    setTextColor(C.TEXT)
    textSize = if (mono) 14f else 15f
    background = shape(C.SURFACE, 10, C.SEG_ON)
    setPadding(dp(12), 0, dp(12), 0)
    isSingleLine = true
    inputType = when {
        password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        number -> InputType.TYPE_CLASS_NUMBER
        else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
    }
    // После inputType: «видимый пароль» сам ставит моноширинный шрифт — и подсказка поиска была моноширинной.
    typeface = if (mono) Typeface.MONOSPACE else Typeface.DEFAULT
    // После однострочного режима: он задаёт высоту в строках и сбрасывает минимальную высоту.
    minHeight = dp(46)
    gravity = Gravity.CENTER_VERTICAL
}

/** Убрать из прежнего контейнера (поле переносится при перестройке формы). */
fun <T : View> T.detached(): T {
    (parent as? ViewGroup)?.removeView(this)
    return this
}

/** Подпись над полем. */
fun Context.labeled(label: String, v: View): LinearLayout = vbox(6) {
    addView(text(label, 12f, C.MUTED))
    addView(v.detached(), lp())
}

/** Заголовок раздела над карточкой. */
fun Context.section(s: String): TextView = text(s, 12f, C.MUTED, bold = true).apply { setPadding(dp(4), 0, 0, 0) }

fun Context.scroll(content: View): ScrollView = ScrollView(this).apply {
    isVerticalScrollBarEnabled = false
    addView(content, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
}

/**
 * Выдвижная панель снизу. content — содержимое без кнопки «Готово» (её добавляет вызывающий); top — над
 * прокручиваемой частью (поиск, фильтры); tall — сразу на 85% экрана (длинный список не «прыгает» при поиске).
 */
fun Activity.sheet(title: String, content: View, bottom: View? = null, top: View? = null, tall: Boolean = false,
                   onDismiss: () -> Unit = {}): Dialog {
    val d = Dialog(this)
    d.requestWindowFeature(Window.FEATURE_NO_TITLE)
    val root = vbox(14) {
        background = GradientDrawable().apply {
            setColor(C.SURFACE)
            cornerRadii = FloatArray(8) { i -> if (i < 4) dpf(24f) else 0f }
        }
        pad(20, 12, 20, 24)
        // Снятый с поля фокус (крестик поиска) уходит сюда, а не обратно в поле.
        isFocusable = true
        isFocusableInTouchMode = true
        addView(View(context).apply { background = shape(0xFF3A3E45.toInt(), 2) },
            LinearLayout.LayoutParams(dp(40), dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        addView(hbox {
            addView(text(title, 20f, bold = true), lp(0, WRAP_CONTENT, 1f))
            addView(text("Отмена", 14f, C.MUTED).apply {
                setPadding(dp(8), dp(12), 0, dp(12))
                setOnClickListener { d.dismiss() }
            })
        })
        if (top != null) addView(top, lp())
        addView(scroll(content), lp(MATCH_PARENT, 0, 1f))
        if (bottom != null) addView(bottom, lp())
    }
    d.setContentView(root)
    d.window?.apply {
        setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        setGravity(Gravity.BOTTOM)
        setLayout(MATCH_PARENT, WRAP_CONTENT)
        setDimAmount(0.7f)
        addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        // Клавиатура не закрывает поля панели (для окон-диалогов это по-прежнему работает).
        @Suppress("DEPRECATION")
        setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }
    // Не выше 85% экрана — список внутри прокручивается.
    d.setOnShowListener {
        val max = (resources.displayMetrics.heightPixels * 0.85f).toInt()
        if (tall || root.height > max) d.window?.setLayout(MATCH_PARENT, max)
    }
    d.setOnDismissListener { onDismiss() }
    d.show()
    return d
}

/**
 * Поле поиска — одно на всё приложение (п. 21 и В13 отзыва 02.12): лупа слева; пока в поле фокус или текст —
 * крестик справа: очищает поиск, снимает фокус и прячет клавиатуру. Фокус снимается и «Назад», и нажатием мимо поля
 * ([MainActivity.dispatchTouchEvent]). onChange — на каждый ввод, onFocus — фокус появился или ушёл.
 */
fun Context.searchField(value: String, hint: String, bg: Int = C.SURFACE, onFocus: (Boolean) -> Unit = {},
                        onChange: (String) -> Unit): EditText = field(value, hint).apply {
    background = shape(bg, 12, C.BORDER)
    compoundDrawablePadding = dp(10)
    compoundDrawableTintList = ColorStateList.valueOf(C.MUTED)
    fun icons() = setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_search, 0,
        if (hasFocus() || text.isNotEmpty()) R.drawable.ic_close else 0, 0)
    icons()
    addTextChangedListener(object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(e: android.text.Editable?) { icons(); onChange(e.toString()) }
    })
    setOnFocusChangeListener { _, has -> icons(); onFocus(has) }
    // Нажатие на крестик (край поля справа, с запасом под палец).
    @Suppress("ClickableViewAccessibility")
    setOnTouchListener { v, ev ->
        val close = compoundDrawablesRelative[2] ?: return@setOnTouchListener false
        val hit = ev.x >= v.width - v.paddingEnd - close.intrinsicWidth - dp(12)
        if (!hit) return@setOnTouchListener false
        if (ev.action == android.view.MotionEvent.ACTION_UP) {
            if (text.isNotEmpty()) setText("")
            (context.getSystemService(android.view.inputmethod.InputMethodManager::class.java))
                .hideSoftInputFromWindow(windowToken, 0)
            clearFocus()
        }
        true
    }
}
