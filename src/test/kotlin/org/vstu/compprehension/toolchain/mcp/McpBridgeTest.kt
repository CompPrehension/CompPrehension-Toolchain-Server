package org.vstu.compprehension.toolchain.mcp

import com.fasterxml.jackson.databind.JsonNode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.vstu.compprehension.toolchain.Json
import org.vstu.compprehension.toolchain.rpc.CallContext
import org.vstu.compprehension.toolchain.rpc.ParamDoc
import org.vstu.compprehension.toolchain.rpc.ResultDoc
import org.vstu.compprehension.toolchain.rpc.RpcMethod
import org.vstu.compprehension.toolchain.rpc.Schemas
import org.vstu.compprehension.toolchain.rpc.ToolModule

class McpBridgeTest {
    private val module = ToolModule(
        route = "/rpc/test",
        title = "test",
        description = "Test module",
        methods = listOf(
            RpcMethod(
                name = "inspect",
                summary = "Inspect payloads",
                description = "Test schema projection.",
                params = listOf(
                    ParamDoc("file", "File", true, Schemas.fileSource()),
                    ParamDoc("directory", "Directory", true, Schemas.dirSource()),
                ),
                result = ResultDoc(
                    "result",
                    "Structured result",
                    Schemas.objectSchema(mapOf("value" to Schemas.string())),
                ),
            ) { mapOf("value" to "ok") },
        ),
    )
    private val bridge = McpBridge(listOf(module), "test-server", "1.0")

    @Test
    fun `MCP schemas omit multipart ref variants`() {
        val response = handle("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
        val tool = response.at("/result/tools/0")
        val fileSchema = tool.at("/inputSchema/properties/file")
        val directorySchema = tool.at("/inputSchema/properties/directory")

        assertFalse(fileSchema.toString().contains("\"ref\""))
        assertFalse(directorySchema.toString().contains("\"ref\""))
        assertEquals("string", tool.at("/outputSchema/properties/value/type").asText())
        assertTrue(tool.at("/outputSchema/required").any { it.asText() == "value" })
    }

    @Test
    fun `initialize negotiates only supported versions`() {
        val supported = initialize(McpBridge.DEFAULT_PROTOCOL_VERSION)
        val unsupported = initialize("1900-01-01")

        assertEquals(McpBridge.DEFAULT_PROTOCOL_VERSION, supported.at("/result/protocolVersion").asText())
        assertEquals(McpBridge.DEFAULT_PROTOCOL_VERSION, unsupported.at("/result/protocolVersion").asText())
    }

    @Test
    fun `initialize requires protocol version`() {
        val response = handle(
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"capabilities":{},"clientInfo":{"name":"test","version":"1"}}}"""
        )

        assertEquals(-32602, response.at("/error/code").asInt())
    }

    @Test
    fun `protocol header validation supports negotiated and legacy versions`() {
        assertNull(McpBridge.protocolVersionError("initialize", "unsupported"))
        assertNull(McpBridge.protocolVersionError("tools/list", McpBridge.DEFAULT_PROTOCOL_VERSION))
        assertNull(McpBridge.protocolVersionError("tools/list", null))
        assertNotNull(McpBridge.protocolVersionError("tools/list", "1900-01-01"))
    }

    private fun initialize(protocolVersion: String): JsonNode = handle(
        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"$protocolVersion","capabilities":{},"clientInfo":{"name":"test","version":"1"}}}"""
    )

    private fun handle(request: String): JsonNode =
        Json.mapper.valueToTree(bridge.handle(Json.parse(request), CallContext("test", java.time.Duration.ofSeconds(60))))
}

