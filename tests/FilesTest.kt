// Pruebas del almacenamiento, la papelera, los traspasos, los comprimidos y el renombrado. Ver README.
import es.doc.docfilesplus.*
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import kotlin.random.Random

/** Una nube en memoria que puede fallar en cualquier paso. */
class Cloud : Disk {
    override val id = "onedrive"
    override val label = "OneDrive"
    val files = sortedMapOf<String, ByteArray>()
    val folders = sortedSetOf("")
    var left = Int.MAX_VALUE
    private fun tick() { if (left-- == 0) throw IOException("sin red") }
    override fun list(path: String): List<RemoteItem> {
        tick(); check(path in folders)
        fun direct(p: String) = p.isNotEmpty() && Paths.parent(p) == path
        return folders.filter(::direct).map { RemoteItem(Paths.name(it), "onedrive:$it", true, -1, "") } +
            files.filterKeys(::direct).map { RemoteItem(Paths.name(it.key), "onedrive:${it.key}", false, it.value.size.toLong(), "") }
    }
    override fun makeFolder(path: String) { tick(); folders += path }
    override fun duplicate(path: String, isDir: Boolean, to: String, watch: Watch) = error("no se usa")
    override fun move(path: String, isDir: Boolean, to: String) = error("no se usa")
    override fun remove(path: String, isDir: Boolean) { files.keys.removeIf { Paths.inside(it, path) }; folders.removeIf { it.isNotEmpty() && Paths.inside(it, path) } }
    override fun fetch(path: String, to: File, watch: Watch) { tick(); check(!to.exists()); to.parentFile.mkdirs(); to.writeBytes(files[path]!!) }
    override fun store(from: File, to: String, watch: Watch) { tick(); check(to !in files); files[to] = from.readBytes() }
}

fun File.tree() = walk().filter { it != this }.map { it.relativeTo(this).path + if (it.isDirectory) "/" else "=" + it.readBytes().contentHashCode() }.toSortedSet()
fun fails(body: () -> Unit) = runCatching(body).exceptionOrNull()

