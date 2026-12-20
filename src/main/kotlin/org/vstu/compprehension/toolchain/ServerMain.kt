package org.vstu.compprehension.toolchain

import com.fasterxml.jackson.databind.node.NullNode
import io.javalin.Javalin
import io.javalin.compression.CompressionStrategy
import io.javalin.compression.Gzip
import io.javalin.config.SizeUnit
import io.javalin.http.Context
import org.vstu.compprehension.toolchain.docs.HtmlDocs
import org.vstu.compprehension.toolchain.docs.OpenRpc
import org.vstu.compprehension.toolchain.mcp.McpBridge
import org.vstu.compprehension.toolchain.mcp.McpProtocol
import org.vstu.compprehension.toolchain.rpc.CallContext
import org.vstu.compprehension.toolchain.rpc.Dispatcher
import org.vstu.compprehension.toolchain.rpc.Limits
import org.vstu.compprehension.toolchain.rpc.RpcError
import org.vstu.compprehension.toolchain.rpc.RpcErrorCodes
import org.vstu.compprehension.toolchain.rpc.RpcResponse
import org.vstu.compprehension.toolchain.rpc.Supervisor
import org.vstu.compprehension.toolchain.rpc.ToolModule
import org.vstu.compprehension.toolchain.tools.DomainService
import org.vstu.compprehension.toolchain.tools.MeaningTreeService
import org.vstu.compprehension.toolchain.tools.ReasonerService
import java.time.Duration

const val SERVER_NAME = "compph-toolchain-server"
const val SERVER_VERSION = "0.2.0"

private val MODULES: List<ToolModule> = listOf(
    DomainService.module(),
    ReasonerService.module(),
    MeaningTreeService.module(),
)

/**
 * Health / self-description payload built from the tool registry ([MODULES]) and the live execution
 * counters. The status is `degraded` while any abandoned (timed-out but still running) call exists.
 */
private fun healthPayload(supervisor: Supervisor): Map<String, Any?> = mapOf(
    "status" to if (supervisor.zombies() > 0) "degraded" else "ok",
    "server" to SERVER_NAME,
    "version" to SERVER_VERSION,
    "execution" to mapOf(
        "limits" to with(supervisor.limits) {
            mapOf(
                "requestTtlMs" to defaultTtl.toMillis(),
                "requestTtlMaxMs" to maxTtl.toMillis(),
                "maxConcurrentPerRoute" to maxConcurrentPerRoute,
                "maxConcurrentPerClient" to maxConcurrentPerClient,
                "queueWaitMs" to queueWait.toMillis(),
                "maxBatchSize" to Dispatcher.maxBatchSize,
            )
        },
        "zombies" to supervisor.zombies(),
        "activeClients" to supervisor.activeClients(),
        "routes" to supervisor.stats(),
    ),
    "tools" to MODULES.map { module ->
        mapOf(
            "name" to module.title,
            "description" to module.description,
            "route" to module.route,
            "docs" to "${module.route}/docs",
            "openrpc" to "${module.route}/openrpc.json",
        )
    },
)

private val TRUTHY = setOf("true", "1", "yes", "on")

/** Reads a numeric setting; fails start-up with a clear message instead of silently using a default. */
private fun envLong(key: String, default: Long, min: Long): Long {
    val raw = Env[key]?.trim()?.takeIf { it.isNotEmpty() } ?: return default
    val value = raw.toLongOrNull() ?: error("$key must be an integer, got '$raw'")
    require(value >= min) { "$key must be >= $min, got $value" }
    return value
}

private fun envInt(key: String, default: Int, min: Int): Int {
    val value = envLong(key, default.toLong(), min.toLong())
    require(value <= Int.MAX_VALUE) { "$key is too large: $value" }
    return value.toInt()
}

private fun limitsFromEnv(): Limits {
    val defaults = Limits()
    return Limits(
        defaultTtl = Duration.ofMillis(envLong("REQUEST_TTL_MS", defaults.defaultTtl.toMillis(), 1)),
        maxTtl = Duration.ofMillis(envLong("REQUEST_TTL_MAX_MS", defaults.maxTtl.toMillis(), 1)),
        maxConcurrentPerRoute = envInt("MAX_CONCURRENT_PER_ROUTE", defaults.maxConcurrentPerRoute, 1),
        maxConcurrentPerClient = envInt("MAX_CONCURRENT_PER_CLIENT", defaults.maxConcurrentPerClient, 0),
        queueWait = Duration.ofMillis(envLong("QUEUE_WAIT_MS", defaults.queueWait.toMillis(), 0)),
    )
}

