"""Recorre la app en un emulador, comprueba los archivos por fuera y guarda capturas."""
import base64, hashlib, http.server, io, json, os, re, subprocess, sys, threading, time
import xml.etree.ElementTree as ET

from PIL import Image

APP = "es.doc.docfilesplus"
BASE = "/sdcard/Download/DOCFiles-pruebas"
OUT = "capturas"
os.makedirs(OUT, exist_ok=True)
failed = []
n = 0


def adb(*a, check=False):
    return subprocess.run(["adb", *a], capture_output=True, text=True, check=check).stdout


def sh(cmd):
    return adb("shell", cmd).strip()


def shot(name):
    global n
    n += 1
    png = subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True).stdout
    open(f"{OUT}/{n:02}-{name}.png", "wb").write(png)
    # En pequeño también en el registro, para verlas sin descargar nada.
    image = Image.open(io.BytesIO(png)).convert("RGB")
    image.thumbnail((900, 900))
    data = io.BytesIO()
    image.save(data, "JPEG", quality=55)
    text = base64.b64encode(data.getvalue()).decode()
    for i in range(0, len(text), 4000):
        print(f"@@{n:02}-{name}@{text[i:i + 4000]}", flush=True)


def nodes():
    for _ in range(5):
        # Si la pantalla no para de cambiar no se puede leer, y valdría la lectura anterior.
        sh("rm -f /sdcard/ui.xml; uiautomator dump /sdcard/ui.xml")
        text = adb("exec-out", "cat", "/sdcard/ui.xml")
        try:
            found = [e.attrib for e in ET.fromstring(text).iter("node")]
            wait = [e for e in found if e["text"] == "Wait"]
            # El aviso de que otra app del emulador no responde. Los nuestros saldrían en el registro.
            if wait and not any("DOCFiles" in e["text"] for e in found if "responding" in e["text"]):
                x1, y1, x2, y2 = map(int, re.findall(r"\d+", wait[0]["bounds"]))
                sh(f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}")
                time.sleep(2)
                continue
            return found
        except ET.ParseError:
            time.sleep(1)
    return []


def find(label, part=False, wait=12, last=False):
    end = time.time() + wait
    while True:
        hits = [a for a in nodes() for v in (a["text"], a["content-desc"])
                if v and (label.lower() in v.lower() if part else v.lower() == label.lower())]
        if hits:
            return hits[-1 if last else 0]
        if time.time() > end:
            return None
        time.sleep(0.5)


def tap(label, long=False, **k):
    a = find(label, **k)
    if a is None:
        raise RuntimeError(f"no aparece «{label}»; se ve: {[x['text'] or x['content-desc'] for x in nodes() if x['text'] or x['content-desc']]}")
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", a["bounds"]))
    x, y = (x1 + x2) // 2, (y1 + y2) // 2
    sh(f"input swipe {x} {y} {x} {y} 800" if long else f"input tap {x} {y}")
    time.sleep(0.8)


def write(text):
    sh(f"input text '{text}'")
    time.sleep(0.4)


def ok(what, value, detail=""):
    print(("ok     " if value else "FALLO  ") + what, "" if value else detail, flush=True)
    if not value:
        failed.append(what)


# Para repetir solo algunos pasos: SOLO="rar,docpdf". Los dos primeros preparan la app.
SOLO = {s.strip() for s in os.environ.get("SOLO", "").split(",") if s.strip()}


def step(name):
    def run(f):
        if SOLO and name not in SOLO | {"inicio-sin-conectar", "sin-permiso"}:
            return
        try:
            f()
            shot(name)
        except Exception as e:
            shot("fallo-" + name)
            ok(name, False, str(e))
            home()
    return run


def home():
    sh(f"am force-stop {APP}")
    sh(f"am start -W -n {APP}/.MainActivity")
    time.sleep(3)


def pruebas():
    home()
    tap("Barra lateral")
    tap("Móvil")
    tap("Download")
    tap("DOCFiles-pruebas")
    assert find("carpeta")


def until(test, wait=20):
    end = time.time() + wait
    while time.time() < end:
        if test():
            return True
        time.sleep(0.5)
    return False


exists = lambda p: sh(f"[ -e '{BASE}/{p}' ] && echo si") == "si"
read = lambda p: sh(f"cat '{BASE}/{p}'")

apk = sys.argv[1]
print(adb("install", "-r", apk))
print(adb("install", "-r", "tests/emulador/oficina/build/outputs/apk/debug/oficina-debug.apk"))
sh("appops set com.microsoft.office.word MANAGE_EXTERNAL_STORAGE allow")
adb("root")
time.sleep(4)
adb("wait-for-device")
adb("logcat", "-c")
# El lanzador del emulador a veces se bloquea y su aviso taparía la app. Los nuestros se ven en el registro.
sh("settings put global hide_error_dialogs 1; input keyevent 4")
time.sleep(20)
sh(f"rm -rf {BASE}; mkdir -p {BASE}/carpeta/dentro {BASE}/destino")
for name, text in [("uno.md", "contenido uno"), ("dos.md", "contenido dos"), ("Tres.TXT", "contenido tres"),
                   ("carpeta/cuatro.md", "contenido cuatro"), ("carpeta/dentro/cinco.md", "contenido cinco")]:
    sh(f"echo '{text}' > {BASE}/{name}")
adb("push", os.path.join(os.path.dirname(__file__), "cifrado.rar"), f"{BASE}/cifrado.rar")
home()


@step("inicio-sin-conectar")
def _():
    ok("arranca y ofrece conectar OneDrive", find("Conectar", wait=30))


@step("sin-permiso")
def _():
    tap("Barra lateral")
    shot("barra-lateral")
    tap("Móvil")
    ok("pide permiso para ver el móvil", find("Dar permiso"))


sh(f"appops set {APP} MANAGE_EXTERNAL_STORAGE allow")
sh(f"pm grant {APP} android.permission.POST_NOTIFICATIONS")


@step("carpeta")
def _():
    pruebas()


@step("comprimir")
def _():
    pruebas()
    tap("carpeta", long=True)
    tap("uno.md", long=True)
    shot("seleccion")
    shot("barra-con-comprimir")
    tap("Comprimir")
    tap("Contraseña (opcional)")
    write("clave")
    shot("dialogo-comprimir")
    tap("Comprimir", last=True)
    ok("crea el ZIP", until(lambda: exists("DOCFiles-pruebas.zip")))
    ok("el ZIP está cifrado y completo", "cinco" in sh(f"unzip -l {BASE}/DOCFiles-pruebas.zip"))


