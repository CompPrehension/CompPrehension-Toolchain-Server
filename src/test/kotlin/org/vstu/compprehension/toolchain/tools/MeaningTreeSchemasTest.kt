package org.vstu.compprehension.toolchain.tools

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MeaningTreeSchemasTest {
    private val methods = MeaningTreeService.module().methodsByName

    @Test
    fun `operation results expose their structured fields`() {
        for (methodName in listOf("translate", "generate")) {
            val schema = methods.getValue(methodName).result.schema
            @Suppress("UNCHECKED_CAST")
            val properties = schema.getValue("properties") as Map<String, Map<String, Any?>>

            assertEquals(setOf("kind", "format", "result"), properties.keys)
            assertEquals(listOf("kind", "format", "result"), schema["required"])
        }
    }

    @Test
    fun `project schema documents string and object forms`() {
        val project = methods.getValue("translate").params.single { it.name == "project" }.schema
        @Suppress("UNCHECKED_CAST")
        val alternatives = project.getValue("oneOf") as List<Map<String, Any?>>

        assertEquals("string", alternatives.first()["type"])
        assertEquals("object", alternatives.last()["type"])
        assertTrue((alternatives.last()["required"] as List<*>).containsAll(listOf("root", "currentFile")))
    }

    @Test
    fun `list and hierarchy results expose their structured fields`() {
        val listSchema = methods.getValue("list-langs").result.schema
        val hierarchySchema = methods.getValue("node-hierarchy").result.schema

        assertEquals(listOf("languages"), listSchema["required"])
        assertEquals(listOf("hierarchy"), hierarchySchema["required"])
    }
}
