package es.doc.docfilesplus

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.pdf.PdfRenderer
import android.media.ThumbnailUtils
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.LruCache
import android.util.Size
import java.io.File
import java.util.concurrent.Executors

/**
 * Miniaturas de lo que hay en el dispositivo, solo en la memoria. De una nube o un servidor habría que
 * traer cada archivo entero, así que allí no se hacen.
 */
object Thumbs {
    private val main = Handler(Looper.getMainLooper())
    private val workers = Executors.newFixedThreadPool(3)
    private val ready = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 8).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    /** Las que no se han podido hacer, para no intentarlo cada vez. Solo desde el hilo principal. */
    private val failed = HashSet<String>()

    private fun able(item: RemoteItem) = !item.isDir && item.size > 0 && !Disks.isRemote(item.path) &&
        (Query.kind(item.name) in setOf("foto", "video", "audio") || Paths.extension(item.name) in setOf("pdf", "apk"))

    /**
     * La miniatura, si ya está. Si no, se prepara y se avisa con [arrived]; [wanted] dice, llegado el turno,
     * si todavía hace falta: al deslizar deprisa la mayoría ya no.
     */
    fun get(context: Context, item: RemoteItem, side: Int, wanted: () -> Boolean, arrived: (Bitmap) -> Unit): Bitmap? {
        if (!able(item)) return null
        val key = "$side ${item.modified} ${item.size} ${item.path}"
        ready.get(key)?.let { return it }
        if (key in failed) return null
        val file = Disks.find(item.path)?.file(Paths.raw(item.path)) ?: return null
        val app = context.applicationContext
        workers.execute {
            if (!wanted()) return@execute
            val made = runCatching { make(app, file, item.name, side) }.getOrNull()
            main.post {
                if (made == null) {
                    if (failed.size > 5000) failed.clear()
                    failed += key
                } else {
                    ready.put(key, made)
                    if (wanted()) arrived(made)
                }
            }
        }
        return null
    }

    private fun make(context: Context, file: File, name: String, side: Int): Bitmap? = when {
        Paths.extension(name) == "pdf" -> pdf(file, side)
        Paths.extension(name) == "apk" -> context.packageManager.getPackageArchiveInfo(file.path, 0)?.applicationInfo?.let {
            it.sourceDir = file.path
            it.publicSourceDir = file.path
            val icon = it.loadIcon(context.packageManager)
            Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888).also { image ->
                icon.setBounds(side / 6, side / 6, side * 5 / 6, side * 5 / 6)
                icon.draw(Canvas(image))
            }
        }
        Query.kind(name) == "foto" -> ThumbnailUtils.createImageThumbnail(file, Size(side, side), null)
        Query.kind(name) == "video" -> ThumbnailUtils.createVideoThumbnail(file, Size(side, side), null)
        else -> ThumbnailUtils.createAudioThumbnail(file, Size(side, side), null)
    }

    private fun pdf(file: File, side: Int): Bitmap? =
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { source ->
            PdfRenderer(source).use { document ->
                if (document.pageCount == 0) return null
                document.openPage(0).use { page ->
                    val height = (side.toLong() * page.height / page.width).coerceIn(side / 2L, side * 2L).toInt()
                    Bitmap.createBitmap(side, height, Bitmap.Config.ARGB_8888).also {
                        it.eraseColor(Color.WHITE)
                        page.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    }
                }
            }
        }
}
