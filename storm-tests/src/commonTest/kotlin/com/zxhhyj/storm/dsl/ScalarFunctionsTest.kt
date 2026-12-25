@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm.dsl

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.gte
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.lt
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.int
import com.zxhhyj.storm.schema.varchar
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ScalarFunctionsTest {

    private object ScalarTestTable : Table("t_scalar") {
        val name = varchar("name")
        val age = int("age")
        val backup = varchar("backup")
    }

    @Test
    fun coalesceColumnAndLiteral() {
        assertEquals(
            "COALESCE(\"t_scalar\".\"name\", 'anonymous')",
            coalesce(ScalarTestTable.name, "anonymous").build(),
        )
    }

    @Test
    fun coalesceWithNullAndFallback() {
        assertEquals(
            "COALESCE(\"t_scalar\".\"name\", NULL, 'fallback')",
            coalesce(ScalarTestTable.name, null, "fallback").build(),
        )
    }

    @Test
    fun nullifColumnAndLiteral() {
        assertEquals(
            "NULLIF(\"t_scalar\".\"age\", 0)",
            nullif(ScalarTestTable.age, 0).build(),
        )
    }

    @Test
    fun nullifTwoColumns() {
        assertEquals(
            "NULLIF(\"t_scalar\".\"name\", \"t_scalar\".\"backup\")",
            nullif(ScalarTestTable.name, ScalarTestTable.backup).build(),
        )
    }

    @Test
    fun iifTernary() {
        assertEquals(
            "IIF(\"t_scalar\".\"age\" = 18, 'adult', 'minor')",
            iif(ScalarTestTable.age eq 18, "adult", "minor").build(),
        )
    }

    @Test
    fun caseWhenWithOtherwise() {
        assertEquals(
            "CASE WHEN \"t_scalar\".\"age\" >= 18 THEN 'adult' ELSE 'minor' END",
            caseWhen {
                branch(ScalarTestTable.age gte 18) thenValue "adult"
                otherwise("minor")
            }.build(),
        )
    }

    @Test
    fun caseWhenMultipleBranches() {
        assertEquals(
            "CASE WHEN \"t_scalar\".\"age\" < 13 THEN 'child' " +
                    "WHEN \"t_scalar\".\"age\" < 18 THEN 'teen' ELSE 'adult' END",
            caseWhen {
                branch(ScalarTestTable.age lt 13) thenValue "child"
                branch(ScalarTestTable.age lt 18) thenValue "teen"
                otherwise("adult")
            }.build(),
        )
    }

    @Test
    fun caseWhenRequiresAtLeastOneBranch() {
        assertFailsWith<IllegalArgumentException> {
            caseWhen { otherwise("only-else") }
        }
    }

    @Test
    fun scalarExpressionUsableInComparison() {
        assertEquals(
            "COALESCE(\"t_scalar\".\"name\", 'default') = 'default'",
            (coalesce(ScalarTestTable.name, "default") eq "default").build(),
        )
    }
}
