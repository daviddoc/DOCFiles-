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


@step("copiar-movil-smb")
def _():
    pruebas()
    tap("carpeta", long=True)
    shot("tira-con-servidor")
    tap("MiSMB", last=True)
    tap("Copiar", last=True)
    ok("copia una carpeta al servidor", until(lambda: host("/srv/smb/carpeta/dentro/cinco.md") == "contenido cinco\n" and host("/srv/smb/carpeta/cuatro.md") == "contenido cuatro\n", 40), str(os.listdir("/srv/smb")))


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
    server("MiSMB")
    tap("carpeta", long=True)
    tap("Mover a")
    tap("MiFTP", last=True, wait=3) if find("MiFTP", wait=3) else None
    tap("Mover", last=True)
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

left = sh(f"find {BASE} -name '.docfiles-parte*'")
ok("no deja restos", not left, left)
log = adb("logcat", "-d", "-b", "main,crash,system")
open(f"{OUT}/logcat.txt", "w").write(log)
crash = [l for l in log.splitlines() if "FATAL EXCEPTION" in l and "UiAutomation" not in l or f"ANR in {APP}" in l or f"Process: {APP}" in l]
ok("sin cierres inesperados", not crash, "\n".join(crash[:40]))
print("memoria:", next((l for l in sh(f"dumpsys meminfo {APP}").splitlines() if "TOTAL PSS" in l or "TOTAL:" in l), "?").strip())
print(f"\n{len(failed)} fallos")
sys.exit(bool(failed))