@step("extraer")
def _():
    tap("DOCFiles-pruebas.zip")
    ok("pide la contraseña", find("Contraseña"))
    tap("Contraseña")
    write("mala")
    tap("Entrar")
    ok("avisa si la contraseña está mal", find("no es correcta", part=True))
    shot("mala")
    tap("Contraseña")
    write("clave")
    tap("Entrar")
    ok("entra en el ZIP como en una carpeta", find("carpeta") and find("uno.md") and find("DOCFiles-pruebas.zip"))
    shot("dentro-del-zip")
    tap("carpeta")
    tap("dentro")
    tap("cinco.md")
    ok("dentro se ve sin sacarlo", find("contenido cinco", part=True, wait=15), str([x["text"] for x in nodes()]))
    shot("vista-desde-zip")
    tap("Cerrar la vista previa")
    tap("cinco.md", long=True)
    tap("Extraer")
    ok("saca solo un archivo", until(lambda: exists("cinco.md")) and read("cinco.md") == "contenido cinco")
    sh(f"rm {BASE}/cinco.md")
    tap("Subir una carpeta")
    tap("Subir una carpeta")
    tap("Extraer todo")
    ok("extrae con la contraseña", until(lambda: exists("DOCFiles-pruebas/carpeta/dentro/cinco.md")))
    ok("contenido intacto", read("DOCFiles-pruebas/carpeta/dentro/cinco.md") == "contenido cinco")


@step("7z")
def _():
    pruebas()
    tap("dos.md", long=True)
    tap("Comprimir")
    tap("7Z")
    tap("Contraseña (opcional)")
    write("abc")
    tap("Comprimir", last=True)
    ok("crea el 7Z", until(lambda: exists("dos.7z")))
    sh(f"rm {BASE}/dos.md")
    pruebas()
    tap("dos.7z")
    tap("Contraseña")
    write("abc")
    tap("Entrar")
    ok("entra en el 7Z", find("dos.md") and find("Extraer todo"))
    tap("Extraer todo")
    ok("extrae el 7Z", until(lambda: exists("dos.md")) and read("dos.md") == "contenido dos")


@step("rar")
def _():
    pruebas()
    before = set(sh(f"ls {BASE}").split())
    tap("cifrado.rar")
    ok("el RAR pide contraseña", find("Contraseña"))
    tap("Contraseña")
    write("password")
    tap("Entrar")
    ok("entra en el RAR", find("Extraer todo"))
    shot("dentro-del-rar")
    tap("Extraer todo")
    ok("extrae el RAR", until(lambda: set(sh(f"ls {BASE}").split()) - before), sh(f"ls -R {BASE}"))


def at(a):
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", a["bounds"]))
    return (x1 + x2) // 2, (y1 + y2) // 2


@step("tar")
def _():
    os.makedirs("/tmp/tar/fotos", exist_ok=True)
    open("/tmp/tar/fotos/leeme.md", "w").write("hola tar")
    for name, how in [("copia.tar", "cf"), ("copia2.tar.gz", "czf")]:
        subprocess.run(["tar", how, "/tmp/" + name, "-C", "/tmp/tar", "."], check=True)
        adb("push", "/tmp/" + name, f"{BASE}/{name}")
        pruebas()
        tap(name)
        ok(f"entra en {name}", find("Extraer todo"))
        tap("fotos")
        tap("leeme.md")
        ok(f"{name}: se ve lo que hay dentro", find("hola tar", part=True, wait=15))
        tap("Cerrar la vista previa")
        tap("Subir una carpeta")
        tap("Extraer todo")
        ok(f"{name}: se extrae", until(lambda: exists("fotos/leeme.md")), sh(f"ls {BASE}"))
        sh(f"rm -r {BASE}/fotos {BASE}/{name}")


def patched(source, target):
    """DOCPDF con dos arreglos solo para la prueba: pide el complemento como lo ofrece Capacitor y se deja leer el archivo recibido."""
    import zipfile
    with zipfile.ZipFile(source) as a, zipfile.ZipFile("/tmp/sin-firmar.apk", "w") as b:
        for info in a.infolist():
            data = a.read(info)
            if info.filename.startswith("META-INF/") and info.filename.endswith((".SF", ".RSA", ".MF")):
                continue
            if info.filename == "assets/public/index.html":
                page = data.decode()
                assert page.count('C.registerPlugin ? C.registerPlugin("OpenWith") : null') == 1 and page.count("connect-src https") == 1
                page = page.replace('C.registerPlugin ? C.registerPlugin("OpenWith") : null', "C.Plugins && C.Plugins.OpenWith")
                data = page.replace("connect-src https", "connect-src 'self' https").encode()
            b.writestr(info, data, info.compress_type)
    tools = sorted(__import__("glob").glob(os.environ["ANDROID_HOME"] + "/build-tools/*"))[-1]
    subprocess.run([tools + "/zipalign", "-f", "-p", "4", "/tmp/sin-firmar.apk", target], check=True)
    key = "/tmp/prueba.jks"
    subprocess.run(["keytool", "-genkeypair", "-keystore", key, "-storepass", "prueba1", "-keypass", "prueba1", "-alias", "a", "-dname", "CN=a", "-keyalg", "RSA"], check=True, capture_output=True)
    subprocess.run([tools + "/apksigner", "sign", "--ks", key, "--ks-pass", "pass:prueba1", target], check=True)


@step("docpdf")
def _():
    if "docpdf" not in SOLO:
        return  # Depende de otra app: solo si se pide.
    subprocess.run("curl -sSL -o /tmp/docpdf.apk https://github.com/daviddoc/DOCA_PDF_Editor/releases/download/latest/DOCPDF.apk", shell=True, check=True)
    for i in range(1, 4):
        Image.new("RGB", (600, 800), "#dbeafe").save(f"/tmp/informe{i}.pdf")
        adb("push", f"/tmp/informe{i}.pdf", f"{BASE}/informe{i}.pdf")
        sh(f"am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file://{BASE}/informe{i}.pdf")
    sh("content call --uri content://media --method scan_volume --arg external_primary")

    def result(what, name):
        time.sleep(14)
        shot("docpdf-" + what)
        seen = [x["text"] or x["content-desc"] for x in nodes()]
        ok(f"DOCPDF abre el archivo ({what})", not any("Choose a PDF" == s for s in seen) and any(name in s for s in seen), str([s for s in seen if s])[:300])
        log = adb("logcat", "-d", "-t", "3000")
        print("\n".join(l[:300] for l in log.splitlines() if re.search(r"Capacitor|chromium|UriGrants|act=android.intent.action.VIEW", l))[-5000:])
        sh("logcat -c")

    for version in ["publicado", "corregido"]:
        apk = "/tmp/docpdf.apk"
        if version == "corregido":
            adb("uninstall", "es.doc.docpdf")
            patched(apk, "/tmp/docpdf2.apk")
            apk = "/tmp/docpdf2.apk"
        print(adb("install", "-r", apk))
        # Control: el mismo archivo, entregado por Android y no por DOCFiles+.
        found = re.search(r"_id=(\d+)", sh("content query --uri content://media/external/file --projection _id:_display_name --where \"_display_name='informe1.pdf'\""))
        print(found)
        if found:
            print(sh(f"am start -a android.intent.action.VIEW -t application/pdf -d content://media/external/file/{found[1]} --grant-read-uri-permission -n es.doc.docpdf/.MainActivity"))
            result(version + ", desde Android", "informe1")
        sh("am force-stop es.doc.docpdf")
        pruebas()
        if version == "publicado":
            tap("informe2.pdf")
            tap("DOCPDF")
            if find("Just once", wait=3):
                tap("Just once")
        else:
            tap("informe2.pdf")
        result(version + ", desde DOCFiles+", "informe2")
        pruebas()
        tap("informe3.pdf")
        result(version + ", ya abierto", "informe3")


