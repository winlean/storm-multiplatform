#!/usr/bin/env bash
set -euo pipefail
source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"

export LC_ALL=C
install_openjdk
fork_version=$(awk -F '"' '$0 ~ "^kotlin[[:space:]]*=" { print $2 }' harmony/gradle/libs.versions.toml)
case "$fork_version" in
    2.4.21-0.2.0-01) compiler_sha256=42147dbf4e31187b8d42223021de8a77835ec333d00740bc7a8db28c02645141 ;;
    *) printf 'No verified OHOS compiler distribution checksum for %s\n' "$fork_version" >&2; exit 1 ;;
esac

scratch=$(mktemp -d /tmp/storm-ohos.XXXXXXXX)
trap 'rm -rf -- "${scratch:?}"' EXIT
prepared=false
if [[ -n "${KOTLIN_NATIVE_HOME:-}" ]]; then
    export KONAN_DATA_DIR="${KONAN_DATA_DIR:-$HOME/.konan}"
elif [[ -n "${CI_OHOS_DATA_DIR:-}" ]]; then
    export KONAN_DATA_DIR="$CI_OHOS_DATA_DIR"
    prepared=true
else
    export KONAN_DATA_DIR="${KONAN_DATA_DIR:-$scratch/konan-data}"
fi
if ! $prepared; then mkdir -p "$KONAN_DATA_DIR/dependencies/cache"; fi
KONAN_DATA_DIR=$(realpath -- "$KONAN_DATA_DIR")

# 大文件（LLVM 约 900MB）在 Gradle 缓存卷里复用，未命中才重新下载。
cache_dir="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/storm/ohos"
if ! $prepared; then mkdir -p "$cache_dir"; fi

fetch_checked() {
    local url=$1 checksum=$2 archive=$3
    printf 'Downloading %s\n' "$url"
    curl --fail --show-error --progress-bar --retry 3 --retry-delay 2 \
        --connect-timeout 30 --max-time 1800 --proto '=https' --output "$archive" "$url"
    printf '%s  %s\n' "$checksum" "$archive" | sha256sum --check --strict
    gzip -t "$archive"
}

cpf=https://maven.eazytec-cloud.com/nexus/repository
compiler_name="kotlin-native-prebuilt-linux-x86_64-$fork_version"
if [[ -n "${KOTLIN_NATIVE_HOME:-}" ]]; then
    compiler_home=$(realpath -- "$KOTLIN_NATIVE_HOME")
else
    compiler_home="$KONAN_DATA_DIR/$compiler_name"
    if $prepared; then
        if [[ ! -x "$compiler_home/bin/cinterop" || ! -f "$compiler_home/.cnb-sha256" ]] || [[ $(< "$compiler_home/.cnb-sha256") != "$compiler_sha256" ]]; then
            printf 'Prepared OHOS compiler is missing or invalid at %s\n' "$compiler_home" >&2
            exit 1
        fi
    elif [[ ! -x "$compiler_home/bin/cinterop" ]]; then
        cached="$cache_dir/$compiler_name-$compiler_sha256.tar.gz"
        if [[ -f "$cached" ]] && \
            printf '%s  %s\n' "$compiler_sha256" "$cached" | sha256sum --check --status; then
            archive="$cached"
        else
            archive="$scratch/$compiler_name.tar.gz"
            fetch_checked "$cpf/maven-public/org/jetbrains/kotlin/kotlin-native-prebuilt/$fork_version/kotlin-native-prebuilt-$fork_version-linux-x86_64.tar.gz" \
                "$compiler_sha256" "$archive"
            cp -- "$archive" "$cached"
        fi
        tar -xzf "$archive" --no-same-owner -C "$KONAN_DATA_DIR"
    fi
fi
test -x "$compiler_home/bin/cinterop"
properties="$compiler_home/konan/konan.properties"
grep -Eq '^llvmOhos\.linux_x64[[:space:]]*=[[:space:]]*cpf-llvm-19-x86_64-linux-dev-24$' "$properties"
grep -Eq '^targetSysRoot\.ohos_arm64[[:space:]]*=[[:space:]]*sysroot-ohos-26\.0\.0\.38-01$' "$properties"
grep -Eq '^additionalTargetSysRoot\.ohos[[:space:]]*=[[:space:]]*sysroot-hms-26\.0\.0\.38-01$' "$properties"

