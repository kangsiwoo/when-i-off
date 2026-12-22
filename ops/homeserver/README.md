# 상시 서버 배포

출퇴근 시간에 폴링이 끊기지 않으려면 항상 켜져 있는 서버가 필요하다. 이 디렉터리는 **sudo 없이, Docker 없이**
Ubuntu 24.04(x86_64) 한 대에 전체를 올린다. 다른 서비스가 함께 도는 서버라고 가정하고 홈 디렉터리 안과
systemd **사용자** 서비스만 쓴다. Docker를 쓸 수 있으면 루트의 `docker-compose.yml`로도 된다.

## 올라가는 것

| 유닛 | 하는 일 |
|---|---|
| `wio-postgres.service` | PostgreSQL 16. 127.0.0.1:5432와 0700 소켓 디렉터리에만 연다 |
| `wio-backend.service` | Spring Boot. 127.0.0.1:8080 |
| `wio-web.service` | 데스크톱 화면과 `/api/*` 프록시. 127.0.0.1:8090 |
| `wio-analytics-nightly.timer` | 03:00 KST. 도보 구간·버스 도착 파생 → 보정 → 평가 |
| `wio-analytics-recommend.timer` | 10분마다. 시간 창 안인 활성 경로의 추천 |
| `wio-backup.timer` | 04:00 KST. `pg_dump`, 최근 14개 |

모두 루프백에만 연다. 밖에서 쓰려면 앞에 TLS 프록시나 VPN을 둔다(아래 "밖에서 접속").

서버의 `~/when-i-off/`: `pg/data`(DB), `env`(비밀 값, 0600), `backups/`, `releases/<시각>-<커밋>/`, `current`(지금 버전).

## 처음 올리기

```bash
export WIO_DEPLOY_HOST=user@host        # 키로 로그인되는 ssh 대상
ops/homeserver/deploy.sh setup          # Postgres·JRE·uv 설치, DB 비밀번호·API 토큰 생성, 서비스 등록
ops/homeserver/deploy.sh keys .env      # 외부 API 키 4개만 옮긴다 (값은 출력하지 않는다)
ops/homeserver/deploy.sh restore FILE   # 기존 DB를 옮길 때만. ops/backup/pg_dump.sh가 만든 파일
ops/homeserver/deploy.sh release        # 빌드 → 전송 → 전환 → 확인
ops/homeserver/deploy.sh status
```

- 서버에 필요한 것: `rsync`, `curl`, `python3`(3.12), `openssl`, 그리고 `caddy` 바이너리(`PATH`나 `~/bin/caddy`).
- 로그아웃하거나 재부팅해도 돌려면 linger가 켜져 있어야 한다. 꺼져 있으면 한 번만 `sudo loginctl enable-linger $USER`.
- **폴링은 한 곳에서만 켠다.** TAGO는 오퍼레이션마다 하루 1,000건이라 개발 머신과 서버가 함께 부르면 한도를
  나눠 쓴다. 서버를 켰으면 개발 머신의 `.env`는 `WIO_POLLING_ENABLED=false`로 둔다.

## 새 버전 올리기

`deploy.sh release`를 다시 돌린다. 전환 직전에 DB를 덤프하고(`backups/before-release-*`), 2분 안에 health가 뜨지
않으면 로그를 보여 주고 직전 릴리스(코드와 systemd 유닛)로 되돌린다. 릴리스는 최근 5개를 남긴다.

되돌려도 **DB는 그대로다.** 이미 적용된 마이그레이션은 그대로 남고, 옛 버전은 모르는 마이그레이션을 무시하고
뜬다. 컬럼을 지우거나 뜻을 바꾸는 마이그레이션이면 위 덤프로 `restore --force`까지 해야 한다.

커밋하지 않은 변경이 있으면 릴리스 이름 끝에 `-dirty`가 붙는다.

## 운영

```bash
systemctl --user status 'wio-*'
journalctl --user -u wio-backend -f
systemctl --user start wio-backup.service          # 지금 백업
systemctl --user list-timers 'wio-*'
```

- DB 접속: 서버에서 `psql -h ~/when-i-off/run -U wio when_i_off`
  (`~/when-i-off/pg/current/usr/lib/postgresql/16/bin`, `LD_LIBRARY_PATH`는 `wio-postgres.service` 참고).
- Postgres 보안 업데이트: `deploy.sh setup`을 다시 돌리면 apt 목록의 새 16.x로 바꾸고 다시 띄운다.
  apt가 자동으로 올려 주지 않으니 가끔 돌린다.
- 복원(`restore --force`)은 새 DB에 다 푼 뒤에 이름을 바꾼다. 실패하면 지금 DB가 그대로 남고, 성공하면 바뀌기 전
  내용이 `backups/before-restore-*`에 남는다.
- API 토큰은 서버의 `~/when-i-off/env`에 있다. 바꾸면 `systemctl --user restart wio-backend`.
- 백업은 같은 디스크에 있다. 디스크 고장에 대비하려면 `backups/`를 다른 기기로도 복사한다.

## 밖에서 접속

집·회사 위치와 이동 기록이 담긴 API를 토큰 하나로 지킨다. 그래서 기본은 어디에도 열지 않는다.

- **SSH 터널**(설정 없음): `ssh -L 8090:127.0.0.1:8090 $WIO_DEPLOY_HOST` 뒤 <http://localhost:8090>
- **VPN**(Tailscale 등): 내 기기에서만 보인다. iOS 앱은 LAN이 아니면 https만 허용한다.
- **공개 도메인 + TLS 프록시**: `127.0.0.1:8090`으로 넘긴다. 주소를 아는 누구나 로그인 화면까지는 온다.

  앞단이 Caddy라면 아래 블록이면 된다. 인증서는 Caddy가 받는다. 프록시 오류 로그에는 요청 헤더가 실리므로, 전역
  블록에서 토큰을 뺀다.

  ```caddyfile
  {
  	log default {
  		format filter {
  			request>headers>X-Api-Token delete
  		}
  	}
  }

  app.example.com {
  	header Strict-Transport-Security "max-age=31536000"
  	reverse_proxy 127.0.0.1:8090
  }
  ```