@step("ruta-deslizable")
def _():
    pruebas()
    tap("carpeta")
    tap("dentro")
    ok("entra en una subcarpeta", find("cinco.md"))
    shot("ruta")
    tap("DOCFiles-pruebas")
    ok("tocar la ruta sube varias carpetas de una vez", find("destino"))


@step("copiar-con-menu-de-carpetas")
def _():
    pruebas()
    tap("destino")
    tap("Subir una carpeta")
    tap("uno.md", long=True)
    shot("barra-seleccion")
    tap("Copiar", long=True)
    ok("sale el menú con pestañas e historial", find("Historial"))
    shot("menu-carpetas")
    tap("destino", last=True)
    ok("copia en la carpeta elegida", until(lambda: exists("destino/uno.md")) and exists("uno.md"))
    tap("Deshacer")
    ok("deshacer quita la copia", until(lambda: not exists("destino/uno.md")))


@step("icono-de-pegar")
def _():
    pruebas()
    tap("uno.md", long=True)
    tap("Copiar")
    tap("Tres.TXT", long=True)
    tap("Cortar")
    ok("el icono cuenta lo que lleva", find("Pegar: 2 elementos"))
    tap("destino")
    tap("Pegar: 2 elementos")
    shot("panel-pegar")
    tap("uno.md", last=True)
    ok("pega solo el tocado", until(lambda: exists("destino/uno.md")) and exists("Tres.TXT"))
    if find("Vaciar", wait=2):
        sh("input keyevent 4")
    tap("Pegar: 1 elemento", long=True)
    ok("la pulsación larga pega el resto", until(lambda: exists("destino/Tres.TXT") and not exists("Tres.TXT")))
    ok("al terminar, el icono desaparece", find("Pegar", part=True, wait=2) is None)
    sh(f"rm {BASE}/destino/uno.md")


@step("favoritos-arrastrar")
def _():
    home()
    tap("Barra lateral")
    stars = lambda: [x for x in nodes() if x["text"] in ("Móvil", "Download")]
    first = stars()
    x, y = at(first[0])
    x2, y2 = at(first[1])
    right = int(max(int(re.findall(r"\d+", a["bounds"])[2]) for a in nodes() if a["text"] == "Historial")) - 20
    sh(f"input swipe {right} {y} {right} {y2 + 10} 1200")
    time.sleep(1)
    after = stars()
    ok("arrastrar cambia el orden de los favoritos", after[0]["text"] == first[1]["text"], str([a["text"] for a in after]))
    x, y = at(after[0])
    x2, y2 = at(after[1])
    sh(f"input swipe {right} {y} {right} {y2 + 10} 1200")


@step("renombrar-varios")
def _():
    pruebas()
    tap("uno.md", long=True)
    tap("dos.md", long=True)
    tap("Cambiar el nombre")
    tap("Nombre")
    tap("{nombre}")
    tap("Número 001")
    time.sleep(1)
    shot("vista-previa")
    tap("Cambiar 2")
    names = lambda: sorted(x for x in sh(f"ls {BASE}").split() if x.endswith(".md"))
    ok("cambia varios nombres", until(lambda: "dos.md" not in names() and "uno.md" not in names()), str(names()))
    shot("renombrados")
    tap("Deshacer")
    ok("deshacer devuelve los nombres", until(lambda: {"uno.md", "dos.md"} <= set(names())), str(names()))


@step("borrar-y-recuperar")
def _():
    pruebas()
    tap("uno.md", long=True)
    tap("Borrar")
    ok("va a la papelera", until(lambda: not exists("uno.md")))
    tap("Barra lateral")
    tap("Papelera")
    shot("papelera")
    tap("uno.md")
    tap("Recuperar")
    ok("se recupera intacto", until(lambda: exists("uno.md")) and read("uno.md") == "contenido uno")


@step("abrir-local")
def _():
    sh(f"echo 'texto de prueba' > {BASE}/nota.txt")
    pruebas()
    tap("nota.txt")
    time.sleep(3)
    shot("abriendo")
    tap("HTML Viewer")
    time.sleep(3)
    ok("otra app abre el archivo", find("texto de prueba", part=True), sh("dumpsys activity activities | grep -m1 ResumedActivity"))


@step("filtro")
def _():
    pruebas()
    tap("Filtrar y buscar")
    write("cinco")
    sh("input keyevent 66")
    ok("busca en las subcarpetas", find("cinco.md"))


@step("filtro-por-datos")
def _():
    sh(f"mkdir -p {BASE}/vistas/dentro; cd {BASE}/vistas; echo a > hoy.md; echo b > viejo.md; echo c > ayer.txt; echo d > dentro/hondo.md; head -c 3000000 /dev/zero > grande.bin")
    for name, ago in [("viejo.md", 400), ("ayer.txt", 1), ("grande.bin", 3)]:
        sh(f"touch -d @$(( $(date +%s) - {ago} * 86400 )) {BASE}/vistas/{name}")
    pruebas()
    tap("vistas")
    seen = lambda: {n for n in ["hoy.md", "viejo.md", "ayer.txt", "grande.bin", "dentro"] if n in [x["text"] for x in nodes()]}
    tap("Filtrar y buscar")
    shot("filtro-datos")
    tap(":hoy")
    ok(":hoy a un toque", seen() == {"hoy.md", "dentro"}, str(seen()))
    tap(":ayer")
    ok("dos fechas suman", seen() == {"hoy.md", "dentro", "ayer.txt"}, str(seen()))
    tap(":hoy")
    tap(":ayer")
    ok("otro toque lo quita", len(seen()) == 5, str(seen()))
    write(">1mb")
    ok(">1mb escrito", seen() == {"grande.bin"}, str(seen()))
    tap("Cerrar el filtro")
    tap("Filtrar y buscar")
    write("ho :doc")
    sh("input keyevent 66")
    ok("busca en las subcarpetas por nombre y tipo", find("hondo.md") and seen() == {"hoy.md"}, str(seen()))
    shot("busqueda-datos")


@step("tirar-para-actualizar")
def _():
    pruebas()
    tap("vistas")
    sh(f"echo x > {BASE}/vistas/nuevo.md")
    ok("aún no se ve", find("nuevo.md", wait=1) is None)
    x, y = at(find("hoy.md"))
    sh(f"input swipe {x} {y} {x} {y + 900} 500")
    ok("al tirar hacia abajo se actualiza", find("nuevo.md", wait=6))
    ok("y no abre ni selecciona nada", find("vistas") and find("seleccionado", part=True, wait=1) is None)


