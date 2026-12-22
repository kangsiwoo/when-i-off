#!/usr/bin/env bash
# 상시 서버 준비 (#116). **서버에서** 돈다 — deploy.sh가 ssh로 보내 실행한다. 다시 돌려도 안전하다.
#
# sudo 없이 홈 디렉터리 안에만 설치하고 systemd 사용자 서비스로 돌린다.
#   $WIO_HOME(기본 ~/when-i-off)
#     pg/<버전>/  pg/current -> …   Ubuntu 공식 저장소의 postgresql-16 패키지를 푼 것
#     pg/data                        DB (여기만 데이터다)
#     java/<버전>/ java/current      Temurin JRE 21
#     bin/{uv,caddy}
#     env                            비밀번호·토큰·API 키 (0600, 서버에서 만든다)
#     run/                           Postgres 유닉스 소켓 (0700)
#     releases/<id>/  current -> …   배포본
#     backups/                       pg_dump
set -euo pipefail

export PATH="/usr/bin:/bin:$PATH" LC_ALL=C.UTF-8
home="${WIO_HOME:-$HOME/when-i-off}"
units_src="${1:?usage: setup.sh <units dir>}"
uv_version=0.8.24 # analytics/Dockerfile과 같은 버전
log() { printf 'setup: %s\n' "$*"; }
die() { printf 'setup: ERROR: %s\n' "$*" >&2; exit 1; }

[[ "$(uname -m)" == x86_64 ]] || die "x86_64만 지원한다 (지금 $(uname -m))"
[[ "$(id -u)" != 0 ]] || die "root로 돌리지 않는다"
umask 077
mkdir -p "$home"/{pg,java,bin,run,releases,backups}
chmod 700 "$home" # 같은 서버의 다른 사용자가 배포본·백업을 읽지 못하게
tmp="$(mktemp -d "$home/.setup.XXXXXX")"
trap 'rm -rf "$tmp"' EXIT

