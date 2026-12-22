#!/usr/bin/env bash
# 상시 서버 배포 (#116). **개발 머신에서** 돈다. 순서와 설명은 ops/homeserver/README.md.
#
#   export WIO_DEPLOY_HOST=user@host
#   deploy.sh setup            서버 준비 (Postgres·JRE·uv·서비스 등록). 다시 돌려도 안전
#   deploy.sh keys <.env>      외부 API 키만 서버 env로 옮긴다 (값은 출력하지 않는다)
#   deploy.sh restore <dump>   pg_dump -Fc 파일로 DB를 덮어쓴다. 이미 데이터가 있으면 --force가 필요하다
#   deploy.sh release          빌드 → 전송 → 전환 → 확인. 안 뜨면 직전 릴리스로 되돌린다
#   deploy.sh status           서비스·타이머·최근 수집
#
# 비밀 값은 이 스크립트·인자·로그에 싣지 않는다.
set -euo pipefail

repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
host="${WIO_DEPLOY_HOST:?WIO_DEPLOY_HOST=user@host 를 준다}"
keep_releases=5
log() { printf '==> %s\n' "$*"; }
die() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }
# 원격은 서버의 기본 위치(~/when-i-off)를 쓴다.
remote() { ssh -o BatchMode=yes -o ConnectTimeout=10 "$host" "$@"; }

cmd_setup() {
  log "서버 준비"
  remote 'mkdir -p ~/when-i-off/.incoming'
  rsync -a --delete "$repo/ops/homeserver/" "$host:when-i-off/.incoming/homeserver/"
  remote 'bash ~/when-i-off/.incoming/homeserver/setup.sh ~/when-i-off/.incoming/homeserver/units'
}

cmd_keys() {
  local file="${1:?usage: deploy.sh keys <.env>}"
  [[ -f "$file" ]] || die "파일이 없다: $file"
  # 아래 네 이름만 옮긴다. 같은 이름이 여러 번 나오면 마지막 줄(셸에서 source했을 때와 같다).
  # 빈 값은 건너뛴다. 값은 표준 입력으로만 흐른다.
  awk -F= '
    /^[[:space:]]*(export[[:space:]]+)?(TAGO_BUS_API|REALTIME_TREFFIC_LIGHT_API|KAKAO_REST_API_KEY|ODSAY_API_KEY)=/ {
      name = $1; sub(/^[[:space:]]*(export[[:space:]]+)?/, "", name)
      value = substr($0, index($0, "=") + 1); sub(/[[:space:]]+$/, "", value)
      if (value ~ /^".*"$/ || value ~ /^\047.*\047$/) value = substr(value, 2, length(value) - 2)
      last[name] = value
    }
    END { for (n in last) if (last[n] != "") print n "=" last[n] }
  ' "$file" | remote '
    set -eu; umask 077; env=~/when-i-off/env; new=$(mktemp ~/when-i-off/.env.XXXXXX); incoming=$(cat)
    names=$(printf "%s\n" "$incoming" | cut -d= -f1)
    grep -vE "^($(printf "%s" "$names" | paste -sd"|" -))=" "$env" >"$new" || true
    printf "%s\n" "$incoming" >>"$new"; mv "$new" "$env"
    echo "keys: $(printf "%s" "$names" | paste -sd" " -)"'
  if remote 'systemctl --user is-active -q wio-backend.service'; then remote 'systemctl --user restart wio-backend.service'; fi
}