@step("ordenar-y-agrupar")
def _():
    pruebas()
    tap("vistas")
    tap("Ordenar")
    shot("panel-orden")
    texts = [x["text"] for x in nodes()]
    ok("un botón por cada sentido", all(o in texts for o in ["Nombre A-Z", "Nombre Z-A", "Fecha: recientes", "Fecha: antiguos", "Tamaño: mayor", "Tamaño: menor", "Tipo A-Z", "Tipo Z-A"]), str(texts))
    order = lambda: [x["text"] for x in sorted((n for n in nodes() if n["text"] in ("hoy.md", "viejo.md", "ayer.txt", "grande.bin", "nuevo.md")), key=lambda n: at(n)[1])]
    tap("Nombre Z-A")
    ok("Z-A", order() == ["viejo.md", "nuevo.md", "hoy.md", "grande.bin", "ayer.txt"], str(order()))
    tap("Ordenar")
    tap("Agrupar por día")
    texts = [x["text"] for x in nodes()]
    ok("agrupa por día", all(g in texts for g in ["Carpetas", "Hoy", "Ayer", "Hace 3 días"]), str(texts))
    shot("agrupado")
    tap("Seleccionar: Hoy")
    ok("elige un grupo entero", find("2 seleccionados", part=True))
    sh("input keyevent 4")


@step("vistas")
def _():
    for i, color in enumerate(["#c0392b", "#27ae60", "#2980b9"]):
        Image.new("RGB", (800, 600), color).save(f"/tmp/foto{i}.png")
        adb("push", f"/tmp/foto{i}.png", f"{BASE}/vistas/foto{i}.png")
    pruebas()
    tap("vistas")
    for label in ["Iconos grandes", "Lista", "Iconos"]:
        tap("Ordenar")
        tap(label)
        ok(f"vista {label}", find("foto1.png"))
        time.sleep(1)
        shot("vista-" + label.replace(" ", "-"))
    tap("Seleccionar foto1.png")
    ok("el círculo selecciona", find("1 seleccionado", part=True))
    shot("iconos-seleccion")
    sh("input keyevent 4")
    pruebas()
    ok("las demás carpetas siguen como estaban", find("12/", part=True))
    tap("vistas")
    ok("cada carpeta recuerda la suya", find("Hoy") and find("Seleccionar foto1.png"))
    tap("dentro")
    ok("en iconos, tocar abre", find("hondo.md"))
    home()
    pruebas()
    tap("vistas")
    tap("Ordenar")
    tap("Detallada")
    tap("Ordenar")
    tap("Agrupar por día")
    tap("Ordenar")
    tap("Nombre A-Z")
    ok("vuelve a la detallada", find("Hoy", wait=1) is None and find("foto1.png"))
    sh(f"rm -r {BASE}/vistas")


@step("casilla-del-grupo")
def _():
    sh(f"mkdir -p {BASE}/muchos; cd {BASE}/muchos; for i in $(seq 10 80); do echo x > a$i.txt; done; for i in $(seq 10 40); do echo x > b$i.txt; touch -d @$(( $(date +%s) - 86400 )) b$i.txt; done")
    pruebas()
    tap("muchos")
    tap("Ordenar")
    tap("Agrupar por día")
    box = find("Seleccionar: Hoy")
    first = next(x["text"] for x in nodes() if re.fullmatch(r"a\d+.txt", x["text"]))
    name = find(first)
    ok("la casilla está a la izquierda", at(box)[0] < at(name)[0], str(box))
    tap("Seleccionar: Hoy")
    ok("en una lista larga elige el grupo entero", find("71 seleccionados", part=True))
    ok("y la lista no se mueve", find(first, wait=2) and at(find(first)) == at(name))
    tap(first, long=True)
    ok("con parte del grupo, la casilla sigue disponible", find("70 seleccionados", part=True) and find("Seleccionar: Hoy"))
    shot("casilla-a-medias")
    sh("input keyevent 4")
    tap("Ordenar")
    tap("Agrupar por día")
    tap("Ordenar")
    tap("Nombre A-Z")
    sh(f"rm -r {BASE}/muchos")


@step("vista-previa")
def _():
    sh(f"mkdir -p {BASE}/ver")
    for name in os.listdir("tests/muestras"):
        adb("push", "tests/muestras/" + name, f"{BASE}/ver/{name}")
    pages = [Image.new("RGB", (600, 800), c) for c in ("#ffffff", "#dbeafe", "#fee2e2")]
    pages[0].save("/tmp/papel.pdf", save_all=True, append_images=pages[1:])
    Image.effect_mandelbrot((1600, 1000), (-2, -1.2, 1, 1.2), 60).save("/tmp/foto.png")
    import wave
    with wave.open("/tmp/tono.wav", "wb") as f:
        f.setnchannels(1); f.setsampwidth(2); f.setframerate(8000); f.writeframes(b"\0\0" * 160000)
    open("/tmp/nota.md", "w").write("# Título\n\n- [x] hecho\n- pendiente **ya**\n\n|a|b|\n|-|-|\n|1|2|\n\n<script>alert(1)</script>\n")
    open("/tmp/viejo.txt", "wb").write("año y niño".encode("cp1252"))
    for name in ["papel.pdf", "foto.png", "tono.wav", "nota.md", "viejo.txt"]:
        adb("push", "/tmp/" + name, f"{BASE}/ver/{name}")
    pruebas()
    tap("ver")
    def view(name, *texts):
        tap(name, long=True)
        tap("Vista previa")
        for text in texts:
            ok(f"{name}: se ve «{text}»", find(text, part=True, wait=15), str([x["text"] or x["content-desc"] for x in nodes()])[:500])
        time.sleep(1)
        shot("ver-" + name.replace(".", "-"))
    view("acta.docx", "Acta <uno>", "negrita", "punto a")
    sh("input keyevent 4")
    time.sleep(2)
    sh("input keyevent 4")
    view("horas.xlsx", "Ana & Eva", "24/12/2026")
    tap("Archivo anterior")
    ok("pasa al anterior", find("foto.png"))
    tap("Cerrar la vista previa")
    sh("input keyevent 4")
    for name, texts in [("charla.pptx", ["Portada", "Primera idea"]), ("papel.pdf", ["Página 1 de 3"]), ("foto.png", []), ("nota.md", ["Título", "<script>"]), ("viejo.txt", ["año y niño"]), ("tono.wav", ["tono.wav"])]:
        view(name, *texts)
        if name == "papel.pdf":
            tap("Página 1 de 3")
            write("3")
            tap("Ir")
            ok("salta a una página", find("Página 3 de 3", wait=5))
        if name == "tono.wav":
            time.sleep(3)
            sh("input tap 500 1000")
            ok("el audio se pausa al tocar", find("Reproducir", wait=8) and find(" / 0:20", part=True), str([x["text"] or x["content-desc"] for x in nodes()]))
            shot("audio-en-pausa")
        if name == "nota.md":
            tap("Abrir")
            ok("«Abrir» va al editor de siempre", until(lambda: "ResolverActivity" in sh("dumpsys activity activities | grep -i resumed") or "Chooser" in sh("dumpsys activity activities | grep -i resumed") or "docfilesplus/.MainActivity" not in sh("dumpsys activity activities | grep -i topResumed"), 10))
            home()
            pruebas()
            tap("ver")
            continue
        tap("Cerrar la vista previa")
        sh("input keyevent 4")
    sh(f"rm -r {BASE}/ver")


