// Pruebas del sincronizador con un OneDrive simulado que falla cuando se le pide.
// Se ejecutan sin Android: ver README.
import es.doc.docfilesplus.*
import java.io.File
import java.io.IOException
import kotlin.random.Random

/** Simula que Android mata el proceso: no lo captura ningún catch de Exception. */
class Killed : Error("proceso terminado")

class FakeRemote : Remote {
    val files = HashMap<String, ByteArray>()
    var user = "cuenta"
    var step = 0
    var failAt = -1
    var kill = false
    var uploads = 0
    var beforeUpload: () -> Unit = {}

    /** Cambios que hace el servidor al recibir un documento, como OneDrive con Office. */
    var rewrite: (String, ByteArray) -> ByteArray = { _, b -> b }
    var afterDownload: () -> Unit = {}

    /** Punto de corte antes y después de cada operación remota. */
    private fun point() {
        if (step++ == failAt) {
            failAt = -1
            if (kill) throw Killed() else throw IOException("sin red")
        }
    }

    private fun state(b: ByteArray) = RemoteState("h" + b.contentHashCode() + ":" + b.size, b.size.toLong())
    override fun account() = user
    override fun stat(path: String): RemoteState? { point(); return files[path]?.let(::state) }
    override fun download(path: String, target: File) { point(); target.writeBytes(files[path]!!); afterDownload(); point() }
    override fun upload(source: File, path: String) {
        point(); beforeUpload(); uploads++; files[path] = rewrite(path, source.readBytes()); point()
    }
    override fun hash(file: File) = state(file.readBytes()).hash
}

var passed = 0
fun test(name: String, body: (File) -> Unit) {
    val dir = File.createTempFile("docfiles", "").apply { delete(); mkdirs() }
    try { body(dir); passed++; println("ok     $name") } catch (e: Throwable) { println("FALLA  $name"); throw e } finally { dir.deleteRecursively() }
}

fun docx(text: String, stamp: String = "") = java.io.ByteArrayOutputStream().also { out ->
    java.util.zip.ZipOutputStream(out).use { z ->
        fun put(n: String, t: String) { z.putNextEntry(java.util.zip.ZipEntry(n)); z.write(t.toByteArray()); z.closeEntry() }
        put("[Content_Types].xml", "tipos$stamp"); put("word/document.xml", text); put("word/_rels/document.xml.rels", "r$stamp")
        if (stamp.isNotEmpty()) put("docProps/custom.xml", stamp)
    }
}.toByteArray()

fun textOf(b: ByteArray): String = java.util.zip.ZipInputStream(b.inputStream()).use { z ->
    generateSequence { z.nextEntry }.first { it.name == "word/document.xml" }; String(z.readBytes())
}

/** Servidor que añade sus datos a cada documento recibido, siempre distintos. */
fun officeServer(vararg files: Pair<String, ByteArray>) = FakeRemote().apply {
    this.files.putAll(files)
    rewrite = { _, b -> docx(textOf(b), "sello ${uploads}") }
}

const val W = "Trabajo/acta.docx"
const val P = "DOCFiles-pruebas/notas.md"

