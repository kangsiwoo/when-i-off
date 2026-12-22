#!/usr/bin/env bash
# systemd 사용자 유닛 설치. **서버에서** 돈다. 유닛은 릴리스마다 달라질 수 있어서, 전환하거나 되돌릴 때마다
# 그 릴리스의 것을 깐다. 유닛은 %h/when-i-off를 가리킨다 — WIO_HOME을 바꿨으면 그 경로로 치환한다.
set -euo pipefail

src="${1:?usage: install-units.sh <units dir> [unit...]}"
shift
home="${WIO_HOME:-$HOME/when-i-off}"
dst="$HOME/.config/systemd/user"
mkdir -p "$dst"
units=("$@")
if [[ ${#units[@]} -eq 0 ]]; then for path in "$src"/wio-*; do units+=("$(basename "$path")"); done; fi
for unit in "${units[@]}"; do
  sed "s#%h/when-i-off#$home#g" "$src/$unit" >"$dst/.$unit.new"
  chmod 644 "$dst/.$unit.new"
  mv "$dst/.$unit.new" "$dst/$unit"
done
systemctl --user daemon-reload
