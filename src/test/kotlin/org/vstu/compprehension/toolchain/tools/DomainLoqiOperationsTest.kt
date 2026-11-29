package org.vstu.compprehension.toolchain.tools

import its.model.definition.loqi.DomainLoqiBuilder
import org.vstu.compprehension.toolchain.Json
import org.vstu.compprehension.toolchain.rpc.CallContext
import org.vstu.compprehension.toolchain.rpc.Dispatcher
import org.vstu.compprehension.toolchain.rpc.RpcErrorCodes
import org.vstu.compprehension.toolchain.rpc.RpcException
import org.vstu.compprehension.toolchain.rpc.RpcResponse
import java.io.StringReader
import java.time.Duration
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DomainLoqiOperationsTest {
    private val module = DomainService.module()
    private val call = CallContext("test", Duration.ofSeconds(60))

    private fun invoke(method: String, params: Map<String, Any>, parts: Map<String, ByteArray> = emptyMap()): String {
        val result = Dispatcher.invoke(module, module.methodsByName.getValue(method), Json.mapper.valueToTree(params), parts, call)
        return Json.mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(result).get("loqi").asText()
    }

    private fun parse(text: String) = StringReader(text).use(DomainLoqiBuilder::buildDomain)

    @Test
    fun `merge accepts text and base64 payloads and combines definitions`() {
        val loqi = invoke("merge-domain-loqi", mapOf(
            "leftLoqi" to mapOf("text" to "class Thing { class prop rank: int = 1; } [ label = \"base\"; ]"),
            "rightLoqi" to mapOf("base64" to Base64.getEncoder().encodeToString(
                "class Thing { obj prop value: int; }\nobj a : Thing { value = 2; }".toByteArray(Charsets.UTF_8),
            )),
            "validate" to true,
            "separateMetadata" to true,
            "separateClassPropertyValues" to true,
        ))
        val result = parse(loqi)
        assertEquals(1, result.classes.get("Thing")!!.getPropertyValue("rank"))
        assertEquals("base", result.classes.get("Thing")!!.metadata.get("label"))
        assertEquals(2, result.objects.get("a")!!.getPropertyValue("value"))
        assertTrue(loqi.contains("values for class Thing"))
        assertTrue(loqi.contains("meta for class Thing"))
    }

    @Test
    fun `subtract accepts multipart payloads and preserves enum-only results`() {
        val result = parse(invoke("subtract-domain-loqi", mapOf(
            "leftLoqi" to mapOf("ref" to "left"),
            "rightLoqi" to "class Thing\nenum Color { green }",
        ), mapOf("left" to "class Thing\nenum Color { red, green }".toByteArray(Charsets.UTF_8))))
        assertTrue(result.classes.isEmpty())
        assertEquals(listOf("red"), result.enums.get("Color")!!.values.map { it.name })
    }

    @Test
    fun `empty models are accepted and identical subtraction round trips`() {
        val source = "class Thing\nenum Color { red } [ label = \"colors\"; ]"
        val loqi = invoke("subtract-domain-loqi", mapOf("leftLoqi" to source, "rightLoqi" to source))
        assertTrue(parse(loqi).classes.isEmpty())
        assertTrue(parse(loqi).enums.isEmpty())
        val merged = invoke("merge-domain-loqi", mapOf("leftLoqi" to loqi, "rightLoqi" to "class Thing"))
        assertNotNull(parse(merged).classes.get("Thing"))
    }

    @Test
    fun `partial subtraction result can be returned or rejected by validation`() {
        val params = mapOf("leftLoqi" to "class Thing\nobj a : Thing", "rightLoqi" to "class Thing")
        val result = parse(invoke("subtract-domain-loqi", params))
        assertNull(result.classes.get("Thing"))
        assertNotNull(result.objects.get("a"))
        val error = assertFailsWith<RpcException> {
            invoke("subtract-domain-loqi", params + ("validate" to true))
        }
        assertEquals(RpcErrorCodes.TOOL_EXECUTION_ERROR, error.error.code)
    }

    @Test
    fun `subtract only removes matching statements from an object that changed`() {
        val loqi = invoke("subtract-domain-loqi", mapOf(
            "leftLoqi" to "obj a : Thing { x = 1; y = 5; next(b); }",
            "rightLoqi" to "obj a : Thing { x = 2; y = 5; next(c); }",
        ))
        val a = assertNotNull(parse(loqi).objects.get("a"))
        assertEquals(listOf("x" to 1), a.definedPropertyValues.map { it.propertyName to it.value })
        assertEquals(listOf(listOf("b")), a.relationshipLinks.map { it.objectNames })
    }

    @Test
    fun `merge conflicts and malformed LOQI become tool errors`() {
        for (right in listOf("class Thing { obj prop value: string; }", "class {")) {
            val error = assertFailsWith<RpcException> {
                invoke("merge-domain-loqi", mapOf(
                    "leftLoqi" to "class Thing { obj prop value: int; }",
                    "rightLoqi" to right,
                ))
            }
            assertEquals(RpcErrorCodes.TOOL_EXECUTION_ERROR, error.error.code)
        }
    }

    @Test
    fun `both operations require two payloads through JSON-RPC dispatch`() {
        for (method in listOf("merge-domain-loqi", "subtract-domain-loqi")) {
            for (missing in listOf("leftLoqi", "rightLoqi")) {
                val request = Json.mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(mapOf(
                    "jsonrpc" to "2.0", "id" to 1, "method" to method,
                    "params" to (mapOf("leftLoqi" to "", "rightLoqi" to "") - missing),
                ))
                val response = Dispatcher.handle(module, request, emptyMap(), call) as RpcResponse
                assertEquals(RpcErrorCodes.INVALID_PARAMS, response.error?.code)
                assertTrue(response.error!!.message.contains(missing))
            }
        }
    }
}
