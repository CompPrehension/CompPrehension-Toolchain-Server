package org.vstu.compprehension.toolchain.mcp

import org.vstu.compprehension.toolchain.rpc.RpcErrorCodes
import org.vstu.compprehension.toolchain.rpc.RpcException
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat

/** Immutable agent skills bundled as classpath resources by Maven. */
class SkillCatalog(files: Map<String, ByteArray>) {
    private data class Resource(val uri: String, val name: String, val bytes: ByteArray) {
        private val mimeType = when (name.substringAfterLast('.')) {
            "md" -> "text/markdown"
            "json" -> "application/json"
            "yaml", "yml" -> "application/yaml"
            "js", "mjs" -> "text/javascript"
            "pdf" -> "application/pdf"
            "loqi", "tpg", "g4", "txt", "LICENSE" -> "text/plain"
            else -> "application/octet-stream"
        }

        fun descriptor() = mapOf("uri" to uri, "name" to name, "mimeType" to mimeType)

        fun digest() = mapOf(
            "uri" to uri,
            "digest" to "sha256:${HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))}",
            "size" to bytes.size,
        )

        fun content(): Map<String, Any?> = buildMap {
            put("uri", uri)
            put("mimeType", mimeType)
            if (mimeType.startsWith("text/") || mimeType in setOf("application/json", "application/yaml")) {
                put("text", bytes.decodeToString(throwOnInvalidSequence = true))
            } else {
                put("blob", Base64.getEncoder().encodeToString(bytes))
            }
        }
    }

    private val resources = files.toSortedMap().map { (path, bytes) ->
        require(path.contains('/') && path.split('/').none { it.isBlank() || it == "." || it == ".." || '\\' in it })
        val name = path.substringBefore('/')
        val relativePath = path.substringAfter('/')
        Resource(URI("skill", name, "/$relativePath", null, null).toASCIIString(), relativePath.substringAfterLast('/'), bytes)
    }.associateBy { it.uri }

    private val skills = files.keys.map { it.substringBefore('/') }.distinct().sorted().associate { name ->
        val uri = "skill://$name/SKILL.md"
        val root = resources.getValue(uri)
        val lines = root.bytes.decodeToString(throwOnInvalidSequence = true).lines()
        val end = lines.drop(1).indexOf("---") + 1
        require(lines.first() == "---" && end > 0) { "Missing SKILL.md frontmatter: $name" }
        val yaml = lines.subList(1, end).joinToString("\n")
        val frontmatter = Yaml(SafeConstructor(LoaderOptions().apply { isAllowDuplicateKeys = false }))
            .load<Map<String, Any?>>(yaml)
        require(frontmatter["name"] == name && frontmatter["description"] is String) { "Invalid SKILL.md frontmatter: $name" }
        val members = resources.values.filter { it.uri.startsWith("skill://$name/") }
        uri to mapOf("uri" to uri, "frontmatter" to frontmatter, "resources" to members.map { it.digest() })
    }

    fun listSkills(): Map<String, Any?> = mapOf("skills" to skills.values.toList())
    fun getSkill(uri: String): Map<String, Any?> = mapOf("skill" to (skills[uri] ?: unknown(uri)))
    fun listResources(): Map<String, Any?> = mapOf("resources" to resources.values.map { it.descriptor() })
    fun readResource(uri: String): Map<String, Any?> = mapOf("contents" to listOf((resources[uri] ?: unknown(uri)).content()))

    fun readDirectory(uri: String): Map<String, Any?> {
        if (uri.endsWith('/')) unknown(uri)
        val prefix = "$uri/"
        val children = resources.values.filter { it.uri.startsWith(prefix) }.associate { resource ->
            val relative = resource.uri.removePrefix(prefix)
            if ('/' in relative) {
                val child = relative.substringBefore('/')
                "$prefix$child" to mapOf("uri" to "$prefix$child", "name" to URI("/$child").path.substring(1), "mimeType" to "inode/directory")
            } else {
                resource.uri to resource.descriptor()
            }
        }
        if (children.isEmpty()) unknown(uri)
        return mapOf("resources" to children.values.toList())
    }

    private fun unknown(uri: String): Nothing = throw RpcException(RpcErrorCodes.INVALID_PARAMS, "Unknown skill resource '$uri'")

    companion object {
        fun load(): SkillCatalog {
            val loader = SkillCatalog::class.java.classLoader
            val paths = loader.getResourceAsStream("skills/index.txt")?.bufferedReader()?.use { it.readLines() }.orEmpty()
            return SkillCatalog(paths.associateWith { path ->
                requireNotNull(loader.getResourceAsStream("skills/$path")) { "Missing bundled skill resource: $path" }.use { it.readBytes() }
            })
        }
    }
}
