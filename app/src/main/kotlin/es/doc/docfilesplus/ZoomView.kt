package es.doc.docfilesplus

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.LruCache
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.OverScroller
import java.io.File
import java.util.concurrent.Executors

/** Páginas una debajo de otra que se amplían con los dedos. Una foto es un documento de una sola página. */
class ZoomView(context: Context, private val source: Source) : View(context) {
    /** Se usa siempre desde un mismo hilo, salvo [sizes]. */
    interface Source {
        /** Ancho y alto de cada página, en la unidad que sea. */
        val sizes: List<Pair<Int, Int>>
        /** La página entera, con ese ancho. */
        fun page(index: Int, width: Int): Bitmap
        /** Una parte de la página, para que se vea nítida al ampliar. Null si no se gana nada. */
        fun part(index: Int, target: Bitmap, matrix: Matrix): Boolean
        fun close()
    }

    class Photo(private val bitmap: Bitmap) : Source {
        override val sizes = listOf(bitmap.width to bitmap.height)
        override fun page(index: Int, width: Int) = bitmap
        override fun part(index: Int, target: Bitmap, matrix: Matrix) = false
        override fun close() = Unit
    }

    class Pdf(file: File) : Source {
        private val renderer = PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY))
        override val sizes = (0 until renderer.pageCount).map { i -> renderer.openPage(i).use { maxOf(it.width, 1) to maxOf(it.height, 1) } }
        override fun page(index: Int, width: Int): Bitmap {
            val (w, h) = sizes[index]
            return Bitmap.createBitmap(width, (width.toLong() * h / w).toInt().coerceIn(1, width * 6), Bitmap.Config.ARGB_8888).also {
                it.eraseColor(-1)
                renderer.openPage(index).use { page -> page.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }
            }
        }
        override fun part(index: Int, target: Bitmap, matrix: Matrix): Boolean {
            renderer.openPage(index).use { it.render(target, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }
            return true
        }
        override fun close() = renderer.close()
    }

    var onPage: (Int) -> Unit = {}
    var onSwipe: (right: Boolean) -> Unit = {}

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var closed = false
    private val gap = Ui.dp(context, 8)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val blank = Paint().apply { color = -1 }
    private var zoom = 1f
    private var x = 0f
    private var y = 0f
    private var page = -1
    private val scroller = OverScroller(context)

    private val ready = object : LruCache<Int, Bitmap>((Runtime.getRuntime().maxMemory() / 4).toInt()) {
        override fun sizeOf(key: Int, value: Bitmap) = value.byteCount
    }
    private val asked = HashSet<Int>()

    /** Lo que se ve ahora, dibujado a su tamaño exacto, y dónde estaba al dibujarlo. */
    private var sharp: Bitmap? = null
    private var sharpAt = Triple(0f, 0f, 0f)

    private fun wide(index: Int): Float {
        val (w, h) = source.sizes[index]
        // Una sola página se ve entera; un documento, a todo el ancho.
        return if (source.sizes.size == 1 && source is Photo) minOf(width.toFloat(), height.toFloat() * w / h) else width.toFloat()
    }
    private fun tall(index: Int) = source.sizes[index].let { (w, h) -> wide(index) * h / w }

    /** Arriba de cada página, sin ampliar. */
    private var tops = FloatArray(0)
    private val total get() = tops.lastOrNull() ?: 0f

    private fun measureAll() {
        tops = FloatArray(source.sizes.size + 1)
        for (i in source.sizes.indices) tops[i + 1] = tops[i] + tall(i) + if (i < source.sizes.lastIndex) gap else 0
    }

    override fun onSizeChanged(w: Int, h: Int, oldW: Int, oldH: Int) {
        val at = page
        ready.evictAll()
        asked.clear()
        sharp = null
        measureAll()
        zoom = 1f
        x = 0f
        y = if (at > 0) tops[at] else 0f
        clamp()
    }

    private fun clamp() {
        x = x.coerceIn(0f, maxOf(0f, width * zoom - width))
        y = y.coerceIn(0f, maxOf(0f, total * zoom - height))
    }

    private fun place(index: Int, box: RectF) {
        val side = (width - wide(index)) / 2 * zoom
        val above = maxOf(0f, (height - total * zoom) / 2)
        box.left = side - x
        box.top = tops[index] * zoom - y + above
        box.right = box.left + wide(index) * zoom
        box.bottom = box.top + tall(index) * zoom
    }

    override fun onDraw(canvas: Canvas) {
        if (tops.isEmpty()) return
        val box = RectF()
        var middle = 0
        for (i in source.sizes.indices) {
            place(i, box)
            if (box.bottom < 0) continue
            if (box.top > height) break
            if (box.top <= height / 2f) middle = i
            val image = ready.get(i)
            if (image != null) canvas.drawBitmap(image, null, box, paint) else {
                if (source !is Photo) canvas.drawRect(box, blank)
                ask(i)
            }
        }
        sharp?.let { if (sharpAt == Triple(zoom, x, y)) canvas.drawBitmap(it, 0f, 0f, paint) }
        if (middle != page) {
            page = middle
            post { onPage(middle) }
        }
    }

    private fun ask(index: Int) {
        if (closed || !asked.add(index)) return
        val width = wide(index).toInt().coerceAtLeast(1)
        worker.execute {
            val made = runCatching { source.page(index, width) }.getOrNull()
            main.post {
                asked.remove(index)
                if (made != null && !closed) {
                    ready.put(index, made)
                    invalidate()
                }
            }
        }
    }

    private val sharpen = Runnable {
        if (closed || zoom <= 1.05f || source is Photo || width == 0) return@Runnable
        val at = Triple(zoom, x, y)
        val pages = source.sizes.indices.mapNotNull { i ->
            RectF().also { place(i, it) }.takeIf { it.bottom > 0 && it.top < height }?.let { i to it }
        }
        val size = width to height
        worker.execute {
            val image = runCatching {
                Bitmap.createBitmap(size.first, size.second, Bitmap.Config.ARGB_8888).also { target ->
                    val canvas = Canvas(target)
                    for ((i, box) in pages) {
                        canvas.drawRect(box, blank)
                        val scale = box.width() / source.sizes[i].first
                        source.part(i, target, Matrix().apply { setScale(scale, scale); postTranslate(box.left, box.top) })
                    }
                }
            }.getOrNull()
            main.post {
                if (!closed && image != null && at == Triple(zoom, x, y)) {
                    sharp = image
                    sharpAt = at
                    invalidate()
                }
            }
        }
    }

    private fun moved() {
        clamp()
        removeCallbacks(sharpen)
        postDelayed(sharpen, 160)
        postInvalidateOnAnimation()
    }

    private fun zoomTo(next: Float, fx: Float, fy: Float) {
        val now = next.coerceIn(1f, 10f)
        x = (x + fx) * now / zoom - fx
        y = (y + fy) * now / zoom - fy
        zoom = now
        moved()
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            x = scroller.currX.toFloat()
            y = scroller.currY.toFloat()
            moved()
        }
    }

    fun show(index: Int) {
        scroller.forceFinished(true)
        y = tops.getOrElse(index.coerceIn(source.sizes.indices)) { 0f } * zoom
        moved()
    }

    private val scales = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            zoomTo(zoom * d.scaleFactor, d.focusX, d.focusY)
            return true
        }
    })
    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean { scroller.forceFinished(true); return true }
        override fun onScroll(first: MotionEvent?, now: MotionEvent, dx: Float, dy: Float): Boolean {
            x += dx
            y += dy
            moved()
            return true
        }
        override fun onFling(first: MotionEvent?, now: MotionEvent, vx: Float, vy: Float): Boolean {
            if (zoom < 1.05f && kotlin.math.abs(vx) > kotlin.math.abs(vy) * 1.5f) onSwipe(vx > 0) else {
                scroller.fling(x.toInt(), y.toInt(), -vx.toInt(), -vy.toInt(), 0, maxOf(0, (width * zoom - width).toInt()), 0, maxOf(0, (total * zoom - height).toInt()))
                postInvalidateOnAnimation()
            }
            return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            zoomTo(if (zoom > 1.05f) 1f else 2.5f, e.x, e.y)
            return true
        }
    })

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scales.onTouchEvent(e)
        if (!scales.isInProgress) gestures.onTouchEvent(e)
        return true
    }

    /** El documento se cierra cuando acabe lo que se esté dibujando. */
    fun close() {
        closed = true
        worker.execute { runCatching { source.close() } }
        worker.shutdown()
    }
}
