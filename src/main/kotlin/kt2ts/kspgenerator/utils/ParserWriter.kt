package kt2ts.kspgenerator.utils

import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.KSTypeParameter
import com.google.devtools.ksp.symbol.KSTypeReference
import com.google.devtools.ksp.symbol.Nullability
import kt2ts.kspgenerator.utils.ClassMapper.ClassMapping

// [doc] emits, next to each generated type, a `parseX(json: any): X` function reviving the parsed
// JSON into the runtime shape the declared type claims — the case that motivates it being a
// `Temporal.Instant` where the wire carries a string. These functions *revive*, they do not
// validate: no field-presence check, no typed errors, no runtime dependency. The only `throw` is
// the default branch of a sealed dispatch.
//
// Everything below the `Emitted` model is pure: the KSP layer resolves a class into that model,
// and the emission works on the model alone, which is what makes the interesting cases (nesting,
// nullability, dispatch) testable without a compiler.
object ParserWriter {

    // [doc] what to do with one JSON value. Identity means "leave it to the `...json` spread" and
    // is what makes a parser body collapse to `return { ...json }` — the common case.
    sealed class Conversion {
        object Identity : Conversion()

        // [doc] tsFile is where the function is imported from, or null when it is declared in the
        // file being written (same-file references are filtered out by the import writer anyway,
        // but keeping it null states the intent).
        data class Call(val function: String, val tsFile: String? = null) : Conversion()

        // [doc] `absent` is what a null becomes: `undefined` for a property declared `f?: T`,
        // `null` inside a generic, where the declared type is `(T | null)[]`. Each matches what
        // the type just above it asserts.
        data class Nullable(val inner: Conversion, val absent: String) : Conversion()

        data class Elements(val element: Conversion) : Conversion()

        data class Values(val value: Conversion) : Conversion()

        data class Tuple(val components: List<Conversion>) : Conversion()
    }

    data class Field(val name: String, val conversion: Conversion)

    data class Case(val discriminatorValue: String, val function: String, val tsFile: String?)

    sealed class Emitted {
        abstract val function: String

        // [doc] the usual case: an interface, revived by spreading the JSON and overwriting the
        // fields that need a conversion.
        data class Object(
            override val function: String,
            val typeName: String,
            val typeParameters: String,
            val fields: List<Field>,
        ) : Emitted()

        // [doc] a sealed hierarchy: dispatch on the discriminator to the subtype's own parser.
        data class Dispatch(
            override val function: String,
            val typeName: String,
            val discriminator: String,
            val cases: List<Case>,
        ) : Emitted()

        // [doc] a value class erased by Jackson (`value class EventDate(val d: Instant)` ->
        // `export type EventDate = Instant`): revived as the type it wraps.
        data class Alias(
            override val function: String,
            val typeName: String,
            val conversion: Conversion,
        ) : Emitted()
    }

    // ---------------------------------------------------------------------------------------- //
    // Emission (pure)                                                                           //
    // ---------------------------------------------------------------------------------------- //

    fun emit(e: Emitted): String {
        val sb = StringBuilder()
        when (e) {
            is Emitted.Object -> {
                sb.appendLine(
                    "export function ${e.function}${e.typeParameters}(json: any): ${e.typeName} {"
                )
                val conversions =
                    e.fields.mapNotNull { f ->
                        expression(f.conversion, "json.${f.name}")?.let { "${f.name}: $it" }
                    }
                if (conversions.isEmpty()) {
                    sb.appendLine("  return { ...json };")
                } else {
                    sb.appendLine("  return {")
                    sb.appendLine("    ...json,")
                    conversions.forEach { sb.appendLine("    $it,") }
                    sb.appendLine("  };")
                }
                sb.appendLine("}")
            }
            is Emitted.Dispatch -> {
                sb.appendLine("export function ${e.function}(json: any): ${e.typeName} {")
                sb.appendLine("  switch (json.${e.discriminator}) {")
                e.cases.forEach {
                    sb.appendLine("    case '${it.discriminatorValue}':")
                    sb.appendLine("      return ${it.function}(json);")
                }
                sb.appendLine("    default:")
                sb.appendLine(
                    "      throw new Error('Unknown ${e.typeName} ${e.discriminator}: ' + " +
                        "json.${e.discriminator});"
                )
                sb.appendLine("  }")
                sb.appendLine("}")
            }
            is Emitted.Alias -> {
                sb.appendLine("export function ${e.function}(json: any): ${e.typeName} {")
                sb.appendLine("  return ${expression(e.conversion, "json") ?: "json"};")
                sb.appendLine("}")
            }
        }
        sb.appendLine("")
        return sb.toString()
    }

