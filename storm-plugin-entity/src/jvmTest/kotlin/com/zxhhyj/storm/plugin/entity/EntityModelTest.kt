package com.zxhhyj.storm.plugin.entity

import com.zxhhyj.storm.schema.ColumnBuilder
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.boolean
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlin.reflect.KProperty1
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class EntityModelTest {
    interface Label<T> {
        var URL: T
    }

    interface Record : Entity<Record>, Label<String> {
        companion object : Entity.Factory<Record>()
        val id: Long
        var isReady: Boolean
        var isCode: String
        var note: String?
        var tags: List<String>
        val computed: String get() = URL.uppercase()
    }

    private object Records : EntityTable<Record>("records") {
        val key = long("row_key").primaryKey().autoincrement().bindTo(Record::id)
        val label = varchar("label").bindTo(Record::URL)
        val ready = boolean("flag").default(false).bindTo(Record::isReady)
        val code = varchar("code").bindTo(Record::isCode)
        val tags = varchar("packed_tags").transform(save = { v: List<String> -> v.joinToString() }, restore = { it.split(", ") })
            .bindTo(Record::tags)
    }

    @Test
    fun factoriesCreateDistinctEntitiesWithStableIdentity() {
        val first = Record { isReady = true }
        val second = Record { isReady = true }
        assertEquals(first, first)
        assertNotEquals(first, second)
        val members = setOf(first)
        first.isReady = false
        assertEquals(System.identityHashCode(first), first.hashCode())
        assertTrue(first in members)
        assertFalse(second in members)
    }

    @Test
    fun missingAndExplicitNullRemainDistinctEvenOnNullableProperties() {
        val entity = Record()
        val state = entityState(entity)
        assertNull(state.persistence)
        assertContains(assertFailsWith<IllegalStateException> { entity.note }.message.orEmpty(), "note")
        assertFalse("note" in state.values)
        entity.note = null
        assertNull(entity.note)
        assertTrue("note" in state.values)
        state.values["id"] = 7L
        assertEquals(7L, entity.id)
        state.values.remove("id")
        assertContains(assertFailsWith<IllegalStateException> { entity.id }.message.orEmpty(), "id")
    }

    @Test
    fun accessorsUseKotlinNamesRatherThanBeanOrSqlNames() {
        val entity = Record { URL = "Ada"; isReady = true; isCode = "A" }
        assertEquals(mapOf<String, Any?>("URL" to "Ada", "isReady" to true, "isCode" to "A"), entityState(entity).values)
        assertEquals("Ada", (entity as Label<String>).URL)
        assertTrue(entity.isReady)
        assertEquals("A", entity.isCode)
        assertFailsWith<UnsupportedOperationException> { entity.computed }

        val ownerTyped: ColumnBuilder<Records, Long, Long> = Records.key
        assertSame(Record::class.java, Records.entityClass)
        assertEquals(listOf("id", "URL", "isReady", "isCode", "tags"), Records.bindings.keys.toList())
        assertSame(ownerTyped, Records.bindings["id"])
        assertSame(Records.label, Records.bindings["URL"])
        assertSame(Records.tags, Records.bindings["tags"])
    }

    @Test
    fun duplicatePropertiesAndColumnsAreRejected() {
        assertFailsWith<IllegalArgumentException> {
            object : EntityTable<Record>("duplicate_property") {
                val first = varchar("one").bindTo(Record::URL)
                val second = varchar("two").bindTo(Record::URL)
            }
        }
        assertFailsWith<IllegalArgumentException> {
            object : EntityTable<Record>("duplicate_column") {
                val first = varchar("shared").bindTo(Record::URL)
                val second = varchar("shared").bindTo(Record::isCode)
            }
        }
    }

    private interface Other : Label<String>

    @Test
    fun foreignOrComputedReferencesCannotMasqueradeAsStoredProperties() {
        assertFailsWith<IllegalArgumentException> {
            object : EntityTable<Record>("records") {
                val wrong = Records.label.bindTo(Record::URL)
            }
        }
        @Suppress("UNCHECKED_CAST")
        val foreign = Other::URL as KProperty1<Record, String>
        assertFailsWith<IllegalArgumentException> {
            object : EntityTable<Record>("foreign_property") {
                val wrong = varchar("label").bindTo(foreign)
            }
        }
        assertFailsWith<IllegalArgumentException> {
            object : EntityTable<Record>("computed_property") {
                val wrong = varchar("computed").bindTo(Record::computed)
            }
        }
    }

    @Test
    fun rejectsNullabilityAndKotlinTypeMismatches() {
        assertFailsWith<IllegalArgumentException> {
            object : EntityTable<Record>("nullable_column") {
                val wrong = varchar("label").nullable().bindTo(Record::URL)
            }
        }
        @Suppress("UNCHECKED_CAST")
        val wrongType = Record::tags as KProperty1<Record, List<Int>>
        val failure = assertFailsWith<IllegalArgumentException> {
            object : EntityTable<Record>("wrong_type") {
                val wrong = varchar("ints").transform(save = { v: List<Int> -> v.joinToString() }, restore = { listOf(it.toInt()) })
                    .bindTo(wrongType)
            }
        }
        assertContains(failure.message.orEmpty(), "tags")
    }

    @Test
    fun columnsReplacedOrRetypedAfterBindingAreDetectedBeforeUse() {
        val replaced = object : EntityTable<Record>("replaced") {
            val bound = long("id").bindTo(Record::id)
            val other = long("id")
        }
        assertFailsWith<IllegalStateException> { replaced.bindings }
        val retyped = object : EntityTable<Record>("retyped") {
            val bound = varchar("label").bindTo(Record::URL).transform(save = Int::toString, restore = String::toInt)
        }
        assertFailsWith<IllegalStateException> { retyped.bindings }
    }

    @JvmInline
    private value class Code(val text: String)

    private interface InlineRecord : Entity<InlineRecord> {
        var code: Code
    }

    private class Concrete : Entity<Concrete>

    @Test
    fun unsupportedEntityLayoutsFailClearly() {
        assertFailsWith<IllegalArgumentException> { newEntity(Concrete::class.java) }
        assertFailsWith<IllegalArgumentException> { entityState(Concrete()) }
        val failure = assertFailsWith<IllegalArgumentException> { newEntity(InlineRecord::class.java) }
        assertContains(failure.message.orEmpty(), "unboxed value-class")
    }
}
