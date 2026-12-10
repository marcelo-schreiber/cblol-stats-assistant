# syntax=docker/dockerfile:1.7
#
# cblolz: the API, its SQL worker (same jar) and the database in one image.
#
#   docker build -t cblolz .                                  # downloads the raw data from the Release
#   docker build -t cblolz --build-context release=dist .     # uses dist/ (scripts/package-data.sh)
#   docker run --rm -p 8080:8080 -m 512m -e EMPIRIOLABS_API_KEY cblolz
#
# Two users: the app runs as cblolz, the worker that runs the generated SQL as cblolz-worker, so
# code running in the worker cannot read the app's environment (the API key), memory or files.

ARG JDK_IMAGE=eclipse-temurin:21-jdk-noble@sha256:43151467884a80872f6b3683c08969a8d07188ce3d0c357da52bb7e931c350c1
ARG JRE_IMAGE=eclipse-temurin:21-jre-noble@sha256:d8c4be3c3bfbb003cf84ce7ad32dd73533cee8f21bd8a0a1f9a38eaddcdfd443

# The raw snapshot the database is built from: bump with a new Release (and DATA_TAG in evals.yml).
ARG DATA_TAG=data-lta-south-2025-v2
ARG DATA_FILE=raw-lta-south-2025.tar.zst
ARG DATA_SHA256=c90da950840e96e95177c882fa92ca9fdaddbe51238394534b935aa81cc20cfc
ARG DATA_URL=https://github.com/marcelo-schreiber/cblol-stats-assistant/releases/download

# --- The jar --------------------------------------------------------------------------------------
FROM ${JDK_IMAGE} AS build
# unzip: without it the wrapper fetches Maven's .tar.gz, whose SHA-256 is not the pinned one (.zip).
RUN apt-get update \
 && apt-get install -y --no-install-recommends unzip \
 && rm -rf /var/lib/apt/lists/*
WORKDIR /src
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
# Dependencies in their own layer: a code change does not download them again.
RUN ./mvnw -B -ntp -q dependency:go-offline -Dmaven.test.skip=true
COPY src/main/ src/main/
# Tests and quality gates run in CI (./mvnw verify); here only the jar is built.
RUN ./mvnw -B -ntp -q package -Dmaven.test.skip=true -Djacoco.skip=true \
 && java -Djarmode=tools -jar target/cblolz-*.jar extract --destination /out \
 && mv /out/cblolz-*.jar /out/cblolz.jar

# --- The raw snapshot (replaced by --build-context release=<dir> for a local copy) ----------------
FROM scratch AS release
ARG DATA_TAG
ARG DATA_FILE
ARG DATA_SHA256
ARG DATA_URL
ADD --checksum=sha256:${DATA_SHA256} ${DATA_URL}/${DATA_TAG}/${DATA_FILE} /${DATA_FILE}

# --- The database, built from the raw snapshot by this commit's transform -------------------------
# Same as the Evals workflow: the data and the COMMENTs the prompt shows always match the code.
FROM ${JDK_IMAGE} AS data
ARG DATA_FILE
ARG DATA_SHA256
RUN apt-get update \
 && apt-get install -y --no-install-recommends zstd \
 && rm -rf /var/lib/apt/lists/*
WORKDIR /work
COPY --from=release /${DATA_FILE} ./
COPY --from=build /out/ /app/
# Checked again: a local --build-context skips ADD's checksum.
RUN echo "${DATA_SHA256}  ${DATA_FILE}" | sha256sum -c - \
 && mkdir raw data \
 && zstd -q -d -c "${DATA_FILE}" | tar -C raw -xf - \
 && java --enable-native-access=ALL-UNNAMED -jar /app/cblolz.jar \
      --spring.profiles.active=transform \
      --transform.raw-dir="$(ls -d raw/*/)" \
      --transform.output=data/cblolz.duckdb

