#!/usr/bin/env bash
set -euo pipefail

cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../../.."
root=$PWD

version() {
    local value
    value=$(awk -F '"' -v key="$1" '$0 ~ "^" key "[[:space:]]*=" { print $2 }' gradle/libs.versions.toml)
    [[ "$value" =~ ^[0-9]+(\.[0-9]+)*$ ]] || { printf 'Invalid version: %s\n' "$1" >&2; return 1; }
    printf '%s\n' "$value"
}

as_root() {
    if [[ "$(id -u)" -eq 0 ]]; then
        "$@"
    else
        sudo "$@"
    fi
}

download() {
    curl --fail --show-error --progress-bar --retry 3 --retry-delay 2 \
        --connect-timeout 30 --max-time 600 --proto '=https' --output "$2" "$1"
}

gradle() {
    export KONAN_DATA_DIR="${KONAN_DATA_DIR:-${CI_NATIVE_DATA_DIR:-${GRADLE_USER_HOME:-$HOME/.gradle}/caches/storm/konan}}"
    gradle_retry "${CI_GRADLE:-$root/gradlew}" --no-daemon --console=plain --info --stacktrace --parallel \
        --max-workers="${GRADLE_MAX_WORKERS:-$(nproc)}" \
        -Dorg.gradle.internal.repository.max.tentatives=5 \
        -Dorg.gradle.internal.repository.initial.backoff=3000 \
        -Pkotlin.user.home="$root/build/kotlin-tooling" "$@"
}

# 仅在日志出现限流时重试，其他失败立即返回，避免掩盖真实错误。
# Retry only on throttling; other failures return immediately so real errors stay visible.
gradle_retry() {
    local attempt=1 max_attempts=${STORM_GRADLE_RETRIES:-3} backoff=${STORM_GRADLE_BACKOFF:-30}
    local status log
    log=$(mktemp /tmp/storm-gradle.XXXXXXXX)
    while :; do
        set +e
        "$@" 2>&1 | tee "$log"
        status=${PIPESTATUS[0]}
        set -e
        if (( status == 0 )); then
            rm -f -- "$log"
            return 0
        fi
        if (( attempt >= max_attempts )) || ! grep -qE 'status code 429|Too Many Requests|HTTP 429' "$log"; then
            rm -f -- "$log"
            return "$status"
        fi
        attempt=$((attempt + 1))
        printf '\n==> Maven 仓库限流（429），%d 秒后第 %d/%d 次重试\n' "$backoff" "$attempt" "$max_attempts" >&2
        sleep "$backoff"
        backoff=$((backoff * 2))
    done
}

# gradle/gradle-daemon-jvm.properties 把守护进程钉在 JDK 25。这里按官方 GA 归档的
# 固定校验和装一份，避免 Gradle 在流水线里临时解析 foojay / 厂商仓库。
# Pin the JDK 25 the daemon criteria require, with a verified official archive.
install_openjdk() {
    if [[ -n "${CI_JAVA_HOME:-}" ]]; then
        test -x "$CI_JAVA_HOME/bin/javac"
        export JAVA_HOME="$CI_JAVA_HOME"
        export PATH="$JAVA_HOME/bin:$PATH"
        return
    fi
    local base="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/storm/jdk"
    local home="$base/jdk-25.0.2"
    local archive="$base/openjdk-25.0.2_linux-x64_bin.tar.gz"
    local sha256=555ce0821e4fe175ea50d54518cd6fbece9663c1998de529bc6ce429534457df
    if [[ ! -x "$home/bin/javac" ]]; then
        mkdir -p "$base"
        if [[ -f "$archive" ]] && \
            printf '%s  %s\n' "$sha256" "$archive" | sha256sum --check --status; then
            :
        else
            printf '\n==> Install OpenJDK 25 (Gradle daemon requirement)\n'
            download 'https://download.java.net/java/GA/jdk25.0.2/b1e0dfa218384cb9959bdcb897162d4e/10/GPL/openjdk-25.0.2_linux-x64_bin.tar.gz' "$archive"
            printf '%s  %s\n' "$sha256" "$archive" | sha256sum --check --strict
        fi
        tar -xzf "$archive" --no-same-owner -C "$base"
    fi
    test -x "$home/bin/javac"
    export JAVA_HOME="$home"
    export PATH="$JAVA_HOME/bin:$PATH"
}