@step("portapapeles-y-deshacer")
def _():
    pruebas()
    tap("uno.md", long=True)
    tap("Más opciones")
    tap("Copiar ruta")
    # Android enseña lo copiado unos segundos encima de la barra.
    time.sleep(10)
    sh("input keyevent 4")
    tap("Crear")
    shot("crear-con-portapapeles")
    tap("Pegar lo copiado")
    made = lambda: sh(f"cat {BASE}/pegado*.txt")
    ok("crea un archivo con el texto copiado", until(lambda: "uno.md" in made()), made())
    time.sleep(8)
    tap("Más opciones")
    shot("menu-deshacer")
    tap("Deshacer:", part=True)
    ok("se deshace aunque el aviso ya no esté", until(lambda: "No such file" in made() or not made()), made())


@step("comprimir-con-avance")
def _():
    # Lo que dejaron otros pasos, para que lo de este se vea sin bajar.
    sh(f"rm -rf {BASE}/cifrado* {BASE}/DOCFiles-pruebas* {BASE}/dos.7z {BASE}/ver {BASE}/pos {BASE}/ruta {BASE}/nueva")
    sh(f"mkdir -p {BASE}/pesado; head -c 700000000 /dev/urandom > {BASE}/pesado/datos.bin")
    pruebas()
    tap("pesado", long=True)
    tap("Comprimir", long=True)
    ok("comprimir enseña su avance", find("Trabajos en marcha", wait=8))
    shot("comprimiendo")
    tap("Trabajos en marcha")
    time.sleep(1)
    shot("panel-comprimiendo")
    sh("input keyevent 4")
    part = lambda: sh(f"stat -c %s {BASE}/.docfiles-parte*")
    tap("Trabajos en marcha")
    w, h = map(int, re.findall(r"(\d+)x(\d+)", sh("wm size"))[-1])
    # Mientras avanza no se puede leer la pantalla: el botón se busca por su sitio.
    sh(f"input tap {int(w * .17)} {int(h * .256)}")
    ok("se puede pausar", find("Seguir", wait=8) and find("En pausa", part=True))
    shot("pausado")
    before = part()
    time.sleep(3)
    ok("en pausa no avanza", before and before == part(), before)
    tap("Seguir")
    sh("input keyevent 4")
    ok("la pulsación larga crea el ZIP sin preguntar", until(lambda: exists("pesado.zip"), 150))
    ok("sin restos", until(lambda: not sh(f"find {BASE} -name '.docfiles-parte*'"), 10))
    tap("pesado.zip")
    tap("Extraer todo")
    ok("extraer enseña su avance", find("Trabajos en marcha", wait=8))
    ok("y sale igual", until(lambda: exists("pesado (2)/datos.bin") or exists("pesado (2)/pesado/datos.bin"), 150), sh(f"ls {BASE}"))
    sh(f"rm -rf {BASE}/pesado*")


def new(text):
    pruebas()
    tap("Crear")
    write(text)


@step("crear")
def _():
    new("nueva/")
    shot("crear-carpeta")
    tap("Crear", last=True)
    ok("crea una carpeta con la barra final", until(lambda: sh(f"[ -d {BASE}/nueva ] && echo si") == "si"))
    new("ruta/dentro/tres.md")
    shot("crear-ruta")
    tap("Crear", last=True)
    ok("crea la ruta entera y el archivo", until(lambda: exists("ruta/dentro/tres.md")))
    for name in ("acta.docx", "notas.xlsx", "charla.pptx"):
        new(name)
        tap("Crear", last=True)
        ok(f"crea {name}", until(lambda: exists(name)) and "[Content_Types].xml" in sh(f"unzip -l {BASE}/{name}"))
        sh(f"rm {BASE}/{name}")
    new("viejo.doc")
    ok("avisa del formato antiguo", find("Usa .docx", part=True))


@step("aplicaciones")
def _():
    home()
    tap("Barra lateral")
    tap("Aplicaciones")
    time.sleep(3)
    tap("Todas")
    time.sleep(4)
    ok("lista las aplicaciones", find("Seleccionar", part=True))


@step("ajustes")
def _():
    pruebas()
    tap("Más opciones")
    tap("Ajustes")


@step("renombrar-por-posicion")
def _():
    sh(f"mkdir -p {BASE}/pos; echo 1 > {BASE}/pos/IMG_2026.txt; echo 2 > {BASE}/pos/IMG_2027.txt")
    pruebas()
    tap("pos")
    tap("Seleccionar todo")
    tap("Cambiar el nombre")
    tap("Posición")
    tap("nº")
    write("1")
    tap("todas")
    write("4")
    tap("Texto")
    write("Foto-")
    time.sleep(1)
    shot("posicion")
    tap("Cambiar 2")
    ok("quita e inserta por posición", until(lambda: exists("pos/Foto-2026.txt") and exists("pos/Foto-2027.txt")), sh(f"ls {BASE}/pos"))


def add(kind, port="", folder=""):
    """Crea una conexión con el equipo que ejecuta el emulador."""
    home()
    tap("Barra lateral")
    tap("Añadir conexión")
    tap("Equipo de la red (SMB o FTP)")
    time.sleep(1)
    tap(kind, last=True)
    for hint, text in [("Servidor: nombre o dirección", "10.0.2.2" + port + folder), ("Usuario (vacío: invitado)", "prueba"),
                       ("Contraseña", "clave%s1"), ("Nombre en DOCFiles+ (opcional)", "Mi" + kind + port[1:])]:
        tap(hint)
        write(text)
    sh("input keyevent 4")
    time.sleep(1)


def host(path):
    try:
        return open(path).read()
    except OSError:
        return None


def hostwrite(path, text):
    subprocess.run(["sudo", "-u", "prueba", "tee", path], input=text, text=True, stdout=subprocess.DEVNULL, check=True)


def edit(name, text):
    """Hace lo que haría un editor: escribir en la copia de trabajo de ese archivo."""
    root = f"/data/data/{APP}/files/trabajo"
    ids = sh(f"grep -l 'remotePath=.*{name}' {root}/*/datos.properties").split()
    fresh = [i for i in ids if "retired=true" not in sh(f"cat {i}")]
    f = fresh[-1].replace("datos.properties", "contenido")
    sh(f"printf '{text}' > {f}")


@step("smb-buscar")
def _():
    home()
    tap("Barra lateral")
    tap("Añadir conexión")
    tap("Equipo de la red (SMB o FTP)")
    ok("encuentra equipos en la red", find("10.0.2.2", part=True, wait=60))


