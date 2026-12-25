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

Cada compilación correcta reemplaza a la anterior en la publicación [`ultima`](../../releases/tag/ultima). El APK es para ARM64 y Android 10 o posterior, y se instala encima de la versión anterior porque la firma es siempre la misma.

La clave de firma está en el repositorio, así que la firma no demuestra quién hizo un APK. Descárgalo solo desde esta página.

## Privacidad

- La sesión se guarda solo en el dispositivo, cifrada, y queda fuera de las copias de seguridad.
- La app habla directamente con Microsoft. No tiene servidores propios ni estadísticas.
- Usa el identificador que Rclone comparte entre sus usuarios. Una organización puede bloquearlo.

## Licencia

MIT. Rclone conserva su propia licencia MIT, incluida en `THIRD_PARTY.txt`.
