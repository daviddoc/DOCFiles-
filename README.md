# DOCFiles+

Gestor de archivos para Android con SMB, FTP y OneDrive. Su requisito principal es que ningún cambio se pierda sin aviso.

**Estado: 1.2, OneDrive, Google Drive, kDrive, SMB, FTP y almacenamiento del dispositivo.** Es reciente: pruébala antes con archivos de los que tengas copia.

## Qué hace

- Tocar el icono selecciona; tocar el nombre abre.
- Pestañas que se cambian deslizando, favoritos, historial y elementos fijados arriba.
- Copiar y cortar llevan lo seleccionado al icono de la cabecera, desde donde se pega de uno en uno o todo a la vez. Con pulsación larga se elige la carpeta de destino.
- Copiar, comprimir y extraer enseñan su avance en ese icono: porcentaje, velocidad y cancelar.
- Tirar de la lista hacia abajo la actualiza.
- Vistas detallada, lista e iconos con miniaturas (imágenes, vídeos, audio, PDF y APK del dispositivo). Cada carpeta recuerda la suya.
- Ordena por nombre, fecha, tamaño o tipo y agrupa por día: hoy, ayer, la semana pasada, el mes pasado…
- Filtra al escribir y, con Intro, busca en las subcarpetas. Entiende los mismos datos que DOCFiles: `:hoy`, `:7d`, `:2026-11`, `:foto`, `>10mb`, `<500kb`, `informes/`. Se combinan con el nombre: `acta :doc :2026`.
- Busca en la red equipos con SMB o FTP. En FTP usa la conexión cifrada si el servidor la ofrece y, si no, avisa.
- Copia y mueve entre el móvil, sus tarjetas, OneDrive y los servidores. Al mover, el original solo se quita cuando la copia está comprobada.
- Crea al escribir el nombre: `acta.docx`, `carpeta/` o `uno/dos/tres.md`, con las carpetas que falten. Word, Excel, PowerPoint, HTML y JSON salen listos para abrirse.
- Copia, mueve, cambia el nombre y borra. Nunca sobrescribe: si hay algo con el mismo nombre, pregunta.
- Edita con cualquier app, también Word, Excel y PowerPoint actuales, y recuerda cuál usas para cada tipo.
- Vista previa sin salir de la app: fotos, PDF, Word, Excel, PowerPoint, Markdown, texto, código, audio y vídeo.
- Entra en los ZIP, 7Z, RAR, TAR y TAR.GZ como si fueran carpetas, para ver lo que hay o sacar solo una parte.
- Pausa y sigue las copias. Lo que va por la red se para al acabar el archivo en curso.
- Deshace lo último copiado, movido, renombrado o creado, también desde el menú ⋮. Una copia en SMB o FTP, solo en el momento.
- Crea un archivo con el texto o la imagen del portapapeles.
- Comprime en ZIP y 7Z, con contraseña si quieres, y extrae también RAR, TAR y TAR.GZ.
- Cambia muchos nombres de una vez y enseña antes cómo quedarán.
- Aplicaciones: abrir, desinstalar y guardar o compartir su APK.
- Accesos a archivos y carpetas en la pantalla de inicio de Android.

En OneDrive se abren solo para leer las imágenes, el audio, los vídeos, los comprimidos, HTML y los formatos antiguos de Office. OneDrive puede cambiar estos dos últimos al recibirlos, y no hay forma segura de comprobarlos.

Lo borrado de una nube va a la papelera de esa nube. Lo borrado del dispositivo se guarda 30 días en la papelera de la app, una carpeta oculta del mismo almacenamiento. SMB y FTP no tienen papelera: ahí pregunta antes de borrar.

## Cómo protege los cambios