# --- The image ------------------------------------------------------------------------------------
FROM ${JRE_IMAGE}
# - tini as PID 1: reaps the worker after its keeper shell is killed (it is orphaned then).
# - A copy of setpriv that can switch user (CAP_SETUID, CAP_SETGID) and lets the worker's keeper
#   shell kill it across users (CAP_KILL), and that only the app's group may run: the worker,
#   outside that group, with no capability and with no_new_privs, can neither run it nor gain
#   anything from it.
# - No setuid or setgid program left in the image.
# - java and tini execute-only (0711): Linux makes a process that runs a program it may not read
#   non-dumpable, so no other process of its user (a worker running native code, when it shares
#   the app's user) can open its /proc entries: environment and memory. The app checks it before
#   starting a worker. (The container runtime may start PID 1 while still holding capabilities,
#   which defeats this for tini: hence the entrypoint, which keeps the keys out of every
#   environment.)
RUN set -eux \
 && apt-get update \
 && apt-get install -y --no-install-recommends tini libcap2-bin \
 && groupadd --system --gid 10001 cblolz \
 && useradd --system --uid 10001 --gid cblolz --home-dir /nonexistent --no-create-home \
      --shell /usr/sbin/nologin cblolz \
 && groupadd --system --gid 10002 cblolz-worker \
 && useradd --system --uid 10002 --gid cblolz-worker --home-dir /nonexistent --no-create-home \
      --shell /usr/sbin/nologin cblolz-worker \
 && install -d -o root -g cblolz -m 0750 /usr/local/lib/cblolz \
 && install -o root -g cblolz -m 0750 /usr/bin/setpriv /usr/local/lib/cblolz/setpriv \
 && setcap cap_setuid,cap_setgid,cap_kill=ep /usr/local/lib/cblolz/setpriv \
 && getcap /usr/local/lib/cblolz/setpriv | grep -q 'cap_kill,cap_setgid,cap_setuid=ep' \
 && apt-get purge -y --auto-remove libcap2-bin \
 && rm -rf /var/lib/apt/lists/* \
 && chmod 0711 /opt/java/openjdk/bin/java /usr/bin/tini \
 && find / -xdev -type f -perm /6000 -exec chmod ug-s {} + \
 && test -z "$(find / -xdev -type f -perm /6000)"

WORKDIR /app
# Owned by root and read-only for both users: neither can change the code or the data.
COPY --from=build --chown=root:root --chmod=a=rX /out/ /app/
COPY --from=data --chown=root:root --chmod=a=r /work/data/cblolz.duckdb /app/data/cblolz.duckdb
COPY --chown=root:root --chmod=0755 src/main/docker/entrypoint.sh /usr/local/bin/cblolz-entrypoint

# On hosts that take CAP_SETUID away (Render), set QUERY_WORKER_RUN_AS_USER=none: the worker then
# shares the app's user, and the key is protected by the app being non-dumpable.
ENV QUERY_DATABASE=/app/data/cblolz.duckdb \
    QUERY_WORKER_RUN_AS_USER=cblolz-worker \
    QUERY_WORKER_REQUIRE_NON_DUMPABLE_APP=true \
    QUERY_WORKER_SETPRIV=/usr/local/lib/cblolz/setpriv

USER cblolz:cblolz
EXPOSE 8080
# Sized for 512 MB in all: this JVM ~150-200 MB, the worker up to its 256 MB RLIMIT_DATA.
# The entrypoint moves the API keys from the environment into files the app reads and deletes,
# then runs tini -- java with these arguments.
ENTRYPOINT ["/usr/local/bin/cblolz-entrypoint", \
  "-XX:+UseSerialGC", "-Xmx128m", "-Xss512k", "-XX:MaxMetaspaceSize=128m", \
  "-XX:ReservedCodeCacheSize=48m", "-XX:MaxDirectMemorySize=32m", "-XX:TieredStopAtLevel=1", \
  "-XX:+ExitOnOutOfMemoryError", "-XX:-UsePerfData", "-Dfile.encoding=UTF-8", \
  "--enable-native-access=ALL-UNNAMED", "-jar", "/app/cblolz.jar"]