cmd_restore() {
  local file="${1:?usage: deploy.sh restore <dump> [--force]}" force="${2:-}"
  [[ "$(head -c 5 "$file")" == PGDMP ]] || die "pg_dump -Fc 파일이 아니다: $file"
  log "DB 복원: $(basename "$file")"
  # shellcheck disable=SC2029 # $force는 여기서 펼친다
  remote "force='$force' bash -c '
    set -euo pipefail
    h=~/when-i-off; bin=\$h/pg/current/usr/lib/postgresql/16/bin
    export LD_LIBRARY_PATH=\$h/pg/current/usr/lib/x86_64-linux-gnu PGHOST=\$h/run PGUSER=wio PGDATABASE=when_i_off
    tables=\$(\$bin/psql -qAt -c \"SELECT count(*) FROM information_schema.tables WHERE table_schema = current_schema()\")
    if [ \"\$tables\" != 0 ] && [ \"\$force\" != --force ]; then
      cat >/dev/null; echo \"이미 테이블이 \$tables개 있다. 덮어쓰려면 --force\" >&2; exit 1
    fi
    was=\$(systemctl --user is-active wio-backend.service || true)
    systemctl --user stop wio-backend.service 2>/dev/null || true
    if [ \"\$tables\" != 0 ]; then \$bin/pg_dump -Fc --no-owner -f \$h/backups/before-restore-\$(date -u +%Y%m%dT%H%M%SZ).dump; fi
    \$bin/pg_restore -d when_i_off --clean --if-exists --no-owner --no-acl --single-transaction --exit-on-error
    \$bin/psql -qAt -c \"SET client_min_messages = error\" -c \"ANALYZE\"
    if [ \"\$was\" = active ]; then systemctl --user start wio-backend.service; fi
    echo \"restored: \$(\$bin/psql -qAt -c \"SELECT count(*) FROM information_schema.tables WHERE table_schema = current_schema()\") tables\"
  '" <"$file"
}

cmd_release() {
  local sha id stage
  sha="$(git -C "$repo" rev-parse --short HEAD)"
  [[ -z "$(git -C "$repo" status --porcelain)" ]] || sha="$sha-dirty"
  id="$(date -u +%Y%m%dT%H%M%SZ)-$sha"
  log "빌드 $id"
  (cd "$repo/backend" && ./gradlew -q bootJar -x test) &
  local jar_pid=$!
  (cd "$repo/desktop" && { [[ -d node_modules ]] || npm ci --no-audit --no-fund --silent; } && npm run -s build >/dev/null) || die "데스크톱 빌드 실패"
  wait "$jar_pid" || die "백엔드 빌드 실패"

  stage="$(mktemp -d)"
  # shellcheck disable=SC2064 # 지금 값을 박아 둔다
  trap "rm -rf '$stage'" EXIT
  local jars=("$repo"/backend/build/libs/*.jar) jar=""
  for f in "${jars[@]}"; do [[ "$f" == *-plain.jar ]] || jar="$f"; done
  [[ -f "$jar" ]] || die "bootJar 결과가 없다"
  cp "$jar" "$stage/backend.jar"
  cp -R "$repo/desktop/dist" "$stage/web"
  mkdir -p "$stage/analytics" "$stage/ops"
  cp -R "$repo/analytics/src" "$repo/analytics/pyproject.toml" "$repo/analytics/uv.lock" "$repo/analytics/README.md" "$stage/analytics/"
  cp -R "$repo/ops/backup" "$repo/ops/homeserver" "$stage/ops/"
  find "$stage" -name __pycache__ -type d -prune -exec rm -rf {} +

  log "전송"
  rsync -a --chmod=go= "$stage/" "$host:when-i-off/releases/$id/"
  log "전환"
  remote "id='$id' keep='$keep_releases' bash -s" <<'REMOTE'
set -euo pipefail
h=~/when-i-off
cd "$h"
bash "releases/$id/ops/homeserver/setup.sh" "releases/$id/ops/homeserver/units"
(cd "releases/$id/analytics" && UV_CACHE_DIR="$h/.uv-cache" UV_PYTHON_DOWNLOADS=never "$h/bin/uv" sync --quiet --locked --no-dev --python /usr/bin/python3)
previous="$(readlink current 2>/dev/null || true)"

switch() {
  ln -sfn "$1" current.new && mv -T current.new current
  systemctl --user restart wio-backend.service wio-web.service
}
healthy() {
  for _ in $(seq 1 60); do
    if curl -fsS -m 3 http://127.0.0.1:8090/healthz 2>/dev/null | grep -q '"UP"'; then return 0; fi
    sleep 2
  done
  return 1
}

# 새 버전이 스키마를 바꿀 수 있으니 전환 직전 상태를 남긴다 (정기 백업과 따로, 최근 5개)
if [[ -n "$previous" ]]; then
  LD_LIBRARY_PATH="$h/pg/current/usr/lib/x86_64-linux-gnu" "$h/pg/current/usr/lib/postgresql/16/bin/pg_dump" \
    -h "$h/run" -U wio -d when_i_off -Fc --no-owner -f "backups/before-release-$id.dump"
  ls -1 backups | grep '^before-release-' | sort -r | tail -n +6 | while IFS= read -r old; do rm -f -- "backups/$old"; done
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
REMOTE
}

cmd_status() {
  remote 'bash -s' <<'REMOTE'
h=~/when-i-off
echo "release  $(basename "$(readlink "$h/current" 2>/dev/null || echo none)")"
for unit in wio-postgres wio-backend wio-web; do
  printf '%-9s%s\n' "${unit#wio-}" "$(systemctl --user show "$unit.service" -p ActiveState,NRestarts,ActiveEnterTimestamp --value | paste -sd' ' -)"
done
echo "health   $(curl -fsS -m 3 http://127.0.0.1:8090/healthz 2>/dev/null || echo down)"
for unit in wio-analytics-nightly wio-analytics-recommend wio-backup; do
  printf '%-26slast %s\n' "$unit" "$(systemctl --user show "$unit.service" -p Result,ExecMainStartTimestamp --value | paste -sd' ' -)"
done
LD_LIBRARY_PATH="$h/pg/current/usr/lib/x86_64-linux-gnu" "$h/pg/current/usr/lib/postgresql/16/bin/psql" -h "$h/run" -U wio -d when_i_off -qAt -F ' ' \
  -c "SELECT 'polls   ', count(*), 'last', to_char(max(polled_at) AT TIME ZONE 'Asia/Seoul', 'MM-DD HH24:MI') FROM transit_arrival_polls" \
  -c "SELECT 'arrivals', count(*), 'last', to_char(max(observed_at) AT TIME ZONE 'Asia/Seoul', 'MM-DD HH24:MI') FROM transit_arrival_observations"
ls -1 "$h/backups" 2>/dev/null | grep '^when_i_off-' | tail -1 | sed 's/^/backup   /'
REMOTE
}

command="${1:-}"
[[ $# -gt 0 ]] && shift
case "$command" in
  setup) cmd_setup ;;
  keys) cmd_keys "$@" ;;
  restore) cmd_restore "$@" ;;
  release) cmd_release ;;
  status) cmd_status ;;
  *) sed -n '2,11p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 2 ;;
esac
