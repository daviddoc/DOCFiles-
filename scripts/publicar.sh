#!/usr/bin/env bash
# Publica el APK en la release única «ultima»: sustituye el archivo y su .json, sin acumular versiones.
#
#   scripts/publicar.sh <apk> <version>
#
# La app lee el .json para saber si hay una compilación más nueva. Necesita GH_TOKEN con permiso de escritura.
set -euo pipefail
archivo="$1"; version="$2"
nombre="$(basename "$archivo")"
commit="${GITHUB_SHA:0:7}"
json="$(dirname "$archivo")/DOCFilesPlus-android.json"
cat > "$json" <<FIN
{
  "plataforma": "android",
  "version": "$version",
  "compilacion": $GITHUB_RUN_NUMBER,
  "commit": "$commit",
  "fecha": "$(date -u +%Y-%m-%dT%H:%M:%SZ)",
  "archivo": "$nombre",
  "tamano": $(wc -c < "$archivo" | tr -d ' '),
  "sha256": "$(sha256sum "$archivo" | cut -d' ' -f1)"
}
FIN
cat "$json"

titulo="DOCFiles+ $version · compilación $GITHUB_RUN_NUMBER"
notas="APK para Android 10 o posterior (ARM64). Compilación $GITHUB_RUN_NUMBER, $GITHUB_SHA. Se sustituye en cada compilación, y la app comprueba aquí si hay una nueva."
export GH_REPO="$GITHUB_REPOSITORY"
if ! gh release view ultima >/dev/null 2>&1; then
  gh release create ultima --target "$GITHUB_SHA" --title "$titulo" --notes "$notas" --latest || sleep 5
fi
# El .json va el último: así nunca anuncia un APK que aún no está.
gh release upload ultima "$archivo" --clobber
gh release upload ultima "$json" --clobber
gh release edit ultima --title "$titulo" --notes "$notas"
# La etiqueta señala el código de lo publicado. Si no se puede mover, el APK ya está bien publicado.
gh api -X PATCH "repos/$GITHUB_REPOSITORY/git/refs/tags/ultima" -f sha="$GITHUB_SHA" -F force=true >/dev/null || echo "No se ha movido la etiqueta"