@step("smb-clave-mala")
def _():
    add("SMB", folder="/pruebas")
    tap("Contraseña") if find("Contraseña", wait=1) else None
    a = [x for x in nodes() if x.get("password") == "true"][0]
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", a["bounds"]))
    sh(f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}")
    write("mal")
    sh("input keyevent 4")
    tap("Conectar")
    ok("explica que la contraseña no vale", find("no acepta el usuario", part=True, wait=30))


@step("smb-conectar")
def _():
    hostwrite("/srv/smb/remoto.txt", "de la red")
    add("SMB", folder="/pruebas")
    shot("formulario")
    tap("Conectar")
    ok("conecta por SMB y enseña la carpeta", find("remoto.txt", wait=40))


def server(name):
    home()
    tap("Barra lateral")
    tap(name, last=True)


@step("smb-editar")
def _():
    server("MiSMB")
    tap("remoto.txt")
    ok("abre un archivo del servidor con la app recordada", find("de la red", part=True, wait=30))
    edit("remoto.txt", "editado en el movil")
    sh(f"am start -n {APP}/.MainActivity")
    ok("el cambio llega al servidor", until(lambda: host("/srv/smb/remoto.txt") == "editado en el movil", 60), str(host("/srv/smb/remoto.txt")))
    ok("sin restos en el servidor", os.listdir("/srv/smb") == ["remoto.txt"], str(os.listdir("/srv/smb")))
    # Lo cambia otro equipo mientras se edita aquí.
    time.sleep(6)
    hostwrite("/srv/smb/remoto.txt", "del ordenador")
    edit("remoto.txt", "otra vez en el movil")
    # Durante la subida se ve un nombre provisional: cuenta lo que queda al final.
    state = lambda: {f: host("/srv/smb/" + f) for f in os.listdir("/srv/smb")}
    settled = until(lambda: len(state()) == 2 and not any(f.startswith("docfiles-parte") for f in state()), 60)
    time.sleep(3)
    now = state()
    ok("un conflicto conserva las dos versiones", settled and len(now) == 2, str(now))
    ok("el original tiene lo del ordenador", now.get("remoto.txt") == "del ordenador", str(now))
    ok("la copia tiene lo del movil", any("conflicto" in f and v == "otra vez en el movil" for f, v in now.items()), str(now))
    print("       ", now)


DOCX = """import io,sys,zipfile
b=io.BytesIO(); z=zipfile.ZipFile(b,"w"); z.writestr("[Content_Types].xml","<Types/>"); z.writestr("word/document.xml",sys.argv[1]); z.close()
sys.stdout.buffer.write(b.getvalue())"""


@step("office-en-servidor")
def _():
    # Lo que dejaron otros pasos, para que lo de este se vea sin bajar.
    sh(f"rm -rf {BASE}/cifrado* {BASE}/DOCFiles-pruebas* {BASE}/dos.7z {BASE}/ver {BASE}/pos {BASE}/ruta {BASE}/nueva {BASE}/pesado*")
    make = lambda text: subprocess.run([sys.executable, "-c", DOCX, text], capture_output=True).stdout
    open("/tmp/acta.docx", "wb").write(make("primera"))
    subprocess.run("sudo -u prueba cp /tmp/acta.docx /srv/smb/acta.docx", shell=True, check=True)
    open("/tmp/acta2.docx", "wb").write(make("cambiado en Office"))
    adb("push", "/tmp/acta2.docx", "/sdcard/acta2.docx")
    # La app de prueba ocupa el lugar de Word: escribe en lo que recibe solo si es una ruta.
    sh(f"cp /sdcard/acta2.docx {BASE}/local.docx; echo antes > {BASE}/local.docx")
    pruebas()
    tap("local.docx")
    shot("con-que-abrir")
    tap("Word de prueba")
    ok("Word recibe la ruta de un archivo del móvil", find("Guardado en file:///storage/", part=True, wait=15), str([x["text"] for x in nodes()]))
    ok("y guarda en el propio archivo", sh(f"cmp /sdcard/acta2.docx {BASE}/local.docx && echo igual") == "igual")
    sh(f"rm {BASE}/local.docx")
    server("MiSMB")
    tap("acta.docx")
    ok("la segunda vez abre Word sin preguntar", find("Guardado en file:///storage/", part=True, wait=40), str([x["text"] for x in nodes()]))
    lent = lambda: sh(f"ls /sdcard/Android/media/{APP}/editar/*/acta.docx 2>/dev/null")
    ok("presta el documento a Office por su ruta", until(lambda: "acta.docx" in lent(), 40))
    path = lent().split()[0].replace("/sdcard", "/storage/emulated/0")
    told = sh(f"content query --uri content://{APP}.work{path}")
    ok("le dice la ruta real", f"_data={path}" in told, told)
    sh("input keyevent 4")
    same = lambda: subprocess.run("sudo cmp /tmp/acta2.docx /srv/smb/acta.docx", shell=True, capture_output=True).returncode == 0
    ok("lo guardado en esa copia llega al servidor", until(same, 60))
    subprocess.run("sudo rm /srv/smb/acta.docx", shell=True)


@step("copiar-movil-smb")
def _():
    server("MiSMB")
    pruebas()
    tap("carpeta", long=True)
    tap("Copiar", long=True)
    shot("menu-con-servidor")
    tap("MiSMB", last=True)
    ok("copia una carpeta al servidor", until(lambda: host("/srv/smb/carpeta/dentro/cinco.md") == "contenido cinco\n" and host("/srv/smb/carpeta/cuatro.md") == "contenido cuatro\n", 40), str(os.listdir("/srv/smb")))


@step("progreso")
def _():
    subprocess.run("sudo truncate -s 1500M /srv/smb/grande.bin; sudo truncate -s 200M /srv/smb/mediano.bin; sudo chown prueba /srv/smb/*.bin", shell=True, check=True)
    server("MiSMB")
    tap("grande.bin", long=True)
    tap("Seleccionar mediano.bin")
    tap("Copiar")
    tap("Barra lateral")
    tap("Móvil", last=True)
    tap("Download")
    tap("DOCFiles-pruebas")
    tap("destino")
    tap("Pegar: 2 elementos", long=True)
    ok("el icono enseña el avance", find("Trabajos en marcha", wait=15))
    time.sleep(3)
    shot("cuadrado")
    tap("Trabajos en marcha")
    time.sleep(2)
    shot("panel-avance")
    # Con el servidor parado el avance se detiene y se puede leer la pantalla.
    subprocess.run("sudo pkill -STOP smbd", shell=True)
    time.sleep(6)
    seen = " ".join(x["text"] for x in nodes())
    ok("el panel da porcentaje y tamaño", "%" in seen and " de " in seen, seen[:300])
    subprocess.run("sudo pkill -CONT smbd", shell=True)
    sh("input keyevent 4")
    tap("Subir una carpeta")
    ok("se puede seguir usando la app", find("carpeta", wait=5))
    tap("carpeta", long=True)
    ok("mientras copia se puede seleccionar", find("1 seleccionado", part=True, wait=5))
    sh("input keyevent 4")
    if find("Trabajos en marcha", wait=2):
        tap("Trabajos en marcha")
        subprocess.run("sudo pkill -STOP smbd", shell=True)
        time.sleep(6)
        tap("Cancelar")
        subprocess.run("sudo pkill -CONT smbd", shell=True)
        ok("al cancelar, lo que falta vuelve al icono", find("Pegar", part=True, wait=40))
    ok("cancelar no deja archivos a medias", until(lambda: not sh(f"find {BASE}/destino -name '.docfiles-parte*'"), 20))
    # Android cierra la app a mitad de copia.
    tap("Subir una carpeta")
    tap("DOCFiles-pruebas")
    tap("destino")
    tap("Pegar", part=True, long=True)
    time.sleep(5)
    ok("hay una copia a medias", sh(f"find {BASE}/destino -name '.docfiles-parte*'"))
    home()
    ok("al volver avisa de que se cortó", find("Una copia se quedó a medias"))
    shot("copia-cortada")
    tap("Aceptar")
    ok("al volver quita lo que quedó a medias", until(lambda: not sh(f"find {BASE}/destino -name '.docfiles-parte*'"), 10))
    ok("el original sigue", os.path.getsize("/srv/smb/grande.bin") == 1500 * 1024 * 1024)
    subprocess.run("sudo rm /srv/smb/*.bin", shell=True)
    sh(f"rm -f {BASE}/destino/*.bin")


