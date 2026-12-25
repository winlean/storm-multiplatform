#!/usr/bin/env bash
source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"

prepare() {
    local -a packages=(ca-certificates git curl unzip)
    case "${1:-}" in
        all) packages+=(postgresql postgresql-client mariadb-server mariadb-client binutils libcrypt1 libstdc++6 libatomic1 zlib1g) ;;
        jvm) ;;
        database) packages+=(postgresql postgresql-client mariadb-server mariadb-client) ;;
        native) packages+=(binutils libcrypt1 libstdc++6 postgresql postgresql-client) ;;
        windows) packages+=(binutils libstdc++6) ;;
        ohos) packages+=(binutils libstdc++6 libatomic1 zlib1g) ;;
        *) printf 'Unknown build target: %s\n' "${1:-}" >&2; return 2 ;;
    esac
    apt-get update -qq
    DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends "${packages[@]}"
    git --version
    java -version
}

# 主构建的全部 JVM/Android 宿主测试、Wasm 编译，外加只读 API 约束和发布坐标的消费方冒烟。
# 发布校验只在 push 上跑：PR 没有必要为每个提交生成一遍 Dokka 制品。
verify_jvm() {
    install_openjdk
    install_android_sdk

    local -a tasks=(
        checkAll checkDocLinks
        :storm-core:compileKotlinWasmJs
        :storm-driver-sqlite:compileKotlinWasmJs
        :storm-driver-androidx-sqlite:compileKotlinWasmJs
        :storm-driver-sqljs:compileKotlinWasmJs
    )
    local publish_check=false
    if [[ "${CNB_EVENT:-push}" != "pull_request" && "${GITHUB_EVENT_NAME:-push}" != "pull_request" ]]; then
        publish_check=true
        rm -rf build/staging
        local stage_version=${RELEASE_VERSION:-}
        if [[ -z "$stage_version" ]]; then
            if [[ "${GITHUB_REF_TYPE:-}" == "tag" && "${GITHUB_REF_NAME:-}" == v* ]]; then
                stage_version=${GITHUB_REF_NAME#v}
            elif [[ "${CNB_IS_TAG:-}" == "true" && "${CNB_BRANCH:-}" == v* ]]; then
                stage_version=${CNB_BRANCH#v}
            else
                stage_version=0.0.0
            fi
        fi
        tasks+=("-PreleaseVersion=$stage_version" -PstagingRepository=build/staging stageJvmArtifacts)
    fi

    printf '\n==> Run module checks, doc links, Wasm and (on push) staged publications\n'
    gradle "${tasks[@]}"

    printf '\n==> Check the read-only API surface\n'
    GRADLE="${GRADLE:-${CI_GRADLE:-$root/gradlew}}" bash .cnb/scripts/check-readonly-api.sh \
        --no-daemon --parallel --max-workers="${GRADLE_MAX_WORKERS:-$(nproc)}" \
        -Pkotlin.user.home="$root/build/kotlin-tooling"

    if $publish_check; then
        printf '\n==> Compile a real consumer against the staged coordinates\n'
        local storm_version=${RELEASE_VERSION:-}
        if [[ -z "$storm_version" ]]; then
            if [[ "${GITHUB_REF_TYPE:-}" == "tag" && "${GITHUB_REF_NAME:-}" == v* ]]; then
                storm_version=${GITHUB_REF_NAME#v}
            elif [[ "${CNB_IS_TAG:-}" == "true" && "${CNB_BRANCH:-}" == v* ]]; then
                storm_version=${CNB_BRANCH#v}
            else
                storm_version=0.0.0
            fi
        fi
        gradle -p .cnb/verification/jvm -PstormVersion="$storm_version" test
    fi
}

# PostgreSQL / MariaDB 实库：JVM 侧 JDBC 与方言。
verify_databases() {
    install_openjdk
    install_android_sdk
    start_postgres
    start_mariadb

    printf '\n==> Run PostgreSQL and MariaDB integration tests\n'
    gradle :storm-tests-postgres:test :storm-tests-mysql:test
}

# Linux Native：本机 Linux x64 真正执行测试；linuxArm64 交叉链接并校验产物。
verify_native() {
    install_openjdk
    install_android_sdk
    provision_native_toolchain
    start_postgres stormtest_native

    printf '\n==> Run Linux x64 Native tests and cross-link the arm64 ones\n'
    gradle "${native_args[@]}" \
        :storm-tests:linuxX64Test \
        :storm-dialect-postgresql:linuxX64Test \
        :storm-plugin-observe:linuxX64Test \
        :storm-driver-sqlx4k:linuxX64Test \
        :storm-tests:linkDebugTestLinuxArm64 \
        :storm-dialect-postgresql:linkDebugTestLinuxArm64 \
        :storm-plugin-observe:linkDebugTestLinuxArm64

    local module results total
    for module in storm-tests storm-dialect-postgresql storm-plugin-observe storm-driver-sqlx4k; do
        results="$root/$module/build/test-results/linuxX64Test"
        total=$(grep -ho 'tests="[0-9]*"' "$results"/*.xml 2>/dev/null | awk -F '"' '{ sum += $2 } END { print sum + 0 }')
        [[ "${total:-0}" -gt 0 ]] || { printf 'No Linux Native tests reported by %s\n' "$module" >&2; return 1; }
        printf '%s: %s Linux Native tests\n' "$module" "$total"
    done

    for module in storm-tests storm-dialect-postgresql storm-plugin-observe; do
        local binary="$root/$module/build/bin/linuxArm64/debugTest/test.kexe"
        test -s "$binary"
        grep -Eq 'Machine:[[:space:]]+AArch64' <<< "$(readelf -h "$binary")"
        printf '%s: arm64 test executable linked\n' "$module"
    done
    printf 'Linux arm64 binaries were linked, not executed (the CI host is x64).\n'
}

verify_release() {
    [[ "${CNB_EVENT:-}" == tag_push && "${CNB_IS_TAG:-}" == true && "${CNB_REPO_SLUG:-}" == zxhhyj.com/storm-multiplatform ]] || {
        printf 'Publication is restricted to tag pushes in zxhhyj.com/storm-multiplatform\n' >&2
        exit 1
    }
    [[ "${CNB_BRANCH:-}" =~ ^v[0-9]+\.[0-9]+\.[0-9]+(-(alpha|beta|rc)[0-9]+)?$ && "$(git rev-parse HEAD)" == "${CNB_COMMIT:-}" ]] || exit 1
    local release_version=${CNB_BRANCH#v}
    : "${CNB_TOKEN:?CNB_TOKEN is required to publish}"
    local registry=${MAVEN_REPO_URL:?MAVEN_REPO_URL is required to publish}
    [[ "$registry" == 'https://maven.cnb.cool/zxhhyj.com/maven/-/packages/' ]] || {
        printf 'Unexpected Maven release repository\n' >&2
        exit 1
    }

    bash .cnb/scripts/ci/build.sh jvm
    bash .cnb/scripts/ci/build.sh database
    bash .cnb/scripts/ci/build.sh native
    bash .cnb/scripts/ci/windows.sh
    bash .cnb/scripts/ci/ohos.sh

    install_openjdk
    install_android_sdk
    provision_native_toolchain
    local staging="$scratch/maven"
    printf '\n==> Stage all official Kotlin Maven publications\n'
    gradle "${native_args[@]}" "-PstagingRepository=$staging" stageReleaseArtifacts

    local module flags
    while read -r module flags; do
        [[ -n "$module" && "$module" != \#* && " $flags " != *' --no-publish '* ]] || continue
        test -s "$staging/com/zxhhyj/$module/$release_version/$module-$release_version.pom"
    done < gradle/storm-modules.txt

    printf '\n==> Check every staged Maven coordinate is unused\n'
    local directory pom relative status
    shopt -s nullglob
    for directory in "$staging" "$root/harmony/build/staging-ohos"; do
        local -a poms=("$directory"/com/zxhhyj/*/"$release_version"/*.pom)
        (( ${#poms[@]} > 0 )) || { printf 'No staged POMs in %s\n' "$directory" >&2; exit 1; }
        for pom in "${poms[@]}"; do
            relative=${pom#"$directory"/}
            status=$(curl --silent --show-error --max-time 30 --proto '=https' --head --output /dev/null --write-out '%{http_code}' \
                -u "cnb:$CNB_TOKEN" "$registry$relative")
            [[ "$status" == 404 ]] || { printf 'Cannot publish %s: expected an unused version (HTTP %s)\n' "$relative" "$status" >&2; exit 1; }
        done
    done
    shopt -u nullglob

    local fork_version ohos_home
    fork_version=$(awk -F '"' '$0 ~ "^kotlin[[:space:]]*=" { print $2 }' harmony/gradle/libs.versions.toml)
    ohos_home="${CI_OHOS_DATA_DIR:?OHOS preparation stage is required}/kotlin-native-prebuilt-linux-x86_64-$fork_version"
    test -x "$ohos_home/bin/cinterop"
    printf '\n==> Publish validated version %s to CNB Maven\n' "$release_version"
    (
        export ORG_GRADLE_PROJECT_publishRepoUrl="$registry"
        export ORG_GRADLE_PROJECT_publishRepoUser=cnb
        export ORG_GRADLE_PROJECT_publishRepoPass="$CNB_TOKEN"
        export STORM_GRADLE_RETRIES=1
        gradle "${native_args[@]}" publishReleaseArtifacts
        export KONAN_DATA_DIR="$CI_OHOS_DATA_DIR"
        gradle -p harmony "-Pkotlin.native.home=$ohos_home" \
            "-Pkotlin.user.home=$root/harmony/build/kotlin-tooling" publishAllOhos
    )
}

case "${1:-}" in
    prepare) prepare "${2:-}" ;;
    jvm|database|native|release)
        scratch=$(mktemp -d /tmp/storm-ci.XXXXXXXX)
        trap 'rm -rf -- "${scratch:?}"' EXIT
        case "$1" in
            jvm) verify_jvm ;;
            database) verify_databases ;;
            native) verify_native ;;
            release) verify_release ;;
        esac
        ;;
    *) printf 'Usage: %s prepare {all|jvm|database|native|windows|ohos} | {jvm|database|native|release}\n' "$0" >&2; exit 2 ;;
esac
