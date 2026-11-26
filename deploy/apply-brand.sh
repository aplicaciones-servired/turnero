#!/usr/bin/env bash
set -euo pipefail

brand="${1:?Uso: apply-brand.sh SERVIRED|MULTIRED [raiz] [--check]}"
root="${2:-.}"
mode="${3:-apply}"

case "$brand" in
  SERVIRED) from=multired; to=servired ;;
  MULTIRED) from=servired; to=multired ;;
  *) echo "Marca invalida: $brand (usa SERVIRED o MULTIRED)"; exit 2 ;;
esac

from_upper=$(printf '%s' "$from" | tr '[:lower:]' '[:upper:]')
to_upper=$(printf '%s' "$to" | tr '[:lower:]' '[:upper:]')
from_title=$(printf '%s' "$from" | sed 's/^./\U&/')
to_title=$(printf '%s' "$to" | sed 's/^./\U&/')

cd "$root"

count=0
while IFS= read -r -d '' file; do
  count=$((count + 1))
  if [ "$mode" = "--check" ]; then
    echo "Pendiente: $file"
  else
    sed -i \
      -e "s/${from_upper}/${to_upper}/g" \
      -e "s/${from_title}/${to_title}/g" \
      -e "s/${from}/${to}/g" \
      "$file"
    echo "Actualizado: $file"
  fi
done < <(grep -rlIZ -e "$from_upper" -e "$from_title" -e "$from" . \
  --exclude-dir=.git \
  --exclude-dir=node_modules \
  --exclude-dir=dist \
  --exclude-dir=build \
  --exclude-dir=.gradle \
  --exclude=Jenkinsfile \
  --exclude=apply-brand.sh 2>/dev/null || true)

if [ "$mode" = "--check" ] && [ "$count" -gt 0 ]; then
  echo "Faltan $count archivo(s) con la marca $from."
  exit 1
fi

if [ "$mode" = "--check" ]; then
  echo "Marca $brand verificada: $count archivo(s) pendiente(s)."
else
  echo "Marca $brand aplicada: $count archivo(s) actualizado(s)."
fi
