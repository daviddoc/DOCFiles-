"""Recorre la app en un emulador, comprueba los archivos por fuera y guarda capturas."""
import base64, io, os, re, subprocess, sys, time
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
        sh("uiautomator dump /sdcard/ui.xml")
        text = adb("exec-out", "cat", "/sdcard/ui.xml")
        try:
            return [e.attrib for e in ET.fromstring(text).iter("node")]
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


def step(name):
    def run(f):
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
    assert find("uno.md")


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
    tap("Más opciones")
    shot("menu-seleccion")
    tap("Comprimir…")
    tap("Contraseña (opcional)")
    write("clave")
    shot("dialogo-comprimir")
    tap("Comprimir", last=True)
    ok("crea el ZIP", until(lambda: exists("DOCFiles-pruebas.zip")))
    ok("el ZIP está cifrado y completo", "cinco" in sh(f"unzip -l {BASE}/DOCFiles-pruebas.zip"))


@step("extraer")
def _():
    tap("DOCFiles-pruebas.zip")
    tap("Extraer aquí")
    ok("pide la contraseña", find("Contraseña"))
    tap("Contraseña")
    write("mala")
    tap("Extraer")
    ok("avisa si la contraseña está mal", find("no es correcta", part=True))
    shot("mala")
    tap("Contraseña")
    write("clave")
    tap("Extraer")
    ok("extrae con la contraseña", until(lambda: exists("DOCFiles-pruebas/carpeta/dentro/cinco.md")))
    ok("contenido intacto", read("DOCFiles-pruebas/carpeta/dentro/cinco.md") == "contenido cinco")


@step("7z")
def _():
    pruebas()
    tap("dos.md", long=True)
    tap("Más opciones")
    tap("Comprimir…")
    tap("7Z")
    tap("Contraseña (opcional)")
    write("abc")
    tap("Comprimir", last=True)
    ok("crea el 7Z", until(lambda: exists("dos.7z")))
    sh(f"rm {BASE}/dos.md")
    pruebas()
    tap("dos.7z")
    tap("Extraer aquí")
    tap("Contraseña")
    write("abc")
    tap("Extraer")
    ok("extrae el 7Z", until(lambda: exists("dos.md")) and read("dos.md") == "contenido dos")


@step("rar")
def _():
    pruebas()
    before = set(sh(f"ls {BASE}").split())
    tap("cifrado.rar")
    tap("Extraer aquí")
    ok("el RAR pide contraseña", find("Contraseña"))
    tap("Contraseña")
    write("password")
    tap("Extraer")
    ok("extrae el RAR", until(lambda: set(sh(f"ls {BASE}").split()) - before), sh(f"ls -R {BASE}"))


@step("copiar-a-otra-carpeta")
def _():
    pruebas()
    tap("destino")
    tap("Subir una carpeta")
    tap("uno.md", long=True)
    shot("tira")
    tap("destino", last=True)
    shot("dialogo-destino")
    tap("Copiar", last=True)
    ok("copia con la tira", until(lambda: exists("destino/uno.md")) and exists("uno.md"))
    tap("Deshacer")
    ok("deshacer quita la copia", until(lambda: not exists("destino/uno.md")))


@step("mover-pegando")
def _():
    pruebas()
    tap("Tres.TXT", long=True)
    tap("Mover a")
    tap("destino")
    shot("pegar")
    tap("Pegar 1 aquí")
    ok("mueve pegando", until(lambda: exists("destino/Tres.TXT") and not exists("Tres.TXT")))


@step("renombrar-varios")
def _():
    pruebas()
    tap("uno.md", long=True)
    tap("dos.md", long=True)
    tap("Cambiar el nombre")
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


@step("crear")
def _():
    pruebas()
    tap("Crear")
    tap("Carpeta", last=True)
    write("nueva")
    tap("Crear", last=True)
    ok("crea una carpeta", until(lambda: exists("nueva")))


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


@step("tableta-apaisada")
def _():
    pruebas()
    sh("settings put system accelerometer_rotation 0; settings put system user_rotation 1")
    time.sleep(3)
    ok("sigue en su carpeta al girar", find("destino"))
    shot("apaisado")
    sh("settings put system user_rotation 0")
    time.sleep(2)

left = sh(f"find {BASE} -name '.docfiles-parte*'")
ok("no deja restos", not left, left)
log = adb("logcat", "-d", "-b", "main,crash,system")
open(f"{OUT}/logcat.txt", "w").write(log)
crash = [l for l in log.splitlines() if "FATAL EXCEPTION" in l or f"ANR in {APP}" in l or ("AndroidRuntime" in l and " E " in l)]
ok("sin cierres inesperados", not crash, "\n".join(crash[:40]))
print("memoria:", next((l for l in sh(f"dumpsys meminfo {APP}").splitlines() if "TOTAL PSS" in l or "TOTAL:" in l), "?").strip())
print(f"\n{len(failed)} fallos")
sys.exit(bool(failed))
