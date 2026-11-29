package org.vstu.compprehension.toolchain.tools

import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ToolOutputSchemasTest {
    @Test
    fun `all tool outputs document structured fields`() {
        val methods = listOf(
            DomainService.module(),
            ReasonerService.module(),
            MeaningTreeService.module(),
        ).flatMap { it.methods }

        for (method in methods) {
            @Suppress("UNCHECKED_CAST")
            val properties = method.result.schema["properties"] as? Map<String, Any?>
            assertNotNull(properties, "${method.name} must describe its output properties")
            assertTrue(properties.isNotEmpty(), "${method.name} must describe at least one output property")
        }
    }
}
