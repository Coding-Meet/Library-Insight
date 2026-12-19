package com.meet.libraryinsight.export

import com.meet.libraryinsight.model.*

data class MarkdownExportOptions(
    val publicOnly: Boolean = true,
    val includeSynthetic: Boolean = false,
    val compact: Boolean = false
)

object MarkdownExporter {

    private val SYNTHETIC_CLASS_REGEX = Regex(
        "(\\\$WhenMappings|\\\$[0-9]+|\\\$\\\$|DefaultImpls|ComposableSingletons|\\\$inlined\\\$|Kt\\\$|\\\$lambda)"
    )
    private val KLIB_SRC_WRAPPER_REGEX = Regex("^klib_src_[0-9]+Kt$")
    private val NOISE_METHOD_NAMES = setOf("equals", "hashCode", "toString")
    private val NOISE_METHOD_REGEX = Regex("(\\\$default\$|access\\\$|get-.*-impl|copy\\\$default|component[0-9]+)")
    private val HIDDEN_ANNOTATIONS = setOf(
        "Metadata",
        "StabilityInferred",
        "Stable",
        "Immutable",
        "NotNull",
        "Nullable",
        "SinceKotlin",
        "Suppress",
        "JvmInline"
    )

    /**
     * Exports the library API index to a readable Markdown reference documentation.
     */
    fun export(
        index: LibraryApiIndex,
        options: MarkdownExportOptions = MarkdownExportOptions()
    ): String {
        val filteredPackages = filterPackages(index.packages, options)
        return if (options.compact) {
            exportCompact(index, filteredPackages)
        } else {
            exportDetailed(index, filteredPackages, options)
        }
    }

    private data class FilteredClass(
        val clazz: ClassApi,
        val properties: List<PropertyApi>,
        val constructors: List<ConstructorApi>,
        val methods: List<MethodApi>
    )

    private data class FilteredPackage(
        val name: String,
        val classes: List<FilteredClass>
    )

