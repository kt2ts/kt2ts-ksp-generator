package kt2ts.kspgenerator.utils

import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.KSTypeParameter
import com.google.devtools.ksp.symbol.KSTypeReference
import com.google.devtools.ksp.symbol.Nullability
import kt2ts.kspgenerator.utils.ClassMapper.ClassMapping

object ClassWriter {

    // [doc] separator Jackson Id.NAME uses for nested classes (the JVM binary-name `$`). Always
    // emitted as-is in the `objectType` discriminator value so wire format keeps matching the
    // server, independently of the TS-side nestedClassSeparator chosen for type names.
    private const val JACKSON_NESTED_SEPARATOR = "$"

    // TODO[tmpl] about support of Jackson annotations ? field @Ignore
    fun toTs(
        parsed: ClassParser.Parsed,
        mappings: Map<String, String>,
        nominalStringMappings: Set<String>,
        nominalStringImport: String?,
        nominalNumberMappings: Set<String>,
        nominalNumberImport: String?,
        mapClassMapping: ClassMapping?,
        nestedClassSeparator: String = JACKSON_NESTED_SEPARATOR,
        discriminatorProperty: String = "objectType",
        emitEnumValues: Boolean = false,
    ): StringBuilder {
        val d = parsed.type.declaration as? KSClassDeclaration ?: throw IllegalArgumentException()
        val mapping =
            ClassMapper.mapClass(
                d,
                nominalStringMappings,
                nominalStringImport,
                nominalNumberMappings,
                nominalNumberImport,
                mappings,
                mapClassMapping,
                nestedClassSeparator,
            )
        val sb = StringBuilder()
        val sealedParents =
            (parsed.type.declaration as KSClassDeclaration)
                .superTypes
                .mapNotNull { it.resolve().declaration as? KSClassDeclaration }
                .filter { it.getSealedSubclasses().count() != 0 }
                .toList()
        val parentIsSealedClass = sealedParents.isNotEmpty()
        // [doc] prefer a Jackson @JsonTypeInfo(property = "…") declared on the sealed parent over
        // the static configuration default, so a project that uses several discriminator names
        // (e.g. "_type" for one polymorphism hierarchy, "objectType" for another) stays consistent
        // without having to special-case via global config.
        val effectiveDiscriminator =
            sealedParents.firstNotNullOfOrNull { jsonTypeInfoProperty(it) } ?: discriminatorProperty
        if (mapping == null) {
            when (d.classKind) {
                ClassKind.INTERFACE -> {
                    val subTypes = d.getSealedSubclasses().toList()
                    if (subTypes.isNotEmpty()) {
                        sb.appendLine("export type ${className(d, nestedClassSeparator)} =")
                        subTypes.forEach {
                            sb.appendLine("  | ${className(it, nestedClassSeparator)}")
                        }
                        sb.appendLine("")
                    }
                }

                ClassKind.CLASS -> {
                    // TODO[tmpl] filtering on properties existence should be done at initial
                    // selection => or not for sealed
                    // TODO some class can have properties AND be a sealed class
                    val properties =
                        d.declarations.filterIsInstance<KSPropertyDeclaration>().toList()
                    // TODO || parentIsSealedClass ??
                    val isSealedClass = d.getSealedSubclasses().toList().isNotEmpty()
                    if (!isSealedClass) {
                        // former if : if (properties.isNotEmpty() || parentIsSealedClass) {
                        // TODO[tmpl] about class which are not data classes
                        sb.appendLine("export interface ${className(d, nestedClassSeparator)} {")
                        if (parentIsSealedClass) {
                            // TODO[tmpl] depends on the jackson annotation
                            sb.appendLine(
                                "  $effectiveDiscriminator: '${className(d, JACKSON_NESTED_SEPARATOR)}';"
                            )
                        }
                        d.declarations.filterIsInstance<KSPropertyDeclaration>().forEach {
                            // [doc] not it.type: an inferred `= null` override says Nothing?, the
                            // overridden declaration is what carries the type.
                            val type = PropertyTypes.typeOf(it)
                            val nullableMark =
                                when (type.resolve().nullability) {
                                    Nullability.NULLABLE -> "?"
                                    Nullability.NOT_NULL,
                                    Nullability.PLATFORM -> ""
                                }
                            val c =
                                propertyClassMap(
                                    type,
                                    mappings,
                                    mapClassMapping,
                                    nestedClassSeparator,
                                )
                            sb.appendLine("  ${it.simpleName.asString()}$nullableMark: ${c.name};")
                        }
                        sb.appendLine("}")
                        sb.appendLine("")
                    } else {
                        val subTypes = d.getSealedSubclasses().toList()
                        if (subTypes.isNotEmpty()) {
                            sb.appendLine("export type ${className(d, nestedClassSeparator)} =")
                            subTypes.forEach {
                                sb.appendLine("  | ${className(it, nestedClassSeparator)}")
                            }
                            sb.appendLine("")
                        }
                    }
                }

                ClassKind.ENUM_CLASS -> {
                    val entries =
                        d.declarations
                            .filterIsInstance<KSClassDeclaration>()
                            .filter { it.classKind == ClassKind.ENUM_ENTRY }
                            .map { it.simpleName.asString() }
                            .toList()
                    val typeName = className(d, nestedClassSeparator)
                    sb.appendLine("export type $typeName = ")
                    entries.forEach { sb.appendLine(" | '$it'") }
                    sb.appendLine("")
                    // [doc] the union type exists only at compile time; a project that needs to
                    // iterate the enum at runtime (a <select>, a filter list…) needs this array
                    // too, and keeping it generated is the only way it cannot drift from Kotlin.
                    if (emitEnumValues) {
                        val constName = enumValuesConstName(typeName)
                        val values = entries.joinToString(", ") { "'$it'" }
                        sb.appendLine(
                            "export const $constName: $typeName[] = " +
                                "enumValues<$typeName>()($values);"
                        )
                        sb.appendLine("")
                    }
                }

                ClassKind.ENUM_ENTRY ->
                    TODO(
                        "ClassKind.ENUM_ENTRY is not implemented ${className(d, nestedClassSeparator)}"
                    )

                ClassKind.OBJECT -> {
                    if (
                        d.declarations
                            .toList()
                            .filterIsInstance<KSPropertyDeclaration>()
                            .isNotEmpty()
                    ) {
                        TODO(
                            "ClassKind.OBJECT with declarations is not implemented ${className(d, nestedClassSeparator)}"
                        )
                    } else {
                        // TODO[tmpl] not good but the only way to handle EmptyCommandResponse for
                        // the moment
                        if (parentIsSealedClass) {
                            sb.appendLine(
                                "export interface ${className(d, nestedClassSeparator)} {"
                            )
                            sb.appendLine(
                                "  $effectiveDiscriminator: '${className(d, JACKSON_NESTED_SEPARATOR)}';"
                            )
                            sb.appendLine("}")
                            sb.appendLine("")
                        }
                    }
                }

                ClassKind.ANNOTATION_CLASS ->
                    TODO(
                        "ClassKind.ANNOTATION_CLASS is not implemented ${className(d, nestedClassSeparator)}"
                    )
            }
        } else {
            sb.appendLine("export type ${className(d, nestedClassSeparator)} = ${mapping.name};")
            sb.appendLine("")
        }
        return sb
    }