@step("ftps-conectar")
def _():
    add("FTP")
    tap("Conectar")
    ok("avisa del certificado", find("Confiar y conectar", wait=30))
    shot("certificado")
    tap("Confiar y conectar")
    ok("conecta por FTP cifrado", find("Carpeta vacía", wait=40))


@step("ftp-conectar")
def _():
    hostwrite("/srv/ftp2/plano.txt", "sin cifrar")
    add("FTP", port=":2121")
    tap("Conectar")
    ok("avisa de que no cifra", find("no cifra", part=True, wait=30))
    shot("sin-cifrar")
    tap("Conectar", last=True)
    ok("conecta por FTP sin cifrar", find("plano.txt", wait=40))


@step("ftp-editar")
def _():
    server("MiFTP2121")
    tap("plano.txt")
    ok("abre un archivo del FTP", find("sin cifrar", part=True, wait=30))
    edit("plano.txt", "editado por FTP")
    sh(f"am start -n {APP}/.MainActivity")
    ok("sube aunque el FTP no deje renombrar encima", until(lambda: host("/srv/ftp2/plano.txt") == "editado por FTP", 60), str(host("/srv/ftp2/plano.txt")))
    ok("sin restos en el FTP", until(lambda: os.listdir("/srv/ftp2") == ["plano.txt"], 10), str(os.listdir("/srv/ftp2")))


@step("mover-smb-ftp")
def _():
    server("MiFTP")
    server("MiSMB")
    tap("carpeta", long=True)
    tap("Cortar", long=True)
    tap("MiFTP", last=True)
    ok("mueve una carpeta de un servidor a otro", until(
        lambda: host("/srv/ftp/carpeta/dentro/cinco.md") == "contenido cinco\n" and not os.path.exists("/srv/smb/carpeta"), 60),
       str((os.listdir("/srv/ftp"), os.listdir("/srv/smb"))))


@step("borrar-en-servidor")
def _():
    server("MiFTP")
    tap("carpeta", long=True)
    tap("Borrar")
    ok("pregunta antes de borrar", find("¿Borrar para siempre?"))
    shot("borrar-para-siempre")
    ok("no borra sin confirmar", os.path.exists("/srv/ftp/carpeta/cuatro.md"))
    tap("Borrar", last=True)
    ok("borra al confirmar", until(lambda: os.listdir("/srv/ftp") == [], 40), str(os.listdir("/srv/ftp")))


@step("servidor-apagado")
def _():
    subprocess.run(["sudo", "systemctl", "stop", "vsftpd"], check=True)
    home()
    tap("Barra lateral")
    tap("MiFTP", last=True)
    ok("avisa pronto si el servidor no está", find("No se llega a", part=True, wait=15))


@step("barra-con-servidores")
def _():
    tap("Barra lateral")


def cloud(kind, page):
    sh("echo '_ --disable-fre --no-default-browser-check --no-first-run' > /data/local/tmp/chrome-command-line")
    sh("am set-debug-app --persistent com.android.chrome")
    home()
    tap("Barra lateral")
    tap("Añadir conexión")
    tap(kind)
    shot("formulario-" + kind.replace(" ", ""))
    tap("Iniciar sesión")
    if kind == "Google Drive":
        ok("avisa de que hace falta un identificador propio", find("Sin identificador propio"))
        tap("Probar igualmente")
    chrome = until(lambda: "chrome" in sh("dumpsys activity activities | grep -m1 ResumedActivity"), 40)
    ok(f"{kind}: abre el navegador", chrome)
    time.sleep(12)
    if find("No thanks", wait=2):
        tap("No thanks")
        time.sleep(2)
    shot("acceso-" + kind.replace(" ", ""))
    seen = " ".join(x["text"] for x in nodes())
    ok(f"{kind}: llega a su página de acceso", any(p in seen.lower() for p in page), seen[:400])
    sh(f"am start -n {APP}/.MainActivity")
    tap("Cancelar", wait=20)
    ok(f"{kind}: se puede cancelar", find("Has cancelado", part=True, wait=20))
    home()
    tap("Barra lateral")
    ok(f"{kind}: cancelar no deja una conexión a medias", find(kind, wait=2) is None)


@step("google-drive")
def _():
    cloud("Google Drive", ["accounts.google.com", "sign in", "email or phone"])


@step("kdrive")
def _():
    cloud("kDrive", ["infomaniak"])


@step("tableta-apaisada")
def _():
    pruebas()
    sh("settings put system accelerometer_rotation 0; settings put system user_rotation 1")
    time.sleep(3)
    ok("sigue en su carpeta al girar", find("destino"))
    shot("apaisado")
    sh("settings put system user_rotation 0")
    time.sleep(2)


class Release(http.server.BaseHTTPRequestHandler):
    """Hace de GitHub: sirve el .json y el APK, que puede llegar mal o despacio."""
    build, bad, slow, asked = 6, "", 0, 0

    def do_GET(self):
        data = open("app-6.apk", "rb").read()
        if self.path.endswith(".json"):
            Release.asked += 1
            data = json.dumps({"plataforma": "android", "version": "1.2", "compilacion": Release.build, "commit": "abcdef1",
                               "fecha": "", "archivo": "DOCFilesPlus.apk", "tamano": len(data),
                               "sha256": hashlib.sha256(data).hexdigest()}).encode()
        elif Release.bad == "tamaño":
            data = data[:-1000]
        elif Release.bad == "huella":
            data = data[:5000] + bytes([data[5000] ^ 1]) + data[5001:]
        self.send_response(200)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        try:
            for i in range(0, len(data), 1 << 20):
                self.wfile.write(data[i:i + (1 << 20)])
                time.sleep(Release.slow)
        except OSError:
            pass

    def log_message(self, *a):
        pass


