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
        point(); beforeUpload(); uploads++; files[path] = source.readBytes(); point()
    }
    override fun hash(file: File) = state(file.readBytes()).hash
}

var passed = 0
fun test(name: String, body: (File) -> Unit) {
    val dir = File.createTempFile("docfiles", "").apply { delete(); mkdirs() }
    try { body(dir); passed++; println("ok     $name") } catch (e: Throwable) { println("FALLA  $name"); throw e } finally { dir.deleteRecursively() }
}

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
        check(new.id != old.id && s.content(new.id).readText() == "del pc" && s.visible().size == 1)
        s.content(old.id).writeText("uno, editado"); check(y.syncAll() == 0)
        check(String(r.files[P]!!) == "del pc" && r.files.values.any { String(it) == "uno, editado" })
        check(s.visible().size == 2 && y.open(P).id == new.id)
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
    println("$passed pruebas superadas")
}
