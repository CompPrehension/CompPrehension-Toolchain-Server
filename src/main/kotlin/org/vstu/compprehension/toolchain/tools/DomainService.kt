package org.vstu.compprehension.toolchain.tools

import com.fasterxml.jackson.databind.JsonNode
import its.model.DirectoryScanUtils
import its.model.DomainSolvingModel
import its.model.definition.DomainModel
import its.model.definition.compat.DomainDictionariesRDFBuilder
import its.model.definition.loqi.DomainLoqiBuilder
import its.model.definition.loqi.DomainLoqiWriter
import its.model.definition.loqi.LoqiWriteOptions
import its.model.definition.loqi.TreeLoqiBuilder
import its.model.definition.loqi.TreeLoqiWriter
import its.model.definition.rdf.DomainRDFFiller
import its.model.definition.rdf.DomainRDFWriter
import its.model.definition.rdf.RDFUtils
import its.model.nodes.DecisionTree
import its.model.nodes.DecisionTreeNode
import its.model.nodes.allNodes
import its.model.nodes.childrenSummary
import its.model.nodes.toJsonMap
import its.model.nodes.toView
import its.model.nodes.xml.DecisionTreeXMLBuilder
import its.model.nodes.xml.DecisionTreeXMLWriter
import org.vstu.compprehension.toolchain.boolOr
import org.vstu.compprehension.toolchain.child
import org.vstu.compprehension.toolchain.intOrNull
import org.vstu.compprehension.toolchain.rpc.ParamDoc
import org.vstu.compprehension.toolchain.rpc.ResultDoc
import org.vstu.compprehension.toolchain.rpc.RpcCall
import org.vstu.compprehension.toolchain.rpc.RpcMethod
import org.vstu.compprehension.toolchain.rpc.Schemas
import org.vstu.compprehension.toolchain.rpc.ToolModule
import org.vstu.compprehension.toolchain.rpc.invalidParams
import org.vstu.compprehension.toolchain.textOrNull
import java.io.StringReader
import java.io.StringWriter
import java.nio.file.Path
import java.util.concurrent.locks.ReentrantLock

/**
 * Wraps the `its_DomainModel` CLI (`domain-cli`) as JSON-RPC methods. Each method mirrors a CLI
 * subcommand but returns structured JSON instead of printing to stdout.
 */
object DomainService {

    /**
     * Guards the global mutable flag [DecisionTreeXMLWriter.SHOULD_USE_CDATA_EXPRESSIONS]. Interruptible,
     * so a call waiting for it can still be abandoned after its TTL.
     */
    private val cdataLock = ReentrantLock()

    fun module(): ToolModule = ToolModule(
        route = "/rpc/domain",
        title = "its_DomainModel",
        description = "Validation and conversion of domain models and decision trees (LOQI / XML / RDF / CSV dictionaries).",
        methods = listOf(
            validateDsm(),
            treeLoqiToXml(),
            decompileTree(),
            discoverTree(),
            dictToLoqi(),
            validateDomainLoqi(),
            domainLoqiOperation(
                "merge-domain-loqi",
                "Merge two domain LOQI files",
                "Merges rightLoqi into leftLoqi using DomainModel.addMerge. Incompatible definitions fail.",
                DomainModel::addMerge,
            ),
            domainLoqiOperation(
                "subtract-domain-loqi",
                "Subtract one domain LOQI file from another",
                "Subtracts rightLoqi from leftLoqi using DomainModel.subtract. Matching definitions are removed when empty; non-matching definitions are retained.",
                DomainModel::subtract,
            ),
            domainToRdf(),
            rdfToDomainLoqi(),
        ),
    )

    // ------------------------------------------------------------------ validate-dsm

