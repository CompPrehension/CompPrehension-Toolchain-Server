package org.vstu.compprehension.toolchain.tools

import com.fasterxml.jackson.databind.JsonNode
import org.vstu.compprehension.toolchain.Json
import org.vstu.compprehension.toolchain.rpc.CallContext
import org.vstu.compprehension.toolchain.rpc.Dispatcher
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals

class TpgReasonerTest {
    @Test
    fun `reasoning uses TPG 4 arithmetic and regex in the selected tag`() {
        val module = ReasonerService.module()
        val params = mapOf(
            "model" to mapOf("files" to mapOf(
                "domain.loqi" to "class Item { obj prop i: int; }",
                "tag_demo.loqi" to "class Item { obj prop name: string; }",
                "main.tpg" to """
                    tpg Check(A: Item) {
                        ask (A.i + 1 == 4 and text:regex(A.name, "\\bword\\b")) {
                            true -> { conclude: correct };
                            false -> { conclude: error };
                        }
                    }
                """.trimIndent(),
            )),
            "tag" to "demo",
            "domainLoqi" to """var A = obj item: Item { i = 3; name = "a word!"; }""",
        )
        val result = Dispatcher.invoke(
            module, module.methodsByName.getValue("reason"), Json.mapper.valueToTree(params),
            emptyMap(), CallContext("test", Duration.ofSeconds(60)),
        )
        assertEquals("CORRECT", Json.mapper.valueToTree<JsonNode>(result).get("branchResult").asText())
    }
}
