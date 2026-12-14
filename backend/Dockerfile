# syntax=docker/dockerfile:1

# 베이스 이미지는 태그(패치 버전·배포판)와 digest까지 고정해 같은 커밋이 언제 빌드해도 같은 JDK/OS가
# 되게 한다. 태그만으로는 같은 태그에 OS 패치가 다시 올라오면 내용이 바뀐다. digest는 멀티 아키텍처
# 인덱스의 것이라 amd64(CI)와 arm64(Mac) 모두에서 쓸 수 있다.
# 갱신은 Dependabot(.github/dependabot.yml)이 PR로 올린다. 손으로 올릴 때는 두 FROM을 함께 바꾼다.
FROM eclipse-temurin:21.0.13.1_2-jdk-noble@sha256:43151467884a80872f6b3683c08969a8d07188ce3d0c357da52bb7e931c350c1 AS build
WORKDIR /src
# gradle.properties(jvmargs·빌드 캐시 설정)가 빠지면 로컬·CI와 다른 설정으로 빌드된다.
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle ./gradle
COPY src ./src
# 테스트는 실 PostgreSQL에 붙으므로(CONVENTIONS: Testcontainers 안 씀) 이미지 빌드에서는 제외한다.
# 테스트는 CI와 로컬에서 `./gradlew check`로 돌린다.
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon bootJar -x test

FROM eclipse-temurin:21.0.13.1_2-jre-noble@sha256:d8c4be3c3bfbb003cf84ce7ad32dd73533cee8f21bd8a0a1f9a38eaddcdfd443
# compose healthcheck가 actuator를 찌르는 데 필요하다 (JRE 이미지에는 curl이 없다).
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*
RUN useradd --system --create-home --shell /usr/sbin/nologin wio
USER wio
WORKDIR /app
COPY --from=build /src/build/libs/*.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