    private fun validateDsm() = RpcMethod(
        name = "validate-dsm",
        summary = "Validate a DomainSolvingModel directory",
        description = "Builds a DomainSolvingModel from an imitated directory and validates it.",
        params = listOf(
            ParamDoc("model", "Directory with domain.loqi, tag_*.loqi and tree files (or CSV+TTL for DICT_RDF).", true, Schemas.dirSource()),
            ParamDoc("buildMethod", "How to build the model.", false, Schemas.enumOf("LOQI", "DICT_RDF")),
            ParamDoc("debug", "Skip the check for debug-namespace procedures in decision trees.", false, Schemas.boolean(false)),
        ),
        result = ResultDoc(
            "result",
            "Validation outcome.",
            Schemas.objectSchema(mapOf(
                "valid" to Schemas.boolean(),
                "buildMethod" to Schemas.enumOf("LOQI", "DICT_RDF"),
            )),
        ),
    ) { call ->
        val dir = call.workspace.materializeDir(call.params.child("model"), "model")
        val buildMethod = parseBuildMethod(call.params.textOrNull("buildMethod"))
        val debug = call.params.boolOr("debug", false)
        DomainSolvingModel(dir.toString(), buildMethod).validate(debug = debug)
        mapOf("valid" to true, "buildMethod" to buildMethod.name)
    }

    // ------------------------------------------------------------------ tree-loqi-to-xml

    private fun treeLoqiToXml() = RpcMethod(
        name = "tree-loqi-to-xml",
        summary = "Convert a decision tree from LOQI to XML",
        description = "Parses a LOQI/TPG decision tree and serializes it as XML. Optionally validates it against a model.",
        params = listOf(
            ParamDoc("treeLoqi", "Decision tree in LOQI format.", true, Schemas.fileSource()),
            ParamDoc("modelDir", "If present, validate the tree against this DomainSolvingModel directory.", false, Schemas.dirSource()),
            ParamDoc("tag", "Domain tag used for validation (requires modelDir).", false, Schemas.string()),
            ParamDoc("useCDataExpressions", "Write expressions as CDATA with LOQI representation.", false, Schemas.boolean(false)),
        ),
        result = ResultDoc(
            "result",
            "The XML string and optional validation info.",
            Schemas.objectSchema(
                properties = mapOf(
                    "xml" to Schemas.string(),
                    "validatedFor" to Schemas.objectSchema(mapOf("tag" to Schemas.nullable(Schemas.string()))),
                ),
                required = listOf("xml"),
            ),
        ),
    ) { call ->
        val loqi = call.workspace.resolveText(call.params.child("treeLoqi"), "treeLoqi")
        val decisionTree = StringReader(loqi).use(TreeLoqiBuilder::buildTree)

        val validatedFor = validateTreeIfRequested(call, decisionTree)
        val useCData = call.params.boolOr("useCDataExpressions", false)

        cdataLock.lockInterruptibly()
        val xml = try {
            val previous = DecisionTreeXMLWriter.SHOULD_USE_CDATA_EXPRESSIONS
            DecisionTreeXMLWriter.SHOULD_USE_CDATA_EXPRESSIONS = useCData
            try {
                DecisionTreeXMLWriter.decisionTreeToXmlString(decisionTree)
            } finally {
                DecisionTreeXMLWriter.SHOULD_USE_CDATA_EXPRESSIONS = previous
            }
        } finally {
            cdataLock.unlock()
        }
        buildMap<String, Any?> {
            put("xml", xml)
            if (validatedFor != null) put("validatedFor", validatedFor)
        }
    }

    private fun validateTreeIfRequested(call: RpcCall, decisionTree: DecisionTree): Map<String, Any?>? {
        val modelDirNode = call.params.child("modelDir") ?: run {
            if (call.params.textOrNull("tag") != null) invalidParams("'tag' can only be used together with 'modelDir'")
            return null
        }
        val tag = call.params.textOrNull("tag")
        val dir = call.workspace.materializeDir(modelDirNode, "modelDir")
        val model = DomainSolvingModel(dir.toString(), DomainSolvingModel.BuildMethod.LOQI)
        val domain = resolveDomain(model, tag)
        domain.validateAndThrow()
        decisionTree.validate(domain)
        return mapOf("tag" to tag)
    }

