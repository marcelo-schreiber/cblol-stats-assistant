# syntax=docker/dockerfile:1.7
#
# cblolz: the API, its SQL worker (same jar) and the database in one image.
#
#   docker build -t cblolz .                                  # downloads the raw data from the Release
#   docker build -t cblolz --build-context release=dist .     # uses dist/ (scripts/package-data.sh)
#   docker run --rm -p 8080:8080 -m 512m -e EMPIRIOLABS_API_KEY cblolz
#
# One behaviour everywhere, the one Render allows: it takes CAP_SETUID away, so the worker that runs
# the generated SQL shares the app's user (cblolz). What keeps the API key from code running in the
# worker needs no privilege: the app is non-dumpable and no process has the key in its
# environment (see the last stage). scripts/docker-check.sh tests it with restrictions equal to or
# looser than Render's, never stricter.

ARG JDK_IMAGE=eclipse-temurin:25-jdk-noble@sha256:e1a6ad3d4280bd8c0e501c240b51c85534caf2322a2ae9156fc64ed263f3892f
ARG JRE_IMAGE=eclipse-temurin:25-jre-noble@sha256:22979b66470fe2b26bfe2716793388ddcc131cc6965772f1d0383c8154138fdd

# The raw snapshot the database is built from: bump with a new Release (and DATA_TAG in evals.yml).
ARG DATA_TAG=data-lta-south-2025-v2
ARG DATA_FILE=raw-lta-south-2025.tar.zst
ARG DATA_SHA256=c90da950840e96e95177c882fa92ca9fdaddbe51238394534b935aa81cc20cfc
ARG DATA_URL=https://github.com/marcelo-schreiber/cblolz/releases/download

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
# DuckDB's driver carries its native library for 4 platforms (~240 MB) and inflates the one it needs
# into /tmp on every start of the worker: 71 MB, ~5 of the ~13 s a worker took at Render's 0.1 CPU.
# Only this platform's library goes in, already extracted: with none left in the jar, the driver
# loads it from java.library.path (/app/native).
RUN set -eu \
 && jar=$(echo /out/lib/duckdb_jdbc-*.jar) && test -f "$jar" \
 && mkdir /tmp/duckdb /out/native \
 && unzip -q "$jar" -d /tmp/duckdb \
 && mv "/tmp/duckdb/libduckdb_java.so_linux_$(dpkg --print-architecture)" /out/native/libduckdb_java.so \
 && rm /tmp/duckdb/libduckdb_java.so_* \
 && mv /tmp/duckdb/META-INF/MANIFEST.MF /tmp/MANIFEST.MF \
 && rm "$jar" \
 && jar --create --file "$jar" --manifest /tmp/MANIFEST.MF -C /tmp/duckdb . \
 && ! unzip -l "$jar" | grep -q libduckdb_java \
 && rm -rf /tmp/duckdb /tmp/MANIFEST.MF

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
 && java --enable-native-access=ALL-UNNAMED -Djava.library.path=/app/native -jar /app/cblolz.jar \
      --spring.profiles.active=transform \
      --transform.raw-dir="$(ls -d raw/*/)" \
      --transform.output=data/cblolz.duckdb