    private fun filterPackages(
        packages: List<PackageApi>,
        options: MarkdownExportOptions
    ): List<FilteredPackage> {
        val knownClasses = packages.asSequence()
            .flatMap { it.classes.asSequence() }
            .associateBy { it.name }
        val result = mutableListOf<FilteredPackage>()
        for (pkg in packages.sortedBy { it.name }) {
            if (options.publicOnly && isInternalPackage(pkg.name)) {
                continue
            }
            if (!options.includeSynthetic && pkg.name.isBlank()) {
                continue
            }
            val parentClass = knownClasses[pkg.name]
            if (parentClass != null && (!options.includeSynthetic || (options.publicOnly && parentClass.visibility != Visibility.PUBLIC))) {
                continue
            }

            val classes = mutableListOf<FilteredClass>()
            val topLevelProps = linkedMapOf<String, PropertyApi>()
            val topLevelMethods = linkedMapOf<String, MethodApi>()

            for (clazz in pkg.classes.sortedBy { it.simpleName }) {
                if (options.publicOnly && clazz.visibility != Visibility.PUBLIC) {
                    continue
                }
                if (!options.includeSynthetic && (isSyntheticClass(clazz) || clazz.simpleName == "module-info")) {
                    continue
                }

                val properties = clazz.properties.filter {
                    !options.publicOnly || it.visibility == Visibility.PUBLIC
                }
                val constructors = clazz.constructors.filter {
                    !options.publicOnly || it.visibility == Visibility.PUBLIC
                }
                val methods = clazz.methods.filter { method ->
                    if (options.publicOnly && method.visibility != Visibility.PUBLIC) {
                        return@filter false
                    }
                    if (!options.includeSynthetic && isNoiseMethod(method.name)) {
                        return@filter false
                    }
                    true
                }

                // Merge klib_src_<hash>Kt and *Kt / *Kt__*Kt top-level facade classes into one clean section
                val isTopLevelFacade = KLIB_SRC_WRAPPER_REGEX.matches(clazz.simpleName) ||
                    (options.compact &&
                        clazz.kind == ClassKind.CLASS &&
                        constructors.isEmpty() &&
                        (clazz.simpleName.endsWith("Kt") || clazz.simpleName.contains("Kt__")))
                if (!options.includeSynthetic && isTopLevelFacade) {
                    for (prop in properties) {
                        val key = "${prop.isMutable}:${prop.name}:${prop.type}"
                        val existing = topLevelProps[key]
                        if (existing == null || (existing.doc.isNullOrBlank() && !prop.doc.isNullOrBlank())) {
                            topLevelProps[key] = prop
                        }
                    }
                    for (method in methods) {
                        val isJavaBridge = method.parameters.any { it.name.matches(Regex("^p[0-9]+$")) }
                        val arityKey = "${method.extensionReceiverType ?: ""}.${method.name}(${method.parameters.size})"
                        val exactKey = "${method.extensionReceiverType ?: ""}.${method.name}(${method.parameters.joinToString(",") { it.type }}):${method.returnType}"
                        if (isJavaBridge) {
                            val hasKotlinOverload = topLevelMethods.keys.any { it.startsWith("${method.extensionReceiverType ?: ""}.${method.name}(") && it.count { c -> c == ',' } + (if (method.parameters.isEmpty()) 0 else 1) == method.parameters.size && !it.endsWith("#java") }
                            if (!hasKotlinOverload) {
                                topLevelMethods.putIfAbsent("$arityKey#java", method)
                            }
                        } else {
                            topLevelMethods.remove("$arityKey#java")
                            val existing = topLevelMethods[exactKey]
                            val existingDefaults = existing?.parameters?.count { it.defaultValue != null } ?: -1
                            val newDefaults = method.parameters.count { it.defaultValue != null }
                            if (existing == null ||
                                newDefaults > existingDefaults ||
                                (existing.doc.isNullOrBlank() && !method.doc.isNullOrBlank())
                            ) {
                                topLevelMethods[exactKey] = method
                            }
                        }
                    }
                    continue
                }

                // Skip empty *Kt file wrappers after filtering
                if (!options.includeSynthetic &&
                    properties.isEmpty() &&
                    constructors.isEmpty() &&
                    methods.isEmpty() &&
                    clazz.kind == ClassKind.CLASS &&
                    clazz.simpleName.endsWith("Kt")
                ) {
                    continue
                }

                classes.add(FilteredClass(clazz, properties, constructors, methods))
            }

            if (topLevelProps.isNotEmpty() || topLevelMethods.isNotEmpty()) {
                val syntheticTopLevel = ClassApi(
                    name = "${pkg.name}.TopLevel",
                    simpleName = "Top-Level Functions & Properties",
                    visibility = Visibility.PUBLIC,
                    kind = ClassKind.CLASS,
                    modifiers = emptyList(),
                    typeParameters = emptyList(),
                    superTypes = emptyList(),
                    annotations = emptyList(),
                    constructors = emptyList(),
                    methods = topLevelMethods.values.sortedBy { it.name },
                    properties = topLevelProps.values.sortedBy { it.name },
                    nestedClasses = emptyList()
                )
                classes.add(FilteredClass(syntheticTopLevel, syntheticTopLevel.properties, emptyList(), syntheticTopLevel.methods))
            }

            if (classes.isNotEmpty()) {
                result.add(FilteredPackage(pkg.name, classes))
            }
        }
        return result
    }

    private fun isInternalPackage(pkgName: String): Boolean {
        return pkgName.contains(".internal.") || pkgName.endsWith(".internal")
    }

    private fun isSyntheticClass(clazz: ClassApi): Boolean {
        if (clazz.simpleName.isEmpty() || clazz.simpleName.all { it.isDigit() }) {
            return true
        }
        return SYNTHETIC_CLASS_REGEX.containsMatchIn(clazz.name)
    }

    private fun isNoiseMethod(name: String): Boolean {
        return name in NOISE_METHOD_NAMES || NOISE_METHOD_REGEX.containsMatchIn(name)
    }