    // [doc] the expression reviving `expr`, or null when nothing has to be done — which is what
    // callers use to decide whether to emit the field at all. `depth` only names the lambda
    // parameters of nested generics (e, e2, e3…) so an inner lambda never shadows an outer one,
    // and parenthesizes nested ternaries.
    internal fun expression(c: Conversion, expr: String, depth: Int = 0): String? =
        when (c) {
            is Conversion.Identity -> null
            is Conversion.Call -> "${c.function}($expr)"
            is Conversion.Nullable ->
                expression(c.inner, expr, depth)?.let {
                    val ternary = "$expr == null ? ${c.absent} : $it"
                    if (depth == 0) ternary else "($ternary)"
                }
            is Conversion.Elements -> {
                val e = param("e", depth)
                expression(c.element, e, depth + 1)?.let { "$expr.map(($e: any) => $it)" }
            }
            is Conversion.Values -> {
                val k = param("k", depth)
                val v = param("v", depth)
                expression(c.value, v, depth + 1)?.let {
                    "Object.fromEntries(Object.entries($expr)" +
                        ".map(([$k, $v]: [string, any]) => [$k, $it]))"
                }
            }
            is Conversion.Tuple -> {
                val parts =
                    c.components.mapIndexed { i, component ->
                        expression(component, "$expr[$i]", depth + 1)
                    }
                if (parts.all { it == null }) {
                    null
                } else {
                    parts.mapIndexed { i, part -> part ?: "$expr[$i]" }.joinToString(", ", "[", "]")
                }
            }
        }

    private fun param(base: String, depth: Int) = if (depth == 0) base else "$base${depth + 1}"

    // [doc] every function the emitted body calls, so the import writer can bring them in. A null
    // tsFile means "declared in the file being written".
    fun requiredImports(e: Emitted): List<ClassMapping> =
        when (e) {
            is Emitted.Object -> e.fields.flatMap { calls(it.conversion) }
            is Emitted.Alias -> calls(e.conversion)
            is Emitted.Dispatch ->
                e.cases.mapNotNull { c -> c.tsFile?.let { ClassMapping(c.function, it) } }
        }

    private fun calls(c: Conversion): List<ClassMapping> =
        when (c) {
            is Conversion.Identity -> emptyList()
            is Conversion.Call ->
                c.tsFile?.let { listOf(ClassMapping(c.function, it)) } ?: emptyList()
            is Conversion.Nullable -> calls(c.inner)
            is Conversion.Elements -> calls(c.element)
            is Conversion.Values -> calls(c.value)
            is Conversion.Tuple -> c.components.flatMap { calls(it) }
        }

    // ---------------------------------------------------------------------------------------- //
    // Resolution (KSP)                                                                          //
    // ---------------------------------------------------------------------------------------- //

    // [doc] everything the resolution needs, gathered once per generation. `tsFileOf` maps a class
    // declared in this compilation unit to the generated file it lands in — its parser lives in
    // that same file, which is why no manifest format beyond the `parsers` block is needed.
    data class Context(
        val configuration: Kt2TsConfiguration,
        val mapClassMapping: ClassMapping?,
        val tsFileOf: (KSClassDeclaration) -> String?,
    )

    fun parserName(d: KSClassDeclaration, nestedClassSeparator: String) =
        "parse" + ClassWriter.rawName(d, nestedClassSeparator)