    // ------------------------------------------------------------------ decompile-tree

    private fun decompileTree() = RpcMethod(
        name = "decompile-tree",
        summary = "Decompile a decision tree from XML to LOQI/TPG (experimental)",
        description = "Reads an XML decision tree and emits its LOQI/TPG representation. Experimental: not production-ready.",
        params = listOf(
            ParamDoc("treeXml", "Decision tree in XML format.", true, Schemas.fileSource()),
            ParamDoc("treeName", "Tree name used in the TPG header.", false, Schemas.string()),
        ),
        result = ResultDoc(
            "result",
            "The TPG/LOQI string plus an experimental warning.",
            Schemas.objectSchema(mapOf(
                "tpg" to Schemas.string(),
                "warning" to Schemas.string(),
            )),
        ),
    ) { call ->
        val xmlFile: Path = call.workspace.materializeFile(call.params.child("treeXml"), "treeXml", "tree.xml")
        val treeName = call.params.textOrNull("treeName") ?: "ExprEval"
        val decisionTree = DecisionTreeXMLBuilder.fromXMLFile(xmlFile.toUri().toString())
        val writer = StringWriter()
        TreeLoqiWriter.writeTree(decisionTree, writer, treeName)
        mapOf(
            "tpg" to writer.toString(),
            "warning" to EXPERIMENTAL_DECOMPILE_WARNING,
        )
    }

    // ------------------------------------------------------------------ discover-tree

    private fun discoverTree() = RpcMethod(
        name = "discover-tree",
        summary = "Search decision tree nodes by metadata",
        description = "Parses a decision tree (LOQI/TPG or XML) and returns nodes whose metadata match the given " +
            "name/value criteria. Multiple criteria are combined with AND unless 'union' is set. If 'line' is " +
            "among the criteria, a LOQI/TPG tree is built with debug metadata so 'line' becomes searchable.",
        params = listOf(
            ParamDoc("treeLoqi", "Decision tree in LOQI/TPG format. Exactly one of treeLoqi/treeXml is required.", false, Schemas.fileSource()),
            ParamDoc("treeXml", "Decision tree in XML format. Exactly one of treeLoqi/treeXml is required.", false, Schemas.fileSource()),
            ParamDoc("meta", "Metadata search criteria; at least one is required.", true, Schemas.array(metaCriterionSchema())),
            ParamDoc("union", "Combine criteria with OR instead of AND.", false, Schemas.boolean(false)),
            ParamDoc("limit", "Maximum number of nodes to return. If omitted, all matches are returned.", false, Schemas.integer()),
            ParamDoc(
                "debug",
                "Build LOQI/TPG trees with debug metadata (line) even if 'line' isn't among the criteria.",
                false,
                Schemas.boolean(false),
            ),
            ParamDoc(
                "children",
                "Include immediate (depth-1) child nodes of each match: total count plus id/alias/line/skill " +
                    "descriptors of named children.",
                false,
                Schemas.boolean(false),
            ),
        ),
        result = ResultDoc(
            "result",
            "found/shown counts and matching nodes (nodeType + metadata).",
            Schemas.objectSchema(mapOf(
                "found" to Schemas.integer(),
                "shown" to Schemas.integer(),
                "nodes" to Schemas.array(Schemas.obj()),
            )),
        ),
    ) { call ->
        val criteria = parseMetaCriteria(call.params)
        if (criteria.isEmpty()) invalidParams("'meta' must contain at least one {name, value} criterion")
        val union = call.params.boolOr("union", false)
        val limit = call.params.intOrNull("limit")?.also { if (it < 0) invalidParams("limit must be non-negative") }
        val debug = call.params.boolOr("debug", false)
        val debugMeta = debug || criteria.any { (name, _) -> name == "line" }
        val includeChildren = call.params.boolOr("children", false)

        val decisionTree = loadDecisionTreeForDiscovery(call, debugMeta)
        val matches = decisionTree.allNodes().filter { it.matchesMetaCriteria(criteria, union) }.toList()
        val shown = limit?.let { matches.take(it) } ?: matches

        mapOf(
            "found" to matches.size,
            "shown" to shown.size,
            "nodes" to shown.map { node ->
                val childrenFields = if (includeChildren) mapOf("children" to node.childrenSummary().toJsonMap()) else emptyMap()
                node.toView().toJsonMap() + childrenFields
            },
        )
    }

