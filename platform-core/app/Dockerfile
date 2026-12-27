FROM gradle:8.14.3-jdk21 AS build

WORKDIR /workspace
COPY app/docker/gradle-retry.sh /usr/local/bin/gradle-retry.sh
COPY settings.gradle.kts build.gradle.kts ./
COPY gradle ./gradle
COPY app/build.gradle.kts app/build.gradle.kts
COPY identity/build.gradle.kts identity/build.gradle.kts
COPY shared-ai/build.gradle.kts shared-ai/build.gradle.kts
COPY shared-audit/build.gradle.kts shared-audit/build.gradle.kts
COPY document-hub/build.gradle.kts document-hub/build.gradle.kts
COPY foundation-dynamo/build.gradle.kts foundation-dynamo/build.gradle.kts
COPY app/src app/src
COPY identity/src identity/src
COPY shared-ai/src shared-ai/src
COPY shared-audit/src shared-audit/src
COPY document-hub/src document-hub/src
COPY foundation-dynamo/src foundation-dynamo/src
RUN --mount=type=secret,id=proxy_ca,required=false \
    set -eu; \
    config_dir="$(mktemp -d)"; \
    truststore="$config_dir/cacerts"; \
    gradle_properties=/workspace/gradle.properties; \
    trap 'rm -f "$gradle_properties"; rm -rf "$config_dir"' EXIT; \
    proxy_url="${HTTPS_PROXY:-${https_proxy:-${HTTP_PROXY:-${http_proxy:-}}}}"; \
    if [ -n "$proxy_url" ] || [ -f /run/secrets/proxy_ca ]; then \
        umask 077; \
        : > "$gradle_properties"; \
    fi; \
    if [ -n "$proxy_url" ]; then \
        proxy_authority="${proxy_url#*://}"; \
        proxy_authority="${proxy_authority##*@}"; \
        proxy_authority="${proxy_authority%%/*}"; \
        proxy_host="${proxy_authority%:*}"; \
        proxy_port="${proxy_authority##*:}"; \
        printf 'systemProp.http.proxyHost=%s\nsystemProp.http.proxyPort=%s\nsystemProp.https.proxyHost=%s\nsystemProp.https.proxyPort=%s\n' \
            "$proxy_host" "$proxy_port" "$proxy_host" "$proxy_port" >> "$gradle_properties"; \
    fi; \
    if [ -f /run/secrets/proxy_ca ]; then \
        cp "$JAVA_HOME/lib/security/cacerts" "$truststore"; \
        chmod 600 "$truststore"; \
        keytool -importcert -noprompt -trustcacerts -alias codex-session-proxy \
            -file /run/secrets/proxy_ca -keystore "$truststore" -storepass changeit; \
        printf 'systemProp.javax.net.ssl.trustStore=%s\nsystemProp.javax.net.ssl.trustStorePassword=changeit\n' \
            "$truststore" >> "$gradle_properties"; \
    fi; \
    sh /usr/local/bin/gradle-retry.sh --no-daemon :app:bootJar

FROM eclipse-temurin:21-jre

RUN apt-get update \
    && apt-get install --no-install-recommends --yes curl \
    && rm -rf /var/lib/apt/lists/*

# Official AWS RDS ap-northeast-2 trust bundle; checksum pins the reviewed CA set.
COPY app/docker/rds-ap-northeast-2-bundle.pem /etc/platform/rds-ca-bundle.pem
RUN echo "913fb5b814f17af79d4c1622584a8d0ceddf5b0d76fe353d0c7d1186cdd6b229  /etc/platform/rds-ca-bundle.pem" | sha256sum -c - \
    && chmod 0444 /etc/platform/rds-ca-bundle.pem

WORKDIR /app
COPY --from=build /workspace/app/build/libs/*.jar app.jar

EXPOSE 8081
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
