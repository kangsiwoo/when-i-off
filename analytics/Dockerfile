# syntax=docker/dockerfile:1

# 상주 서비스가 아니라 배치다. compose에서 `docker compose run --rm analytics <command>`로 돌린다
# (analytics/cron.example).
# 베이스 이미지는 태그와 digest까지 고정한다(backend/Dockerfile과 같은 이유). 갱신은 Dependabot이 PR로
# 올린다. uv도 COPY --from에 바로 쓰지 않고 FROM 단계로 둬서 Dependabot이 FROM 줄로 찾게 한다.
FROM ghcr.io/astral-sh/uv:0.14.0@sha256:63f073253f2826c7776cfd6072c08003422c4ada0ed87c7edc734ad2358f2c7f AS uv

FROM python:3.12.16-slim-trixie@sha256:df5f432ededef71dda688441d1e57f631b2427541ac6cce5cf65da41745d3f76
COPY --from=uv /uv /usr/local/bin/uv

ENV UV_COMPILE_BYTECODE=1 \
    UV_LINK_MODE=copy \
    UV_PROJECT_ENVIRONMENT=/opt/venv \
    PATH=/opt/venv/bin:$PATH

WORKDIR /app
# 의존성 레이어를 소스와 분리해 소스만 바뀌면 다시 받지 않게 한다. 버전은 uv.lock 그대로다.
COPY pyproject.toml uv.lock ./
RUN --mount=type=cache,target=/root/.cache/uv uv sync --locked --no-dev --no-install-project
COPY src ./src
RUN --mount=type=cache,target=/root/.cache/uv uv sync --locked --no-dev

RUN useradd --system --create-home --shell /usr/sbin/nologin wio
USER wio
ENTRYPOINT ["wio-analytics"]
CMD ["--help"]
