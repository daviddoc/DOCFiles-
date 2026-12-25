# DOCFiles+

Gestor de archivos para Android con SMB, FTP y OneDrive. Su requisito principal es que ningún cambio se pierda sin aviso.

**Estado: fase 0.1, prueba de conexión.** Todavía no es un gestor de archivos ni sirve para editar.

## Qué hace la 0.1

- Inicia sesión en OneDrive desde el navegador, con Rclone integrado en la app.
- Muestra las carpetas.
- Descarga un archivo para comprobar la lectura y borra la copia al terminar.
- Sube un archivo generado a `DOCFiles-pruebas`, lo descarga y comprueba que es idéntico.
- Muestra el tamaño del APK y la memoria en uso.

## Estructura

| Carpeta | Contenido |
|---|---|
| `engine/` | Puente en Go con Rclone 1.76.1: almacenamiento local, OneDrive, SMB y FTP |
| `app/` | App en Kotlin, sin bibliotecas añadidas |

SMB y FTP van en el motor para medir el tamaño real, pero aún no aparecen en la app.

## Compilar

En GitHub: **Actions → Compilar APK → Run workflow**. No se compila al subir cambios.

El APK es solo para ARM64 y Android 10 o posterior. Lleva una firma de pruebas que cambia en cada compilación, así que hay que desinstalar la versión anterior.

## Privacidad

- La sesión se guarda solo en el dispositivo, cifrada, y queda fuera de las copias de seguridad.
- La app habla directamente con Microsoft. No tiene servidores propios ni estadísticas.
- Usa el identificador que Rclone comparte entre sus usuarios. Una organización puede bloquearlo.

## Licencia

MIT. Rclone conserva su propia licencia MIT, incluida en `THIRD_PARTY.txt`.