# 复用镜像里已有的 SDK，否则装到 Gradle 缓存卷里，后续构建直接复用。
# Reuse a preinstalled SDK; otherwise install into the cached Gradle volume.
install_android_sdk() {
    local compile_sdk sdk_home sdkmanager
    compile_sdk="$(version android-compile-sdk)"
    if [[ -n "${ANDROID_HOME:-}" && -s "$ANDROID_HOME/platforms/android-$compile_sdk.0/android.jar" && \
        -x "$ANDROID_HOME/build-tools/37.0.0/aapt2" && -x "$ANDROID_HOME/build-tools/36.0.0/aapt2" && \
        -x "$ANDROID_HOME/platform-tools/adb" ]]; then
        printf 'Reusing Android SDK at %s\n' "$ANDROID_HOME"
        export ANDROID_SDK_ROOT="$ANDROID_HOME"
        return
    fi
    if [[ -n "${CNB_EVENT:-}" ]]; then
        printf 'Prepared Android SDK is incomplete at %s; run the shared Android preparation stage\n' "${ANDROID_HOME:-<unset>}" >&2
        return 1
    fi

    if [[ -n "${ANDROID_HOME:-}" && -w "$ANDROID_HOME" && -x "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" ]]; then
        sdk_home="$ANDROID_HOME"
    else
        sdk_home="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/storm/android-sdk"
    fi
    export ANDROID_HOME="$sdk_home"
    export ANDROID_SDK_ROOT="$ANDROID_HOME"
    mkdir -p "$ANDROID_HOME"
    sdkmanager="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
    if [[ ! -x "$sdkmanager" ]]; then
        local archive="$scratch/android-command-line-tools.zip"
        local tools_sha1=004febf4fc1c08a429c3a8bb9811ce5b48c69652
        local tools_name=commandlinetools-linux-17093898_latest.zip
        printf '\n==> Install Android command-line tools\n'
        download "https://dl.google.com/android/repository/$tools_name" "$archive"
        printf '%s  %s\n' "$tools_sha1" "$archive" | sha1sum --check --strict
        rm -rf -- "${ANDROID_HOME:?}/cmdline-tools/latest"
        mkdir -p "$ANDROID_HOME/cmdline-tools"
        unzip -q "$archive" -d "$ANDROID_HOME/cmdline-tools"
        mv -- "$ANDROID_HOME/cmdline-tools/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
    fi

    if [[ ! -d "$ANDROID_HOME/platforms/android-$compile_sdk.0" || \
        ! -d "$ANDROID_HOME/build-tools/37.0.0" || \
        ! -d "$ANDROID_HOME/build-tools/36.0.0" || \
        ! -x "$ANDROID_HOME/platform-tools/adb" ]]; then
        if [[ ! -d "$ANDROID_HOME/licenses" ]]; then
            (set +o pipefail; yes | "$sdkmanager" --sdk_root="$ANDROID_HOME" --licenses >/dev/null)
        fi
        # AGP 9.4 默认使用 36.0.0；显式装 37.0.0 以匹配 compileSdk 37。
        "$sdkmanager" --sdk_root="$ANDROID_HOME" --install \
            'platform-tools' "platforms;android-$compile_sdk.0" \
            'build-tools;37.0.0' 'build-tools;36.0.0'
    fi
    printf 'Android SDK ready at %s\n' "$ANDROID_HOME"
}