    // [doc] the parser of a class, or null when it gets none — an enum (a union of string
    // literals, nothing to revive), a nominal alias over a scalar, a bare interface that emits no
    // declaration at all. Mirrors exactly what ClassWriter emits, so a reference site never calls
    // a function that was not written.
    fun parserOf(d: KSClassDeclaration, ctx: Context): Emitted? = resolve(d, ctx, withFields = true)

    // [doc] the name a reference site has to call, resolved *without* descending into the target's
    // properties: two types referencing each other (or a type referencing itself) would otherwise
    // recurse forever at generation time. At runtime the mutual recursion is fine — the functions
    // are hoisted declarations that only call each other when the data actually nests.
    fun parserFunctionOf(d: KSClassDeclaration, ctx: Context): String? =
        resolve(d, ctx, withFields = false)?.function

    private fun resolve(d: KSClassDeclaration, ctx: Context, withFields: Boolean): Emitted? {
        if (!ctx.configuration.generateParsers) return null
        val conf = ctx.configuration
        val separator = conf.nestedClassSeparator
        val function = parserName(d, separator)
        val typeName = ClassWriter.className(d, separator)
        val mapping =
            ClassMapper.mapClass(
                d,
                conf.nominalStringMappings,
                conf.nominalStringImport,
                conf.nominalNumberMappings,
                conf.nominalNumberImport,
                conf.mappings,
                ctx.mapClassMapping,
                separator,
            )
        if (mapping != null) {
            // [doc] the class body is an alias. Only a value class has something to revive, and
            // only when the type it wraps does: a `NominalString<'UserId'>` is a string on the
            // wire and stays one.
            val underlying =
                ClassMapper.valueClassUnderlying(d)?.let { ClassMapper.unwrapValueClass(it) }
                    ?: return null
            val conversion = conversionOf(underlying, ctx, topLevel = false)
            return if (conversion is Conversion.Identity) {
                null
            } else {
                Emitted.Alias(function, typeName, conversion)
            }
        }
        val subTypes = d.getSealedSubclasses().toList()
        if (subTypes.isNotEmpty()) {
            return Emitted.Dispatch(
                function,
                typeName,
                ClassWriter.discriminatorOfHierarchy(d, conf.discriminatorProperty),
                subTypes.map { sub ->
                    Case(
                        // [doc] the discriminator *value* keeps the Jackson `$` separator, like
                        // the `objectType: '…'` field ClassWriter emits on the subtype.
                        ClassWriter.className(sub, JACKSON_NESTED_SEPARATOR),
                        parserName(sub, separator),
                        ctx.tsFileOf(sub),
                    )
                },
            )
        }
        return when (d.classKind) {
            ClassKind.CLASS ->
                Emitted.Object(
                    function,
                    typeName,
                    typeParameters(d),
                    if (!withFields) {
                        emptyList()
                    } else {
                        d.declarations.filterIsInstance<KSPropertyDeclaration>().toList().map {
                            Field(
                                it.simpleName.asString(),
                                conversionOf(it.type, ctx, topLevel = true),
                            )
                        }
                    },
                )
            // [doc] an object only gets a declaration when it belongs to a sealed hierarchy (it is
            // then an interface carrying just the discriminator); outside of one it emits nothing.
            ClassKind.OBJECT ->
                if (isSealedSubtype(d)) {
                    Emitted.Object(function, typeName, "", emptyList())
                } else {
                    null
                }
            // A plain interface emits no declaration, an enum needs no revival.
            else -> null
        }
    }

    private fun typeParameters(d: KSClassDeclaration) =
        if (d.typeParameters.isEmpty()) {
            ""
        } else {
            d.typeParameters.joinToString(", ", "<", ">") { it.simpleName.asString() }
        }

    private fun isSealedSubtype(d: KSClassDeclaration) =
        d.superTypes.any { s ->
            (s.resolve().declaration as? KSClassDeclaration)?.getSealedSubclasses()?.any() == true
        }

