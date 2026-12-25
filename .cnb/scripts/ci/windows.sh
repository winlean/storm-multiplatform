#!/usr/bin/env bash
set -euo pipefail
export LC_ALL=C

source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"

scratch=$(mktemp -d /tmp/storm-windows.XXXXXXXX)
trap 'rm -rf -- "${scratch:?}"' EXIT

install_openjdk
install_android_sdk
provision_native_toolchain

modules=()
while read -r module _; do
    [[ -n "$module" && "$module" != \#* ]] || continue
    [[ -f "$root/$module/build.gradle.kts" ]] || continue
    grep -q 'mingwX64()' "$root/$module/build.gradle.kts" || continue
    modules+=("$module")
done < gradle/storm-modules.txt
[[ ${#modules[@]} -gt 0 ]] || { printf 'No module declares mingwX64\n' >&2; exit 1; }
printf 'MinGW targets: %s\n' "${modules[*]}"

tasks=()
for module in "${modules[@]}"; do
    tasks+=(":$module:compileKotlinMingwX64")
done
# 这两个模块的 commonTest 会一起编译进 Windows 测试可执行文件。
tasks+=(
    :storm-dialect-postgresql:linkDebugTestMingwX64
    :storm-plugin-observe:linkDebugTestMingwX64
)

printf '\n==> Cross-compile and link Windows x64 Kotlin/Native targets\n'
gradle "${native_args[@]}" "${tasks[@]}"

printf '\n==> Verify every Windows test executable is a PE x86-64 image\n'
for module in storm-dialect-postgresql storm-plugin-observe; do
    binary="$root/$module/build/bin/mingwX64/debugTest/test.exe"
    test -s "$binary"
    objdump -f "$binary" | grep -F 'file format pei-x86-64'
    printf '%s: %s\n' "$module" "$(stat -c %s "$binary") bytes"
done
printf 'Windows x64 targets were cross-linked, not executed (the CI host is Linux).\n'