    private fun loadDecisionTreeForDiscovery(call: RpcCall, debugMeta: Boolean): DecisionTree {
        val loqiNode = call.params.child("treeLoqi")
        val xmlNode = call.params.child("treeXml")
        if (loqiNode != null && xmlNode != null) invalidParams("Provide only one of 'treeLoqi' or 'treeXml'")
        if (loqiNode != null) {
            val loqi = call.workspace.resolveText(loqiNode, "treeLoqi")
            return StringReader(loqi).use { reader -> TreeLoqiBuilder.buildTree(reader, debugMeta) }
        }
        if (xmlNode != null) {
            val xmlFile = call.workspace.materializeFile(xmlNode, "treeXml", "tree.xml")
            return DecisionTreeXMLBuilder.fromXMLFile(xmlFile.toUri().toString())
        }
        invalidParams("Provide either 'treeLoqi' or 'treeXml'")
    }

    private fun metaCriterionSchema(): Map<String, Any?> = mapOf(
        "title" to "MetaCriterion",
        "type" to "object",
        "required" to listOf("name", "value"),
        "properties" to mapOf(
            "name" to mapOf("type" to "string", "description" to "Metadata property name, e.g. 'id' or 'line'."),
            "value" to mapOf("type" to "string", "description" to "Expected value (compared against the metadata value's string form)."),
        ),
    )

    private fun parseMetaCriteria(params: JsonNode?): List<Pair<String, String>> {
        val node = params?.child("meta") ?: return emptyList()
        if (!node.isArray) invalidParams("'meta' must be an array of {name, value} objects")
        return node.map { entry ->
            val name = entry.child("name")?.asText() ?: invalidParams("Each 'meta' entry requires a 'name' field")
            val value = entry.child("value")?.asText() ?: invalidParams("Each 'meta' entry requires a 'value' field")
            name to value
        }
    }

    private fun DecisionTreeNode.matchesMetaCriteria(criteria: List<Pair<String, String>>, union: Boolean): Boolean {
        val checks = criteria.map { (key, value) ->
            metadata.entries.any { it.propertyName == key && it.value.toString() == value }
        }
        return if (union) checks.any { it } else checks.all { it }
    }

    // ------------------------------------------------------------------ dict-to-loqi

    private fun dictToLoqi() = RpcMethod(
        name = "dict-to-loqi",
        summary = "Build a domain from CSV dictionaries + domain.ttl and emit LOQI",
        description = "Builds a domain from enums/classes/properties/relationships CSV plus domain.ttl, returns domain.loqi and any decision-tree files found.",
        params = listOf(
            ParamDoc("model", "Directory with enums.csv, classes.csv, properties.csv, relationships.csv and domain.ttl.", true, Schemas.dirSource()),
            ParamDoc("separateMetadata", "Emit metadata in separate LOQI sections.", false, Schemas.boolean(false)),
            ParamDoc("separateClassPropertyValues", "Emit class property values in separate LOQI sections.", false, Schemas.boolean(false)),
        ),
        result = ResultDoc(
            "result",
            "domain.loqi content and copied tree files.",
            Schemas.objectSchema(mapOf(
                "domainLoqi" to Schemas.string(),
                "trees" to mapOf("type" to "object", "additionalProperties" to Schemas.string()),
            )),
        ),
    ) { call ->
        val dir = call.workspace.materializeDir(call.params.child("model"), "model")
        val domain = DomainDictionariesRDFBuilder.buildDomain(dir.toString())
        val options = loqiWriteOptions(call)
        val loqi = StringWriter().also { DomainLoqiWriter.saveDomain(domain, it, options) }.toString()
        val trees = collectTreeFiles(dir)
        mapOf("domainLoqi" to loqi, "trees" to trees)
    }