1. El editor trabaja sobre una copia permanente, nunca sobre un temporal.
2. El cambio se anota en disco antes de subirlo.
3. Justo antes de subir, se compara la huella del original con la que tenía al abrirlo.
4. Tras subir, se comprueba que la huella en el destino es la de lo enviado. En Office, que OneDrive retoca, se compara el contenido del documento.
   En SMB y FTP, que no dan huellas, se sube con un nombre provisional, se relee entero y solo entonces sustituye al original.
5. No se puede mover, renombrar ni borrar algo que tenga cambios sin subir.
6. Las copias ya subidas se borran del móvil tras 7 días sin uso. Las que tienen cambios, nunca.

Los documentos propios de Google no son archivos: se abren en su app. Fuera de Google Drive se copian convertidos a Word, Excel o PowerPoint, y no se pueden mover.

Las apps de Microsoft tratan como de solo lectura lo que reciben como `content://`, así que se les da la ruta del archivo (`file://`). Por eso los documentos de Word, Excel y PowerPoint de una nube o un servidor se prestan en una copia dentro de `Android/media/es.doc.docfilesplus`. Mientras está ahí, la pueden leer otras apps con permiso de almacenamiento. Se retira al día siguiente de subirse.

Desinstalar la app o borrar sus datos sí elimina lo que no se haya subido.

## Estructura

| Carpeta | Contenido |
|---|---|
| `engine/` | Puente en Go con Rclone 1.76.1: almacenamiento local, OneDrive, Google Drive, kDrive, SMB y FTP |
| `app/` | App en Kotlin. Solo añade bibliotecas para los comprimidos |
| `tests/` | Pruebas de subidas y copias con cortes simulados, y recorrido por la app en un emulador |

## Compilar

En GitHub: **Actions → Compilar APK → Run workflow**. No se compila al subir cambios.

Cada compilación correcta reemplaza a la anterior en la publicación [`ultima`](../../releases/tag/ultima), con `scripts/publicar.sh`: sube `DOCFilesPlus.apk` y, después, `DOCFilesPlus-android.json`, que dice su número de compilación, tamaño y SHA-256. No se acumulan versiones. El repositorio tiene que ser público para que la app pueda leerlo. El APK es para ARM64 y Android 10 o posterior, y se instala encima de la versión anterior porque la firma es siempre la misma.

La clave de firma está en el repositorio, así que la firma no demuestra quién hizo un APK. Descárgalo solo desde esta página.

## Actualizar

- **Versión instalada:** en Ajustes, junto a «Buscar actualizaciones»: `1.2 · compilación 13 · 5615d2a`. Una «compilación local» no se actualiza nunca.
- **Aviso:** al abrir la app, como mucho cada 5 minutos, se lee el `.json`. Si hay una compilación mayor, sale una franja sobre la lista. La X la oculta hasta la siguiente. Si no hay red, no se dice nada.
- **Descargar:** baja el APK, comprueba tamaño y SHA-256 y abre el instalador de Android, que pide confirmarlo. La primera vez hay que permitir que DOCFiles+ instale apps y volver a pulsar «Descargar».
- Con una copia en marcha, el instalador espera a que acabe. Si hay cambios sin subir, avisa antes; no se pierden.
- También se puede descargar en el navegador, desde «Buscar actualizaciones».

La huella viene de la misma página que el APK: detecta descargas dañadas, no a quien pudiera cambiar la publicación.

## Privacidad

- Al abrirse consulta en GitHub si hay una compilación nueva. No envía ningún dato tuyo.
- Los permisos de archivos y de ver las aplicaciones instaladas se usan solo dentro de la app.
- La sesión y las contraseñas de los servidores se guardan solo en el dispositivo, cifradas, y quedan fuera de las copias de seguridad.
- La app habla directamente con cada servicio. No tiene servidores propios ni estadísticas.
- Usa el identificador que Rclone comparte entre sus usuarios. Una organización puede bloquearlo.

## Licencia

MIT. Rclone y las demás bibliotecas conservan sus licencias, incluidas en `THIRD_PARTY.txt`.
