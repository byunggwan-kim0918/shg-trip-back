ARG VALHALLA_ARM64_IMAGE=ghcr.io/valhalla/valhalla-scripted@sha256:691a938491ece288258e005bd017bd88ac54b244c460c72e03cdc850f2840090
FROM --platform=linux/arm64 ${VALHALLA_ARM64_IMAGE} AS valhalla-arm64
COPY docker/routing/collect-valhalla.sh /tmp/collect-valhalla.sh
RUN /bin/sh /tmp/collect-valhalla.sh /opt/valhalla

# STAGE 1 Build (빌드 환경)
FROM gradle:8.5-jdk21 AS builder

# STAGE 1 Build (빌드 환경 - 작업 dir)
WORKDIR /shgapp

# STAGE 1 Build (의존성 먼저 캐시: build.gradle 먼저 복사)
COPY build.gradle settings.gradle ./
RUN nice -n 10 gradle dependencies --no-daemon --max-workers=1 > /dev/null 2>&1 || true

# STAGE 1 Build (소스 복사 후 빌드)
COPY src ./src
COPY gradle ./gradle

# STAGE 1 Build (jar 파일 생성 - 의존성 캐시 활용)
RUN nice -n 10 gradle bootJar --no-daemon --max-workers=1


# STAGE 2 RUN (실행 환경 - jre만 포함 서버 띄우기)
FROM eclipse-temurin:21-jre-jammy AS app-runtime

# STAGE 2 RUN (실행 환경 - jar 실행용 user 생성)
RUN groupadd -r shgapp && useradd -r -g shgapp shgapp

ARG TARGETARCH
COPY --from=valhalla-arm64 /opt/valhalla/ /opt/valhalla/
COPY --chmod=755 docker/routing/valhalla_service /usr/local/bin/valhalla_service

RUN mkdir -p /logs && chown shgapp:shgapp /logs

USER shgapp
RUN if [ "$TARGETARCH" = arm64 ]; then \
      test "$(nice -n 10 prlimit --cpu=4 --data=536870912 -- valhalla_service --version)" = "3.9.3"; \
    fi

EXPOSE 8080

ENTRYPOINT ["java", \
  "-XX:+UseG1GC", \
  "-XX:MaxGCPauseMillis=200", \
  "-Dspring.jmx.enabled=false", \
  "-jar", "shg-app.jar"]


FROM app-runtime AS application
COPY --chown=shgapp:shgapp --from=builder /shgapp/build/libs/*.jar /shg-app.jar
