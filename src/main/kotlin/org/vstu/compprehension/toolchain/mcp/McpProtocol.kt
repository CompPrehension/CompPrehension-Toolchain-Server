package org.vstu.compprehension.toolchain.mcp

import com.fasterxml.jackson.databind.JsonNode
import org.vstu.compprehension.toolchain.rpc.RpcError
import org.vstu.compprehension.toolchain.rpc.RpcErrorCodes
import java.util.Base64

/** Per-request revision selection and routing-header validation for Streamable HTTP. */
internal object McpProtocol {
    const val MODERN_VERSION = "2026-07-28"
    const val DEFAULT_LEGACY_VERSION = "2025-06-18"
    const val EARLIEST_VERSION = "2025-03-26"
    val legacyVersions = listOf(DEFAULT_LEGACY_VERSION, EARLIEST_VERSION)
    val supportedVersions = listOf(MODERN_VERSION) + legacyVersions

    private const val VERSION_KEY = "io.modelcontextprotocol/protocolVersion"
    private const val CAPABILITIES_KEY = "io.modelcontextprotocol/clientCapabilities"
    private const val CLIENT_INFO_KEY = "io.modelcontextprotocol/clientInfo"

    fun isModern(body: JsonNode, versionHeader: String? = null): Boolean =
        versionHeader == MODERN_VERSION || body.path("method").asText() == "server/discover" ||
            body.path("params").path("_meta").has(VERSION_KEY)

    fun validateHttp(body: JsonNode, header: (String) -> String?): RpcError? {
        val versionHeader = header("MCP-Protocol-Version")
        if (!isModern(body, versionHeader)) {
            if (body.path("method").asText() == "initialize") return null
            val requested = versionHeader ?: EARLIEST_VERSION
            return if (requested in legacyVersions) null else unsupportedVersion(requested)
        }

        val requested = body.path("params").path("_meta").path(VERSION_KEY).takeIf { it.isTextual }?.asText()
        if (versionHeader == null || versionHeader != requested) return headerMismatch("MCP-Protocol-Version")
        validateModernMetadata(body)?.let { return it }
        val method = body.path("method").takeIf { it.isTextual }?.asText()
            ?: return RpcError(RpcErrorCodes.INVALID_REQUEST, "Missing or non-string 'method'")
        if (header("Mcp-Method") != method) return headerMismatch("Mcp-Method")
        val nameField = when (method) {
            "tools/call", "prompts/get" -> "name"
            "resources/read" -> "uri"
            else -> null
        }
        if (nameField != null) {
            val name = body.path("params").path(nameField).takeIf { it.isTextual }?.asText()
                ?: return RpcError(RpcErrorCodes.INVALID_PARAMS, "$method requires '$nameField'")
            if (decodeName(header("Mcp-Name")) != name) return headerMismatch("Mcp-Name")
        }
        return null
    }

    fun validateModernMetadata(body: JsonNode): RpcError? {
        val meta = body.path("params").path("_meta")
        val requested = meta.path(VERSION_KEY).takeIf { it.isTextual }?.asText()
            ?: return RpcError(RpcErrorCodes.INVALID_PARAMS, "Missing or non-string '$VERSION_KEY'")
        if (requested != MODERN_VERSION) return unsupportedVersion(requested)
        if (!meta.path(CAPABILITIES_KEY).isObject) {
            return RpcError(RpcErrorCodes.INVALID_PARAMS, "Missing or invalid '$CAPABILITIES_KEY'")
        }
        // Client identity is optional in the final 2026-07-28 revision.
        meta.get(CLIENT_INFO_KEY)?.let {
            if (!it.isObject || !it.path("name").isTextual || !it.path("version").isTextual) {
                return RpcError(RpcErrorCodes.INVALID_PARAMS, "Invalid '$CLIENT_INFO_KEY'")
            }
        }
        return null
    }

    private fun headerMismatch(name: String) =
        RpcError(-32020, "Header mismatch: missing or inconsistent $name")

    private fun unsupportedVersion(requested: String) =
        RpcError(-32022, "Unsupported protocol version", mapOf(
            "supported" to supportedVersions,
            "requested" to requested,
        ))

    private fun decodeName(value: String?): String? {
        if (value == null || value.any { it !in ' '..'~' && it != '\t' }) return null
        if (!value.startsWith("=?base64?") || !value.endsWith("?=")) return value
        return try {
            Base64.getDecoder().decode(value.removePrefix("=?base64?").removeSuffix("?=")).decodeToString(throwOnInvalidSequence = true)
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: java.nio.charset.CharacterCodingException) {
            null
        }
    }
}
