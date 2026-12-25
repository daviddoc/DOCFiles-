# DOCFiles+

Gestor de archivos para Android con SMB, FTP y OneDrive. Su requisito principal es que ningún cambio se pierda sin aviso.

**Estado: 1.0, OneDrive.** Es reciente: pruébala antes con archivos de los que tengas copia. El almacenamiento del móvil, SMB y FTP llegan en las siguientes entregas.

## Qué hace

- Tocar el icono selecciona; tocar el nombre abre.
- Pestañas que se cambian deslizando, favoritos, historial y elementos fijados arriba.
- Al seleccionar, una tira copia o mueve a otra pestaña, a una carpeta reciente o a un favorito.
- Filtra al escribir y, con Intro, busca en las subcarpetas.
- Crea, copia, mueve, cambia el nombre y borra. Nunca sobrescribe: si hay algo con el mismo nombre, pregunta.
- Edita con cualquier app, también Word, Excel y PowerPoint actuales, y recuerda cuál usas para cada tipo.
- Accesos a archivos y carpetas en la pantalla de inicio de Android.

Se abren solo para leer las imágenes, el audio, los vídeos, los comprimidos, HTML y los formatos antiguos de Office. OneDrive puede cambiar estos dos últimos al recibirlos, y no hay forma segura de comprobarlos.

Lo borrado va a la papelera de OneDrive.

## Cómo protege los cambios

1. El editor trabaja sobre una copia permanente, nunca sobre un temporal.
2. El cambio se anota en disco antes de subirlo.
3. Justo antes de subir, se compara la huella del original con la que tenía al abrirlo.
4. Tras subir, se comprueba que la huella en OneDrive es la de lo enviado. En Office, que OneDrive retoca, se compara el contenido del documento.
5. No se puede mover, renombrar ni borrar algo que tenga cambios sin subir.
6. Las copias ya subidas se borran del móvil tras 7 días sin uso. Las que tienen cambios, nunca.

Desinstalar la app o borrar sus datos sí elimina lo que no se haya subido.

## Estructura

| Carpeta | Contenido |
|---|---|
| `engine/` | Puente en Go con Rclone 1.76.1: almacenamiento local, OneDrive, SMB y FTP |
| `app/` | App en Kotlin, sin bibliotecas añadidas |
| `tests/` | Pruebas de las subidas con cortes simulados en cada paso |

SMB y FTP van en el motor para medir el tamaño real, pero aún no aparecen en la app.

## Compilar

En GitHub: **Actions → Compilar APK → Run workflow**. No se compila al subir cambios.

Cada compilación correcta reemplaza a la anterior en la publicación [`ultima`](../../releases/tag/ultima). El APK es para ARM64 y Android 10 o posterior, y se instala encima de la versión anterior porque la firma es siempre la misma.

La clave de firma está en el repositorio, así que la firma no demuestra quién hizo un APK. Descárgalo solo desde esta página.

## Privacidad

- La sesión se guarda solo en el dispositivo, cifrada, y queda fuera de las copias de seguridad.
- La app habla directamente con Microsoft. No tiene servidores propios ni estadísticas.
- Usa el identificador que Rclone comparte entre sus usuarios. Una organización puede bloquearlo.

## Licencia

MIT. Rclone conserva su propia licencia MIT, incluida en `THIRD_PARTY.txt`.
