package org.vstu.compprehension.toolchain.tools

import com.fasterxml.jackson.databind.JsonNode
import org.vstu.compprehension.toolchain.Json
import org.vstu.compprehension.toolchain.rpc.CallContext
import org.vstu.compprehension.toolchain.rpc.Dispatcher
import java.time.Duration
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * translate/generate run without a global lock: each call numbers nodes and tokens from its own
 * per-thread counters, so parallel calls must give byte-identical output to sequential ones.
 */
class MeaningTreeConcurrencyTest {
    private val module = MeaningTreeService.module()
    private val call = CallContext("test", Duration.ofSeconds(60))

    private val code = """
        def f(n):
            total = 0
            for i in range(n):
                if i % 2 == 0:
                    total += i * 3
            return total
        print(f(10))
    """.trimIndent() + "\n"

    private fun invoke(method: String, params: Map<String, Any?>): String {
        val result = Dispatcher.invoke(
            module, module.methodsByName.getValue(method), Json.mapper.valueToTree(params), emptyMap(), call,
        )
        return Json.mapper.valueToTree<JsonNode>(result).get("result").asText()
    }

    private fun serialize() = invoke("translate", mapOf("from" to "python", "serialize" to "json", "code" to code))
    private fun tokens() = invoke("translate", mapOf("from" to "python", "to" to "java", "tokenize" to true, "code" to code))

    private fun <T> inParallel(threads: Int, task: () -> T): List<T> {
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val barrier = CyclicBarrier(threads)
            val futures = (1..threads).map { pool.submit<T> { barrier.await(); task() } }
            return futures.map { it.get(60, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `parallel translate serializes the same node ids as a sequential run`() {
        val expected = serialize()
        assertEquals(expected, serialize(), "sequential calls are deterministic")
        assertTrue(expected.contains("\"id\""), "serialized tree carries node ids")
        inParallel(8) { serialize() }.forEach { assertEquals(expected, it) }
    }

    @Test
    fun `parallel tokenize assigns the same token ids as a sequential run`() {
        val expected = tokens()
        assertEquals(expected, tokens(), "the first call is numbered like every later one")
        inParallel(8) { tokens() }.forEach { assertEquals(expected, it) }
    }

    @Test
    fun `generate from the same tree is deterministic across calls`() {
        val tree = serialize()
        val params = mapOf("input" to tree, "format" to "json", "inputType" to "node", "serialize" to "json")
        val expected = invoke("generate", params)
        inParallel(4) { invoke("generate", params) }.forEach { assertEquals(expected, it) }
    }
}