# --- The worker's seccomp launcher (src/main/docker/sandbox.c) ------------------------------------
# Static, so the image needs neither gcc nor libseccomp: only this binary goes in.
FROM ${JDK_IMAGE} AS sandbox
RUN apt-get update \
 && apt-get install -y --no-install-recommends gcc libc6-dev libseccomp-dev \
 && rm -rf /var/lib/apt/lists/*
COPY src/main/docker/sandbox.c /src/
RUN mkdir /out \
 && gcc -std=c11 -O2 -Wall -Wextra -Werror -static -o /out/cblolz-sandbox /src/sandbox.c -lseccomp

# --- The image ------------------------------------------------------------------------------------
FROM ${JRE_IMAGE}
# - tini as PID 1: reaps processes and passes signals on to the app.
# - libc6, libc-bin and locales are named so that apt brings them to the archive's current fix when
#   the pinned base image is older than a glibc security update (a no-op once it is not).
# - No setuid or setgid program left in the image.
# - java and tini execute-only (0711): Linux makes a process that runs a program it may not read
#   non-dumpable, so no other process of its user (the worker, running native code after a DuckDB
#   bug) can open its /proc entries: environment and memory. The app checks it before starting a
#   worker. (The container runtime may start PID 1 while still holding capabilities, which defeats
#   this for tini: hence the entrypoint, which keeps the keys out of every environment.)
RUN set -eux \
 && apt-get update \
 && apt-get install -y --no-install-recommends tini libc6 libc-bin locales \
 && rm -rf /var/lib/apt/lists/* \
 && groupadd --system --gid 10001 cblolz \
 && useradd --system --uid 10001 --gid cblolz --home-dir /nonexistent --no-create-home \
      --shell /usr/sbin/nologin cblolz \
 && chmod 0711 /opt/java/openjdk/bin/java /usr/bin/tini \
 && find / -xdev -type f -perm /6000 -exec chmod ug-s {} + \
 && test -z "$(find / -xdev -type f -perm /6000)"

WORKDIR /app
# Owned by root and read-only: neither the app nor the worker can change the code or the data.
COPY --from=build --chown=root:root --chmod=a=rX /out/ /app/
COPY --from=data --chown=root:root --chmod=a=r /work/data/cblolz.duckdb /app/data/cblolz.duckdb
COPY --chown=root:root --chmod=0755 src/main/docker/entrypoint.sh /usr/local/bin/cblolz-entrypoint
COPY --from=sandbox --chown=root:root --chmod=0755 /out/cblolz-sandbox /usr/local/bin/cblolz-sandbox

# The worker starts through cblolz-sandbox (seccomp: no network, no new processes, no signals to
# other processes...); the app refuses a worker that reports no filter.
ENV QUERY_DATABASE=/app/data/cblolz.duckdb \
    QUERY_WORKER_REQUIRE_NON_DUMPABLE_APP=true \
    QUERY_WORKER_SANDBOX=/usr/local/bin/cblolz-sandbox \
    QUERY_WORKER_JVM_OPTIONS=-XX:AOTCache=/app/cds/worker.aot,-XX:+UseCompactObjectHeaders,-Djava.library.path=/app/native

# The AOT caches (JDK 25) of the app and the worker, made here because they only serve
# this JVM and these jars (src/main/docker/cds-train.sh). The options are the ENTRYPOINT's.
RUN --mount=type=bind,source=src/main/docker/cds-train.sh,target=/cds-train.sh \
    /usr/bin/tini -s -- /bin/sh /cds-train.sh \
      -XX:+UseCompactObjectHeaders -XX:+UseSerialGC -Xmx128m -Xss512k -XX:MaxMetaspaceSize=128m \
      -XX:ReservedCodeCacheSize=48m -XX:MaxDirectMemorySize=32m -XX:TieredStopAtLevel=1 \
      -XX:+ExitOnOutOfMemoryError -XX:-UsePerfData -Dfile.encoding=UTF-8 \
      --enable-native-access=ALL-UNNAMED \
 && rm -rf /tmp/*

USER cblolz:cblolz
EXPOSE 8080
# Sized for 512 MB in all: this JVM ~150-200 MB, the worker up to its 256 MB RLIMIT_DATA.
# The entrypoint moves the API keys from the environment into files the app reads and deletes,
# then runs tini -- java with these arguments.
ENTRYPOINT ["/usr/local/bin/cblolz-entrypoint", "-XX:AOTCache=/app/cds/app.aot", \
  "-XX:+UseCompactObjectHeaders", "-XX:+UseSerialGC", "-Xmx128m", "-Xss512k", "-XX:MaxMetaspaceSize=128m", \
  "-XX:ReservedCodeCacheSize=48m", "-XX:MaxDirectMemorySize=32m", "-XX:TieredStopAtLevel=1", \
  "-XX:+ExitOnOutOfMemoryError", "-XX:-UsePerfData", "-Dfile.encoding=UTF-8", \
  "--enable-native-access=ALL-UNNAMED", "-jar", "/app/cblolz.jar"]
