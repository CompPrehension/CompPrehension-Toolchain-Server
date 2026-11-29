package org.vstu.compprehension.toolchain.rpc

import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Execution limits applied to every tool call. */
data class Limits(
    /** TTL of a tool call when the client does not ask for one. */
    val defaultTtl: Duration = Duration.ofSeconds(60),
    /** Upper bound for a client-requested TTL. */
    val maxTtl: Duration = Duration.ofMinutes(5),
    /** Concurrent tool calls per route (module). */
    val maxConcurrentPerRoute: Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
    /**
     * Concurrent tool calls per client; `0` disables the per-client quota (the default). Many agents
     * on one machine, or every client behind a reverse proxy, share one IP, so the quota is only
     * meaningful when clients identify themselves with `X-Client-Id`.
     */
    val maxConcurrentPerClient: Int = 0,
    /** How long a call may wait for a free slot before it is rejected with BUSY. */
    val queueWait: Duration = Duration.ofSeconds(10),
) {
    init {
        require(!defaultTtl.isNegative && !defaultTtl.isZero) { "defaultTtl must be positive" }
        require(!maxTtl.isNegative && !maxTtl.isZero) { "maxTtl must be positive" }
        require(maxConcurrentPerRoute > 0) { "maxConcurrentPerRoute must be positive" }
        require(maxConcurrentPerClient >= 0) { "maxConcurrentPerClient must not be negative" }
        require(!queueWait.isNegative) { "queueWait must not be negative" }
    }

    /** The TTL to apply: the client's request (if any), capped by [maxTtl]. */
    fun effectiveTtl(requestedMs: Long?): Duration {
        val requested = requestedMs?.takeIf { it > 0 }?.let(Duration::ofMillis) ?: defaultTtl
        return if (requested > maxTtl) maxTtl else requested
    }
}

/** Who issued a call and how long it may run. Built per HTTP request by the transport layer. */
data class CallContext(
    val client: String,
    val ttl: Duration,
)

/**
 * Runs tool calls on a dedicated worker pool with a TTL, per-route and per-client concurrency limits.
 *
 *  - A call that cannot get a slot within [Limits.queueWait] fails fast with [RpcErrorCodes.BUSY].
 *  - A call that does not finish within its TTL fails with [RpcErrorCodes.TIMEOUT]; its worker is
 *    interrupted. Toolchains that check interruption (its_Reasoner) stop; others keep running as a
 *    *zombie* until they return on their own.
 *  - Slots are released by the task itself, not by the waiting thread, so a zombie keeps occupying its
 *    slot: the limits always reflect the CPU that is really busy, and zombies cannot pile up without bound.
 *  - The per-client quota is optional (see [Limits.maxConcurrentPerClient]). Its entries are dropped as soon as a client has no running or waiting calls, so the
 *    client map does not grow with the number of distinct clients ever seen.
 */
class Supervisor(val limits: Limits) {

    private val pool: ExecutorService = ThreadPoolExecutor(
        0, Int.MAX_VALUE, 60, TimeUnit.SECONDS, SynchronousQueue(), NamedDaemonThreads("tool-worker-"),
    )

    private val routes = ConcurrentHashMap<String, RouteState>()
    private val clients = ConcurrentHashMap<String, ClientSlot>()