    // ------------------------------------------------------------------ validate-domain-loqi

    private fun validateDomainLoqi() = RpcMethod(
        name = "validate-domain-loqi",
        summary = "Validate an arbitrary domain LOQI merged into a model",
        description = "Merges an extra domain LOQI into a (tag-resolved) DomainSolvingModel domain and validates the result.",
        params = listOf(
            ParamDoc("domainLoqi", "Arbitrary domain LOQI file.", true, Schemas.fileSource()),
            ParamDoc("model", "DomainSolvingModel directory.", true, Schemas.dirSource()),
            ParamDoc("tag", "Tag from the model to merge.", false, Schemas.string()),
            ParamDoc("printMergedLoqi", "Include the merged model as LOQI in the response.", false, Schemas.boolean(false)),
        ),
        result = ResultDoc(
            "result",
            "Validation outcome and optional merged LOQI.",
            Schemas.objectSchema(
                properties = mapOf(
                    "valid" to Schemas.boolean(),
                    "tag" to Schemas.nullable(Schemas.string()),
                    "mergedLoqi" to Schemas.string(),
                ),
                required = listOf("valid", "tag"),
            ),
        ),
    ) { call ->
        val dir = call.workspace.materializeDir(call.params.child("model"), "model")
        val extraLoqi = call.workspace.resolveText(call.params.child("domainLoqi"), "domainLoqi")
        val tag = call.params.textOrNull("tag")
        val model = DomainSolvingModel(dir.toString(), DomainSolvingModel.BuildMethod.LOQI)
        val extraDomain = StringReader(extraLoqi).use(DomainLoqiBuilder::buildDomain)
        val merged = resolveDomain(model, tag).copy().apply { addMerge(extraDomain) }
        merged.validateAndThrow()
        buildMap<String, Any?> {
            put("valid", true)
            put("tag", tag)
            if (call.params.boolOr("printMergedLoqi", false)) {
                put("mergedLoqi", StringWriter().also { DomainLoqiWriter.saveDomain(merged, it) }.toString())
            }
        }
    }

    // ------------------------------------------------------------------ merge/subtract-domain-loqi

    private fun domainLoqiOperation(
        name: String,
        summary: String,
        description: String,
        operation: (DomainModel, DomainModel) -> Unit,
    ) = RpcMethod(
        name = name,
        summary = summary,
        description = "$description Partial models are allowed unless validate is true.",
        params = listOf(
            ParamDoc("leftLoqi", "Left domain LOQI operand.", true, Schemas.fileSource()),
            ParamDoc("rightLoqi", "Domain LOQI to merge into or subtract from the left operand.", true, Schemas.fileSource()),
            ParamDoc("validate", "Also check the result for completeness.", false, Schemas.boolean(false)),
            ParamDoc("separateMetadata", "Emit metadata in separate LOQI sections.", false, Schemas.boolean(false)),
            ParamDoc("separateClassPropertyValues", "Emit class property values in separate LOQI sections.", false, Schemas.boolean(false)),
        ),
        result = ResultDoc("result", "The resulting LOQI string.", Schemas.objectSchema(mapOf("loqi" to Schemas.string()))),
    ) { call ->
        val leftLoqi = call.workspace.resolveText(call.params.child("leftLoqi"), "leftLoqi")
        val rightLoqi = call.workspace.resolveText(call.params.child("rightLoqi"), "rightLoqi")
        val left = StringReader(leftLoqi).use(DomainLoqiBuilder::buildDomain)
        val right = StringReader(rightLoqi).use(DomainLoqiBuilder::buildDomain)
        operation(left, right)
        left.validateAndThrowInvalid()
        if (call.params.boolOr("validate", false)) left.validateAndThrow()
        val loqi = StringWriter().also { DomainLoqiWriter.saveDomain(left, it, loqiWriteOptions(call)) }.toString()
        mapOf("loqi" to loqi)
    }