/** Longest accepted `X-Client-Id`; longer values are truncated. */
private const val MAX_CLIENT_ID_LENGTH = 128

/**
 * Builds the execution context of one HTTP request. The client key is the self-declared `X-Client-Id`
 * header (fairness between cooperating clients, not security), falling back to the remote IP. Several
 * agents on one machine share an IP, so they should send distinct `X-Client-Id`s when the per-client
 * quota is enabled. The TTL comes from an optional `X-Request-Timeout` header in milliseconds, capped
 * by the server maximum.
 */
private fun callContext(ctx: Context, limits: Limits): CallContext {
    val clientId = ctx.header("X-Client-Id")?.trim()?.take(MAX_CLIENT_ID_LENGTH)?.takeIf { it.isNotEmpty() }
    val client = clientId?.let { "id:$it" } ?: "ip:${ctx.ip()}"
    val requestedTtl = ctx.header("X-Request-Timeout")?.trim()?.toLongOrNull()
    return CallContext(client, limits.effectiveTtl(requestedTtl))
}

fun main(args: Array<String>) {
    val host = Env["HOST"] ?: "0.0.0.0"
    val port = (args.firstOrNull() ?: Env["PORT"])?.toIntOrNull() ?: 8080
    Auth.secret = Env["ACCESS_SECRET"]?.takeIf { it.isNotBlank() }
    LocalFilesDiscovery.enabled = Env["LOCAL_FILES_DISCOVERY"]?.trim()?.lowercase() in TRUTHY
    val maxRequestSizeMb = envLong("MAX_REQUEST_SIZE_MB", 64, 1)
    val limits = limitsFromEnv()
    val supervisor = Supervisor(limits)
    Dispatcher.supervisor = supervisor
    Dispatcher.maxBatchSize = envInt("MAX_BATCH_SIZE", 100, 1)

    val app = Javalin.create { config ->
        config.showJavalinBanner = false
        // One size limit for both transports: plain bodies (JSON) and multipart uploads.
        config.http.maxRequestSize = maxRequestSizeMb * 1024 * 1024
        config.jetty.multipartConfig.maxTotalRequestSize(maxRequestSizeMb, SizeUnit.MB)
        config.jetty.multipartConfig.maxFileSize(maxRequestSizeMb, SizeUnit.MB)
        config.http.customCompression(CompressionStrategy(null, Gzip()).apply {
            defaultMinSizeForCompression = 512 * 1024
        })
    }

    val mcp = McpBridge(MODULES, SERVER_NAME, SERVER_VERSION)
    val mcpAllowedOrigins = Env["MCP_ALLOWED_ORIGINS"].orEmpty().split(',').map(String::trim).filter(String::isNotEmpty).toSet()

    app.get("/") { ctx -> ctx.html(HtmlDocs.index(MODULES, SERVER_VERSION)) }
    app.get("/health") { ctx ->
        val payload = healthPayload(supervisor)
        // 503 lets a container healthcheck / watchdog restart a server that has stuck calls.
        ctx.status(if (payload["status"] == "ok") 200 else 503)
            .contentType("application/json").result(Json.writeString(payload))
    }

    app.post("/mcp") { ctx -> handleMcp(mcp, ctx, limits, mcpAllowedOrigins) }
    app.get("/mcp") { ctx -> ctx.status(405) } // no server-initiated SSE stream; request/response only
    app.delete("/mcp") { ctx -> ctx.status(405) } // no MCP sessions

    for (module in MODULES) {
        app.post(module.route) { ctx -> handleRpc(module, ctx, limits) }
        app.get("${module.route}/openrpc.json") { ctx ->
            ctx.contentType("application/json").result(Json.writeString(OpenRpc.document(module, SERVER_VERSION, module.route)))
        }
        app.get("${module.route}/docs") { ctx -> ctx.html(HtmlDocs.modulePage(module, SERVER_VERSION)) }
    }

    app.start(host, port)

    println("CompPrehension Toolchain Server $SERVER_VERSION listening on http://$host:$port")
    println("Docs:  http://$host:$port/")
    println(if (Auth.isConfigured()) "Access secret: ENABLED (send 'X-Access-Secret' header)" else "Access secret: disabled (open access)")
    println(if (LocalFilesDiscovery.isEnabled()) "Local files discovery: ENABLED (clients may reference local paths)" else "Local files discovery: disabled (payload-only mode)")
    println(
        "Limits: TTL ${limits.defaultTtl.toMillis()} ms (max ${limits.maxTtl.toMillis()} ms), " +
            "${limits.maxConcurrentPerRoute} concurrent calls per route, " +
            (if (limits.maxConcurrentPerClient > 0) "${limits.maxConcurrentPerClient} per client" else "no per-client quota") +
            ", request size $maxRequestSizeMb MiB"
    )
    MODULES.forEach { println("  POST ${it.route}   (docs: ${it.route}/docs)") }
    println("  POST /mcp             (MCP Streamable HTTP: all tools)")
}