fun main() {
    test("editar y subir") { d ->
        val r = FakeRemote().apply { files[P] = "uno".toByteArray() }
        val s = WorkStore(d); val y = Syncer(s, r, 0)
        val i = y.open(P)
        check(y.syncAll() == 0 && r.uploads == 0) { "sin cambios no sube nada" }
        s.content(i.id).writeText("dos")
        check(y.scan() == 1 && s.get(i.id)!!.state == SyncState.PENDING)
        check(y.syncAll() == 0 && String(r.files[P]!!) == "dos" && s.get(i.id)!!.state == SyncState.SYNCED)
        check(d.walk().none { it.name == "envio" })
    }
    test("conflicto conserva las dos versiones") { d ->
        val r = FakeRemote().apply { files[P] = "uno".toByteArray() }
        val s = WorkStore(d); val y = Syncer(s, r, 0)
        val i = y.open(P)
        s.content(i.id).writeText("móvil"); r.files[P] = "ordenador".toByteArray()
        check(y.syncAll() == 0)
        check(String(r.files[P]!!) == "ordenador")
        val now = s.get(i.id)!!
        check(now.state == SyncState.CONFLICT && now.conflictOf == P && String(r.files[now.remotePath]!!) == "móvil")
        s.content(i.id).writeText("móvil 2"); check(y.syncAll() == 0)
        check(r.files.size == 2 && String(r.files[now.remotePath]!!) == "móvil 2" && String(r.files[P]!!) == "ordenador")
    }
    test("dos dispositivos editan a la vez") { d ->
        val r = FakeRemote().apply { files[P] = "uno".toByteArray() }
        val s1 = WorkStore(File(d, "1")); val phone = Syncer(s1, r, 0, "realme 14 Pro+")
        val s2 = WorkStore(File(d, "2")); val tablet = Syncer(s2, r, 0, "Tab: S6/Lite. ")
        val a = phone.open(P); val b = tablet.open(P)
        s1.content(a.id).writeText("del móvil"); s2.content(b.id).writeText("de la tableta")
        check(phone.syncAll() == 0 && tablet.syncAll() == 0)
        check(String(r.files[P]!!) == "del móvil" && r.files.size == 2)
        val copy = r.files.keys.single { it != P }
        check(String(r.files[copy]!!) == "de la tableta")
        check(Regex("DOCFiles-pruebas/notas \\(conflicto [0-9. -]+, Tab S6 Lite\\)\\.md").matches(copy)) { copy }
    }
    test("servidor de red: sin huellas, junto a OneDrive") { d ->
        val cloud = FakeRemote().apply { files[P] = "nube".toByteArray() }
        // Como un SMB: la huella sale de leer el archivo entero.
        val inner = FakeRemote().apply { files[P] = "red".toByteArray(); user = "red-1" }
        val net = object : Remote by inner {
            override val label get() = "NAS"
            override val slowHash get() = true
            override fun hash(file: File) = Syncer.sha256(file)
            override fun stat(path: String) = inner.stat(path)?.let { RemoteState(sha(inner.files[path]!!), it.size) }
            fun sha(b: ByteArray) = File(d, "x").let { it.writeBytes(b); Syncer.sha256(it) }
        }
        var gone = false
        val s = WorkStore(File(d, "w")); val y = Syncer(s, cloud, 0, others = { if (gone) throw IOException("ya no existe") else if (it == "red-1") net else null })
        val a = y.open(P); val b = y.open(P, net)
        check(a.id != b.id && s.content(a.id).readText() == "nube" && s.content(b.id).readText() == "red" && y.open(P, net).id == b.id)
        s.content(b.id).writeText("red 2"); s.content(a.id).writeText("nube 2")
        check(runCatching { y.requireClean(P, net) }.isFailure)
        check(y.syncAll() == 0 && String(inner.files[P]!!) == "red 2" && String(cloud.files[P]!!) == "nube 2")
        check(y.open(P, net).id == b.id) { "lo que se acaba de subir no es una versión nueva" }
        inner.files[P] = "del pc".toByteArray(); s.content(b.id).writeText("red 3"); check(y.syncAll() == 0)
        check(String(inner.files[P]!!) == "del pc" && inner.files.size == 2 && cloud.files.size == 1)
        y.alter("DOCFiles-pruebas", "Otra", net) {}
        check(s.get(a.id)!!.remotePath == P && s.get(b.id)!!.remotePath.startsWith("Otra/"))
        // Un servidor quitado no debe impedir que lo demás se suba.
        s.content(a.id).writeText("nube 3"); s.content(b.id).writeText("red 4"); gone = true
        val left = y.syncAll()
        check(left >= 1 && s.content(b.id).readText() == "red 4" && s.get(b.id)!!.state == SyncState.ERROR)
    }
    test("Office: la copia prestada se recoge entera y se sube") { d ->
        fun doc(text: String) = java.io.ByteArrayOutputStream().also { o -> java.util.zip.ZipOutputStream(o).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("word/document.xml")); z.write(text.toByteArray()); z.closeEntry() } }.toByteArray()
        val p = "DOCFiles-pruebas/acta.docx"
        val r = FakeRemote().apply { files[p] = doc("uno") }
        val out = File(d, "publico"); val s = WorkStore(File(d, "w"))
        val y = Syncer(s, r, 0, lent = { File(out, it) })
        val a = y.open(p); val f = y.lend(a)!!
        check(f.name == "acta.docx" && !y.isDirty(a) && y.lend(a) == f && y.scan() == 0)
        // A medio guardar: cuenta como pendiente y no se recoge ni se sube.
        f.writeBytes(doc("dos").copyOf(20)); check(y.isDirty(a) && y.syncAll() == 1 && r.files[p]!!.contentEquals(doc("uno")))
        check(!y.forget(a.id) && runCatching { y.requireClean("DOCFiles-pruebas") }.isFailure)
        f.writeBytes(doc("dos")); check(y.syncAll() == 0 && r.files[p]!!.contentEquals(doc("dos")))
        check(y.open(p).id == a.id && y.lend(s.get(a.id)!!) == f)
        // Office también puede guardar en otro archivo y cambiarle el nombre.
        File(f.parentFile, "tmp").let { it.writeBytes(doc("tres")); it.renameTo(f) }
        check(y.syncAll() == 0 && r.files[p]!!.contentEquals(doc("tres")))
        // Si lo cambia otro equipo, se conservan los dos.
        r.files[p] = doc("del pc"); f.writeBytes(doc("cuatro")); y.syncAll()
        check(r.files[p]!!.contentEquals(doc("del pc")) && r.files.values.any { it.contentEquals(doc("cuatro")) })
        // Protegido con contraseña (no es un ZIP) o vacío: pasado un rato se recoge, y lo vacío no se sube solo.
        val b = y.open(p); val g = y.lend(b)!!
        g.writeBytes(ByteArray(0)); g.setLastModified(System.currentTimeMillis() - 90_000)
        check(y.syncAll() == 1 && r.files[p]!!.contentEquals(doc("del pc")) && s.get(b.id)!!.state == SyncState.ERROR)
        g.writeText("cifrado"); g.setLastModified(System.currentTimeMillis() - 90_000)
        check(y.syncAll() == 0 && String(r.files[p]!!) == "cifrado")
        y.takeBack(System.currentTimeMillis() + 1000); check(!g.exists() && s.content(b.id).readText() == "cifrado")
        check(y.lend(s.get(b.id)!!)!!.readText() == "cifrado" && y.forget(b.id) && !g.exists())
    }
    test("original borrado en OneDrive") { d ->
        val r = FakeRemote().apply { files[P] = "uno".toByteArray() }
        val s = WorkStore(d); val y = Syncer(s, r, 0)
        val i = y.open(P); s.content(i.id).writeText("dos"); r.files.clear()
        check(y.syncAll() == 0 && r.files.values.single().decodeToString() == "dos")
    }
    test("guardar durante la subida no se pierde") { d ->
        val r = FakeRemote().apply { files[P] = "uno".toByteArray() }
        val s = WorkStore(d); val y = Syncer(s, r, 0)
        val i = y.open(P); s.content(i.id).writeText("dos")
        r.beforeUpload = { r.beforeUpload = {}; s.content(i.id).writeText("tres") }
        check(y.syncAll() == 1 && String(r.files[P]!!) == "dos" && s.get(i.id)!!.state == SyncState.PENDING)
        check(y.syncAll() == 0 && String(r.files[P]!!) == "tres")
    }
    test("archivo vacío pide confirmación") { d ->
        val r = FakeRemote().apply { files[P] = "uno".toByteArray() }
        val s = WorkStore(d); val y = Syncer(s, r, 0)
        val i = y.open(P); s.content(i.id).writeText("")
        check(y.syncAll() == 1 && String(r.files[P]!!) == "uno" && s.get(i.id)!!.state == SyncState.ERROR)
        y.confirmEmpty(i.id); check(y.syncAll() == 0 && r.files[P]!!.isEmpty())
    }
    test("reabrir conserva los cambios pendientes") { d ->
        val r = FakeRemote().apply { files[P] = "uno".toByteArray() }
        val s = WorkStore(d); val y = Syncer(s, r, 0)
        val i = y.open(P); s.content(i.id).writeText("dos"); r.files[P] = "otro".toByteArray()
        check(y.open(P).id == i.id && s.content(i.id).readText() == "dos")
    }
    test("reabrir trae la versión nueva y una pestaña antigua no la pisa") { d ->
        val r = FakeRemote().apply { files[P] = "uno".toByteArray() }
        val s = WorkStore(d); val y = Syncer(s, r, 0)
        val old = y.open(P); check(y.open(P).id == old.id)
        r.files[P] = "del pc".toByteArray()
        val new = y.open(P)
        check(new.id != old.id && s.content(new.id).readText() == "del pc" && s.visible().isEmpty())
        s.content(old.id).writeText("uno, editado"); check(y.syncAll() == 0)
        check(String(r.files[P]!!) == "del pc" && r.files.values.any { String(it) == "uno, editado" })
        check(s.visible().size == 1 && y.open(P).id == new.id)
        s.content(new.id).writeText("del pc, editado"); check(y.syncAll() == 0)
        check(String(r.files[P]!!) == "del pc, editado" && r.files.size == 2)
    }
    test("cambio durante la descarga no se acepta") { d ->
        val r = FakeRemote().apply { files[P] = "uno".toByteArray() }
        val s = WorkStore(d); val y = Syncer(s, r, 0)
        r.afterDownload = {}; val real = r.files
        val odd = object : Remote by r {
            override fun download(path: String, target: File) { real[path] = "dos".toByteArray(); r.download(path, target) }
        }
        check(runCatching { Syncer(s, odd, 0).open(P) }.isFailure && s.list().isEmpty())
        check(s.content(y.open(P).id).readText() == "dos")
    }
    test("deshacer un cambio que falló lo da por resuelto") { d ->
        val r = FakeRemote().apply { files[P] = "uno".toByteArray() }
        val s = WorkStore(d); val y = Syncer(s, r, 0)
        val i = y.open(P); s.content(i.id).writeText("dos"); r.step = 0; r.failAt = 0
        check(y.syncAll() == 1 && s.get(i.id)!!.state == SyncState.ERROR)
        s.content(i.id).writeText("uno"); check(y.scan() == 0 && s.get(i.id)!!.state == SyncState.SYNCED && r.uploads == 0)
    }
    test("otra cuenta no recibe el archivo") { d ->
        val r = FakeRemote().apply { files[P] = "uno".toByteArray() }
        val s = WorkStore(d); val y = Syncer(s, r, 0)
        val i = y.open(P); s.content(i.id).writeText("dos"); r.user = "otra"
        check(y.syncAll() == 1 && r.uploads == 0 && s.content(i.id).readText() == "dos")
    }
    test("no se borra lo que falta por subir") { d ->
        val r = FakeRemote().apply { files[P] = "uno".toByteArray() }
        val s = WorkStore(d); val y = Syncer(s, r, 0)
        val i = y.open(P); s.content(i.id).writeText("dos")
        check(!y.forget(i.id)); y.cleanUp(Long.MAX_VALUE); check(s.get(i.id) != null)
        y.syncAll(); y.cleanUp(Long.MAX_VALUE); check(s.get(i.id) == null)
    }
    test("espera a que el editor termine") { d ->
        val r = FakeRemote().apply { files[P] = "uno".toByteArray() }
        val s = WorkStore(d); val y = Syncer(s, r, 60_000)
        val i = y.open(P); s.content(i.id).writeText("a medias")
        check(y.syncAll() == 1 && r.uploads == 0 && s.get(i.id)!!.state == SyncState.PENDING)
    }

    test("Office: OneDrive retoca el documento y no hay conflicto falso") { d ->
        val r = officeServer(W to docx("uno")); val s = WorkStore(d); val y = Syncer(s, r, 0)
        val i = y.open(W)
        for (t in listOf("dos", "tres", "cuatro")) {
            s.content(i.id).writeBytes(docx(t))
            check(y.syncAll() == 0 && textOf(r.files[W]!!) == t && r.files.size == 1 && s.get(i.id)!!.state == SyncState.SYNCED)
        }
        // El servidor vuelve a retocarlo más tarde, sin cambiar lo escrito.
        r.files[W] = docx("cuatro", "otro sello"); s.content(i.id).writeBytes(docx("cinco"))
        check(y.syncAll() == 0 && textOf(r.files[W]!!) == "cinco" && r.files.size == 1)
        check(y.open(W).id == i.id)
    }
    test("Office: un cambio ajeno sí es conflicto") { d ->
        val r = officeServer(W to docx("uno")); val s = WorkStore(d); val y = Syncer(s, r, 0)
        val i = y.open(W); s.content(i.id).writeBytes(docx("mío")); r.files[W] = docx("ajeno", "x")
        check(y.syncAll() == 0 && textOf(r.files[W]!!) == "ajeno" && r.files.size == 2 && r.files.values.any { textOf(it) == "mío" })
    }
    test("Office: una subida estropeada no se da por buena") { d ->
        val r = officeServer(W to docx("uno")); r.rewrite = { _, _ -> docx("roto") }
        val s = WorkStore(d); val y = Syncer(s, r, 0)
        val i = y.open(W); s.content(i.id).writeBytes(docx("mío"))
        check(y.syncAll() == 1 && s.get(i.id)!!.state == SyncState.ERROR && textOf(s.content(i.id).readBytes()) == "mío")
    }
    for (kill in listOf(false, true)) test("Office: corte en cada paso, proceso muerto=$kill") {
        var at = 0
        while (true) {
            val dir = File(it, "$at"); val r = officeServer(W to docx("uno")); val s = WorkStore(dir)
            val i = Syncer(s, r, 0).open(W); s.content(i.id).writeBytes(docx("mío")); r.step = 0; r.failAt = at; r.kill = kill
            try { Syncer(s, r, 0).syncAll() } catch (e: Killed) {}
            val cut = r.failAt == -1; r.failAt = -1
            check(Syncer(WorkStore(dir), r, 0).syncAll() == 0) { "paso $at" }
            check(r.files.size == 1 && textOf(r.files[W]!!) == "mío") { "paso $at: ${r.files.keys}" }
            if (!cut) break
            at++
        }
        check(at >= 6)
    }
    test("mover: la copia de trabajo sigue al archivo") { d ->
        val r = FakeRemote().apply { files["A/n.md"] = "uno".toByteArray() }
        val s = WorkStore(d); val y = Syncer(s, r, 0); val i = y.open("A/n.md")
        y.alter("A", "B/C") { r.files["B/C/n.md"] = r.files.remove("A/n.md")!! }
        s.content(i.id).writeText("dos")
        check(y.syncAll() == 0 && r.files.size == 1 && String(r.files["B/C/n.md"]!!) == "dos")
    }
    test("no se mueve ni se borra con cambios sin subir") { d ->
        val r = FakeRemote().apply { files["A/n.md"] = "uno".toByteArray() }
        val s = WorkStore(d); val y = Syncer(s, r, 0); val i = y.open("A/n.md"); s.content(i.id).writeText("dos")
        check(runCatching { y.alter("a") { error("no debía ejecutarse") } }.exceptionOrNull() is IOException)
        y.alter("AB") { }
        check(y.syncAll() == 0); y.alter("A") { r.files.clear() }
        s.content(i.id).writeText("tres"); check(y.syncAll() == 0 && String(r.files.values.single()) == "tres")
    }
    test("solo se enseña lo editado") { d ->
        val r = FakeRemote().apply { files[P] = "uno".toByteArray() }
        val s = WorkStore(d); val y = Syncer(s, r, 0); val i = y.open(P); check(s.visible().isEmpty())
        s.content(i.id).writeText("dos"); y.syncAll(); check(s.visible().size == 1)
    }
    test("rutas y nombres") {
        check(Paths.moved("A/b/c.md", "A", "Z/A") == "Z/A/b/c.md" && Paths.moved("AB/c", "A", "Z") == "AB/c")
        check(Paths.free("nota.md", false) { it in setOf("nota.md", "nota (2).md") } == "nota (3).md")
        check(Paths.free("v1.2", true) { it == "v1.2" } == "v1.2 (2)" && Paths.free(".env", false) { it == ".env" } == ".env (2)")
        check(Paths.problem("a/b") != null && Paths.problem("a.") != null && Paths.problem(" a") != null && Paths.problem("! ≡ 01 AGENDA.md") == null)
        val f = Paths.matcher("rubrica *.md"); check(f("Rúbrica oral.md") && !f("Rúbrica oral.txt")); check(Paths.matcher("oral rubr")("Rúbrica ORAL.md"))
        check(Paths.matcher("*.md")("Año.MD") && !Paths.matcher("*.md")("a.mdx") && Paths.matcher("a.c")("a.c") && !Paths.matcher("a.c")("abc"))
        check(listOf("Nota 10", "nota 2", "Ábaco", "Nota 02b").sortedWith(Paths.natural) == listOf("Ábaco", "nota 2", "Nota 02b", "Nota 10"))
        check(Paths.extension("a/.env") == "" && Paths.extension("b.c/d") == "")
    }

    // Corte o muerte del proceso en cada operación remota, con y sin conflicto.
    for (kill in listOf(false, true)) for (conflict in listOf(false, true)) {
        test("corte en cada paso: proceso muerto=$kill, conflicto=$conflict") {
            var at = 0
            while (true) {
                val dir = File(it, "$at"); val r = FakeRemote().apply { files[P] = "uno".toByteArray() }
                val s = WorkStore(dir); val i = Syncer(s, r, 0).open(P)
                s.content(i.id).writeText("mío"); if (conflict) r.files[P] = "ajeno".toByteArray()
                r.step = 0; r.failAt = at; r.kill = kill
                try { Syncer(s, r, 0).syncAll() } catch (e: Killed) {}
                val cut = r.failAt == -1
                check(s.content(i.id).readText() == "mío") { "paso $at: copia perdida" }
                r.failAt = -1
                val again = WorkStore(dir).apply { removeUnfinished() }
                check(Syncer(again, r, 0).syncAll() == 0) { "paso $at: no se recupera" }
                val all = r.files.values.map(::String)
                check("mío" in all) { "paso $at: cambio perdido" }
                if (conflict) check(String(r.files[P]!!) == "ajeno") { "paso $at: original pisado" }
                check(r.files.size == if (conflict) 2 else 1) { "paso $at: copias de más ${r.files.keys}" }
                if (!cut) break
                at++
            }
            check(at >= 4) { "solo $at pasos" }
        }
    }

    // Secuencias al azar: todo lo guardado y confirmado debe acabar en OneDrive.
    test("500 secuencias al azar") { base ->
        for (seed in 0 until 500) {
            val rnd = Random(seed); val r = FakeRemote().apply { files[P] = "inicio".toByteArray() }
            val dir = File(base, "$seed"); val s = WorkStore(dir)
            val i = Syncer(s, r, 0).open(P); var last = "inicio"; var foreign: String? = null
            repeat(12) { n ->
                when (rnd.nextInt(4)) {
                    0 -> { last = "móvil $n"; s.content(i.id).writeText(last) }
                    1 -> { foreign = "pc $n"; r.files[P] = foreign!!.toByteArray() }
                    else -> {
                        r.step = 0; r.failAt = if (rnd.nextBoolean()) rnd.nextInt(8) else -1; r.kill = rnd.nextBoolean()
                        val before = r.files[P]; val item = s.get(i.id)!!
                        val ours = item.remotePath == P
                        try { Syncer(WorkStore(dir), r, 0).syncAll() } catch (e: Killed) {}
                        r.failAt = -1
                        if (!ours) check(r.files[P].contentEquals(before)) { "semilla $seed: original pisado" }
                    }
                }
            }
            check(Syncer(WorkStore(dir), r, 0).syncAll() == 0) { "semilla $seed" }
            check(s.content(i.id).readText() == last) { "semilla $seed: copia alterada" }
            val item = s.get(i.id)!!
            if (last != "inicio") check(String(r.files[item.remotePath]!!) == last || String(r.files[P]!!) == foreign) { "semilla $seed: perdido" }
        }
    }
    filesTests()
    println("$passed pruebas superadas")
}
