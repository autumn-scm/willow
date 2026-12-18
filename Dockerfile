FROM maven:3.9-eclipse-temurin-25 AS build

WORKDIR /workspace

COPY pom.xml .
RUN mvn -B -ntp dependency:go-offline

COPY src ./src
RUN mvn -B -ntp package -DskipTests

# A JDK, not a JRE: generated Java is syntax-checked with the JDK compiler (see JavaSyntaxChecker).
FROM eclipse-temurin:25-jdk

ARG TARGETARCH
ARG SEMGREP_VERSION=1.188.0
ARG GITLEAKS_VERSION=8.30.1
ARG TRIVY_VERSION=0.77.0

RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates curl python3 python3-venv \
    && rm -rf /var/lib/apt/lists/* \
    && python3 -m venv /opt/semgrep \
    && /opt/semgrep/bin/pip install --no-cache-dir "semgrep==${SEMGREP_VERSION}" \
    && ln -s /opt/semgrep/bin/semgrep /usr/local/bin/semgrep

RUN set -eux; \
    case "${TARGETARCH}" in \
      amd64) gitleaks_arch=x64; trivy_arch=64bit ;; \
      arm64) gitleaks_arch=arm64; trivy_arch=ARM64 ;; \
      *) echo "Unsupported architecture: ${TARGETARCH}" >&2; exit 1 ;; \
    esac; \
    gitleaks_archive="gitleaks_${GITLEAKS_VERSION}_linux_${gitleaks_arch}.tar.gz"; \
    gitleaks_url="https://github.com/gitleaks/gitleaks/releases/download/v${GITLEAKS_VERSION}"; \
    curl -fsSL "${gitleaks_url}/${gitleaks_archive}" -o /tmp/gitleaks.tar.gz; \
    curl -fsSL "${gitleaks_url}/gitleaks_${GITLEAKS_VERSION}_checksums.txt" -o /tmp/gitleaks-checksums.txt; \
    gitleaks_checksum="$(grep -F "  ${gitleaks_archive}" /tmp/gitleaks-checksums.txt | cut -d ' ' -f 1)"; \
    echo "${gitleaks_checksum}  /tmp/gitleaks.tar.gz" | sha256sum --check -; \
    tar -xzf /tmp/gitleaks.tar.gz -C /usr/local/bin gitleaks; \
    trivy_archive="trivy_${TRIVY_VERSION}_Linux-${trivy_arch}.tar.gz"; \
    trivy_url="https://github.com/aquasecurity/trivy/releases/download/v${TRIVY_VERSION}"; \
    curl -fsSL "${trivy_url}/${trivy_archive}" -o /tmp/trivy.tar.gz; \
    curl -fsSL "${trivy_url}/trivy_${TRIVY_VERSION}_checksums.txt" -o /tmp/trivy-checksums.txt; \
    trivy_checksum="$(grep -F "  ${trivy_archive}" /tmp/trivy-checksums.txt | cut -d ' ' -f 1)"; \
    echo "${trivy_checksum}  /tmp/trivy.tar.gz" | sha256sum --check -; \
    tar -xzf /tmp/trivy.tar.gz -C /usr/local/bin trivy; \
    rm -f /tmp/gitleaks.tar.gz /tmp/gitleaks-checksums.txt /tmp/trivy.tar.gz /tmp/trivy-checksums.txt

RUN useradd --system --uid 10001 --create-home willow \
    && mkdir -p /data /tmp/willow-workspaces /home/willow/.cache/trivy \
    && chown -R willow:willow /data /tmp/willow-workspaces /home/willow

WORKDIR /app
COPY --from=build /workspace/target/*.jar /app/app.jar

ENV WILLOW_DB_PATH=/data/willow.db \
    WILLOW_TEMP_DIR=/tmp/willow-workspaces \
    HOME=/home/willow

USER willow

EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
    CMD curl -fsS http://127.0.0.1:8080/actuator/health || exit 1

ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "--enable-native-access=ALL-UNNAMED", "-jar", "/app/app.jar"]