private fun handleMcp(mcp: McpBridge, ctx: Context, limits: Limits, allowedOrigins: Set<String>) {
    val origin = ctx.header("Origin")
    if (origin != null && origin !in allowedOrigins) {
        ctx.status(403).contentType("application/json")
            .result(Json.writeString(mapOf("error" to "Forbidden: MCP Origin is not allowed")))
        return
    }
    if (!Auth.authorized(ctx)) {
        ctx.status(403).contentType("application/json")
            .result(Json.writeString(mapOf("error" to "Forbidden: missing or invalid access secret")))
        return
    }
    val body = try {
        Json.parse(ctx.body())
    } catch (e: Exception) {
        return writeError(ctx, RpcErrorCodes.PARSE_ERROR, "Invalid JSON: ${e.message}")
    }
    McpProtocol.validateHttp(body, ctx::header)?.let { error ->
        ctx.status(400).contentType("application/json").result(Json.writeString(
            RpcResponse.failure(body.get("id") ?: NullNode.instance, error)
        ))
        return
    }
    val result = mcp.handle(body, callContext(ctx, limits))
    if (result == null) {
        ctx.status(202) // notification: accepted, no response body
    } else {
        if (McpProtocol.isModern(body, ctx.header("MCP-Protocol-Version"))) {
            when (result.error?.code) {
                RpcErrorCodes.METHOD_NOT_FOUND -> ctx.status(404)
                RpcErrorCodes.INVALID_PARAMS, RpcErrorCodes.INVALID_REQUEST -> ctx.status(400)
            }
        }
        ctx.contentType("application/json").result(Json.writeString(result))
    }
}

private fun handleRpc(module: ToolModule, ctx: Context, limits: Limits) {
    if (!Auth.authorized(ctx)) {
        ctx.status(403).contentType("application/json")
            .result(Json.writeString(mapOf("error" to "Forbidden: missing or invalid access secret")))
        return
    }
    val parts = LinkedHashMap<String, ByteArray>()
    val bodyText: String
    try {
        if (ctx.isMultipartFormData()) {
            ctx.uploadedFileMap().forEach { (field, files) ->
                files.firstOrNull()?.let { file ->
                    val bytes = file.content().readBytes()
                    parts[field] = bytes
                    val filename = file.filename()
                    if (!filename.isNullOrBlank() && !parts.containsKey(filename)) parts[filename] = bytes
                }
            }
            bodyText = ctx.formParam("request")
                ?: parts["request"]?.toString(Charsets.UTF_8)
                ?: return writeError(ctx, RpcErrorCodes.INVALID_REQUEST,
                    "multipart/form-data request must include a 'request' field with the JSON-RPC body")
        } else {
            bodyText = ctx.body()
        }
    } catch (e: Exception) {
        return writeError(ctx, RpcErrorCodes.INTERNAL_ERROR, "Failed to read request: ${e.message}")
    }

    val body = try {
        Json.parse(bodyText)
    } catch (e: Exception) {
        return writeError(ctx, RpcErrorCodes.PARSE_ERROR, "Invalid JSON: ${e.message}")
    }

    val result = Dispatcher.handle(module, body, parts, callContext(ctx, limits))
    if (result == null) {
        ctx.status(204)
    } else {
        ctx.contentType("application/json").result(Json.writeString(result))
    }
}

private fun writeError(ctx: Context, code: Int, message: String) {
    val response = RpcResponse.failure(NullNode.instance, RpcError(code, message))
    ctx.status(200).contentType("application/json").result(Json.writeString(response))
}
