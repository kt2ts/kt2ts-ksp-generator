package kt2ts.kspgenerator

import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFile
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.validate
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.LocalDateTime
import kotlin.io.path.absolutePathString
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.notExists
import kotlin.io.path.pathString
import kt2ts.annotation.GenerateTypescript
import kt2ts.kspgenerator.utils.ClassMapper
import kt2ts.kspgenerator.utils.ClassMapper.ClassMapping
import kt2ts.kspgenerator.utils.ClassParser
import kt2ts.kspgenerator.utils.ClassWriter
import kt2ts.kspgenerator.utils.ImportWriter.absolutePath
import kt2ts.kspgenerator.utils.ImportWriter.generatedFileExtention
import kt2ts.kspgenerator.utils.ImportWriter.kotlinToTsFile
import kt2ts.kspgenerator.utils.ImportWriter.relativePath
import kt2ts.kspgenerator.utils.Kt2TsConfiguration
import kt2ts.kspgenerator.utils.ParserWriter
import kt2ts.kspgenerator.utils.PropertyTypes
import kt2ts.kspgenerator.utils.ShellRunner
import kt2ts.kspgenerator.utils.prettyPrint

// TODO[tmpl] use exceptions and catch them for debug report ?
// TODO[tmpl] clean !!
// TODO[tmpl] in TS empty interfaces are useless
// TODO[tmpl]
// https://docs.gradle.org/current/userguide/custom_plugins.html#sec:writing_tests_for_your_plugin
// TODO[tmpl] see ExtensionContainer to extend the plugin
// TODO[tmpl] problem if an objectType in CommandResponse... should be smarter
// support Jackson annotations
class Kt2TsSymbolProcessor(
    val codeGenerator: CodeGenerator,
    val logger: KSPLogger,
    val options: Map<String, String>,
) : SymbolProcessor {
    override fun process(resolver: Resolver): List<KSAnnotated> {
        val startTime = System.currentTimeMillis()
        val symbols =
            resolver
                .getSymbolsWithAnnotation(GenerateTypescript::class.java.name)
                .filterIsInstance<KSClassDeclaration>()
        processSymbols(symbols.toList(), resolver.getAllFiles().toList(), startTime, resolver)
        val unableToProcess = symbols.filterNot { it.validate() }.toList()
        return unableToProcess
    }

    fun processSymbols(
        symbols: List<KSClassDeclaration>,
        modifiedFiles: List<KSFile>,
        startTime: Long,
        resolver: Resolver? = null,
    ) {
        if (symbols.isEmpty()) {
            return
        }
        val configuration = Kt2TsConfiguration.init(options)
        val debugReport = if (configuration.debugFile != null) StringBuilder() else null
        debugReport?.appendLine("<html><body><pre>")
        debugReport?.appendLine("Start generation ${LocalDateTime.now()}")
        debugReport?.appendLine("<h1>Configuration</h1>")
        debugReport?.appendLine(configuration.prettyPrint())
        // [doc] surface mapping → missing-file mistakes at generation time rather than at TS
        // compile time, where the chain of imports makes the original culprit hard to locate.
        verifyMappingTargets(configuration, debugReport)
        verifyNominalMappings(configuration, resolver, debugReport)
        debugReport?.apply {
            appendLine("<h1>Initial symbols selection</h1>")
            symbols
                .sortedBy { it.qualifiedName?.asString() }
                .forEach { appendLine("${it.qualifiedName?.asString()}") }
        }
        //        val visitor = Kt2TsVisitor()
        // TODO[tmpl] add exceptions: mapped classes in configuration
        //        val parsingResult =
        //            symbols.fold(emptySet<ClassParser.Parsed>()) { acc, declaration ->
        //                declaration.accept(visitor, acc)
        //            }
        val mapClassMapping = let {
            if (configuration.mapClass != null && configuration.mapClassFile != null) {
                ClassMapping(configuration.mapClass, configuration.mapClassFile)
            } else {
                ClassMapping("Record", null)
            }
        }
        // [doc] a generated type's parser lives in the very file the type is written to, so the
        // resolution only needs to know where a class lands — no extra lookup table.
        val parserContext =
            ParserWriter.Context(
                configuration = configuration,
                mapClassMapping = mapClassMapping,
                tsFileOf = { d -> d.containingFile?.let { kotlinToTsFile(it, configuration) } },
            )
        val parsingResult =
            symbols
                .fold(emptySet<ClassParser.Parsed>()) { acc, declaration ->
                    ClassParser.parse(
                        declaration.asStarProjectedType(),
                        acc,
                        configuration.mappings,
                        mapClassMapping,
                    )
                }
                .filter { it.file in modifiedFiles }
        debugReport?.apply {
            appendLine("<h1>Class list (${parsingResult.size} items)</h1>")
            parsingResult.forEach { appendLine(it.type.declaration.simpleName.asString()) }
        }
        // [doc] PropertyTypes resolves an inferred type through the override chain; what is left
        // has no parent declaration to borrow from and would silently generate an undefined TS
        // type, so name the property instead of letting the front-end build fail on it.
        warnOnUnresolvedPropertyTypes(parsingResult, debugReport)
        val filesSelection = parsingResult.mapNotNull { it.type.declaration.containingFile }.toSet()
        debugReport?.apply {
            appendLine("<h1>Files list (${filesSelection.size} items)</h1>")
            filesSelection.forEach { appendLine(it.filePath) }
        }
        //        val typesSelection = parsingResult.map { it.declaration }
        //        val importsMap = parsingResult.associateBy { it.declaration }
        val parsingResultMap = parsingResult.associateBy { it.type.declaration }
        val tempDir = Files.createTempDirectory("kt2ts-")
        // [doc] qualified names that actually produced a TS declaration. Not every parsed class
        // does: a plain interface, an object outside a sealed hierarchy… emit nothing. Only these
        // may go into the manifest, or a consumer module would import a type that does not exist.
        val declaredTypes = mutableSetOf<String>()
        // [doc] qualified name → revive function actually written, for the manifest `parsers`
        // block. A consumer module cannot infer it: only the producer knows which of its types got
        // a parser at all (an enum or a nominal alias gets none).
        val declaredParsers = mutableMapOf<String, String>()
        debugReport?.apply {
            appendLine("<h1>Temp dir </h1>")
            appendLine(tempDir.absolutePathString())
        }
        val result =
            filesSelection
                .map { ksFile ->
                    val fileDeclarations =
                        ksFile.declarations.toList().flatMap { d ->
                            val innerDeclarations =
                                if (d is KSClassDeclaration) {
                                    d.declarations.toList()
                                } else emptyList()
                            listOf(d) + innerDeclarations
                        }
                    ksFile to fileDeclarations.mapNotNull { parsingResultMap[it] }
                }
                .map { (ksFile, parsed) ->
                    val file = tempDir.resolve(kotlinToTsFile(ksFile, configuration))
                    //                debugReport?.appendLine("$file")
                    file.parent.toFile().mkdirs()
                    // [doc] index-aligned with `parsed`: null where the class gets no parser (an
                    // enum, a nominal alias, a bare interface). Resolved before the imports so the
                    // functions the bodies call can be imported.
                    val parserModels =
                        parsed.map { p ->
                            (p.type.declaration as? KSClassDeclaration)?.let {
                                ParserWriter.parserOf(it, parserContext)
                            }
                        }
                    // TODO un imports writer...
                    val imports = let {
                        // [doc] a class whose body collapses to `export type X =
                        // NominalString<'X'>`
                        // never references its property types; emitting their imports is dead code
                        // (e.g. an unused `import { UUID }` on every ids.generated.ts).
                        fun bodyEmitsNoPropertyAccess(d: KSClassDeclaration): Boolean {
                            if (d.classKind == ClassKind.ENUM_CLASS) {
                                return true
                            }
                            val mapping =
                                ClassMapper.mapClass(
                                    d,
                                    configuration.nominalStringMappings,
                                    configuration.nominalStringImport,
                                    configuration.nominalNumberMappings,
                                    configuration.nominalNumberImport,
                                    configuration.mappings,
                                    mapClassMapping,
                                    configuration.nestedClassSeparator,
                                ) ?: return false
                            // [doc] a value class aliased to another generated type (`export type
                            // MimeTypeSet = MimeType[]`) does reference its property type, and so
                            // still needs the import the general path would emit.
                            return !mapping.referencesPropertyTypes
                        }
                        val dependenciesImportsMapped: List<ClassMapping> =
                            parsed.flatMap { p ->
                                val d = p.type.declaration as KSClassDeclaration
                                if (bodyEmitsNoPropertyAccess(d)) {
                                    emptyList()
                                } else {
                                    d.declarations
                                        .filterIsInstance<KSPropertyDeclaration>()
                                        .toList()
                                        .flatMap {
                                            // [doc] recurse into type arguments — a mapped type
                                            // can be nested inside a generic (e.g. inside
                                            // DiffWithInserts<X> or List<X>).
                                            ClassMapper.collectMappedTypes(
                                                PropertyTypes.typeOf(it),
                                                configuration.mappings,
                                                mapClassMapping,
                                                configuration.nestedClassSeparator,
                                            )
                                        }
                                }
                            }
                        val dependenciesImports =
                            parsed
                                .flatMap {
                                    val d = it.type.declaration as KSClassDeclaration
                                    if (bodyEmitsNoPropertyAccess(d)) {
                                        emptyList()
                                    } else {
                                        it.dependencies
                                    }
                                }
                                .toSet()
                                .mapNotNull { t -> t.resolve().declaration as? KSClassDeclaration }
                                .mapNotNull { d ->
                                    d.containingFile?.let {
                                        ClassMapper.ClassMapping(
                                            ClassWriter.className(
                                                d,
                                                configuration.nestedClassSeparator,
                                            ),
                                            kotlinToTsFile(it, configuration),
                                        )
                                    }
                                }
                        val classImports =
                            parsed
                                .mapNotNull { it.type.declaration as? KSClassDeclaration }
                                .mapNotNull {
                                    ClassMapper.mapClass(
                                        it,
                                        configuration.nominalStringMappings,
                                        configuration.nominalStringImport,
                                        configuration.nominalNumberMappings,
                                        configuration.nominalNumberImport,
                                        configuration.mappings,
                                        mapClassMapping,
                                        configuration.nestedClassSeparator,
                                    )
                                }
                        // [doc] the `enumValues` helper is imported once per file that declares at
                        // least one enum, independently of the property-type imports above.
                        val enumValuesImport =
                            configuration.enumValues
                                ?.takeIf {
                                    parsed.any { p ->
                                        (p.type.declaration as? KSClassDeclaration)?.classKind ==
                                            ClassKind.ENUM_CLASS
                                    }
                                }
                                ?.let { listOf(ClassMapping("enumValues", it)) } ?: emptyList()
                        // [doc] the revive functions the parser bodies call: a mapped type's, from
                        // the file the configuration points at, and a generated type's, from its
                        // own generated file (including another module's, resolved through the
                        // manifest `parsers` block).
                        val parserImports =
                            parserModels.filterNotNull().flatMap {
                                ParserWriter.requiredImports(it)
                            }
                        dependenciesImportsMapped +
                            dependenciesImports +
                            classImports +
                            enumValuesImport +
                            parserImports
                    }
                    val sb = StringBuilder()
                    val tsFile = kotlinToTsFile(ksFile, configuration)
                    imports
                        .groupBy { it.tsFile }
                        .toList()
                        .mapNotNull { p -> p.first?.let { it to p.second } }
                        .filter { it.first != tsFile }
                        .sortedBy { it.first }
                        .forEach { (file, imports) ->
                            val i =
                                imports
                                    .map {
                                        val i = it.name.indexOf("<")
                                        if (i != -1) {
                                            it.name.substring(0, i)
                                        } else {
                                            it.name
                                        }
                                    }
                                    .distinct()
                                    .sorted()
                                    .joinToString(separator = ", ")
                            val from =
                                if (configuration.absoluteImport) {
                                    absolutePath(file, configuration)
                                } else {
                                    relativePath(file, tsFile, configuration)
                                }
                            sb.appendLine("import { $i } from '$from';")
                        }
                    sb.appendLine("")
                    //                val keepDeclarations = parsed.map { it.type.declaration }
                    // [doc] restarting from file here (instead of using directly parsed) permits
                    // order conservation
                    parsed.forEachIndexed { i, it ->
                        val body =
                            ClassWriter.toTs(
                                it,
                                configuration.mappings,
                                configuration.nominalStringMappings,
                                configuration.nominalStringImport,
                                configuration.nominalNumberMappings,
                                configuration.nominalNumberImport,
                                mapClassMapping,
                                configuration.nestedClassSeparator,
                                configuration.discriminatorProperty,
                                configuration.enumValues != null,
                            )
                        if (body.isNotEmpty()) {
                            it.type.declaration.qualifiedName?.asString()?.let(declaredTypes::add)
                        }
                        sb.append(body)
                        // [doc] written right after the type it revives rather than grouped at the
                        // end of the file, so a type and its parser stay readable together.
                        parserModels[i]?.let { model ->
                            sb.append(ParserWriter.emit(model))
                            it.type.declaration.qualifiedName?.asString()?.let { qn ->
                                declaredParsers[qn] = model.function
                            }
                        }
                    }
                    Files.write(file, sb.toString().toByteArray())
                    ksFile to file
                }
        //        debugReport?.let {
        //            typesSelection.map {
        // debugReport.appendLine("${it.qualifiedName?.asString()}")
        // }
        //        }
        debugReport?.appendLine("<h1>Format</h1>")
        if (
            configuration.prettierBinary != null &&
                configuration.clientDirectory.resolve(configuration.prettierBinary).notExists() &&
                configuration.packageManagerBinary != null
        ) {
            ShellRunner.run(
                configuration.clientDirectory,
                configuration.packageManagerBinary,
                "install",
            )
        }
        result.forEach { (ksFile, path) ->
            // works if packages are ok
            val destination =
                configuration.srcDirectory.resolve(kotlinToTsFile(ksFile, configuration))
            destination.parent.createDirectories()

            // TODO[fmk] format before writing file to avoid triggering webpack hot reload, useless
            // temporary diffs...
            // TODO a plugin option to fail kotlin build in this case
            // TODO a plugin option to fail kotlin build in this case
            configuration.prettierBinary?.let {
                val formatResult =
                    ShellRunner.run(
                        configuration.clientDirectory,
                        configuration.nodeBinary ?: "node",
                        configuration.prettierBinary,
                        "--config",
                        "package.json",
                        "--write",
                        path.absolutePathString(),
                    )
                if (formatResult.exitCode != 0) {
                    Files.write(
                        path,
                        ("// [WARN] could not format files, is node_modules installed ?\n" +
                                Files.readString(path))
                            .toByteArray(Charsets.UTF_8),
                    )
                    debugReport?.appendLine("<pre>Failed format ${path.fileName}</pre>")
                    debugReport?.appendLine("<pre>Output: ${formatResult.output}</pre>")
                    debugReport?.appendLine("<pre>Error output: ${formatResult.errorOutput}</pre>")
                }
            }
            // file is written once at the end of the process to avoid triggering webpack hot reload
            // serveral times
            ShellRunner.run("mv", path.absolutePathString(), destination.absolutePathString())
        }
        // Delete generated .ts files whose Kotlin source has disappeared.
        // [doc] derive every distinct source root from the files KSP saw, instead of just the
        // first one — single-source-root projects (the historical assumption) work the same, but
        // multi-source-root setups (test / main split, multiple modules sharing the output dir)
        // no longer mass-delete files that simply live in a different root.
        configuration.srcDirectory.resolve(configuration.generatedDirectory).let { generatedRoot ->
            debugReport?.appendLine("<h1>Removed files</h1>")
            val kotlinSourceRoots: Set<Path> =
                modifiedFiles
                    .mapNotNull { f ->
                        val dir = f.filePath.dropLastWhile { it != '/' }
                        val pkgPath = f.packageName.asString().replace(".", "/")
                        when {
                            pkgPath.isEmpty() -> dir
                            dir.endsWith("$pkgPath/") -> dir.dropLast(pkgPath.length + 1)
                            else -> null
                        }
                    }
                    .map(Paths::get)
                    .toSet()
            if (kotlinSourceRoots.isEmpty()) {
                debugReport?.appendLine("skipped: no Kotlin source roots inferred from KSP inputs")
                return@let
            }
            generatedRoot.toFile().walk().forEach { tsFile ->
                if (tsFile.extension != generatedFileExtention) return@forEach
                val relativeFilePath =
                    tsFile.absolutePath.let {
                        it.drop(configuration.srcDirectory.pathString.length + 1)
                            .drop(configuration.generatedDirectory.length + 1)
                    }
                val kotlinRelativePath =
                    configuration.dropPackagePrefix.replace(".", "/").let { prefix ->
                        val rest = relativeFilePath.dropLastWhile { it != '.' } + "kt"
                        if (prefix.isEmpty()) rest else "$prefix/$rest"
                    }
                val existsInAnyRoot =
                    kotlinSourceRoots.any { it.resolve(kotlinRelativePath).exists() }
                if (!existsInAnyRoot) {
                    debugReport?.appendLine(tsFile.absolutePath)
                    tsFile.delete()
                }
            }
        }
        // [doc] writes a kt2ts-manifest.json that consumer modules can read to auto-resolve
        // cross-module @GenerateTypescript types. Only meaningful with absolute imports — without
        // them, each consumer's import path differs.
        if (configuration.manifestOutput != null) {
            if (!configuration.absoluteImport || configuration.absoluteImportPrefix == null) {
                logger.warn(
                    "kt2ts:manifestOutput is set but kt2ts:absoluteImport / kt2ts:absoluteImportPrefix " +
                        "are not — manifest emission requires absolute imports. Skipping."
                )
                debugReport?.appendLine("<h1>Manifest</h1>")
                debugReport?.appendLine("skipped: absolute imports not configured")
            } else {
                // [doc] the manifest lists this module's generated @GenerateTypescript classes only
                // (FQN → absolute TS import path). Manual project mappings (java.time.*, UUID, …)
                // are NOT exported: they are project config, redeclared once in the shared config,
                // not part of generated output.
                val manifestClasses =
                    parsingResult
                        .mapNotNull { p ->
                            val qn =
                                p.type.declaration.qualifiedName?.asString()
                                    ?: return@mapNotNull null
                            if (qn !in declaredTypes) return@mapNotNull null
                            val f = p.type.declaration.containingFile ?: return@mapNotNull null
                            qn to absolutePath(kotlinToTsFile(f, configuration), configuration)
                        }
                        .sortedBy { it.first }
                // [doc] emit by hand (not org.json.JSONObject, which is HashMap-backed and would
                // scramble the order) so `classes` stays alphabetically sorted and the file diffs
                // cleanly between builds.
                fun block(entries: List<Pair<String, String>>) =
                    entries.joinToString(",\n") { (k, v) ->
                        "    ${org.json.JSONObject.quote(k)}: ${org.json.JSONObject.quote(v)}"
                    }
                val classesBody = block(manifestClasses)
                // [doc] emitted only when parsers were generated, and only for the classes the
                // manifest declares — an older kt2ts simply ignores the key.
                val manifestParsers =
                    manifestClasses.mapNotNull { (qn, _) -> declaredParsers[qn]?.let { qn to it } }
                val manifest = buildString {
                    appendLine("{")
                    appendLine("  \"version\": 1,")
                    if (manifestClasses.isEmpty()) {
                        appendLine("  \"classes\": {}")
                    } else {
                        appendLine("  \"classes\": {")
                        appendLine(classesBody)
                        append("  }")
                        appendLine(if (manifestParsers.isEmpty()) "" else ",")
                    }
                    if (manifestParsers.isNotEmpty()) {
                        appendLine("  \"parsers\": {")
                        appendLine(block(manifestParsers))
                        appendLine("  }")
                    }
                    append("}")
                }
                configuration.manifestOutput.parentFile?.mkdirs()
                configuration.manifestOutput.writeText(manifest)
                debugReport?.appendLine("<h1>Manifest</h1>")
                debugReport?.appendLine(
                    "wrote ${manifestClasses.size} entries to ${configuration.manifestOutput.absolutePath}"
                )
            }
        }
        debugReport?.appendLine("<h1>Report</h1>")
        debugReport?.appendLine("Finished generation ${LocalDateTime.now()}")
        debugReport?.appendLine("Took ${System.currentTimeMillis() - startTime}ms")
        debugReport?.appendLine("</pre></body></html>")
        debugReport?.let {
            if (configuration.debugFile == null) {
                throw RuntimeException()
            }
            configuration.debugFile.parentFile.mkdirs()
            configuration.debugFile.writeText(debugReport.toString())
        }
    }

    private fun warnOnUnresolvedPropertyTypes(
        parsingResult: List<ClassParser.Parsed>,
        debugReport: StringBuilder?,
    ) {
        parsingResult
            .mapNotNull { it.type.declaration as? KSClassDeclaration }
            .flatMap { d -> d.declarations.filterIsInstance<KSPropertyDeclaration>() }
            .filter { PropertyTypes.carriesNoType(PropertyTypes.typeOf(it)) }
            .forEach {
                val message =
                    "kt2ts: type of ${it.qualifiedName?.asString()} is unusable (Nothing or" +
                        " unresolved, inferred from its initializer) and no overridden declaration" +
                        " provides one; declare the type explicitly"
                logger.warn(message, it)
                debugReport?.appendLine(message)
            }
    }

    // [doc] a nominalStringMappings / nominalNumberMappings entry that resolves to no class is
    // silently inert: the classes that used to inherit that marker fall back to `export interface`
    // and the mistake only surfaces as a tsc error in the client, far from its cause. Happens as
    // soon as a marker base class is renamed or dropped — typically when migrating it to value
    // classes, which no longer need a marker at all.
    private fun verifyNominalMappings(
        configuration: Kt2TsConfiguration,
        resolver: Resolver?,
        debugReport: StringBuilder?,
    ) {
        debugReport?.appendLine("<h1>Nominal mappings</h1>")
        val configured = configuration.nominalStringMappings + configuration.nominalNumberMappings
        if (configured.isEmpty()) {
            debugReport?.appendLine("none configured")
            return
        }
        if (resolver == null) {
            debugReport?.appendLine("skipped: no resolver available")
            return
        }
        val unresolved =
            configured.filter { qualifiedName ->
                runCatching {
                        resolver.getClassDeclarationByName(
                            resolver.getKSNameFromString(qualifiedName)
                        )
                    }
                    .getOrNull() == null
            }
        if (unresolved.isEmpty()) {
            debugReport?.appendLine("all ${configured.size} nominal mapping(s) resolve to a class")
            return
        }
        val msg = buildString {
            appendLine(
                "[kt2ts] ${unresolved.size} nominal mapping(s) resolve to no class in this " +
                    "compilation unit — classes that inherit them will be emitted as " +
                    "`export interface` instead of a nominal type. Either the marker was renamed " +
                    "or removed, or it belongs to another module and should be declared under the " +
                    "matching `targets` section of the config:"
            )
            unresolved.forEach { appendLine("  $it") }
        }
        logger.warn(msg)
        debugReport?.appendLine(msg)
    }

    private fun verifyMappingTargets(
        configuration: Kt2TsConfiguration,
        debugReport: StringBuilder?,
    ) {
        debugReport?.appendLine("<h1>Mapping targets</h1>")
        val missing = mutableListOf<Pair<String, String>>()
        // [doc] a parser can be exported from another file than the type (`parserTsFile`); check
        // both, a missing parser file is the same class of mistake as a missing type file.
        val targets =
            configuration.mappings +
                configuration.parsers.entries.mapNotNull { (qn, p) ->
                    p.tsFile?.let { "$qn (parser ${p.name})" to it }
                }
        targets.forEach { (qn, path) ->
            // Skip package-style paths (npm packages, absolute aliases): nothing to check on disk.
            if (path.startsWith("@") || path.startsWith("./") || path.startsWith("../")) {
                return@forEach
            }
            // Resolve against srcDirectory; try the exact path then with a .ts / .tsx extension.
            val candidates =
                listOf(
                    configuration.srcDirectory.resolve(path),
                    configuration.srcDirectory.resolve("$path.ts"),
                    configuration.srcDirectory.resolve("$path.tsx"),
                )
            if (candidates.none { it.toFile().exists() }) {
                missing += qn to path
            }
        }
        if (missing.isNotEmpty()) {
            val msg = buildString {
                appendLine(
                    "[kt2ts] ${missing.size} mapping target(s) not found under " +
                        "${configuration.srcDirectory}. The TS file may have been moved or " +
                        "renamed:"
                )
                missing.forEach { (qn, path) -> appendLine("  $qn -> $path") }
            }
            logger.warn(msg)
            debugReport?.appendLine(msg)
        } else {
            debugReport?.appendLine("all mapping targets exist on disk")
        }
    }
}
