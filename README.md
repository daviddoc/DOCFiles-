# DOCFiles+

Gestor de archivos para Android con SMB, FTP y OneDrive. Su requisito principal es que ningún cambio se pierda sin aviso.

**Estado: fase 0.2, prueba de subidas seguras.** Todavía no es un gestor de archivos.

## Qué hace la 0.2

- Conecta con OneDrive, con Rclone integrado en la app.
- Abre archivos de `DOCFiles-pruebas` con el editor que elijas. El resto de carpetas es de solo lectura hasta superar esta fase.
- Sube cada guardado y comprueba el resultado antes de marcarlo como «Subido».
- Reanuda lo pendiente al volver la red, al reabrir la app y tras reiniciar.
- Si el original cambió mientras editabas, conserva las dos versiones. La copia lleva la fecha y el nombre del dispositivo.

Los archivos de Office y HTML aún no se editan, porque OneDrive puede modificarlos al recibirlos.

## Cómo protege los cambios

1. El editor trabaja sobre una copia permanente, nunca sobre un temporal.
2. El cambio se anota en disco antes de subirlo.
3. Justo antes de subir, se compara la huella del original con la que tenía al abrirlo.
4. Tras subir, se comprueba que la huella en OneDrive es la de lo enviado.
5. Las copias ya subidas se borran del móvil tras 7 días sin uso. Las que tienen cambios, nunca.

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