# --- Postgres 16: apt가 서명을 확인한 패키지를 내려받아 푼다. 새 마이너 버전이 나오면 다시 돌릴 때 갈아탄다.
pg_version="$(apt-cache policy postgresql-16 | awk '/Candidate:/{print $2}')"
[[ -n "$pg_version" && "$pg_version" != "(none)" ]] || die "apt 목록에 postgresql-16이 없다 (Ubuntu 24.04 기준)"
if [[ ! -d "$home/pg/$pg_version" ]]; then
  log "postgresql-16 $pg_version"
  mkdir -p "$tmp/debs" "$tmp/pgroot"
  (cd "$tmp/debs" && apt-get download -q postgresql-16 postgresql-client-16 libpq5 >/dev/null)
  for deb in "$tmp"/debs/*.deb; do dpkg-deb -x "$deb" "$tmp/pgroot"; done
  mv "$tmp/pgroot" "$home/pg/$pg_version"
fi
# pg/current는 맨 끝에서, 다시 띄우기 직전에 바꾼다. 여기서는 새 버전이 돌 수 있는지만 본다.
pg_bin="$home/pg/$pg_version/usr/lib/postgresql/16/bin"
export LD_LIBRARY_PATH="$home/pg/$pg_version/usr/lib/x86_64-linux-gnu"
missing="$(ldd "$pg_bin/postgres" "$pg_bin/psql" "$pg_bin/pg_dump" | awk '/not found/{print $1}' | sort -u)"
[[ -z "$missing" ]] || die "postgres에 필요한 라이브러리가 없다: $missing"

if [[ ! -f "$home/pg/data/PG_VERSION" ]]; then
  log "initdb"
  # 소켓은 0700 디렉터리 안이라 이 OS 사용자만 닿는다 → 로컬은 trust. TCP는 루프백 + 비밀번호.
  "$pg_bin/initdb" -D "$home/pg/data" -U postgres -E UTF8 --locale=C.UTF-8 \
    --auth-local=trust --auth-host=scram-sha-256 --data-checksums >/dev/null
  cat >>"$home/pg/data/postgresql.conf" <<CONF

# when-i-off (ops/homeserver/setup.sh)
listen_addresses = '127.0.0.1'
port = 5432
unix_socket_directories = '$home/run'
unix_socket_permissions = 0700
shared_buffers = 256MB
max_connections = 40
jit = off
CONF
fi

# --- JRE 21 (Temurin). 체크섬은 Adoptium API가 주는 값으로 확인한다.
if [[ ! -x "$home/java/current/bin/java" ]]; then
  curl -fsS "https://api.adoptium.net/v3/assets/latest/21/hotspot?architecture=x64&image_type=jre&os=linux&vendor=eclipse" >"$tmp/jre.json"
  read -r jre_url jre_sha jre_name < <(python3 - "$tmp/jre.json" <<'PY'
import json, sys
asset = json.load(open(sys.argv[1]))[0]
package = asset["binary"]["package"]
print(package["link"], package["checksum"], asset["release_name"] + "-jre")
PY
  )
  log "Temurin $jre_name"
  curl -fsSL "$jre_url" -o "$tmp/jre.tar.gz"
  echo "$jre_sha  $tmp/jre.tar.gz" | sha256sum -c --quiet
  mkdir -p "$home/java/$jre_name"
  tar -xzf "$tmp/jre.tar.gz" -C "$home/java/$jre_name" --strip-components=1
  ln -sfn "$jre_name" "$home/java/current"
fi

# --- uv (analytics 가상환경)
if [[ "$("$home/bin/uv" --version 2>/dev/null | awk '{print $2}')" != "$uv_version" ]]; then
  log "uv $uv_version"
  uv_tar=uv-x86_64-unknown-linux-gnu.tar.gz
  uv_base="https://github.com/astral-sh/uv/releases/download/$uv_version"
  (cd "$tmp" && curl -fsSLO "$uv_base/$uv_tar" && curl -fsSLO "$uv_base/$uv_tar.sha256" && sha256sum -c --quiet "$uv_tar.sha256")
  tar -xzf "$tmp/$uv_tar" -C "$tmp"
  install -m 700 "$tmp/uv-x86_64-unknown-linux-gnu/uv" "$home/bin/uv"
fi

# --- caddy: 이미 서버에 있는 바이너리를 복사해 쓴다 (다른 사이트의 caddy와 프로세스·설정을 나눈다)
if [[ ! -x "$home/bin/caddy" ]]; then
  caddy_src="${WIO_CADDY_BIN:-$(command -v caddy || echo "$HOME/bin/caddy")}"
  [[ -x "$caddy_src" ]] || die "caddy가 없다. https://caddyserver.com/download 에서 받아 ~/bin/caddy에 두거나 WIO_CADDY_BIN을 준다"
  install -m 700 "$caddy_src" "$home/bin/caddy"
fi

# --- 비밀 값: 서버에서 만들고 서버 밖으로 내보내지 않는다. API 키는 `deploy.sh keys`가 채운다.
if [[ ! -f "$home/env" ]]; then
  log "env (새 DB 비밀번호·API 토큰)"
  cat >"$home/env" <<ENV
WIO_DB_URL=jdbc:postgresql://127.0.0.1:5432/when_i_off
WIO_DB_USER=wio
WIO_DB_PASSWORD=$(openssl rand -hex 24)
WIO_API_TOKEN=$(openssl rand -hex 32)
WIO_POLLING_ENABLED=true
ENV
fi
chmod 600 "$home/env"

db_password="$(sed -n 's/^WIO_DB_PASSWORD=//p' "$home/env")"
[[ -n "$db_password" ]] && grep -q '^WIO_API_TOKEN=.' "$home/env" ||
  die "$home/env에 WIO_DB_PASSWORD나 WIO_API_TOKEN이 없다. 지우고 다시 돌리면 새로 만든다"

# --- Postgres 띄우기. 나머지 유닛은 배포본마다 달라서 deploy.sh release가 전환할 때 깐다.
bash "$(dirname "${BASH_SOURCE[0]}")/install-units.sh" "$units_src" wio-postgres.service
systemctl --user enable -q wio-postgres.service
ln -sfn "$pg_version" "$home/pg/current"
# 심볼릭 링크가 아니라 지금 도는 실행 파일로 판단한다. 지난번에 중간에 멈췄어도 옛 버전이 계속 도는 일이 없다.
pg_pid="$(systemctl --user show wio-postgres.service -p MainPID --value)"
if [[ "$pg_pid" != 0 && "$(readlink "/proc/$pg_pid/exe")" != "$(readlink -f "$pg_bin/postgres")" ]]; then
  systemctl --user restart wio-postgres.service
else
  systemctl --user start wio-postgres.service
fi

psql=("$pg_bin/psql" -h "$home/run" -U postgres -d postgres -v ON_ERROR_STOP=1 -qAt)
if [[ -z "$("${psql[@]}" -c "SELECT 1 FROM pg_roles WHERE rolname = 'wio'")" ]]; then
  log "role"
  "${psql[@]}" -c "CREATE ROLE wio LOGIN"
fi
# env가 기준이다. 비밀번호를 명령행(ps에 보인다)에 싣지 않고 표준 입력으로 준다.
printf "ALTER ROLE wio PASSWORD '%s';\n" "$db_password" | "${psql[@]}"
if [[ -z "$("${psql[@]}" -c "SELECT 1 FROM pg_database WHERE datname = 'when_i_off'")" ]]; then
  log "database"
  "${psql[@]}" -c "CREATE DATABASE when_i_off OWNER wio"
fi

[[ "$(loginctl show-user "$USER" -p Linger --value 2>/dev/null)" == yes ]] ||
  log "주의: linger가 꺼져 있어 로그아웃하면 서비스가 멈춘다. 한 번만: sudo loginctl enable-linger $USER"
log "ok ($home, postgres $pg_version)"