# 把带校验和的归档放进 Kotlin/Native 的下载缓存目录，由它自己解压。
fetch_dependency() {
    local name=$1 relative=$2 checksum=$3
    if [[ -d "$KONAN_DATA_DIR/dependencies/$name" ]] && \
        grep -Fxq "$name" "$KONAN_DATA_DIR/dependencies/.extracted" 2>/dev/null; then
        return
    fi
    local archive="$KONAN_DATA_DIR/dependencies/cache/$name.tar.gz"
    if $prepared; then
        # The shared preparation stage has already verified the archive checksum.
        [[ -s "$archive" ]] || { printf 'Prepared OHOS dependency is missing: %s\n' "$name" >&2; return 1; }
        return
    fi
    if [[ ! -f "$archive" ]]; then
        if [[ -f "$cache_dir/$name.tar.gz" ]] && \
            printf '%s  %s\n' "$checksum" "$cache_dir/$name.tar.gz" | sha256sum --check --status; then
            cp -- "$cache_dir/$name.tar.gz" "$archive"
        else
            fetch_checked "$cpf/file-storage/$relative" "$checksum" "$scratch/$name.tar.gz"
            mv -- "$scratch/$name.tar.gz" "$cache_dir/$name.tar.gz"
            cp -- "$cache_dir/$name.tar.gz" "$archive"
        fi
    else
        printf '%s  %s\n' "$checksum" "$archive" | sha256sum --check --strict
    fi
}

printf '\n==> Provision pinned Kotlin/Native OHOS dependencies\n'
fetch_dependency cpf-llvm-19-x86_64-linux-dev-24 llvm/cpf-llvm-19-x86_64-linux-dev-24.tar.gz \
    a6cde6d9807ff25173e388d70889e33b488c09d9fad6eee22a4bd9e5b897c84b
fetch_dependency sysroot-ohos-26.0.0.38-01 sysroot-ohos-26.0.0.38-01.tar.gz \
    8f37196b1c1aaadc5684a49e2776db6320747403902d980c8c678a8156a3a619
fetch_dependency sysroot-hms-26.0.0.38-01 sysroot-hms-26.0.0.38-01.tar.gz \
    172f1561bc0ee078877e5887666d88cd6389447e54a784f5cf2e31f31db95473

# harmony 是独立的 Gradle 构建：工具链元数据要和主构建分开，避免 KLIB 路径混用。
gradle_harmony() {
    gradle -p harmony "-Pkotlin.native.home=$compiler_home" \
        "-Pkotlin.user.home=$root/harmony/build/kotlin-tooling" "$@"
}

printf '\n==> Compile every -ohos module for ohosArm64\n'
ohos_version=${RELEASE_VERSION:-}
if [[ -z "$ohos_version" ]]; then
    if [[ "${GITHUB_REF_TYPE:-}" == "tag" && "${GITHUB_REF_NAME:-}" == v* ]]; then
        ohos_version=${GITHUB_REF_NAME#v}
    elif [[ "${CNB_IS_TAG:-}" == "true" && "${CNB_BRANCH:-}" == v* ]]; then
        ohos_version=${CNB_BRANCH#v}
    else
        ohos_version=0.0.0
    fi
fi
publish_check=false
if [[ "${CNB_EVENT:-push}" != "pull_request" && "${GITHUB_EVENT_NAME:-push}" != "pull_request" ]]; then
    publish_check=true
    rm -rf "$root/harmony/build/staging-ohos"
    gradle_harmony "-PreleaseVersion=$ohos_version" -PstagingRepository=build/staging-ohos checkOhos stageOhos
else
    gradle_harmony "-PreleaseVersion=$ohos_version" checkOhos
fi

modules=0
for klib in "$root"/harmony/*-ohos/build/classes/kotlin/ohosArm64/main/klib/*/default; do
    manifest="$klib/manifest"
    test -s "$manifest"
    grep -Fxq "compiler_version=$fork_version" "$manifest"
    grep -Fxq 'native_targets=ohos_arm64' "$manifest"
    modules=$((modules + 1))
done
[[ "$modules" -gt 0 ]] || { printf 'No OHOS KLIB manifests were produced\n' >&2; exit 1; }
printf '%s OHOS KLIBs built with the fork toolchain\n' "$modules"

printf '\n==> Stage the -ohos coordinates and compile the consumer against them\n'
if $publish_check; then
    test -d "$root/harmony/build/staging-ohos/com/zxhhyj/storm-core-ohos"
    gradle -p .cnb/verification/ohos "-Pkotlin.native.home=$compiler_home" \
        "-Pkotlin.user.home=$root/.cnb/verification/ohos/build/kotlin-tooling" \
        "-PstormVersion=$ohos_version" \
        "-PstagingRepository=$root/harmony/build/staging-ohos" compileKotlinOhosArm64
    printf 'OHOS arm64 KLIBs and the published-coordinate consumer compiled (not run on Linux).\n'
else
    printf 'Pull request build: skipped staging/consumer, compiled the -ohos KLIBs only.\n'
fi