    // [doc] name of the runtime companion array of an enum: the TS type name lower-camel-cased,
    // suffixed with EnumValues. A nested enum keeps its separator in the name (`Outer$Inner` ->
    // `outer$InnerEnumValues`), which is not a valid identifier — configure nestedClassSeparator
    // to something identifier-safe if the project generates enums nested in another class.
    internal fun enumValuesConstName(typeName: String) =
        typeName.replaceFirstChar { it.lowercase() } + "EnumValues"

    // [doc] discriminator to read when *dispatching on* a sealed type: the @JsonTypeInfo declared
    // on the type itself, else the one of its own sealed parent (a hierarchy nested in another),
    // else the configured default. The mirror of what toTs writes on each subtype, which resolves
    // from the parents only since a subtype is not where @JsonTypeInfo is declared.
    internal fun discriminatorOfHierarchy(d: KSClassDeclaration, default: String): String =
        jsonTypeInfoProperty(d)
            ?: d.superTypes
                .mapNotNull { it.resolve().declaration as? KSClassDeclaration }
                .filter { it.getSealedSubclasses().count() != 0 }
                .toList()
                .firstNotNullOfOrNull { jsonTypeInfoProperty(it) }
            ?: default

    // [doc] inspects @JsonTypeInfo (matched by short name to avoid a Jackson runtime dependency)
    // on a sealed parent and returns its `property = "…"` argument, or null if absent.
    private fun jsonTypeInfoProperty(d: KSClassDeclaration): String? {
        val annotation =
            d.annotations.firstOrNull { it.shortName.asString() == "JsonTypeInfo" } ?: return null
        val arg =
            annotation.arguments.firstOrNull { it.name?.asString() == "property" } ?: return null
        return (arg.value as? String)?.takeIf { it.isNotBlank() }
    }

