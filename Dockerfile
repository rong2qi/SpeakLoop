FROM gradle:9.5.0-jdk17-alpine AS build

WORKDIR /workspace
COPY settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle ./gradle
COPY shared ./shared
COPY server ./server
RUN gradle :server:installDist --no-daemon

FROM eclipse-temurin:17-jre-alpine

RUN apk add --no-cache wget \
    && addgroup -S speakloop && adduser -S -G speakloop speakloop \
    && mkdir -p /opt/speakloop /data \
    && chown -R speakloop:speakloop /opt/speakloop /data
COPY --from=build --chown=speakloop:speakloop /workspace/server/build/install/server /opt/speakloop

ENV SERVER_HOST=0.0.0.0 \
    SERVER_PORT=8080 \
    APP_DATABASE_PATH=/data/oral-practice.db \
    APP_MONTHLY_BUDGET_FEN=20000 \
    APP_FIXED_MONTHLY_FEN=0 \
    APP_PROVIDER=alibaba \
    APP_ASSESSMENT_PROVIDER=tencent_soe_n \
    APP_FAKE_PROVIDER_ENABLED=false \
    ALIBABA_PROVIDER_ENABLED=false \
    TENCENT_PROVIDER_ENABLED=false

EXPOSE 8080
VOLUME ["/data"]
USER speakloop
HEALTHCHECK --interval=15s --timeout=3s --start-period=10s --retries=5 \
    CMD wget -qO- http://127.0.0.1:8080/api/v1/health | grep -q '"ready":true'
ENTRYPOINT ["/opt/speakloop/bin/server"]