fun filesTests() {
    fun sample(d: File): File = File(d, "año ñ").apply {
        File(this, "vacía").mkdirs(); File(this, "sub/más").mkdirs()
        File(this, "a.txt").writeText("hola €"); File(this, "sub/vacío.txt").writeText("")
        File(this, "sub/más/azar.bin").writeBytes(Random(1).nextBytes(700_000)); File(this, "sub/a.txt").writeText("x".repeat(300_000))
        File(this, "a.txt").setLastModified(1_600_000_000_000)
    }
    test("rutas con el sitio delante") {
        check(Paths.parent("movil:a") == "movil:" && Paths.parent("movil:a/b") == "movil:a" && Paths.name("movil:a") == "a" && Paths.name("movil:") == "")
        check(Paths.join("movil:", "a") == "movil:a" && Paths.join("movil:a", "b") == "movil:a/b" && Paths.join("", "a") == "a")
        check(Paths.inside("movil:a/b", "movil:") && !Paths.inside("onedrive:a", "movil:") && Paths.inside("a", "") && Paths.raw("movil:a/b") == "a/b")
        check(Paths.moved("movil:a/b", "movil:a", "onedrive:z") == "onedrive:z/b")
    }
    test("disco: copiar, mover, papelera y recuperar") { d ->
        val disk = LocalDisk("movil", "Móvil", d); val s = sample(d); val before = s.tree()
        disk.duplicate("año ñ", true, "copia", Watch()); check(File(d, "copia").tree() == before)
        check(File(d, "copia/a.txt").lastModified() == 1_600_000_000_000)
        disk.move("copia", true, "otra/copia"); check(File(d, "otra/copia").tree() == before)
        check(fails { disk.move("otra/copia", true, "año ñ") } is IOException && s.tree() == before)
        disk.remove("otra/copia", true); check(!File(d, "otra/copia").exists() && disk.list("").none { it.name.startsWith(".") })
        File(d, "otra/copia").mkdirs(); val e = disk.trash.latest("otra/copia")!!
        check(disk.trash.restore(e) == "otra/copia (2)" && File(d, "otra/copia (2)").tree() == before && disk.trash.list().isEmpty())
        disk.remove("año ñ/a.txt", false); disk.trash.cleanUp(0); check(disk.trash.list().size == 1)
        disk.trash.cleanUp(Long.MAX_VALUE); check(disk.trash.list().isEmpty())
        check(fails { disk.list("no existe") } is IOException && fails { disk.file("../x") } is IOException)
    }
    test("filtro por fecha, tamaño y tipo, como en DOCFiles") {
        val u = java.time.ZoneOffset.UTC; val hoy = java.time.LocalDate.of(2026, 12, 24)
        fun f(name: String, size: Long = 0, day: String = "2026-12-24", dir: Boolean = false) = RemoteItem(name, "movil:$name", dir, size, if (day.isEmpty()) "" else "${day}T12:00:00Z")
        fun q(text: String, item: RemoteItem, folder: String = "") = Query(text, hoy, u).matches(item, folder)
        fun d(word: String, vararg days: String) = days.map { q(word, f("x", 0, it)) }
        check(d(":hoy", "2026-12-24", "2026-12-23") == listOf(true, false) && d(":ayer", "2026-12-24", "2026-12-23") == listOf(false, true))
        check(d(":semana", "2026-12-21", "2026-12-20") == listOf(true, false) && d(":7d", "2026-12-18", "2026-12-17") == listOf(true, false))
        check(d(":mes", "2026-12-01", "2026-11-30") == listOf(true, false) && d(":año", "2026-01-01", "2025-12-31") == listOf(true, false))
        check(d(":2025", "2025-01-01", "2025-12-31", "2026-01-01") == listOf(true, true, false) && d(":2024-2", "2024-02-29", "2024-03-01") == listOf(true, false))
        check(d(":2026-3-5", "2026-03-05", "2026-03-06") == listOf(true, false) && d(":hoy :ayer", "2026-12-24", "2026-12-23", "2026-12-22") == listOf(true, true, false))
        check(!q(":hoy", f("x", 0, "")) && q(":hoy", f("x", dir = true)))
        for (w in listOf(":0d", ":2026-13", ":202", ":", ":ho", ":2026-", ":d", ":99999999999999999999d", ":2026-1-2-3", ">", ">mb", ">1x", "<1.2.3")) check(Query(w, hoy, u).isEmpty) { w }
        check(q(">10mb", f("a", (10L shl 20) + 1)) && !q(">10mb", f("a", 10L shl 20)) && q("<1,5g", f("a", 3L shl 28)) && q(">3", f("a", 4L shl 20)) && !q("<1mb", f("a", -1)) && !q(">1b", f("a", 9, dir = true)))
        val mix = "Acta :foto >1kb :vídeo mayo"
        check(q(mix, f("mayo ACTA.JPG", 2000)) && q(mix, f("Acta de mayo.mp4", 2000)) && !q(mix, f("acta mayo.pdf", 2000)) && !q(mix, f("acta mayo.jpg", 900)) && !q(mix, f("acta.jpg", 2000)))
        check(q(":carpeta", f("x", dir = true)) && !q(":carpeta", f("x")) && q("infor/", f("Informes", dir = true)) && !q("infor/", f("informe")) && q("a:b", f("a:b")))
        check(q("2026 presu", f("Presupuesto.xlsx"), "Cuentas/2026") && !q("2026 presu", f("otro.xlsx"), "Cuentas/2026 presu") && !q("2026 presu", f("Presupuesto.xlsx")))
        fun h(text: String) = Query.hints(text, hoy).map { it.text }
        val all = Query.FACTS.size
        check(h("acta :v") == listOf(":vídeo") && h(":cod") == listOf(":código") && h(":musi") == listOf(":audio") && h(":xyz").isEmpty() && h("").size == all && h("acta :hoy").size == all && h("x >").all { it[0] == '>' })
        fun t(text: String, fact: String) = Query.toggle(text, Query.FACTS.first { it.text == fact }, hoy)
        check(t("acta :v", ":vídeo") == "acta :vídeo " && t("", ":hoy") == ":hoy " && t("acta", ":hoy") == "acta :hoy " && t("acta :hoy x", ":hoy") == "acta x " && t(">1mb a ", ">10mb") == "a >10mb " && t(":hoy", ":foto") == ":hoy :foto ")
        check(Query.FACTS.all { !Query(it.text, hoy, u).isEmpty })
    }
    test("agrupar por día: hoy, ayer, la semana pasada, el mes pasado") {
        fun g(today: String, day: String) = Days.title(java.time.LocalDate.parse(day), java.time.LocalDate.parse(today))
        val jueves = "2026-12-24"
        check(listOf("24", "23", "22", "21", "20", "19", "18", "14", "13", "01").map { g(jueves, "2026-12-$it") } ==
            listOf("Hoy", "Ayer", "Antes de ayer", "Hace 3 días", "Hace 4 días", "Hace 5 días", "La semana pasada", "La semana pasada", "Este mes", "Este mes"))
        check(g(jueves, "2026-11-30") == "El mes pasado" && g(jueves, "2026-10-31") == "Octubre" && g(jueves, "2025-12-31") == "Diciembre de 2025" && g(jueves, "2026-12-25") == "Con fecha futura")
        check(g("2026-12-27", "2026-12-21") == "Hace 6 días" && g("2026-12-27", "2026-12-20") == "La semana pasada" && g("2027-01-02", "2026-12-20") == "El mes pasado")
        val u = java.time.ZoneOffset.UTC
        fun i(n: String, day: String, dir: Boolean = false) = RemoteItem(n, "movil:$n", dir, 0, "${day}T10:00:00Z")
        val list = listOf(i("b", "2026-12-01", true), i("a", "2026-12-24"), i("c", "2026-12-24"), i("d", "2026-12-23"))
        check(Days.split(list, true, java.time.LocalDate.parse(jueves), u).map { it.first to it.second.size } == listOf("Carpetas" to 1, "Hoy" to 2, "Ayer" to 1))
        check(Days.split(list, false, java.time.LocalDate.parse(jueves), u).first().first == "Este mes" && Days.title(null, java.time.LocalDate.parse(jueves)) == "Sin fecha")
    }
    test("vista previa de Word, Excel y PowerPoint") { _ ->
        fun h(n: String) = OfficeView.html(File("tests/muestras/$n"))
        fun has(html: String, vararg parts: String) { for (p in parts) check(p in html) { "$p\n\n${html.replace(Regex("base64,[^\"]*"), "…").take(3000)}" } }
        has(h("acta.docx"), "Acta &lt;uno&gt;</h1>", "<b>negrita</b>", "<i> y cursiva</i>", "•&nbsp; punto a", "1.&nbsp; paso x", "2.&nbsp; paso y", "A1", "B2", "data:image/png;base64,")
        val x = h("horas.xlsx")
        has(x, "<h2>Horas</h2>", "Ana &amp; Eva", "1234,5<", "24/12/2026", "25,6 %", "12,50 €", "VERDADERO", "<h2>Vacía</h2><p class=\"note\">Hoja vacía")
        check("Oculta" !in x && "<td>Nombre</td><td></td><td>Fecha</td>" in x) { x }
        has(h("charla.pptx"), "<h2>Portada</h2>", "Primera idea", "data:image/png", "<h2>Segunda</h2>")
        check(OfficeView.number("44197.75", 22, null) == "01/01/2021 18:00" && OfficeView.number("3", 0, null) == "3" && OfficeView.number("0.1", 0, null) == "0,1" && OfficeView.number("1500000", 0, null) == "1500000")
        for (n in listOf("nuevo.docx", "nuevo.xlsx", "nuevo.pptx")) { val f = File("/tmp/$n"); f.writeBytes(Create.content(n)!!); OfficeView.html(f) }
        val bad = File("/tmp/malo.docx").apply { writeText("no es un zip") }
        check(runCatching { OfficeView.html(bad) }.exceptionOrNull() is java.io.IOException)
    }
    test("vista previa de Markdown") { _ ->
        fun m(text: String, html: String) = check(Markdown.html(text) == html) { "$text\n→ ${Markdown.html(text)}" }
        m("# Uno\ntexto **negrita** y *cursiva*", "<h1>Uno</h1><p>texto <b>negrita</b> y <i>cursiva</i></p>")
        m("- a\n    - b\n- [x] c", "<ul><li>a<ul><li>b</li></ul></li><li class=\"task\">☑ c</li></ul>")
        m("3. x\n4. y", "<ol start=\"3\"><li>x</li><li>y</li></ol>")
        m("|a|b|\n|-|:-:|\n|1|`x|y`|", "<div class=\"wide\"><table><tr><th style=\"text-align:left\">a</th><th style=\"text-align:center\">b</th></tr><tr><td style=\"text-align:left\">1</td><td style=\"text-align:center\"><code>x|y</code></td></tr></table></div>")
        m("<script>x</script>", "<p>&lt;script&gt;x&lt;/script&gt;</p>")
        m("```js\na < b\n```", "<pre>a &lt; b</pre>")
        m("---\na: 1\n---\n> cita\n> dos", "<pre class=\"yaml\">a: 1</pre><blockquote><p>cita<br>dos</p></blockquote>")
        m("---", "<hr>"); m("a_b_c 2*3*4 \\*no\\*", "<p>a_b_c 2<i>3</i>4 *no*</p>")
        m("[[Nota|alias]] #-ESGUEV·sem· ==ya== [w](http://x)", "<p><span class=\"link\">alias</span> <span class=\"tag\">#-ESGUEV·sem·</span> <mark>ya</mark> <span class=\"link\">w</span></p>")
        m("cuesta \\$5 y \\\\", "<p>cuesta \\$5 y \\</p>")
    }
    test("entrar en un comprimido y sacar solo un archivo") { d ->
        val src = File(d, "src"); File(src, "sub/hondo").mkdirs(); File(src, "sub/hondo/a.txt").writeText("aaa"); File(src, "b.txt").writeText("bbbb")
        for (kind in Archives.Kind.entries) for (key in listOf(null, "clave")) {
            val zip = File(d, "$kind$key.${kind.extension}"); Archives.create(kind, src.listFiles()!!.toList(), zip, key, Watch())
            if (key != null) for (bad in listOf(null, "mala")) check(runCatching { Archives.list(zip, bad) }.exceptionOrNull() is BadPassword) { "$kind $bad" }
            var times = 0
            val disk = ArchiveDisk("zip-1", RemoteItem(zip.name, "movil:${zip.name}", false, 1, ""), zip, key, File(d, "work$kind$key"), Archives.list(zip, key)) { into, w -> times++; Archives.extract(zip, into, key, w) }
            check(disk.list("").map { it.name to it.isDir }.toSet() == setOf("sub" to true, "b.txt" to false)) { "${disk.list("")}" }
            check(disk.list("sub/hondo").single().let { it.path == "zip-1:sub/hondo/a.txt" && it.size == 3L })
            val out = File(d, "out$kind$key").apply { mkdirs() }
            disk.fetch("sub/hondo/a.txt", File(out, "a.txt"), Watch()); disk.fetch("b.txt", File(out, "b.txt"), Watch())
            check(File(out, "a.txt").readText() == "aaa" && File(out, "b.txt").readText() == "bbbb" && out.list()!!.size == 2 && times <= 1)
            Transfer.copy(disk, "sub", true, LocalDisk("movil", "", out), "sub", Watch()); check(File(out, "sub/hondo/a.txt").readText() == "aaa")
            check(runCatching { disk.remove("b.txt", false) }.isFailure && zip.exists())
        }
        val bare = File(d, "x.zip"); java.util.zip.ZipOutputStream(bare.outputStream()).use { z -> for (n in listOf("p/q/r.txt", "../fuera.txt")) { z.putNextEntry(java.util.zip.ZipEntry(n)); z.write(1); z.closeEntry() } }
        val disk = ArchiveDisk("z", RemoteItem("x.zip", "movil:x.zip", false, 1, ""), bare, null, d, Archives.list(bare, null)) { _, _ -> }
        check(disk.list("").map { it.name } == listOf("p") && disk.list("p").single().isDir)
    }
    test("TAR y TAR.GZ: entrar, sacar uno y extraer") { d ->
        val src = File(d, "src"); File(src, "sub/muy ñ").mkdirs(); File(src, "sub/muy ñ/${"largo".repeat(40)}.txt").writeText("aaa"); File(src, "b.txt").writeText("bb"); File(src, "b.txt").setLastModified(1_600_000_000_000)
        Runtime.getRuntime().exec(arrayOf("ln", "-s", "/etc/passwd", "$src/enlace")).waitFor()
        for ((name, how) in listOf("x.tar" to "cf", "x.tar.gz" to "czf", "X.TGZ" to "czf")) {
            val tar = File(d, name)
            check(ProcessBuilder("tar", how, tar.path, "-C", src.path, ".").start().waitFor() == 0)
            check(Archives.canExtract(name) && Archives.baseName(name).lowercase() == "x" && Archives.size(tar, null) > 0)
            var times = 0
            val disk = ArchiveDisk("zip-t", RemoteItem(name, "movil:$name", false, 1, ""), tar, null, File(d, "w$name"), Archives.list(tar, null)) { into, w -> times++; Archives.extract(tar, into, null, w) }
            check(disk.list("").map { it.name }.toSet() == setOf("sub", "b.txt")) { "${disk.list("")}" }
            val out = File(d, "o$name").apply { mkdirs() }
            disk.fetch("b.txt", File(out, "b.txt"), Watch()); check(File(out, "b.txt").readText() == "bb" && times == 1)
            Transfer.copy(disk, "sub", true, LocalDisk("movil", "", out), "sub", Watch()); check(File(out, "sub/muy ñ/${"largo".repeat(40)}.txt").readText() == "aaa" && times == 1)
            val cut = File(d, "corto$name").apply { writeBytes(tar.readBytes().copyOf(if (how == "cf") 1200 else 90)) }
            check(runCatching { Archives.extract(cut, File(d, "c$name"), null, Watch()) }.exceptionOrNull() is java.io.IOException)
        }
        check(ProcessBuilder("tar", "cPf", "$d/malo.tar", "-C", src.path, "--transform=s,b.txt,../../fuera.txt,", "b.txt").start().waitFor() == 0)
        check(runCatching { Archives.extract(File(d, "malo.tar"), File(d, "m"), null, Watch()) }.isFailure)
        check(!Archives.canExtract("a.gz") && !Archives.canExtract(".tar") && Archives.baseName("a.b.zip") == "a.b")
    }
    test("pausar: se para y sigue") { _ ->
        val w = Watch(); w.paused = true; var done = false
        val t = kotlin.concurrent.thread { w.step(1); done = true }
        Thread.sleep(300); check(!done && w.waiting); w.paused = false; t.join(2000); check(done && !w.waiting)
        w.paused = true; val u = kotlin.concurrent.thread { check(runCatching { w.step(1) }.exceptionOrNull() is Cancelled) }; Thread.sleep(150); w.cancel(); u.join(2000); check(!u.isAlive)
    }
    test("restos de una copia cortada: se quitan al volver, y solo ellos") { d ->
        val notes = File(d, "notas"); Parts.open(notes)
        val part = Parts.make(d).apply { writeText("a medias") }; val mine = File(d, "mio.txt").apply { writeText("mío") }
        File(notes, "raro").writeText(mine.path)
        Parts.open(notes)
        for (i in 1..50) if (part.exists()) Thread.sleep(20)
        check(!part.exists() && mine.readText() == "mío")
        LocalDisk.copyFile(mine, File(d, "copia.txt"), Watch()); check(notes.list()!!.none { it.startsWith(LocalDisk.PART) })
    }
    test("traspasos: de ida y vuelta queda igual") { d ->
        val disk = LocalDisk("movil", "", File(d, "m").apply { mkdirs() }); val cloud = Cloud(); val before = sample(disk.root).tree()
        Transfer.copy(disk, "año ñ", true, cloud, "Trabajo", Watch()); Transfer.copy(cloud, "Trabajo", true, disk, "vuelta", Watch())
        check(File(disk.root, "vuelta").tree() == before)
    }
    test("traspasos: un corte en cualquier paso no deja restos ni toca el origen") { d ->
        for (up in listOf(true, false)) for (at in 0..40) {
            val disk = LocalDisk("movil", "", File(d, "$up$at").apply { mkdirs() }); val cloud = Cloud(); val before = sample(disk.root).tree()
            if (up) cloud.left = at else { Transfer.copy(disk, "año ñ", true, cloud, "T", Watch()); cloud.left = at }
            val failed = fails { if (up) Transfer.copy(disk, "año ñ", true, cloud, "T", Watch()) else Transfer.copy(cloud, "T", true, disk, "v", Watch()) } != null
            check(File(disk.root, "año ñ").tree() == before)
            if (failed && up) check(cloud.files.isEmpty() && cloud.folders.size == 1) { "restos en $at" }
            if (failed && !up) check(!File(disk.root, "v").exists()) { "restos en $at" }
            if (!failed) break; check(at < 40)
        }
        val disk = LocalDisk("movil", "", d); val w = Watch().apply { cancel() }; File(d, "z").writeText("z")
        check(fails { disk.duplicate("z", false, "y", w) } is Cancelled && !File(d, "y").exists() && disk.list("").none { it.name.startsWith(LocalDisk.PART) })
    }
    for (kind in Archives.Kind.entries) for (password in listOf(null, "cl@ve ñ")) test("${kind.extension} con contraseña=${password != null}") { d ->
        val s = sample(d); val one = File(d, "suelto.md").apply { writeText("uno") }; val z = File(d, "x.${kind.extension}")
        Archives.create(kind, listOf(s, one), z, password, Watch())
        val out = File(d, "out"); Archives.extract(z, out, password, Watch())
        check(File(out, "año ñ").tree() == s.tree() && File(out, "suelto.md").readText() == "uno")
        check(File(out, "año ñ/a.txt").lastModified() / 2000 == 800_000_000L)
        if (password != null) {
            check(fails { Archives.extract(z, File(d, "o2"), null, Watch()) } is BadPassword) { "sin contraseña" }
            check(fails { Archives.extract(z, File(d, "o3"), "mala", Watch()) } is BadPassword) { "contraseña mala" }
            check(!String(z.readBytes(), Charsets.ISO_8859_1).contains("hola"))
        }
        val w = Watch().apply { cancel() }; val c = File(d, "c.${kind.extension}")
        check(fails { Archives.create(kind, listOf(s), c, null, w) } is Cancelled && !c.exists())
        z.writeBytes(z.readBytes().copyOf(z.length().toInt() / 2)); check(fails { Archives.extract(z, File(d, "o4"), password, Watch()) } is IOException)
    }
    test("un comprimido no puede escribir fuera de su carpeta") { d ->
        for (n in listOf("../mal.txt", "a/../../mal.txt", "/etc/mal", "..\\mal")) {
            val z = File(d, "m.zip"); java.util.zip.ZipOutputStream(z.outputStream()).use { it.putNextEntry(java.util.zip.ZipEntry(n)); it.write(1); it.closeEntry() }
            check(fails { Archives.extract(z, File(d, "in/x"), null, Watch()) } is IOException) { n }
        }
        check(d.walk().none { it.name.contains("mal") }); check(Archives.inside(d, "a:b/c?.txt").path.endsWith("a_b/c_.txt"))
    }
    test("de un servidor a otro, con cortes en cada paso") { d ->
        fun full() = Cloud().apply { folders += listOf("T", "T/s"); files["T/a"] = "1".toByteArray(); files["T/s/b"] = "22".toByteArray() }
        Transfer.temp = d
        val copied = ArrayList<String>(); val to = Cloud()
        Transfer.copy(full(), "T", true, to, "Z", Watch()) { copied += it }
        check(to.files.mapValues { String(it.value) } == mapOf("Z/a" to "1", "Z/s/b" to "22") && copied.sorted() == listOf("T/a", "T/s/b"))
        for (at in 0..20) for (up in listOf(true, false)) {
            val from = full(); val target = Cloud(); (if (up) target else from).left = at
            val done = ArrayList<String>()
            val failed = fails { Transfer.copy(from, "T", true, target, "Z", Watch()) { done += it } } != null
            check(from.files.size == 2)
            if (failed) check(target.files.isEmpty() && target.folders.size == 1) else check(target.files.size == 2 && done.size == 2)
        }
        check(d.listFiles()!!.isEmpty()) { "quedan temporales" }
    }
    test("crear: rutas, carpetas y contenido según la extensión") { d ->
        val disk = LocalDisk("movil", "Móvil", d); val temp = File(d, "t")
        fun new(s: String, at: String = "") = Create.run(disk, at, s, temp)
        val m = new("uno/dos/tres.md")
        check(m.first == "uno" && m.target == "uno/dos/tres.md" && !m.isDir && File(d, m.target).length() == 0L)
        check(new("UNO/dos/x/").let { it.first == "uno/dos/x" && it.isDir } && File(d, "uno/dos/x").isDirectory)
        check(new("a.json", "uno").target == "uno/a.json" && File(d, "uno/a.json").readText().trim() == "{}")
        check(new("solo").let { !it.isDir && File(d, "solo").isFile }); new(" b\\\\ c.txt ".replace("\\\\", "\\")); check(File(d, "b/c.txt").isFile)
        for (bad in listOf("", " ", "/", "/a", "a//b", "../x", "a/../b", "uno/", "UNO/dos/tres.md", "solo/x.txt", "viejo.doc", "a:b", "x/")) if (bad != "x/") check(fails { new(bad) } != null) { bad }
        new("p.html"); check("<title>p</title>" in File(d, "p.html").readText())
        check(!temp.exists() && d.walk().none { it.name.startsWith(LocalDisk.PART) })
        check(Create.describe("uno/dos/acta.docx") == "uno / dos / Documento de Word «acta.docx»" && Create.describe("x/") == "Carpeta «x»")
        System.getenv("MUESTRAS")?.let { out -> for (e in listOf("docx", "xlsx", "pptx", "html")) File(out, "nuevo.$e").writeBytes(Create.content("nuevo.$e")) }
        val cloud = Cloud().apply { folders += "T" }; cloud.left = 2
        check(fails { Create.run(cloud, "T", "a/b/c.md", temp) } != null && cloud.folders == sortedSetOf("", "T")) { "si falla, no deja carpetas a medias" }
        cloud.left = 99; check(Create.run(cloud, "T", "a/b/c.md", temp).first == "T/a" && "T/a/b/c.md" in cloud.files)
    }
    test("renombrado masivo") {
        val now = LocalDateTime.of(2026, 12, 25, 10, 0)
        fun items(vararg n: String) = n.map { RemoteItem(it, "movil:F/$it", false, 1, "2026-01-02T12:00:00Z") }
        fun names(r: Rename.Rule, vararg n: String) = Rename.plan(items(*n), r, { emptySet() }, now).map { it.name }
        check(names(Rename.Rule(find = "img_", replace = "Foto $1 "), "IMG_1.JPG") == listOf("Foto \$1 1.JPG"))
        check(names(Rename.Rule(find = "(\\d+)-(\\d+)", replace = "$2-$1", regex = true), "12-34 a.txt") == listOf("34-12 a.txt"))
        check(names(Rename.Rule(template = "{carpeta} {n:03} {modificado} {fecha}", start = 9), "a.txt", "b") == listOf("F 009 2026-01-02 2026-12-25.txt", "F 010 2026-01-02 2026-12-25"))
        check(names(Rename.Rule(case = Rename.Case.SENTENCE, extensionLower = true), "ÁRBOL GRANDE.PDF") == listOf("Árbol grande.pdf"))
        check(Rename.plan(items("a.txt"), Rename.Rule(find = "(", regex = true), { emptySet() }).single().problem != null)
        check(Rename.plan(items("a.txt", "b.txt"), Rename.Rule(template = "x"), { emptySet() }).all { it.problem == "Se repite" })
        check(Rename.plan(items("a.txt"), Rename.Rule(template = "X"), { setOf("x.txt") }).single().problem == "Ya existe")
        check(Rename.plan(items("a.txt"), Rename.Rule(template = "a/b"), { emptySet() }).single().problem != null)
    }
    test("renombrado masivo: insertar y quitar por posición") {
        fun one(r: Rename.Rule, n: String) = Rename.plan(listOf(RemoteItem(n, "movil:F/$n", false, 1, "")), r, { emptySet() }).single().name
        check(one(Rename.Rule(insert = "X-", insertAt = 1), "abc.txt") == "X-abc.txt")
        check(one(Rename.Rule(insert = "-", insertAt = 3), "abcd.txt") == "ab-cd.txt")
        check(one(Rename.Rule(insert = "!", insertAt = 99), "abc.txt") == "abc!.txt")
        check(one(Rename.Rule(insert = "_{n:02}", insertAt = 1, fromEnd = true), "abc.txt") == "abc_01.txt")
        check(one(Rename.Rule(insert = "-", insertAt = 2, fromEnd = true), "abc.txt") == "ab-c.txt")
        check(one(Rename.Rule(removeAt = 1, removeCount = 2), "abcd.txt") == "cd.txt")
        check(one(Rename.Rule(removeAt = 3), "abcd.txt") == "ab.txt")
        check(one(Rename.Rule(removeAt = 1, removeCount = 2, fromEnd = true), "abcd.txt") == "ab.txt")
        check(one(Rename.Rule(removeAt = 2, removeCount = 1, fromEnd = true), "abcd.txt") == "abd.txt")
        check(one(Rename.Rule(removeAt = 9, removeCount = 3), "abc.txt") == "abc.txt")
        check(one(Rename.Rule(removeAt = 1, removeCount = 1, insert = "Z", insertAt = 2), "😀bc.txt") == "bZc.txt")
        check(Rename.plan(listOf(RemoteItem("a.txt", "movil:a.txt", false, 1, "")), Rename.Rule(removeAt = 1), { emptySet() }).single().let { it.name == ".txt" })
    }
    test("renombrado masivo: cadenas e intercambios sin pisar nada") {
        val rnd = Random(7)
        repeat(300) {
            val names = (1..6).map { "$it.txt" }; val target = names.shuffled(rnd).toMutableList().also { l -> if (rnd.nextBoolean()) l[0] = "nuevo.txt" }.distinct()
            val pairs = names.zip(target); val disk = names.associateWith { it }.toMutableMap(); var t = 0
            val lines = pairs.map { (a, b) -> Rename.Line(RemoteItem(a, "movil:$a", false, 1, ""), b, null) }
            val untouched = names - pairs.map { it.first }.toSet()
            if (untouched.any { it in target }) return@repeat
            for ((_, from, to) in Rename.steps(lines) { "tmp${t++}" }) { check(Paths.name(to) !in disk) { "pisa $to" }; disk[Paths.name(to)] = disk.remove(Paths.name(from))!! }
            pairs.forEach { (a, b) -> check(disk[b] == a) }
        }
    }
}
