package es.doc.docfilesplus

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.text.format.Formatter
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.VideoView
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.concurrent.Executors
import kotlin.math.abs

/** Ver un archivo sin abrir otra app. Nunca lo cambia. */
class PreviewActivity : Activity() {
    enum class Kind { PHOTO, PDF, MEDIA, PAGE, TEXT, NONE }

    companion object {
        const val INDEX = "index"
        const val OPEN = "abrir"
        private const val MAX_TEXT = 1_500_000
        private const val ASK_FROM = 50_000_000L
        private const val KEEP = 300_000_000L

        /** Lo que se ve en la lista, para pasar de uno a otro. */
        var items = emptyList<RemoteItem>()

        fun kind(name: String): Kind = when (Paths.extension(name)) {
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif" -> Kind.PHOTO
            "pdf" -> Kind.PDF
            "md", "markdown", "html", "htm", "svg" -> Kind.PAGE
            "txt", "log", "csv", "tsv", "ini", "conf", "cfg", "properties", "ics", "vcf", "srt", "tex", "bat", "cmd", "gradle", "gitignore", "opml" -> Kind.TEXT
            else -> when {
                Office.isModern(name) -> Kind.PAGE
                Query.kind(name) == "codigo" -> Kind.TEXT
                Query.kind(name) in setOf("video", "audio") -> Kind.MEDIA
                else -> Kind.NONE
            }
        }

        fun can(item: RemoteItem) = !item.isDir && item.link.isEmpty() && kind(item.name) != Kind.NONE
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var title: TextView
    private lateinit var place: TextView
    private lateinit var stage: FrameLayout
    private lateinit var before: View
    private lateinit var after: View
    private var index = 0
    private var watch: Watch? = null
    private var zoom: ZoomView? = null
    private var media: VideoView? = null
    /** Una tabla ancha se desliza dentro de la página: ahí el gesto no puede cambiar de archivo. */
    private var slides = false

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        if (items.isEmpty()) return finish()
        index = (saved?.getInt(INDEX) ?: intent.getIntExtra(INDEX, 0)).coerceIn(items.indices)
        title = Ui.text(this, "", 16f).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }
        place = Ui.text(this, "", 13f, Ui.DIM).apply { maxLines = 1 }
        stage = FrameLayout(this)
        before = Ui.button(this, R.drawable.ic_left, "Archivo anterior") { move(-1) }
        after = Ui.button(this, R.drawable.ic_right, "Archivo siguiente") { move(1) }
        val side = Ui.dp(this, 48)
        val top = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Ui.SURFACE)
            setPadding(0, 0, Ui.dp(context, 4), 0)
            addView(Ui.button(context, R.drawable.ic_close, "Cerrar la vista previa") { finish() }, LinearLayout.LayoutParams(side, Ui.dp(context, 56)))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(title)
                addView(place)
            }, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
            addView(before, LinearLayout.LayoutParams(side, side))
            addView(after, LinearLayout.LayoutParams(side, side))
            addView(Ui.chip(context, "Abrir", 0) {
                setResult(RESULT_OK, Intent().putExtra(OPEN, items[index].path))
                finish()
            }, LinearLayout.LayoutParams(Ui.WRAP, Ui.dp(context, 40)).apply { marginStart = Ui.dp(context, 4) })
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BACKGROUND)
            addView(top, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
            addView(stage, LinearLayout.LayoutParams(Ui.MATCH, 0, 1f))
        })
        show()
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putInt(INDEX, index)
    }

    override fun onPause() {
        media?.takeIf { it.isPlaying }?.pause()
        super.onPause()
    }

    override fun onDestroy() {
        clear()
        worker.shutdown()
        super.onDestroy()
    }

    private fun move(by: Int) {
        if (index + by !in items.indices) return
        index += by
        show()
    }

    private fun clear() {
        watch?.let { old -> kotlin.concurrent.thread { old.cancel() } }
        watch = null
        zoom?.close()
        zoom = null
        media?.stopPlayback()
        media = null
        if (::stage.isInitialized) {
            (stage.getChildAt(0) as? WebView)?.destroy()
            stage.removeAllViews()
        }
    }

    private fun show(sure: Boolean = false) {
        clear()
        slides = false
        val item = items[index]
        title.text = item.name
        place.text = "${index + 1} de ${items.size}"
        before.visibility = if (items.size > 1) View.VISIBLE else View.GONE
        after.visibility = before.visibility
        for ((view, by) in listOf(before to -1, after to 1)) (index + by in items.indices).let { view.isEnabled = it; view.alpha = if (it) 1f else 0.3f }
        if (!can(item)) return say("No hay vista previa de este tipo de archivo")
        if (!sure && item.size > ASK_FROM && Disks.isRemote(item.path)) {
            return say("Ocupa ${Formatter.formatShortFileSize(this, item.size)} y hay que descargarlo entero para verlo.", "Descargar y ver") { show(true) }
        }
        stage.addView(ProgressBar(this).apply { contentDescription = "Preparando la vista previa" }, FrameLayout.LayoutParams(Ui.dp(this, 48), Ui.dp(this, 48), Gravity.CENTER))
        val mine = Watch()
        watch = mine
        val kind = kind(item.name)
        worker.execute {
            val made = runCatching {
                mine.check()
                val file = fetch(item, mine)
                when (kind) {
                    Kind.PHOTO -> photo(file)
                    Kind.PDF -> ZoomView.Pdf(file)
                    Kind.MEDIA -> file
                    else -> html(file, kind)
                }
            }
            main.post {
                if (watch !== mine || isDestroyed) {
                    (made.getOrNull() as? ZoomView.Source)?.let { runCatching { it.close() } }
                    return@post
                }
                stage.removeAllViews()
                made.onSuccess { runCatching { put(it, item) }.onFailure { e -> say(explain(e)) } }.onFailure { say(explain(it)) }
            }
        }
    }

    private fun explain(e: Throwable) = when (e) {
        is SecurityException -> "El PDF está protegido con contraseña. Ábrelo con otra app."
        is BadPassword -> "La contraseña del comprimido no es correcta. Sal y vuelve a entrar en él."
        is OutOfMemoryError -> "Es demasiado grande para la vista previa"
        else -> Session.explain(e)
    }

    private fun say(text: String, action: String? = null, run: () -> Unit = {}) {
        stage.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val pad = Ui.dp(context, 28)
            setPadding(pad, pad, pad, pad)
            addView(Ui.text(context, text, 16f, Ui.DIM).apply { gravity = Gravity.CENTER })
            if (action != null) addView(Ui.chip(context, action, 0, Ui.ACCENT, run), LinearLayout.LayoutParams(Ui.WRAP, Ui.dp(context, 48)).apply { topMargin = pad })
        }, FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH))
    }

    // ---------- preparar ----------

    /** El archivo en el dispositivo: el propio, lo que aún no se ha subido, o una copia de paso. */
    private fun fetch(item: RemoteItem, watch: Watch): File {
        val disk = Disks.of(item.path)
        disk.file(Paths.raw(item.path))?.let { return it }
        if (Disks.isRemote(item.path)) Work.unsent(this, item.path)?.let { return Work.store(this).content(it.id).let { kept -> named(kept, item) } }
        val folder = File(cacheDir, "temporal-vista")
        val kept = File(folder, "${"${item.path} ${item.modified} ${item.size}".hashCode().toUInt()}-${item.path.length}/${item.name}")
        if (kept.isFile) return kept
        // Lo visto se guarda un rato, para volver atrás sin descargarlo otra vez.
        val old = folder.listFiles().orEmpty().sortedByDescending { it.lastModified() }
        var sum = 0L
        for (one in old) {
            sum += one.walk().sumOf { it.length() }
            if (sum > KEEP) one.deleteRecursively()
        }
        kept.parentFile!!.mkdirs()
        disk.fetch(Paths.raw(item.path), kept, watch)
        return kept
    }

    /** Las copias de trabajo no llevan extensión, y aquí hace falta. */
    private fun named(content: File, item: RemoteItem): File {
        if (Paths.extension(content.name) == Paths.extension(item.name)) return content
        val copy = File(cacheDir, "temporal-vista/sin-subir/${item.name}")
        copy.parentFile!!.deleteRecursively()
        copy.parentFile!!.mkdirs()
        return content.copyTo(copy)
    }

    private fun photo(file: File): Any {
        val made: Drawable = ImageDecoder.decodeDrawable(ImageDecoder.createSource(file)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val most = maxOf(info.size.width, info.size.height)
            if (most > 4096) decoder.setTargetSize(maxOf(1, info.size.width * 4096 / most), maxOf(1, info.size.height * 4096 / most))
        }
        return if (made is BitmapDrawable) ZoomView.Photo(made.bitmap) else made
    }

    private fun text(file: File): String {
        val all = file.length()
        val bytes = file.inputStream().use { input ->
            val buffer = ByteArray(minOf(all, MAX_TEXT.toLong()).toInt())
            var at = 0
            while (at < buffer.size) {
                val read = input.read(buffer, at, buffer.size - at)
                if (read < 0) break
                at += read
            }
            buffer.copyOf(at)
        }
        val text = when {
            bytes.size > 1 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() -> String(bytes, Charsets.UTF_16)
            bytes.size > 1 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() -> String(bytes, Charsets.UTF_16)
            else -> try {
                // Al cortar un archivo largo puede quedar una letra a medias.
                val whole = if (all > bytes.size) bytes.copyOf(bytes.indexOfLast { it == '\n'.code.toByte() }.let { if (it > 0) it else bytes.size }) else bytes
                Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(whole)).toString()
            } catch (e: CharacterCodingException) {
                String(bytes, charset("windows-1252"))
            }
        }
        return text.removePrefix("\uFEFF") + if (all > bytes.size) "\n\n… El archivo sigue. Ábrelo para verlo entero." else ""
    }

    private fun html(file: File, kind: Kind): String {
        val ext = Paths.extension(file.name)
        if (ext == "html" || ext == "htm") return text(file)
        val body = when {
            kind == Kind.TEXT -> "<pre class=\"all\">${Markdown.escape(text(file))}</pre>"
            ext == "svg" -> "<div class=\"svg\"><img src=\"data:image/svg+xml;base64,${java.util.Base64.getEncoder().encodeToString(file.readBytes())}\"></div>"
            Office.isModern(file.name) -> OfficeView.html(file)
            else -> Markdown.html(text(file))
        }
        slides = kind == Kind.TEXT || "class=\"wide\"" in body || "<pre" in body
        return "<!doctype html><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><style>$STYLE</style>" +
            "<body class=\"$ext\">$body"
    }

    // ---------- enseñar ----------

    private fun put(made: Any, item: RemoteItem) {
        val whole = FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH)
        when (made) {
            is ZoomView.Source -> {
                if (made.sizes.isEmpty()) return say("El documento no tiene páginas")
                val view = ZoomView(this, made)
                zoom = view
                view.contentDescription = "Vista previa de ${item.name}"
                view.onSwipe = { right -> move(if (right) -1 else 1) }
                stage.addView(view, whole)
                if (made.sizes.size > 1) {
                    val pages = Ui.chip(this, "", 0) { askPage(made.sizes.size) }
                    view.onPage = { pages.text = "Página ${it + 1} de ${made.sizes.size}" }
                    stage.addView(pages, FrameLayout.LayoutParams(Ui.WRAP, Ui.dp(this, 40), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = Ui.dp(this@PreviewActivity, 16) })
                }
            }
            is Drawable -> {
                stage.addView(ImageView(this).apply {
                    setImageDrawable(made)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    contentDescription = "Vista previa de ${item.name}"
                }, whole)
                (made as? AnimatedImageDrawable)?.start()
            }
            is File -> play(made, item)
            is String -> stage.addView(page(made, Paths.extension(item.name) in setOf("html", "htm")).apply { contentDescription = "Vista previa de ${item.name}" }, whole)
        }
    }

    private fun askPage(count: Int) {
        val field = android.widget.EditText(this).apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER; hint = "1 a $count" }
        val box = FrameLayout(this).apply { val pad = Ui.dp(context, 20); setPadding(pad, 0, pad, 0); addView(field) }
        android.app.AlertDialog.Builder(this).setTitle("Ir a la página").setView(box)
            .setPositiveButton("Ir") { _, _ -> field.text.toString().toIntOrNull()?.let { zoom?.show(it - 1) } }
            .setNegativeButton("Cancelar", null).show()
        field.requestFocus()
    }

    private fun play(file: File, item: RemoteItem) {
        val video = VideoView(this)
        media = video
        // Un audio no tiene imagen: su nombre ocupa el sitio.
        val audio = Query.kind(item.name) == "audio"
        val screen = FrameLayout(this).apply {
            if (audio) addView(Ui.text(context, "♪\n${item.name}", 20f, Ui.DIM).apply { gravity = Gravity.CENTER }, FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH))
            addView(video, if (audio) FrameLayout.LayoutParams(1, 1) else FrameLayout.LayoutParams(Ui.MATCH, Ui.WRAP, Gravity.CENTER))
        }
        val time = Ui.text(this, "", 13f, Ui.DIM)
        val line = SeekBar(this).apply { contentDescription = "Avance" }
        val button = Ui.button(this, R.drawable.ic_pause, "Pausa") {}
        fun clock(ms: Int) = "%d:%02d".format(ms / 60000, ms / 1000 % 60)
        var held = false
        val tick = object : Runnable {
            override fun run() {
                if (media !== video) return
                val on = video.isPlaying
                val label = if (on) "Pausa" else "Reproducir"
                if (button.contentDescription != label) {
                    button.contentDescription = label
                    button.setImageResource(if (on) R.drawable.ic_pause else R.drawable.ic_play)
                }
                if (!held) line.progress = video.currentPosition
                val now = "${clock(line.progress)} / ${clock(line.max)}"
                if (time.text.toString() != now) time.text = now
                main.postDelayed(this, 300)
            }
        }
        val toggle = { if (video.isPlaying) video.pause() else video.start(); main.removeCallbacks(tick); tick.run() }
        button.setOnClickListener { toggle() }
        screen.setOnClickListener { toggle() }
        line.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, value: Int, byPerson: Boolean) = Unit
            override fun onStartTrackingTouch(bar: SeekBar) { held = true }
            override fun onStopTrackingTouch(bar: SeekBar) { held = false; video.seekTo(bar.progress) }
        })
        stage.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(screen, LinearLayout.LayoutParams(Ui.MATCH, 0, 1f))
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(Ui.SURFACE)
                setPadding(Ui.dp(context, 4), 0, Ui.dp(context, 14), 0)
                addView(button, LinearLayout.LayoutParams(Ui.dp(context, 52), Ui.dp(context, 56)))
                addView(line, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
                addView(time)
            })
        }, FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH))
        video.setOnErrorListener { _, _, _ ->
            if (media === video) {
                clear()
                say("Android no sabe reproducir este archivo. Ábrelo con otra app.")
            }
            true
        }
        video.setOnPreparedListener {
            if (media === video && !isFinishing) {
                line.max = maxOf(video.duration, 0)
                video.start()
                tick.run()
            }
        }
        video.setVideoPath(file.path)
    }

    /** Una página sin internet, sin guiones y sin acceso a los archivos: solo se ve lo que se le da. */
    private fun page(html: String, white: Boolean) = WebView(this).apply {
        setBackgroundColor(if (white) -1 else Ui.BACKGROUND)
        settings.apply {
            javaScriptEnabled = false
            blockNetworkLoads = true
            allowFileAccess = false
            allowContentAccess = false
            builtInZoomControls = true
            displayZoomControls = false
            defaultTextEncodingName = "utf-8"
        }
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
        }
        loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
    }

    private val flings by lazy {
        GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onFling(first: MotionEvent?, now: MotionEvent, vx: Float, vy: Float): Boolean {
                val web = stage.getChildAt(0) as? WebView
                val free = zoom == null && !slides && (web == null || !web.canScrollHorizontally(if (vx > 0) -1 else 1))
                if (free && first != null && first.y > stage.top && abs(vx) > abs(vy) * 2 && abs(now.x - first.x) > Ui.dp(this@PreviewActivity, 90) && (media == null || first.y < stage.bottom - Ui.dp(this@PreviewActivity, 60))) move(if (vx > 0) -1 else 1)
                return false
            }
        })
    }

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        flings.onTouchEvent(e)
        return super.dispatchTouchEvent(e)
    }
}

