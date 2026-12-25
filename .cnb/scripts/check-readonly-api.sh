#!/usr/bin/env bash
# 校验只读 API：只读 SELECT 与显式写入可以编译，所有禁止的调用都被编译器拒绝。
# Verify the read-only API: reads and explicit writes compile while every forbidden call is rejected.
set -euo pipefail

cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.."
root=$PWD
gradle=${GRADLE:-$root/gradlew}
fixture_root=$(mktemp -d "${TMPDIR:-/tmp}/storm-query-api.XXXXXXXX")
trap 'rm -rf -- "${fixture_root:?}"' EXIT
fixture="$fixture_root/QueryApi.kt"

cat >"$fixture" <<'KOTLIN'
package queryapi

import com.zxhhyj.storm.crud.*
import com.zxhhyj.storm.database.*
import com.zxhhyj.storm.dsl.*
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.plugin.entity.*
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.long

private object Items : Table("items") {
    val id = long("id").primaryKey()
}

private interface Item : Entity<Item> {
    companion object : Entity.Factory<Item>()
    var id: Long
}

private object EntityItems : EntityTable<Item>("items") {
    val id = long("id").primaryKey().bindTo(Item::id)
}

private suspend fun check(reader: Database, readOnly: ReadOnlyDatabase, writer: ReadWriteDatabase) {
    val item: Item = reader.entities(EntityItems).where { id eq 1L }.first()
    readOnly.entities(EntityItems).rows()
    writer.insert(EntityItems, Item { id = 2L })
    writer.flushChanges(item)
    writer.delete(item)
    reader.form(Items).select(Items.id).where { id eq 1L }.toList()
    readOnly.form(Items).selectAll().where { id eq 1L }.rows()
    writer.form(Items).selectAll().count()
    writer.insertInto(Items).values { this[Items.id] = 1L }.execute()
    writer.upsert(Items).set { this[Items.id] = 1L }.onConflict(Items.id).execute()
    writer.delete(Items).where { id eq 1L }.execute()
    writer.deleteAll(Items)
KOTLIN

run_compile() {
    "$gradle" --console=plain "$@" \
        "-PstormQueryApiFixture=$fixture_root" :storm-tests:compileQueryApiKotlinJvm
}

printf '\n==> Compile the supported read and write API\n'
printf '}\n' >>"$fixture"
run_compile "$@"
sed -i '$d' "$fixture"

# 逐条追加禁止调用，位置用于比对编译器报错的行列。
# Append each forbidden call; its position is matched against the compiler diagnostics.
forbidden_calls() {
    local receiver method call
    for receiver in reader readOnly writer; do
        for method in delete insertInto upsert; do
            printf '%s\n' "$receiver.form(Items).$method()"
        done
        printf '%s\n' "$receiver.form(Items).selectAll().where { id eq 1L }.deleteAll()"
        if [[ "$receiver" != writer ]]; then
            for method in delete deleteAll insertInto upsert; do
                printf '%s\n' "$receiver.$method(Items)"
            done
            for call in 'insert(EntityItems, item)' 'flushChanges(item)' 'delete(item)'; do
                printf '%s\n' "$receiver.$call"
            done
        fi
    done
}

declare -A expected=() rejected=()
line_number=$(wc -l <"$fixture")
while IFS= read -r call; do
    line="    $call"
    printf '%s\n' "$line" >>"$fixture"
    line_number=$((line_number + 1))
    prefix=${line%.*}
    expected["$line_number:$(( ${#prefix} + 2 ))"]=$call
done < <(forbidden_calls)
printf '}\n' >>"$fixture"

printf '\n==> Compile the forbidden calls and require a rejection for each\n'
set +e
output=$(run_compile "$@" 2>&1)
status=$?
set -e
printf '%s\n' "$output"

unexpected=0
while IFS= read -r line; do
    [[ "$line" == "e: "* ]] || continue
    [[ "$line" =~ QueryApi\.kt:([0-9]+):([0-9]+):?[[:space:]]+\[([A-Z_]+)\] ]] || { unexpected=1; continue; }
    position="${BASH_REMATCH[1]}:${BASH_REMATCH[2]}"
    code="${BASH_REMATCH[3]}"
    if [[ ! -v "expected[$position]" ]]; then
        unexpected=1
        continue
    fi
    case "$code" in
        UNRESOLVED_REFERENCE|UNRESOLVED_REFERENCE_WRONG_RECEIVER) rejected[$position]=1 ;;
        CANNOT_INFER_PARAMETER_TYPE) ;;
        *) unexpected=1 ;;
    esac
done <<<"$output"

missing=()
for position in "${!expected[@]}"; do
    if [[ ! -v "rejected[$position]" ]]; then
        missing+=("$position -> ${expected[$position]}")
    fi
done

if (( status == 0 )) || (( unexpected != 0 )) || [[ ${#missing[@]} -gt 0 ]]; then
    for entry in "${missing[@]}"; do
        printf 'Missing compiler rejection: %s\n' "$entry" >&2
    done
    printf 'Unexpected Kotlin compile result for the read-only API\n' >&2
    exit 1
fi
printf 'Read-only SELECT and explicit writes compiled; all %d forbidden calls were rejected.\n' "${#expected[@]}"