    // ------------------------------------------------------------------ domain-to-rdf

    private fun domainToRdf() = RpcMethod(
        name = "domain-to-rdf",
        summary = "Build a concrete domain and write it as RDF Turtle",
        description = "Resolves a concrete domain from a model (optionally merging an extra LOQI) and serializes it to TTL.",
        params = listOf(
            ParamDoc("model", "DomainSolvingModel directory.", true, Schemas.dirSource()),
            ParamDoc("buildMethod", "How to build the model.", false, Schemas.enumOf("LOQI", "DICT_RDF")),
            ParamDoc("tag", "Tag from the model to merge.", false, Schemas.string()),
            ParamDoc("domainLoqi", "Extra domain LOQI to merge before export.", false, Schemas.fileSource()),
            ParamDoc("basePrefix", "Base RDF prefix for created resources.", false, Schemas.string()),
            ParamDoc("oldNaryCompat", "Use the legacy n-ary relationship representation.", false, Schemas.boolean(false)),
        ),
        result = ResultDoc(
            "result",
            "The TTL string.",
            Schemas.objectSchema(mapOf(
                "ttl" to Schemas.string(),
                "basePrefix" to Schemas.string(),
            )),
        ),
    ) { call ->
        val domain = resolveConcreteDomain(call)
        domain.validateAndThrow()
        val basePrefix = call.params.textOrNull("basePrefix") ?: RDFUtils.POAS_PREF
        val options = buildSet {
            if (call.params.boolOr("oldNaryCompat", false)) add(DomainRDFWriter.Option.NARY_RELATIONSHIPS_OLD_COMPAT)
        }
        val ttl = StringWriter().also { DomainRDFWriter.saveDomain(domain, it, basePrefix, options) }.toString()
        mapOf("ttl" to ttl, "basePrefix" to basePrefix)
    }

    // ------------------------------------------------------------------ rdf-to-domain-loqi

    private fun rdfToDomainLoqi() = RpcMethod(
        name = "rdf-to-domain-loqi",
        summary = "Fill a concrete domain from RDF TTL and emit LOQI",
        description = "Fills a concrete domain (from a model, optionally merged with extra LOQI) using RDF Turtle data, then serializes it to LOQI.",
        params = listOf(
            ParamDoc("model", "DomainSolvingModel directory.", true, Schemas.dirSource()),
            ParamDoc("rdfTtl", "RDF Turtle file with the data to load.", true, Schemas.fileSource()),
            ParamDoc("buildMethod", "How to build the model.", false, Schemas.enumOf("LOQI", "DICT_RDF")),
            ParamDoc("tag", "Tag from the model to merge.", false, Schemas.string()),
            ParamDoc("domainLoqi", "Extra domain LOQI to merge before filling.", false, Schemas.fileSource()),
            ParamDoc("basePrefix", "Base RDF prefix (taken from the TTL or default if omitted).", false, Schemas.string()),
            ParamDoc("oldNaryCompat", "Use the legacy n-ary relationship representation.", false, Schemas.boolean(false)),
            ParamDoc("throwInvalidMeta", "Fail when presumed metadata in RDF are not literal values.", false, Schemas.boolean(false)),
            ParamDoc("separateMetadata", "Emit metadata in separate LOQI sections.", false, Schemas.boolean(false)),
            ParamDoc("separateClassPropertyValues", "Emit class property values in separate LOQI sections.", false, Schemas.boolean(false)),
        ),
        result = ResultDoc(
            "result",
            "The LOQI string.",
            Schemas.objectSchema(mapOf("loqi" to Schemas.string())),
        ),
    ) { call ->
        val domain = resolveConcreteDomain(call)
        val ttlFile = call.workspace.materializeFile(call.params.child("rdfTtl"), "rdfTtl", "data.ttl")
        val fillOptions = buildSet {
            if (call.params.boolOr("oldNaryCompat", false)) add(DomainRDFFiller.Option.NARY_RELATIONSHIPS_OLD_COMPAT)
            if (call.params.boolOr("throwInvalidMeta", false)) add(DomainRDFFiller.Option.THROW_INVALID_META)
        }
        DomainRDFFiller.fillDomain(domain, ttlFile.toString(), fillOptions, call.params.textOrNull("basePrefix"))
        val loqi = StringWriter().also { DomainLoqiWriter.saveDomain(domain, it, loqiWriteOptions(call)) }.toString()
        mapOf("loqi" to loqi)
    }