    // [doc] how a property value is revived. The resolution order deliberately mirrors
    // ClassMapper.mapProperty, so what is emitted always matches the type that was declared for
    // the same property.
    fun conversionOf(t: KSTypeReference, ctx: Context, topLevel: Boolean): Conversion {
        val resolved = t.resolve()
        val conversion = nonNullConversionOf(t, ctx)
        return when (resolved.nullability) {
            Nullability.NULLABLE ->
                if (conversion is Conversion.Identity) {
                    // nothing to revive: the `...json` spread carries the value, null included
                    conversion
                } else {
                    // [doc] `f?: T` at property level, `(T | null)[]` inside a generic — normalize
                    // to what the declared type says, and no further.
                    Conversion.Nullable(conversion, if (topLevel) "undefined" else "null")
                }
            Nullability.NOT_NULL,
            Nullability.PLATFORM -> conversion
        }
    }

    private fun nonNullConversionOf(t: KSTypeReference, ctx: Context): Conversion {
        val conf = ctx.configuration
        val declaration = t.resolve().declaration
        val qualifiedName = declaration.qualifiedName?.asString()
        if (qualifiedName != null) {
            // [doc] a mapped type is opaque: kt2ts knows its name and its file, never its shape.
            // Either the configuration named a parser for it, or the value is left as it comes —
            // including for a mapped generic, whose arguments are inside a type we cannot rebuild.
            if (ClassMapper.lookupMapping(qualifiedName, conf.mappings) != null) {
                return ClassMapper.lookupEntry(qualifiedName, conf.parsers)?.let {
                    Conversion.Call(it.name, it.tsFile)
                } ?: Conversion.Identity
            }
        }
        val d = declaration as? KSClassDeclaration ?: return Conversion.Identity
        // [doc] Jackson erases a value class, so the JSON carries what it wraps — revive that.
        if (ClassMapper.isValueClass(d)) {
            val underlying = ClassMapper.valueClassUnderlying(d) ?: return Conversion.Identity
            return nonNullConversionOf(ClassMapper.unwrapValueClass(underlying), ctx)
        }
        val arguments = t.element?.typeArguments?.mapNotNull { it.type }.orEmpty()
        when (qualifiedName) {
            Set::class.qualifiedName,
            List::class.qualifiedName -> {
                val element = arguments.firstOrNull() ?: return Conversion.Identity
                val conversion = conversionOf(element, ctx, topLevel = false)
                return if (conversion is Conversion.Identity) {
                    conversion
                } else {
                    Conversion.Elements(conversion)
                }
            }
            Map::class.qualifiedName -> {
                // [doc] keys are scalars on the wire (Jackson writes a Map as a JSON object), only
                // values can need reviving.
                val value = arguments.getOrNull(1) ?: return Conversion.Identity
                val conversion = conversionOf(value, ctx, topLevel = false)
                return if (conversion is Conversion.Identity) {
                    conversion
                } else {
                    Conversion.Values(conversion)
                }
            }
            Pair::class.qualifiedName -> {
                if (arguments.size != 2) return Conversion.Identity
                val components = arguments.map { conversionOf(it, ctx, topLevel = false) }
                return if (components.all { it is Conversion.Identity }) {
                    Conversion.Identity
                } else {
                    Conversion.Tuple(components)
                }
            }
        }
        // [doc] a type parameter (T, K…) is not statically resolvable: leave the value raw rather
        // than emit a call that may not match what the argument actually is.
        if (d is KSTypeParameter) return Conversion.Identity
        // [doc] a parser only ever exists in a file this generation writes. Anything declared
        // elsewhere and not mapped — a Kotlin scalar, a JDK type, a class from a jar — is left
        // raw; without this guard `kotlin.String` would resolve as a plain class and get a call
        // to a `parseString` nobody ever writes.
        if (d.containingFile == null) return Conversion.Identity
        // A generated type of this compilation unit: its parser lives in its own generated file.
        val function = parserFunctionOf(d, ctx) ?: return Conversion.Identity
        return Conversion.Call(function, ctx.tsFileOf(d))
    }

    private const val JACKSON_NESTED_SEPARATOR = "$"
}