    fun <T> run(route: String, method: String, call: CallContext, task: () -> T): T {
        val routeState = routes.computeIfAbsent(route) { RouteState(limits.maxConcurrentPerRoute) }
        val clientSlot = if (limits.maxConcurrentPerClient > 0) retainClient(call.client) else null
        var clientAcquired = false
        var routeAcquired = false
        var submitted = false
        try {
            clientAcquired = clientSlot == null ||
                clientSlot.semaphore.tryAcquire(limits.queueWait.toMillis(), TimeUnit.MILLISECONDS)
            if (!clientAcquired) {
                routeState.rejected.incrementAndGet()
                throw busy("Too many concurrent requests from this client (limit ${limits.maxConcurrentPerClient})", route, method)
            }
            routeAcquired = routeState.slots.tryAcquire(limits.queueWait.toMillis(), TimeUnit.MILLISECONDS)
            if (!routeAcquired) {
                routeState.rejected.incrementAndGet()
                throw busy("Route $route is saturated (limit ${limits.maxConcurrentPerRoute} concurrent calls)", route, method)
            }

            val state = AtomicReference(TaskState.RUNNING)
            val future = pool.submit(Callable {
                routeState.inFlight.incrementAndGet()
                try {
                    task()
                } finally {
                    routeState.inFlight.decrementAndGet()
                    if (!state.compareAndSet(TaskState.RUNNING, TaskState.DONE)) {
                        routeState.zombies.decrementAndGet() // abandoned earlier, finished only now
                    }
                    routeState.slots.release()
                    if (clientSlot != null) {
                        clientSlot.semaphore.release()
                        releaseClient(call.client, clientSlot)
                    }
                }
            })
            submitted = true

            return try {
                future.get(call.ttl.toMillis(), TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                // The task may have finished between the timeout and now: then just take its result.
                if (!abandon(future, state, routeState)) return unwrap { future.get() }
                routeState.timedOut.incrementAndGet()
                throw RpcException(
                    RpcErrorCodes.TIMEOUT,
                    "Tool call exceeded its time limit of ${call.ttl.toMillis()} ms",
                    mapOf("ttlMs" to call.ttl.toMillis(), "route" to route, "method" to method),
                )
            } catch (e: InterruptedException) {
                if (!abandon(future, state, routeState)) future.cancel(false)
                Thread.currentThread().interrupt()
                throw RpcException(RpcErrorCodes.INTERNAL_ERROR, "Request thread was interrupted")
            } catch (e: CancellationException) {
                throw RpcException(RpcErrorCodes.INTERNAL_ERROR, "Tool call was cancelled")
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw RpcException(RpcErrorCodes.INTERNAL_ERROR, "Request thread was interrupted")
        } finally {
            if (!submitted) {
                if (routeAcquired) routeState.slots.release()
                if (clientSlot != null) {
                    if (clientAcquired) clientSlot.semaphore.release()
                    releaseClient(call.client, clientSlot)
                }
            }
        }
    }

    /** Snapshot of per-route counters for `/health`. */
    fun stats(): Map<String, RouteStats> =
        routes.entries.sortedBy { it.key }.associate { (route, s) ->
            route to RouteStats(
                inFlight = s.inFlight.get(),
                zombies = s.zombies.get(),
                timedOut = s.timedOut.get(),
                rejected = s.rejected.get(),
                limit = limits.maxConcurrentPerRoute,
            )
        }

    fun zombies(): Int = routes.values.sumOf { it.zombies.get() }

    /** Number of clients that currently have running or waiting calls. */
    fun activeClients(): Int = clients.size

    fun shutdownNow() {
        pool.shutdownNow()
    }

    /** Marks the task abandoned and interrupts it. Returns false when the task had already finished. */
    private fun abandon(future: Future<*>, state: AtomicReference<TaskState>, routeState: RouteState): Boolean {
        if (!state.compareAndSet(TaskState.RUNNING, TaskState.ABANDONED)) return false
        routeState.zombies.incrementAndGet()
        future.cancel(true)
        return true
    }

    private inline fun <T> unwrap(block: () -> T): T =
        try {
            block()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }

    private fun retainClient(client: String): ClientSlot =
        clients.compute(client) { _, existing ->
            (existing ?: ClientSlot(Semaphore(limits.maxConcurrentPerClient))).also { it.users++ }
        }!!

    private fun releaseClient(client: String, slot: ClientSlot) {
        clients.computeIfPresent(client) { _, existing ->
            if (existing !== slot) return@computeIfPresent existing
            existing.users--
            if (existing.users <= 0) null else existing
        }
    }

    private fun busy(message: String, route: String, method: String) =
        RpcException(RpcErrorCodes.BUSY, message, mapOf("route" to route, "method" to method))

    private enum class TaskState { RUNNING, DONE, ABANDONED }

    private class RouteState(limit: Int) {
        val slots = Semaphore(limit)
        val inFlight = AtomicInteger()
        val zombies = AtomicInteger()
        val timedOut = AtomicLong()
        val rejected = AtomicLong()
    }

    /** [users] counts calls holding or waiting for the semaphore; mutated only inside `clients.compute*`. */
    private class ClientSlot(val semaphore: Semaphore) {
        var users = 0
    }

    data class RouteStats(
        val inFlight: Int,
        val zombies: Int,
        val timedOut: Long,
        val rejected: Long,
        val limit: Int,
    )

    private class NamedDaemonThreads(private val prefix: String) : ThreadFactory {
        private val counter = AtomicInteger()
        override fun newThread(r: Runnable): Thread =
            Thread(r, prefix + counter.incrementAndGet()).apply { isDaemon = true }
    }
}