    // ------------------------------------------------------------------ shared helpers

    private fun resolveConcreteDomain(call: RpcCall): DomainModel {
        val dir = call.workspace.materializeDir(call.params.child("model"), "model")
        val buildMethod = parseBuildMethod(call.params.textOrNull("buildMethod"))
        val tag = call.params.textOrNull("tag")
        val model = DomainSolvingModel(dir.toString(), buildMethod)
        val domain = resolveDomain(model, tag).copy()
        call.params.child("domainLoqi")?.let { node ->
            val extraLoqi = call.workspace.resolveText(node, "domainLoqi")
            domain.addMerge(StringReader(extraLoqi).use(DomainLoqiBuilder::buildDomain))
        }
        return domain
    }

    private fun resolveDomain(model: DomainSolvingModel, tag: String?): DomainModel {
        if (tag == null) return model.domainModel
        if (!model.tagsData.containsKey(tag)) {
            val known = model.tagsData.keys.sorted().ifEmpty { listOf("<none>") }.joinToString(", ")
            invalidParams("Tag '$tag' not found. Known tags: $known")
        }
        return model.getMergedTagDomain(tag)
    }

    private fun parseBuildMethod(value: String?): DomainSolvingModel.BuildMethod {
        if (value == null) return DomainSolvingModel.BuildMethod.LOQI
        return runCatching { DomainSolvingModel.BuildMethod.valueOf(value) }
            .getOrElse { invalidParams("Unknown buildMethod '$value'. Expected: LOQI or DICT_RDF") }
    }

    private fun loqiWriteOptions(call: RpcCall): Set<LoqiWriteOptions> = buildSet {
        if (call.params.boolOr("separateMetadata", false)) add(LoqiWriteOptions.SEPARATE_METADATA)
        if (call.params.boolOr("separateClassPropertyValues", false)) add(LoqiWriteOptions.SEPARATE_CLASS_PROPERTY_VALUES)
    }

    /** Reads the same tree/tpg files the CLI's dict-to-loqi would copy, returning name -> content. */
    private fun collectTreeFiles(dir: Path): Map<String, String> {
        val url = dir.toUri().toURL()
        val matches = buildList {
            addAll(DirectoryScanUtils.findFilesMatching(url, Regex("((?:tree|tpg)_\\S+|tree)\\.xml")))
            addAll(DirectoryScanUtils.findFilesMatching(url, Regex("((?:tree|tpg)_\\S+|tree)\\.loqi")))
            addAll(DirectoryScanUtils.findFilesMatching(url, Regex("(\\S+)\\.tpg")))
        }
        return matches.associate { match ->
            val path = Path.of(match.url.toURI())
            path.fileName.toString() to path.toFile().readText()
        }
    }

    private const val EXPERIMENTAL_DECOMPILE_WARNING =
        "decompile-tree is experimental and does not generate production-ready thought process graphs; use it primarily for analysis."
}