# JVM 与 Native 测试使用不同数据库，避免串行阶段间遗留的数据影响测试。
# Use separate databases for JVM and Native tests so one stage cannot affect the next.
start_postgres() {
    local database="${1:-stormtest}"
    printf '\n==> Start PostgreSQL\n'
    as_root service postgresql start >/dev/null 2>&1 || true
    local attempt
    for attempt in $(seq 1 60); do
        pg_isready -q -h 127.0.0.1 -p 5432 && break
        [[ "$attempt" -lt 60 ]] || { printf 'PostgreSQL did not become ready\n' >&2; return 1; }
        sleep 1
    done

    STORM_TEST_PG_PASSWORD=$(head -c 32 /dev/urandom | od -An -tx1 | tr -d ' \n')
    export STORM_TEST_PG_PASSWORD
    if [[ "$(as_root runuser -u postgres -- psql -tAc "SELECT 1 FROM pg_roles WHERE rolname='storm'")" != 1 ]]; then
        as_root runuser -u postgres -- psql -v ON_ERROR_STOP=1 -c 'CREATE ROLE storm LOGIN'
    fi
    as_root runuser -u postgres -- psql -Xq -v ON_ERROR_STOP=1 <<SQL
ALTER ROLE storm PASSWORD '$STORM_TEST_PG_PASSWORD';
SQL
    if [[ "$(as_root runuser -u postgres -- psql -tA -v "database=$database" <<< "SELECT 1 FROM pg_database WHERE datname = :'database';")" != 1 ]]; then
        as_root runuser -u postgres -- createdb -O storm -- "$database"
    fi

    export STORM_TEST_REQUIRE_DATABASES=1
    export STORM_TEST_PG_URL="postgresql://127.0.0.1:5432/$database"
    export STORM_TEST_PG_USER=storm
    PGPASSWORD="$STORM_TEST_PG_PASSWORD" psql -h 127.0.0.1 -U storm -d "$database" -c 'SELECT 1' >/dev/null
}

start_mariadb() {
    printf '\n==> Start MariaDB\n'
    as_root service mariadb start >/dev/null 2>&1 || true
    local attempt
    for attempt in $(seq 1 60); do
        as_root mariadb-admin ping --silent >/dev/null 2>&1 && break
        [[ "$attempt" -lt 60 ]] || { printf 'MariaDB did not become ready\n' >&2; return 1; }
        sleep 1
    done

    STORM_TEST_MYSQL_PASSWORD=$(head -c 32 /dev/urandom | od -An -tx1 | tr -d ' \n')
    export STORM_TEST_MYSQL_PASSWORD
    as_root mariadb <<SQL
CREATE DATABASE IF NOT EXISTS stormtest;
CREATE USER IF NOT EXISTS 'storm'@'127.0.0.1' IDENTIFIED BY '$STORM_TEST_MYSQL_PASSWORD';
ALTER USER 'storm'@'127.0.0.1' IDENTIFIED BY '$STORM_TEST_MYSQL_PASSWORD';
GRANT ALL PRIVILEGES ON stormtest.* TO 'storm'@'127.0.0.1';
SQL

    export STORM_TEST_REQUIRE_DATABASES=1
    export STORM_TEST_MYSQL_HOST=127.0.0.1
    export STORM_TEST_MYSQL_PORT=3306
    export STORM_TEST_MYSQL_DB=stormtest
    export STORM_TEST_MYSQL_USER=storm
    MYSQL_PWD="$STORM_TEST_MYSQL_PASSWORD" mariadb -h 127.0.0.1 -P 3306 -u storm stormtest -e 'SELECT 1' >/dev/null
}

# Kotlin Gradle 插件负责下载官方编译器及目标工具链，缓存放在 CI 的 Gradle 卷中。
# Let the Kotlin Gradle plugin provision the official compiler and target toolchains in the CI cache.
provision_native_toolchain() {
    native_args=()
    if [[ -n "${KOTLIN_NATIVE_HOME:-}" ]]; then
        local compiler_home
        compiler_home=$(realpath -- "$KOTLIN_NATIVE_HOME")
        test -x "$compiler_home/bin/cinterop"
        native_args+=("-Pkotlin.native.home=$compiler_home")
        export KONAN_DATA_DIR="${KONAN_DATA_DIR:-$HOME/.konan}"
    elif [[ -n "${CI_NATIVE_DATA_DIR:-}" ]]; then
        local compiler_home
        compiler_home=$(realpath -- "$CI_NATIVE_DATA_DIR/kotlin-native-prebuilt-linux-x86_64-$(version kotlin)")
        test -x "$compiler_home/bin/cinterop"
        native_args+=("-Pkotlin.native.home=$compiler_home")
        export KONAN_DATA_DIR="$CI_NATIVE_DATA_DIR"
    else
        export KONAN_DATA_DIR="${KONAN_DATA_DIR:-${GRADLE_USER_HOME:-$HOME/.gradle}/caches/storm/konan}"
    fi
    mkdir -p "$KONAN_DATA_DIR"
    printf '\n==> Provision Kotlin/Native target toolchains\n'
    gradle "${native_args[@]}" :storm-core:downloadKotlinNativeDistribution
}