    private fun exportCompact(
        index: LibraryApiIndex,
        packages: List<FilteredPackage>
    ): String {
        val sb = StringBuilder()
        sb.append("# ${index.libraryName} (${index.version}) — Public API Reference\n\n")

        for (pkg in packages) {
            sb.append("## `${pkg.name}`\n\n")
            for (fc in pkg.classes) {
                val clazz = fc.clazz
                val mods = if (clazz.modifiers.isNotEmpty()) clazz.modifiers.joinToString(" ") + " " else ""
                val kind = kindKeyword(clazz.kind)
                val annoTag = clazz.annotations
                    .map { it.name.substringAfterLast('/').substringAfterLast('.') }
                    .filter { it !in HIDDEN_ANNOTATIONS && !it.startsWith("kotlin.jvm.internal") }
                    .distinct()
                    .take(3)
                    .takeIf { it.isNotEmpty() }
                    ?.joinToString(prefix = " [", postfix = "]") { "@$it" }
                    ?: ""

                val heading = if (clazz.simpleName == "Top-Level Functions & Properties") {
                    "### Top-Level Functions & Properties"
                } else {
                    "### `$mods$kind ${clazz.simpleName}`$annoTag"
                }
                sb.append("$heading\n")
                firstSentence(clazz.doc)?.let { summary ->
                    sb.append("> $summary\n")
                }

                for (cons in fc.constructors) {
                    val params = formatParamsCompact(cons.parameters)
                    sb.append("- `constructor($params)`\n")
                }

                for (prop in fc.properties) {
                    val mut = if (prop.isMutable) "var" else "val"
                    val docSuffix = firstSentence(prop.doc)?.let { " — $it" } ?: ""
                    sb.append("- `$mut ${prop.name}: ${shortType(prop.type)}`$docSuffix\n")
                }

                for (method in fc.methods) {
                    val isComposable = method.annotations.any {
                        it.name.substringAfterLast('/').substringAfterLast('.') == "Composable"
                    }
                    val compPrefix = if (isComposable) "@Composable " else ""
                    val modsStr = buildList {
                        if (method.flags.isSuspend) add("suspend")
                        if (method.flags.isInline) add("inline")
                        if (method.flags.isOperator) add("operator")
                        if (method.flags.isInfix) add("infix")
                    }.joinToString(" ").let { if (it.isNotEmpty()) "$it " else "" }

                    val receiver = if (method.extensionReceiverType != null) {
                        "${shortType(method.extensionReceiverType!!)}."
                    } else ""
                    val params = formatParamsCompact(method.parameters)
                    val ret = shortType(method.returnType)
                    val retPart = if (ret == "Unit") "" else ": $ret"
                    val docSuffix = firstSentence(method.doc)?.let { " — $it" } ?: ""
                    sb.append("- `$compPrefix${modsStr}fun $receiver${method.name}($params)$retPart`$docSuffix\n")
                }

                sb.append("\n")
            }
        }

        return sb.toString().trimEnd() + "\n"
    }