private const val STYLE = """
body{background:#121214;color:#e4e4e7;font:16px/1.5 sans-serif;margin:14px;overflow-wrap:break-word}
h1{font-size:1.5em}h2{font-size:1.3em}h3{font-size:1.15em}h1,h2,h3,h4,h5,h6{line-height:1.25;margin:1em 0 .4em}
p{margin:.45em 0}img{max-width:100%;height:auto}hr{border:0;border-top:1px solid #3f3f46}
pre,code{font-family:monospace;background:#1c1c1f;border-radius:4px}code{padding:1px 4px}
pre{padding:10px;overflow-x:auto;font-size:.88em}pre.all{background:none;padding:0;margin:0;overflow:visible;white-space:pre-wrap}
pre.yaml{color:#a1a1aa}blockquote{margin:.6em 0;padding-left:12px;border-left:3px solid #3b82f6;color:#a1a1aa}
.wide{overflow-x:auto;margin:.7em 0}table{border-collapse:collapse}td,th{border:1px solid #3f3f46;padding:4px 8px;vertical-align:top;min-width:1.5em}
th{background:#1c1c1f}.sheet td{white-space:nowrap;font-size:.9em}.sheet td.n{text-align:right}
ul,ol{padding-left:1.5em;margin:.4em 0}li.task{list-style:none;margin-left:-1.2em}mark{background:#854d0e;color:#fff}
.link{color:#60a5fa}.tag{color:#a78bfa}.note{color:#a1a1aa}
section{border:1px solid #3f3f46;border-radius:8px;padding:12px;margin:0 0 14px;position:relative}.number{position:absolute;right:10px;top:8px;color:#a1a1aa}
.svg{background:#fff;padding:8px;text-align:center}.svg img{width:100%}
"""
