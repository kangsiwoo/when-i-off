#!/usr/bin/env bash
# 올라온 릴리스로 전환한다. **서버에서** 돈다 — deploy.sh release가 systemd-run으로 부른다.
# 새 릴리스가 뜨지 않으면 직전 릴리스로 되돌리고 실패로 끝난다.
set -euo pipefail

id="${1:?usage: activate.sh <release id> [keep]}"
keep="${2:-5}"
h=~/when-i-off
cd "$h"
bash "releases/$id/ops/homeserver/setup.sh" "releases/$id/ops/homeserver/units"
(cd "releases/$id/analytics" && UV_CACHE_DIR="$h/.uv-cache" UV_PYTHON_DOWNLOADS=never "$h/bin/uv" sync --quiet --locked --no-dev --python /usr/bin/python3)
previous="$(readlink current 2>/dev/null || true)"

# 유닛도 함께 바꾼다. 새 유닛이 문제였다면 코드만 되돌려서는 살아나지 않는다.
switch() {
  bash "releases/$id/ops/homeserver/install-units.sh" "$1/ops/homeserver/units"
  ln -sfn "$1" current.new && mv -T current.new current
  systemctl --user restart wio-backend.service wio-web.service
}
healthy() {
  for _ in $(seq 1 60); do
    if [[ "$(curl -fsS -m 3 http://127.0.0.1:8090/healthz 2>/dev/null)" == *'"UP"'* ]]; then return 0; fi
    sleep 2
  done
  return 1
}

# 새 버전이 스키마를 바꿀 수 있으니 전환 직전 상태를 남긴다 (정기 백업과 따로, 최근 5개)
if [[ -n "$previous" ]]; then
  LD_LIBRARY_PATH="$h/pg/current/usr/lib/x86_64-linux-gnu" "$h/pg/current/usr/lib/postgresql/16/bin/pg_dump" \
    -h "$h/run" -U wio -d when_i_off -Fc --no-owner -f "backups/before-release-$id.dump"
  dumps=(backups/before-release-*.dump) # 이름에 시각이 있어 오래된 것부터 온다
  for ((i = 0; i < ${#dumps[@]} - 5; i++)); do rm -f -- "${dumps[i]}"; done
fi

switch "releases/$id"
if ! healthy; then
  echo "새 릴리스가 뜨지 않는다. 최근 로그:" >&2
  journalctl --user -u wio-backend.service -n 40 --no-pager -o cat >&2 || true
  if [[ -n "$previous" ]]; then
    switch "$previous"
    if healthy; then echo "직전 릴리스로 되돌렸다: $previous" >&2; else echo "직전 릴리스도 뜨지 않는다: $previous" >&2; fi
  fi
  exit 1
fi
systemctl --user enable -q wio-backend.service wio-web.service
systemctl --user enable -q --now wio-analytics-nightly.timer wio-analytics-recommend.timer wio-backup.timer
# 지금 것과 직전 것은 항상 남긴다
ls -1 releases | sort -r | tail -n +"$((keep + 1))" | while IFS= read -r old; do
  [[ "releases/$old" == "releases/$id" || "releases/$old" == "$previous" ]] || rm -rf -- "releases/${old:?}"
done
echo "live: $id"