    private fun exportDetailed(
        index: LibraryApiIndex,
        packages: List<FilteredPackage>,
        options: MarkdownExportOptions
    ): String {
        val sb = StringBuilder()
        sb.append("# Library Reference: ${index.libraryName}\n\n")
        sb.append("- **Version**: ${index.version}\n")
        sb.append("- **Packages Count**: ${packages.size}\n")
        if (options.publicOnly && !options.includeSynthetic) {
            sb.append("- **Filter**: Public API only (synthetic & boilerplate stripped; pass `--raw` for full dump)\n")
        }
        sb.append("\n")

        sb.append("## Table of Contents\n\n")
        for (pkg in packages) {
            sb.append("- **Package [${pkg.name}](#package-${pkg.name.replace('.', '-')})**\n")
            for (fc in pkg.classes) {
                val clazz = fc.clazz
                sb.append("  - [${clazz.simpleName}](#class-${clazz.name.replace('.', '-').replace('$', '-')}) (${clazz.kind.name.lowercase()})\n")
            }
        }
        sb.append("\n---\n\n")

        for (pkg in packages) {
            sb.append("## Package ${pkg.name}\n\n")

            for (fc in pkg.classes) {
                val clazz = fc.clazz
                sb.append("### Class ${clazz.name}\n\n")

                // Declaration signature (including annotations in a single clean code block)
                sb.append("```kotlin\n")
                if (clazz.annotations.isNotEmpty()) {
                    clazz.annotations.forEach { anno ->
                        val formatted = formatAnnotation(anno)
                        if (formatted.isNotEmpty()) {
                            sb.append(formatted).append("\n")
                        }
                    }
                }
                val vis = clazz.visibility.name.lowercase()
                val mods = if (clazz.modifiers.isNotEmpty()) clazz.modifiers.joinToString(" ") + " " else ""
                val kind = kindKeyword(clazz.kind)
                val generics = if (clazz.typeParameters.isNotEmpty()) {
                    clazz.typeParameters.joinToString(prefix = "<", postfix = ">") { param ->
                        param.name + if (param.upperBounds.isNotEmpty()) " : " + param.upperBounds.joinToString(" & ") else ""
                    }
                } else ""

                val inheritance = if (clazz.superTypes.isNotEmpty()) " : " + clazz.superTypes.joinToString(", ") else ""
                sb.append("$vis $mods$kind ${clazz.simpleName}$generics$inheritance\n")
                sb.append("```\n\n")

                // Show class documentation as blockquote
                val cDoc = clazz.doc
                if (cDoc != null) {
                    sb.append("> ${cDoc.trim().replace("\n", "\n> ")}\n\n")
                }

                // Properties
                if (fc.properties.isNotEmpty()) {
                    sb.append("#### Properties\n\n")
                    sb.append("| Name | Type | Mutability | Visibility | Description |\n")
                    sb.append("| --- | --- | --- | --- | --- |\n")
                    for (prop in fc.properties) {
                        val mutability = if (prop.isMutable) "var" else "val"
                        val other = mutableListOf<String>()
                        if (prop.isConst) other.add("const")
                        if (prop.isLateinit) other.add("lateinit")

                        val annoText = if (prop.annotations.isNotEmpty()) {
                            prop.annotations.map { formatAnnotation(it) }.filter { it.isNotEmpty() }.joinToString { it }
                        } else ""

                        val docText = prop.doc?.trim()?.replace("\n", " ") ?: ""
                        val descriptionParts = mutableListOf<String>()
                        if (annoText.isNotEmpty()) descriptionParts.add(annoText)
                        if (other.isNotEmpty()) descriptionParts.add(other.joinToString(", "))
                        if (docText.isNotEmpty()) descriptionParts.add(docText)
                        val description = descriptionParts.joinToString("; ")

                        sb.append("| `${prop.name}` | `${prop.type}` | `$mutability` | `${prop.visibility.name.lowercase()}` | $description |\n")
                    }
                    sb.append("\n")
                }

                // Constructors
                if (fc.constructors.isNotEmpty()) {
                    sb.append("#### Constructors\n\n")
                    for (cons in fc.constructors) {
                        val params = cons.parameters.joinToString { param ->
                            val defaultVal = formatDefaultValue(param)
                            "${param.name}: ${param.type}$defaultVal"
                        }
                        sb.append("- `${cons.visibility.name.lowercase()} constructor($params)`\n")
                    }
                    sb.append("\n")
                }

                // Methods
                if (fc.methods.isNotEmpty()) {
                    sb.append("#### Methods\n\n")
                    for (method in fc.methods) {
                        val visMethod = method.visibility.name.lowercase()
                        val methodMods = mutableListOf<String>()
                        if (method.flags.isStatic) methodMods.add("static")
                        if (method.flags.isSuspend) methodMods.add("suspend")
                        if (method.flags.isInline) methodMods.add("inline")
                        if (method.flags.isOperator) methodMods.add("operator")
                        if (method.flags.isInfix) methodMods.add("infix")
                        if (method.flags.isAbstract) methodMods.add("abstract")
                        if (method.flags.isOpen) methodMods.add("open")

                        val modsStr = if (methodMods.isNotEmpty()) methodMods.joinToString(" ") + " " else ""
                        val params = method.parameters.joinToString { param ->
                            val defaultVal = formatDefaultValue(param)
                            "${param.name}: ${param.type}$defaultVal"
                        }

                        val receiver = if (method.extensionReceiverType != null) "${method.extensionReceiverType}." else ""
                        val nameAndParams = "$receiver${method.name}($params)"

                        sb.append("- `$visMethod ${modsStr}fun $nameAndParams: ${method.returnType}`\n")

                        val mDoc = method.doc
                        if (mDoc != null) {
                            sb.append("  > ${mDoc.trim().replace("\n", "\n  > ")}\n")
                        }
                        if (method.annotations.isNotEmpty()) {
                            val methodAnnos = method.annotations.map { formatAnnotation(it) }.filter { it.isNotEmpty() }
                            if (methodAnnos.isNotEmpty()) {
                                sb.append("  *Annotations: ${methodAnnos.joinToString()}*\n")
                            }
                        }
                    }
                    sb.append("\n")
                }

                sb.append("---\n\n")
            }
        }

        return sb.toString()
    }

