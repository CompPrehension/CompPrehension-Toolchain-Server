package org.vstu.compprehension.toolchain.rpc

import org.vstu.compprehension.toolchain.Json
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SupervisorTest {
    private val supervisors = mutableListOf<Supervisor>()
    private val background = Executors.newCachedThreadPool()

    @AfterTest
    fun tearDown() {
        background.shutdownNow()
        supervisors.forEach { it.shutdownNow() }
    }

    private fun supervisor(
        perRoute: Int = 4,
        perClient: Int = 0,
        queueWait: Duration = Duration.ofMillis(50),
    ) = Supervisor(
        Limits(
            defaultTtl = Duration.ofSeconds(5),
            maxTtl = Duration.ofSeconds(10),
            maxConcurrentPerRoute = perRoute,
            maxConcurrentPerClient = perClient,
            queueWait = queueWait,
        )
    ).also { supervisors += it }

    private fun call(client: String = "c", ttlMs: Long = 5_000) = CallContext(client, Duration.ofMillis(ttlMs))

    /** Starts a call that blocks until [release] is counted down; returns once the call is running. */
    private fun startBlocking(s: Supervisor, client: String = "c", release: CountDownLatch) {
        val started = CountDownLatch(1)
        background.submit { s.run("/r", "m", call(client)) { started.countDown(); release.await() } }
        assertTrue(started.await(5, TimeUnit.SECONDS))
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "condition not reached in time" }
            Thread.sleep(10)
        }
    }

    @Test
    fun `returns the result and rethrows the task's own exception`() {
        val s = supervisor()
        assertEquals(42, s.run("/r", "m", call()) { 42 })
        val error = assertFailsWith<IllegalStateException> { s.run("/r", "m", call()) { error("boom") } }
        assertEquals("boom", error.message)
        assertEquals(0, s.stats().getValue("/r").inFlight)
    }

    @Test
    fun `interruptible call times out and is stopped`() {
        val s = supervisor()
        val error = assertFailsWith<RpcException> { s.run("/r", "m", call(ttlMs = 100)) { Thread.sleep(60_000) } }
        assertEquals(RpcErrorCodes.TIMEOUT, error.error.code)
        waitUntil { s.stats().getValue("/r").inFlight == 0 }
        assertEquals(0, s.zombies())
        assertEquals(1, s.stats().getValue("/r").timedOut)
    }

    @Test
    fun `non-interruptible call becomes a zombie that keeps its slot until it returns`() {
        val s = supervisor(perRoute = 1)
        val release = AtomicBoolean(false)
        val error = assertFailsWith<RpcException> {
            s.run("/r", "m", call(ttlMs = 100)) {
                while (!release.get()) Thread.onSpinWait() // ignores interruption, like meaning_tree
            }
        }
        assertEquals(RpcErrorCodes.TIMEOUT, error.error.code)
        assertEquals(1, s.zombies())

        val busy = assertFailsWith<RpcException> { s.run("/r", "m", call()) { 1 } }
        assertEquals(RpcErrorCodes.BUSY, busy.error.code, "the zombie still occupies the only slot")

        release.set(true)
        waitUntil { s.zombies() == 0 }
        assertEquals(1, s.run("/r", "m", call()) { 1 })
    }

    @Test
    fun `route limit rejects with BUSY after the queue wait`() {
        val s = supervisor(perRoute = 1)
        val release = CountDownLatch(1)
        startBlocking(s, release = release)
        val error = assertFailsWith<RpcException> { s.run("/r", "m", call("other")) { 1 } }
        assertEquals(RpcErrorCodes.BUSY, error.error.code)
        assertEquals(1, s.stats().getValue("/r").rejected)
        assertEquals(7, s.run("/other-route", "m", call("other")) { 7 }, "routes have separate limits")
        release.countDown()
    }

    @Test
    fun `waiting caller gets the slot when it frees up within the queue wait`() {
        val s = supervisor(perRoute = 1, queueWait = Duration.ofSeconds(5))
        val release = CountDownLatch(1)
        startBlocking(s, release = release)
        background.submit { Thread.sleep(100); release.countDown() }
        assertEquals(1, s.run("/r", "m", call("other")) { 1 })
    }

    @Test
    fun `calls from one machine are not limited per client by default`() {
        val s = supervisor(perRoute = 4, perClient = 0)
        val release = CountDownLatch(1)
        repeat(3) { startBlocking(s, client = "ip:127.0.0.1", release = release) }
        assertEquals(1, s.run("/r", "m", call("ip:127.0.0.1")) { 1 })
        assertEquals(0, s.activeClients(), "no per-client bookkeeping when the quota is off")
        release.countDown()
    }

    @Test
    fun `per-client quota isolates clients and forgets idle ones`() {
        val s = supervisor(perRoute = 4, perClient = 1)
        val release = CountDownLatch(1)
        startBlocking(s, client = "id:a", release = release)
        val error = assertFailsWith<RpcException> { s.run("/r", "m", call("id:a")) { 1 } }
        assertEquals(RpcErrorCodes.BUSY, error.error.code)
        assertEquals(1, s.run("/r", "m", call("id:b")) { 1 })

        release.countDown()
        waitUntil { s.stats().getValue("/r").inFlight == 0 }
        assertEquals(0, s.activeClients())
    }

    @Test
    fun `client-requested TTL is capped by the server maximum`() {
        val limits = Limits(defaultTtl = Duration.ofSeconds(60), maxTtl = Duration.ofSeconds(120))
        assertEquals(Duration.ofSeconds(60), limits.effectiveTtl(null))
        assertEquals(Duration.ofSeconds(60), limits.effectiveTtl(0))
        assertEquals(Duration.ofMillis(500), limits.effectiveTtl(500))
        assertEquals(Duration.ofSeconds(120), limits.effectiveTtl(10_000_000))
    }

    @Test
    fun `abandoned call keeps its temporary files until it really stops`() {
        // Initialize the JDK's temp-directory random generator before starting the short TTL.
        Files.delete(Files.createTempDirectory("compph-test-"))
        val dir = AtomicReference<Path>()
        val release = AtomicBoolean(false)
        val method = RpcMethod(
            name = "hold", summary = "", description = "", params = emptyList(),
            result = ResultDoc("result", "", Schemas.any()),
        ) { call ->
            dir.set(call.workspace.materializeDir(call.params?.get("model"), "model"))
            while (!release.get()) Thread.onSpinWait()
            null
        }
        val module = ToolModule("/rpc/test", "test", "", listOf(method))
        val params = Json.mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(
            mapOf("model" to mapOf("files" to mapOf("a.txt" to "x")))
        )

        val previous = Dispatcher.supervisor
        Dispatcher.supervisor = supervisor()
        try {
            val error = assertFailsWith<RpcException> {
                Dispatcher.invoke(module, method, params, emptyMap(), call(ttlMs = 200))
            }
            assertEquals(RpcErrorCodes.TIMEOUT, error.error.code)
            assertTrue(Files.exists(dir.get().resolve("a.txt")), "files must survive while the zombie runs")

            release.set(true)
            waitUntil { !Files.exists(dir.get()) }
            assertFalse(Files.exists(dir.get()))
        } finally {
            release.set(true)
            Dispatcher.supervisor = previous
        }
    }
}
