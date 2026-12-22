#!/usr/bin/env bash
# DB 복원. **서버에서** 돈다 — `deploy.sh restore`가 덤프(pg_dump -Fc)를 표준 입력으로 준다.
#
# 새 DB에 먼저 풀고, 다 풀린 뒤에 이름을 바꾼다. `pg_restore --clean`으로 덮어쓰면 덤프보다 나중에 생긴 테이블이
# 남아 외래 키에 막히고, 중간에 실패하면 지금 데이터가 위험하다. 이 방식은 실패해도 지금 DB가 그대로다.
set -euo pipefail

force="${1:-}"
home="${WIO_HOME:-$HOME/when-i-off}"
bin="$home/pg/current/usr/lib/postgresql/16/bin"
export LD_LIBRARY_PATH="$home/pg/current/usr/lib/x86_64-linux-gnu" PGHOST="$home/run"
db=when_i_off
incoming=when_i_off_restore
replaced=when_i_off_replaced
admin=("$bin/psql" -U postgres -d postgres -v ON_ERROR_STOP=1 -qAt)
table_count() { "$bin/psql" -U wio -d "$1" -qAt -c "SELECT count(*) FROM information_schema.tables WHERE table_schema = 'public'"; }

tables="$(table_count "$db")"
if [[ "$tables" != 0 && "$force" != --force ]]; then
  cat >/dev/null
  echo "이미 테이블이 ${tables}개 있다. 덮어쓰려면 --force" >&2
  exit 1
fi

swapped=0
restart_backend=0
finish() {
  local status=$?
  if ((!swapped)); then
    "${admin[@]}" -c "DROP DATABASE IF EXISTS $incoming" || true
    echo "복원하지 못했다. 지금 DB는 그대로다." >&2
  fi
  # 재시작을 반복하던 중(activating)이어도 다시 켠다. 꺼 둔 채로 두면 폴링이 조용히 멈춘다.
  if ((restart_backend)); then systemctl --user start wio-backend.service || true; fi
  exit "$status"
}
trap finish EXIT

# $replaced가 남아 있다면 지난 복원이 마지막 정리만 못 한 것이고, 그 내용은 before-restore 덤프에 있다
"${admin[@]}" -c "SET client_min_messages = warning" -c "DROP DATABASE IF EXISTS $incoming" \
  -c "DROP DATABASE IF EXISTS $replaced" -c "CREATE DATABASE $incoming OWNER wio"
"$bin/pg_restore" -U wio -d "$incoming" --no-owner --no-acl --single-transaction --exit-on-error
"$bin/psql" -U wio -d "$incoming" -qAt -c "SET client_min_messages = error" -c "ANALYZE"

case "$(systemctl --user is-active wio-backend.service || true)" in
  active | activating | reloading) restart_backend=1 ;;
esac
systemctl --user stop wio-backend.service 2>/dev/null || true
if [[ "$tables" != 0 ]]; then
  "$bin/pg_dump" -U wio -d "$db" -Fc --no-owner -f "$home/backups/before-restore-$(date -u +%Y%m%dT%H%M%SZ).dump"
fi
"${admin[@]}" -c "SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity WHERE datname IN ('$db', '$incoming')" >/dev/null
"${admin[@]}" --single-transaction \
  -c "ALTER DATABASE $db RENAME TO $replaced" -c "ALTER DATABASE $incoming RENAME TO $db"
swapped=1
"${admin[@]}" -c "DROP DATABASE $replaced" # 내용은 위에서 before-restore 덤프로 남겼다
echo "restored: $(table_count "$db") tables"