    private fun kindKeyword(kind: ClassKind): String = when (kind) {
        ClassKind.COMPANION_OBJECT -> "companion object"
        ClassKind.OBJECT -> "object"
        ClassKind.ANNOTATION -> "annotation class"
        ClassKind.ENUM -> "enum class"
        ClassKind.INTERFACE -> "interface"
        ClassKind.CLASS -> "class"
    }

    private fun formatParamsCompact(params: List<ParameterApi>): String {
        return params.joinToString { param ->
            val defaultVal = formatDefaultValue(param)
            "${param.name}: ${shortType(param.type)}$defaultVal"
        }
    }

    private fun formatDefaultValue(param: ParameterApi): String {
        val raw = param.defaultValue?.trim()
        if (!raw.isNullOrEmpty()) {
            val display = if (raw.length > 60) raw.substring(0, 57).trimEnd() + "..." else raw
            return " = $display"
        }
        return if (param.hasDefaultValue) " = ..." else ""
    }

    private fun shortType(type: String): String {
        return type
            .replace("kotlin.collections.", "")
            .replace("kotlin.jvm.functions.", "")
            .replace("kotlin.coroutines.", "")
            .replace("kotlin.", "")
    }

    private fun firstSentence(doc: String?): String? {
        if (doc.isNullOrBlank()) return null
        val cleaned = doc
            .replace("/**", "")
            .replace("*/", "")
            .lineSequence()
            .map { it.trim().removePrefix("*").trim() }
            .filter { it.isNotEmpty() }
            .takeWhile { !it.startsWith("@") }
            .joinToString(" ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (cleaned.isEmpty()) return null
        val sentenceEnd = Regex("[.!?](\\s|$)").find(cleaned)?.range?.first
        val first = if (sentenceEnd != null) cleaned.substring(0, sentenceEnd + 1) else cleaned
        return if (first.length > 120) {
            first.substring(0, 117).trimEnd() + "..."
        } else {
            first
        }
    }

    private fun formatAnnotation(anno: AnnotationApi): String {
        val normalizedName = anno.name.replace('/', '.')
        if (normalizedName == "kotlin.Metadata" || normalizedName.startsWith("kotlin.jvm.internal")) {
            return ""
        }
        val args = if (anno.arguments.isNotEmpty()) {
            anno.arguments.map { "${it.key} = ${it.value}" }.joinToString()
        } else ""
        return "@${anno.name.substringAfterLast('.')}${if (args.isNotEmpty()) "($args)" else ""}"
    }
}