    fun className(
        d: KSDeclaration,
        nestedClassSeparator: String = JACKSON_NESTED_SEPARATOR,
    ): String {
        // [doc] type parameters (T, K…) carry their declaring class as parentDeclaration; do not
        // prefix or they become invalid TS identifiers like "InsertsDto$T".
        if (d is KSTypeParameter) {
            return d.simpleName.asString()
        }
        // TODO is enough ? only KSClassDeclaration can contain inner classes ?
        val parent = d.parentDeclaration as? KSClassDeclaration
        val prefix =
            parent?.let { className(it, nestedClassSeparator) + nestedClassSeparator } ?: ""
        val suffix =
            if (d is KSClassDeclaration && d.typeParameters.isNotEmpty()) {
                d.typeParameters.joinToString(", ", "<", ">") { it.simpleName.asString() }
            } else {
                ""
            }
        return prefix + d.simpleName.asString() + suffix
    }

    // [doc] like className but without the generic <T, K…> suffix, used at property usage sites
    // where the actual type arguments are appended instead.
    internal fun rawName(d: KSDeclaration, nestedClassSeparator: String): String {
        if (d is KSTypeParameter) {
            return d.simpleName.asString()
        }
        val parent = d.parentDeclaration as? KSClassDeclaration
        val prefix =
            parent?.let { className(it, nestedClassSeparator) + nestedClassSeparator } ?: ""
        return prefix + d.simpleName.asString()
    }

    private fun propertyTypeName(
        t: KSTypeReference,
        mappings: Map<String, String>,
        mapClassMapping: ClassMapping?,
        nestedClassSeparator: String,
    ): String {
        val mapped = ClassMapper.mapProperty(t, mappings, mapClassMapping)
        if (mapped != null) return mapped.name
        val resolved = t.resolve()
        val base = rawName(resolved.declaration, nestedClassSeparator)
        val args = t.element?.typeArguments?.mapNotNull { it.type }.orEmpty()
        return if (args.isEmpty()) base
        else
            base +
                args.joinToString(", ", "<", ">") {
                    propertyTypeName(it, mappings, mapClassMapping, nestedClassSeparator)
                }
    }

    fun propertyClassMap(
        t: KSTypeReference,
        mappings: Map<String, String>,
        mapClassMapping: ClassMapping?,
        nestedClassSeparator: String = JACKSON_NESTED_SEPARATOR,
    ): ClassMapping =
        ClassMapper.mapProperty(t, mappings, mapClassMapping)
            ?: ClassMapping(propertyTypeName(t, mappings, mapClassMapping, nestedClassSeparator))

    fun nullablePropertyClassName(
        t: KSTypeReference,
        mappings: Map<String, String>,
        mapClassMapping: ClassMapping?,
        nestedClassSeparator: String = JACKSON_NESTED_SEPARATOR,
    ) =
        propertyClassMap(t, mappings, mapClassMapping, nestedClassSeparator).name.let {
            when (t.resolve().nullability) {
                Nullability.NULLABLE -> "($it | null)"
                Nullability.NOT_NULL,
                Nullability.PLATFORM -> it
            }
        }
}
