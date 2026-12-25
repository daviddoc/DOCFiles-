package es.doc.oficina

import android.app.Activity
import android.os.Bundle
import android.widget.TextView
import java.io.File

/** Como Word: con una ruta guarda en el sitio; con cualquier otra dirección, solo lectura. */
class Word : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val uri = intent.data!!
        val result = if (uri.scheme != "file") "Solo lectura: $uri" else try {
            File("/sdcard/acta2.docx").copyTo(File(uri.path!!), overwrite = true)
            "Guardado en $uri"
        } catch (e: Exception) {
            "No deja: $uri $e"
        }
        setContentView(TextView(this).apply { text = result; setPadding(40, 300, 40, 40) })
    }
}
