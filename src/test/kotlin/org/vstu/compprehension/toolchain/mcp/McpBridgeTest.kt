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
    private val skillCatalog = SkillCatalog(mapOf(
        "demo/SKILL.md" to "---\nname: demo\ndescription: A demo skill\nmetadata:\n  version: '1'\n---\n# Demo\n".toByteArray(),
        "demo/references/guide.md" to "hello".toByteArray(),
        "demo/assets/example.pdf" to byteArrayOf(0, 1, 2),
    ))
    private val bridge = McpBridge(listOf(module), "test-server", "1.0", skillCatalog)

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
        val initialize = Json.parse("""{"jsonrpc":"2.0","id":1,"method":"initialize"}""")
        val list = Json.parse("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
        assertNull(McpProtocol.validateHttp(initialize) { "unsupported" })
        assertNull(McpProtocol.validateHttp(list) { McpBridge.DEFAULT_PROTOCOL_VERSION })
        assertNull(McpProtocol.validateHttp(list) { null })
        assertNotNull(McpProtocol.validateHttp(list) { "1900-01-01" })
    }

    @Test
    fun `modern discovery and tool calls use complete results and cache metadata`() {
        val discovered = modern("server/discover").at("/result")
        assertEquals("complete", discovered.path("resultType").asText())
        assertTrue(discovered.path("supportedVersions").any { it.asText() == McpProtocol.MODERN_VERSION })
        assertTrue(discovered.path("capabilities").path("tools").isObject)
        assertEquals("test-server", discovered.at("/_meta/io.modelcontextprotocol~1serverInfo/name").asText())
        assertEquals("private", discovered.path("cacheScope").asText())
        assertTrue(discovered.path("ttlMs").asLong() >= 0)

        val listed = modern("tools/list").at("/result")
        assertEquals("complete", listed.path("resultType").asText())
        assertEquals("test__inspect", listed.at("/tools/0/name").asText())
        assertTrue(listed.has("ttlMs"))

        val called = modern("tools/call", ""","name":"test__inspect","arguments":{"file":"a","directory":{"files":{}}}""")
        assertEquals("complete", called.at("/result/resultType").asText())
        assertEquals("ok", called.at("/result/structuredContent/value").asText())
        assertFalse(called.path("result").has("ttlMs"))
        assertFalse(handle("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""").path("result").has("resultType"))
    }

    @Test
    fun `modern requests require matching routing headers and metadata`() {
        val request = modernRequest("tools/call", ""","name":"test__inspect","arguments":{}""")
        val headers = mapOf(
            "MCP-Protocol-Version" to McpProtocol.MODERN_VERSION,
            "Mcp-Method" to "tools/call",
            "Mcp-Name" to "test__inspect",
        )
        assertNull(McpProtocol.validateHttp(request, headers::get))
        for (missing in headers.keys) {
            assertEquals(-32020, McpProtocol.validateHttp(request, (headers - missing)::get)?.code)
        }
        assertEquals(-32020, McpProtocol.validateHttp(request, (headers + ("Mcp-Name" to "other"))::get)?.code)
        val unsupported = modernRequest("tools/list").toString().replace(McpProtocol.MODERN_VERSION, "2099-01-01")
        val error = McpProtocol.validateHttp(Json.parse(unsupported)) { if (it == "MCP-Protocol-Version") "2099-01-01" else null }
        assertEquals(-32022, error?.code)
        assertEquals(-32020, McpProtocol.validateHttp(Json.parse(unsupported), headers::get)?.code)
        assertEquals(-32602, handle("""{"jsonrpc":"2.0","id":1,"method":"server/discover"}""").at("/error/code").asInt())
        assertEquals(-32601, modern("ping").at("/error/code").asInt())
    }

    @Test
    fun `skills are discoverable with complete manifests and readable resources`() {
        val discovered = modern("server/discover")
        assertTrue(discovered.at("/result/capabilities/extensions/io.modelcontextprotocol~1skills/directoryRead").asBoolean())
        val skill = modern("skills/list").at("/result/skills/0")
        assertEquals("skill://demo/SKILL.md", skill.path("uri").asText())
        assertEquals("A demo skill", skill.at("/frontmatter/description").asText())
        assertEquals("1", skill.at("/frontmatter/metadata/version").asText())
        assertEquals(3, skill.path("resources").size())
        assertEquals(skill, resource("skills/get", "skill://demo/SKILL.md").at("/result/skill"))
        val guide = skill.path("resources").single { it.path("uri").asText().endsWith("guide.md") }
        assertEquals("sha256:2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824", guide.path("digest").asText())
        assertEquals(5, guide.path("size").asInt())
        assertEquals("hello", resource("resources/read", "skill://demo/references/guide.md").at("/result/contents/0/text").asText())
        assertEquals("AAEC", resource("resources/read", "skill://demo/assets/example.pdf").at("/result/contents/0/blob").asText())
        val directory = resource("resources/directory/read", "skill://demo").at("/result/resources")
        assertEquals(3, directory.size())
        assertTrue(directory.any { it.path("mimeType").asText() == "inode/directory" && it.path("name").asText() == "references" })
        assertEquals(3, handle("""{"jsonrpc":"2.0","id":1,"method":"resources/list"}""").at("/result/resources").size())
        assertTrue(initialize(McpProtocol.DEFAULT_LEGACY_VERSION).at("/result/capabilities/resources").isObject)
        assertEquals(-32602, resource("resources/read", "skill://demo/../anything").at("/error/code").asInt())
    }

    @Test
    fun `skills and resources lists are empty without bundled skills`() {
        val empty = McpBridge(listOf(module), "test-server", "1.0", SkillCatalog(emptyMap()))
        val call = CallContext("test", java.time.Duration.ofSeconds(60))
        for ((method, field) in listOf("skills/list" to "skills", "resources/list" to "resources")) {
            val response = Json.mapper.valueToTree<JsonNode>(empty.handle(modernRequest(method), call))
            assertTrue(response.at("/result/$field").isArray)
            assertEquals(0, response.at("/result/$field").size())
        }
    }

    private fun modern(method: String, extra: String = ""): JsonNode =
        handle(modernRequest(method, extra).toString())

    private fun resource(method: String, uri: String): JsonNode = modern(method, ",\"uri\":\"$uri\"")

    private fun modernRequest(method: String, extra: String = ""): JsonNode = Json.parse(
        """{"jsonrpc":"2.0","id":1,"method":"$method","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}$extra}}"""
    )

    private fun initialize(protocolVersion: String): JsonNode = handle(
        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"$protocolVersion","capabilities":{},"clientInfo":{"name":"test","version":"1"}}}"""
    )

    private fun handle(request: String): JsonNode =
        Json.mapper.valueToTree(bridge.handle(Json.parse(request), CallContext("test", java.time.Duration.ofSeconds(60))))
}

