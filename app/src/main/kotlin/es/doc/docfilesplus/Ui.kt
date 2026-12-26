package es.doc.docfilesplus

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlin.math.abs

/** Colores de DOCFiles de escritorio y piezas pequeñas que se repiten. */
object Ui {
    val BACKGROUND = Color.parseColor("#121214")
    val SURFACE = Color.parseColor("#18181B")
    val LINE = Color.parseColor("#27272A")
    val ODD = Color.parseColor("#1C1C1F")
    val CHIP = Color.parseColor("#2C2C31")
    val TEXT = Color.parseColor("#E4E4E7")
    val DIM = Color.parseColor("#A1A1AA")
    val ACCENT = Color.parseColor("#3B82F6")
    val SELECTED = Color.parseColor("#1F3458")
    val FOLDER = Color.parseColor("#3DAEE9")
    val WARN = Color.parseColor("#FBBF24")

    const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    fun dp(context: Context, value: Int) = (value * context.resources.displayMetrics.density).toInt()

    fun ripple(color: Int, radius: Float = 0f): RippleDrawable {
        val shape = GradientDrawable().apply { setColor(color); cornerRadius = radius }
        val mask = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = radius }
        return RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), if (color == 0) null else shape, mask)
    }

    fun button(context: Context, icon: Int, label: String, action: (View) -> Unit) = ImageButton(context).apply {
        setImageResource(icon)
        imageTintList = ColorStateList.valueOf(TEXT)
        background = ripple(0, dp(context, 24).toFloat())
        contentDescription = label
        tooltipText = label
        setOnClickListener(action)
    }

    fun text(context: Context, value: String, size: Float, color: Int = TEXT) = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(color)
    }

    fun chip(context: Context, value: String, icon: Int, color: Int = CHIP, action: () -> Unit) = TextView(context).apply {
        text = value
        textSize = 15f
        maxLines = 1
        gravity = Gravity.CENTER_VERTICAL
        setTextColor(if (color == ACCENT) Color.WHITE else TEXT)
        background = ripple(color, dp(context, 10).toFloat())
        val pad = dp(context, 14)
        setPadding(if (icon == 0) pad else dp(context, 10), 0, pad, 0)
        if (icon != 0) {
            val size = dp(context, 18)
            context.getDrawable(icon)?.mutate()?.let {
                it.setBounds(0, 0, size, size)
                it.setTint(DIM)
                setCompoundDrawablesRelative(it, null, null, null)
                compoundDrawablePadding = dp(context, 7)
            }
        }
        setOnClickListener { action() }
        layoutParams = LinearLayout.LayoutParams(WRAP, dp(context, 46)).apply { marginEnd = dp(context, 8) }
    }

    /** Fila de la barra lateral y de los ajustes. */
    fun row(
        context: Context, icon: Int, title: String, note: String = "", on: Boolean = false, action: () -> Unit,
    ) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(context, 50)
        val pad = dp(context, 16)
        setPadding(pad, dp(context, 6), pad, dp(context, 6))
        background = ripple(if (on) SELECTED else 0)
        if (icon != 0) {
            addView(ImageView(context).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(if (on) TEXT else DIM)
            }, LinearLayout.LayoutParams(dp(context, 22), dp(context, 22)).apply { marginEnd = dp(context, 14) })
        }
        addView(text(context, title, 16f).apply { maxLines = 2 }, LinearLayout.LayoutParams(0, WRAP, 1f))
        if (note.isNotEmpty()) {
            addView(text(context, note, 13f, DIM).apply { maxLines = 2; gravity = Gravity.END }, LinearLayout.LayoutParams(WRAP, WRAP).apply {
                marginStart = dp(context, 10)
            })
        }
        setOnClickListener { action() }
    }

    fun line(context: Context) = View(context).apply {
        background = ColorDrawable(LINE)
        layoutParams = LinearLayout.LayoutParams(MATCH, dp(context, 1)).apply {
            topMargin = dp(context, 8)
            bottomMargin = dp(context, 8)
        }
    }
}

/** Icono de cada elemento: carpeta, hoja con su extensión o marca de selección. */
class KindView(context: Context, zoom: Float = 1f) : View(context) {
    private var isDir = false
    private var checked = false
    private var label = ""
    private val folder = context.getDrawable(R.drawable.ic_folder)!!.mutate().apply { setTint(Ui.FOLDER) }
    private val check = context.getDrawable(R.drawable.ic_check)!!.mutate().apply { setTint(Color.WHITE) }
    private val unit = context.resources.displayMetrics.density * zoom
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * unit
        color = Color.parseColor("#71717A")
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.ACCENT }
    private val letters = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Ui.TEXT
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val box = RectF()

    fun show(item: RemoteItem, selected: Boolean) {
        isDir = item.isDir
        checked = selected
        label = Paths.extension(item.name).take(4)
        contentDescription = "${if (selected) "Quitar de la selección" else "Seleccionar"} ${item.name}"
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val x = width / 2f
        val y = height / 2f
        fun place(half: Float, d: android.graphics.drawable.Drawable) {
            val h = (half * unit).toInt()
            d.setBounds(x.toInt() - h, y.toInt() - h, x.toInt() + h, y.toInt() + h)
            d.draw(canvas)
        }
        if (checked) {
            canvas.drawCircle(x, y, 16 * unit, fill)
            place(11f, check)
        } else if (isDir) {
            place(17f, folder)
        } else {
            box.set(x - 15 * unit, y - 18 * unit, x + 15 * unit, y + 18 * unit)
            canvas.drawRoundRect(box, 4 * unit, 4 * unit, border)
            letters.textSize = (if (label.length > 3) 9.5f else 11f) * unit
            canvas.drawText(label, x, y + 4 * unit, letters)
        }
    }
}

