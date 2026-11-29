package org.vstu.compprehension.toolchain.rpc

import kotlin.test.Test
import kotlin.test.assertTrue

class RegistrySchemasTest {
    @Test
    fun `JSON-RPC file schemas retain multipart ref variants`() {
        @Suppress("UNCHECKED_CAST")
        val fileAlternatives = Schemas.fileSource().getValue("oneOf") as List<Map<String, Any?>>
        @Suppress("UNCHECKED_CAST")
        val fileObjectProperties = fileAlternatives.last().getValue("properties") as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val directoryProperties = Schemas.dirSource().getValue("properties") as Map<String, Any?>

        assertTrue("ref" in fileObjectProperties)
        assertTrue("ref" in directoryProperties)
    }
}