@step("actualizar")
def _():
    """La app instalada es la compilación 5 y se le ofrece la 6. Necesita los pasos smb-conectar y smb-editar."""
    version = lambda: re.search(r"versionName=(.*)", sh(f"dumpsys package {APP}"))[1]
    front = lambda: next((l for l in sh("dumpsys activity activities").splitlines() if "ResumedActivity" in l), "")
    installer = lambda: "packageinstaller" in front().lower()
    downloaded = lambda: sh(f"find /sdcard/Android/data/{APP} /data/data/{APP}/cache/compartir -name '*.apk'")

    def search():
        if find("Más opciones", wait=2) is None:
            tap("Barra lateral")
            tap("Móvil", last=True)
        tap("Más opciones")
        tap("Ajustes")
        tap("Buscar actualizaciones")

    home()
    ok("una compilación local no avisa", find("Descargar", wait=4) is None)
    search()
    ok("una compilación local lo dice", find("Es una compilación local", part=True))
    print(adb("install", "-r", "app-5.apk"))
    ok("instalada la 5", version().startswith("1.2 · compilación 5 · "), version())

    home()
    ok("sin red no molesta", find("Descargar", wait=6) is None)
    search()
    ok("a mano dice que no ha podido", find("No se ha podido comprobar", part=True, wait=20))
    shot("sin-red")
    tap("Aceptar")
    ok("Ajustes enseña la versión", find("1.2 · compilación 5", part=True))
    shot("version")

    web = http.server.ThreadingHTTPServer(("0.0.0.0", 8099), Release)
    threading.Thread(target=web.serve_forever, daemon=True).start()
    Release.build = 5
    home()
    ok("con la misma no avisa", find("Descargar", wait=5) is None and Release.asked > 0)
    search()
    ok("a mano dice que es la última", find("Ya tienes la última", part=True))

    Release.build = 6
    home()
    ok("avisa de la nueva", find("Compilación 6 disponible"))
    shot("aviso")
    asked = Release.asked
    sh("input keyevent 3")
    sh(f"am start -n {APP}/.MainActivity")
    time.sleep(3)
    ok("no pregunta más de una vez cada 5 minutos", Release.asked == asked, str(Release.asked - asked))
    tap("Ocultar hasta la siguiente compilación")
    home()
    ok("la X la oculta", find("Descargar", wait=5) is None)
    search()
    ok("a mano sale aunque esté oculta", find("Compilación 6 disponible"))
    shot("a-mano")
    sh(f"appops set {APP} REQUEST_INSTALL_PACKAGES default")
    tap("Descargar")
    time.sleep(2)
    ok("la primera vez abre el permiso", "settings" in front().lower(), front())
    shot("permiso")
    tap("Allow from this source", part=True)
    sh("input keyevent 4")
    ok("al volver lo explica", find("vuelve a pulsar", part=True), front())
    shot("vuelve-a-pulsar")

    for bad, words in [("huella", "no es lo publicado"), ("tamaño", "no ha llegado entera")]:
        Release.bad = bad
        tap("Descargar")
        ok(f"rechaza el APK con mal {bad}", find(words, part=True, wait=40) and not installer(), front())
        shot("mal-" + bad)
        ok(f"no se queda el APK con mal {bad}", not downloaded(), downloaded())
    Release.bad = ""

    Release.slow = 1
    tap("Descargar")
    ok("enseña el avance", find("Descargando", part=True, wait=15))
    shot("avance")
    tap("Cancelar la descarga")
    ok("se puede cancelar", find("Descargando", part=True, wait=2) is None)
    ok("cancelar no deja nada", until(lambda: not downloaded(), 10), downloaded())

    # Con una copia en marcha, el instalador espera.
    subprocess.run("sudo truncate -s 1500M /srv/smb/grande.bin; sudo chown prueba /srv/smb/grande.bin", shell=True, check=True)
    Release.slow = 0
    server("MiSMB")
    tap("grande.bin", long=True)
    tap("Copiar")
    tap("Barra lateral")
    tap("Móvil", last=True)
    tap("Download")
    tap("DOCFiles-pruebas")
    tap("destino")
    tap("Pegar", part=True, long=True)
    time.sleep(2)
    subprocess.run("sudo pkill -STOP smbd", shell=True)
    time.sleep(4)
    search()
    tap("Descargar")
    ok("con una copia en marcha espera", find("Se instalará al acabar", part=True, wait=40) and not installer(), front())
    shot("espera-a-la-copia")
    tap("Trabajos en marcha")
    tap("Cancelar", last=True)
    subprocess.run("sudo pkill -CONT smbd", shell=True)
    ok("al acabar la copia abre el instalador", until(installer, 40), front())
    shot("instalador")
    tap("Cancel")
    ok("si se cancela, sigue pudiéndose instalar", find("Instalar"))
    subprocess.run("sudo rm /srv/smb/grande.bin", shell=True)
    sh(f"rm -f {BASE}/destino/*.bin")

    # Con un cambio sin subir, pregunta.
    server("MiSMB")
    tap("remoto.txt")
    time.sleep(4)
    subprocess.run("sudo systemctl stop smbd", shell=True)
    edit("remoto.txt", "sin subir aun")
    sh(f"am start -n {APP}/.MainActivity")
    time.sleep(6)
    if find("Instalar", wait=2) is None:
        search()
        tap("Descargar")
    else:
        tap("Instalar")
    ok("avisa de los cambios sin subir", find("Hay cambios sin subir", wait=40))
    shot("sin-subir")
    tap("Actualizar ya")
    ok("abre el instalador", until(installer, 20), front())
    tap("Update")
    ok("queda instalada la 6", until(lambda: version().startswith("1.2 · compilación 6"), 60), version())
    subprocess.run("sudo systemctl start smbd", shell=True)
    tap("Open", wait=60)
    time.sleep(3)
    ok("se abre actualizada", APP in front(), front())
    ok("tras actualizar ya no avisa", find("Descargar", wait=5) is None)
    ok("el cambio pendiente se sube después", until(lambda: host("/srv/smb/remoto.txt") == "sin subir aun", 90), str(host("/srv/smb/remoto.txt")))
    ok("no se queda el APK", until(lambda: not downloaded(), 10), downloaded())


left = sh(f"find {BASE} -name '.docfiles-parte*'")
ok("no deja restos", not left, left)
log = adb("logcat", "-d", "-b", "main,crash,system")
open(f"{OUT}/logcat.txt", "w").write(log)
crash = [l for l in log.splitlines() if "FATAL EXCEPTION" in l and "UiAutomation" not in l or f"ANR in {APP}" in l or f"Process: {APP}" in l]
ok("sin cierres inesperados", not crash, "\n".join(crash[:40]))
print("memoria:", next((l for l in sh(f"dumpsys meminfo {APP}").splitlines() if "TOTAL PSS" in l or "TOTAL:" in l), "?").strip())
print(f"\n{len(failed)} fallos")
sys.exit(bool(failed))