/** Icono de la cabecera: cuántas cosas hay por pegar o, mientras se copian, un cuadrado que se llena. */
class ClipView(context: Context) : View(context) {
    private var count = 0
    private var percent: Int? = null
    private val unit = context.resources.displayMetrics.density
    private val icon = context.getDrawable(R.drawable.ic_paste)!!.mutate().apply { setTint(Ui.TEXT) }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.ACCENT }
    private val back = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.CHIP }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.6f * unit; color = Ui.ACCENT }
    private val letters = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD }
    private val box = RectF()
    private val shape = android.graphics.Path()

    fun show(count: Int, percent: Int?) {
        if (this.count == count && this.percent == percent && contentDescription != null) return
        this.count = count
        this.percent = percent
        contentDescription = if (percent != null) "Trabajos en marcha" else "Pegar: ${Browser.count(count)}"
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val x = width / 2f
        val y = height / 2f
        val now = percent
        if (now != null) {
            box.set(x - 17 * unit, y - 17 * unit, x + 17 * unit, y + 17 * unit)
            shape.reset()
            shape.addRoundRect(box, 7 * unit, 7 * unit, android.graphics.Path.Direction.CW)
            canvas.save()
            canvas.clipPath(shape)
            canvas.drawRect(box, back)
            canvas.drawRect(box.left, box.bottom - box.height() * now / 100f, box.right, box.bottom, fill)
            canvas.restore()
            canvas.drawRoundRect(box, 7 * unit, 7 * unit, border)
            letters.textSize = 11.5f * unit
            canvas.drawText("$now%", x, y + 4 * unit, letters)
        } else {
            val h = (12 * unit).toInt()
            icon.setBounds(x.toInt() - h, y.toInt() - h, x.toInt() + h, y.toInt() + h)
            icon.draw(canvas)
        }
        if (count > 0) {
            letters.textSize = 11f * unit
            val text = if (count > 99) "99+" else "$count"
            val half = maxOf(8 * unit, letters.measureText(text) / 2 + 4 * unit)
            val cx = x + 14 * unit
            val cy = y - 13 * unit
            box.set(cx - half, cy - 8 * unit, cx + half, cy + 8 * unit)
            canvas.drawRoundRect(box, 8 * unit, 8 * unit, fill)
            canvas.drawText(text, cx, cy + 4 * unit, letters)
        }
    }
}

/** Deslizar en horizontal cambia de pestaña; en vertical, se desplaza la lista y, si ya está arriba, se actualiza. */
class SwipeLayout(
    context: Context,
    /** ¿Está la lista arriba del todo? */
    private val atTop: () -> Boolean,
    private val onPull: () -> Unit,
    private val onSwipe: (right: Boolean) -> Unit,
) : FrameLayout(context) {
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val reach = Ui.dp(context, 64).toFloat()
    private var x = 0f
    private var y = 0f
    private var pulling = false
    private var since = 0L
    private val wheel = ProgressBar(context).apply {
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Ui.CHIP) }
        indeterminateTintList = ColorStateList.valueOf(Ui.ACCENT)
        val pad = Ui.dp(context, 8)
        setPadding(pad, pad, pad, pad)
        elevation = Ui.dp(context, 6).toFloat()
        visibility = View.GONE
    }

    /** Después de añadir lo demás, para que quede encima. */
    fun addWheel() = addView(wheel, LayoutParams(Ui.dp(context, 42), Ui.dp(context, 42), Gravity.TOP or Gravity.CENTER_HORIZONTAL))

    private fun pulls(e: MotionEvent) =
        e.pointerCount == 1 && e.y - y > slop && e.y - y > abs(e.x - x) * 1.5f && atTop()

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                x = e.x
                y = e.y
                pulling = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (pulls(e)) {
                    pulling = true
                    return true
                }
                val dx = abs(e.x - x)
                return e.pointerCount == 1 && dx > slop * 2 && dx > abs(e.y - y) * 2
            }
        }
        return false
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                // Sobre una carpeta vacía no hay lista que reciba el gesto y llega aquí directamente.
                if (!pulling && pulls(e) && abs(e.x - x) < slop * 2) pulling = true
                if (pulling) follow(((e.y - y - slop) / 2).coerceIn(0f, reach * 1.3f))
            }
            MotionEvent.ACTION_UP -> {
                val dx = e.x - x
                if (pulling) {
                    if (wheel.translationY + wheel.height >= reach) {
                        since = SystemClock.uptimeMillis()
                        onPull()
                    } else {
                        hide()
                    }
                } else if (abs(dx) > Ui.dp(context, 56) && abs(dx) > abs(e.y - y) * 1.5f) {
                    onSwipe(dx > 0)
                }
                pulling = false
            }
            MotionEvent.ACTION_CANCEL -> {
                if (pulling) hide()
                pulling = false
            }
        }
        return true
    }

    private fun follow(distance: Float) {
        wheel.removeCallbacks(hiding)
        wheel.visibility = View.VISIBLE
        wheel.translationY = distance - wheel.height
        wheel.alpha = (distance / reach).coerceIn(0.2f, 1f)
    }

    private val hiding = Runnable { wheel.visibility = View.GONE }
    private fun hide(after: Long = 0) {
        wheel.removeCallbacks(hiding)
        wheel.postDelayed(hiding, after)
    }

    /** Ya se ha leído la carpeta. La rueda se ve un momento aunque haya sido inmediato, para que se note que ha respondido. */
    fun done() {
        if (!pulling && wheel.visibility == View.VISIBLE) hide(maxOf(0, since + 450 - SystemClock.uptimeMillis()))
    }
}
