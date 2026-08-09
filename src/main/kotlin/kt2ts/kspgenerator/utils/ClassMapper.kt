package kt2ts.kspgenerator.utils

import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSTypeReference
import com.google.devtools.ksp.symbol.Modifier
import kt2ts.kspgenerator.utils.ClassWriter.nullablePropertyClassName
import kt2ts.kspgenerator.utils.ClassWriter.propertyClassMap

object ClassMapper {

    // TODO[tmpl] an example if there isn't in default generated code
    data class ClassMapping(
        val name: String,
        val tsFile: String? = null,
        // [doc] only meaningful on a mapClass() result: true when the emitted body is an alias to
        // another *generated* type (a value class over a project class), so the class still needs
        // the imports of its property types. False for the usual case, where the body is a
        // standalone literal (`NominalString<'X'>`, `boolean`) referencing nothing.
        val referencesPropertyTypes: Boolean = false,
    )

    private const val DEFAULT_NOMINAL_IMPORT = "utils/nominal-class"

    // [doc] Walk a property's type tree and return every mapping that applies — the outer type
    // plus any mapped type argument. mapProperty alone misses arguments deep inside generics
    // (e.g. ProviderInformations inside DiffWithInserts<ProviderInformations>), which then go
    // unimported in the generated TS.
    fun collectMappedTypes(
        t: KSTypeReference,
        mappings: Map<String, String>,
        mapClassMapping: ClassMapping?,
        nestedClassSeparator: String = "$",
    ): List<ClassMapping> {
        val self = listOfNotNull(mapProperty(t, mappings, mapClassMapping, nestedClassSeparator))
        val args =
            t.element
                ?.typeArguments
                ?.mapNotNull { it.type }
                ?.flatMap {
                    collectMappedTypes(it, mappings, mapClassMapping, nestedClassSeparator)
                } ?: emptyList()
        return self + args
    }

    fun mapProperty(
        t: KSTypeReference,
        mappings: Map<String, String>,
        mapClassMapping: ClassMapping?,
        nestedClassSeparator: String = "$",
    ): ClassMapping? {
        val rawDecl = t.resolve().declaration
        // [doc] check mappings before casting to KSClassDeclaration so type aliases work too.
        val qualifiedName = rawDecl.qualifiedName?.asString()
        if (qualifiedName != null) {
            val mapped = lookupMapping(qualifiedName, mappings)
            if (mapped != null) {
                // [doc] keep the type arguments of a mapped generic (e.g. ClosedRange<LocalDate>)
                // — a scalar mapping (LocalDate, UUID) simply has none. Each argument is resolved
                // through the usual pipeline so its own mapping/nullability applies; the matching
                // imports are gathered separately by collectMappedTypes walking the same tree.
                val args = t.element?.typeArguments?.mapNotNull { it.type }.orEmpty()
                val name =
                    if (args.isEmpty()) {
                        rawDecl.simpleName.asString()
                    } else {
                        rawDecl.simpleName.asString() +
                            args.joinToString(", ", "<", ">") {
                                nullablePropertyClassName(
                                    it,
                                    mappings,
                                    mapClassMapping,
                                    nestedClassSeparator,
                                )
                            }
                    }
                return ClassMapping(name, mapped)
            }
        }
        val d = rawDecl as? KSClassDeclaration ?: return null
        // [doc] a value class declared outside the current compilation unit never gets a generated
        // .ts of its own, and it is not in `mappings` (checked just above), so emitting its name
        // would leave a dangling identifier in the output. Jackson erases it on the wire anyway,
        // so fall back on the type it wraps.
        if (isValueClass(d) && d.containingFile == null) {
            valueClassUnderlying(d)?.let {
                return propertyClassMap(
                    unwrapValueClass(it),
                    mappings,
                    mapClassMapping,
                    nestedClassSeparator,
                )
            }
        }
        return when (qualifiedName) {
            Boolean::class.qualifiedName -> ClassMapping("boolean")
            Double::class.qualifiedName -> ClassMapping("number")
            Int::class.qualifiedName -> ClassMapping("number")
            Long::class.qualifiedName -> ClassMapping("number")
            String::class.qualifiedName -> ClassMapping("string")
            Set::class.qualifiedName,
            List::class.qualifiedName -> {
                val type =
                    t.element?.typeArguments?.firstOrNull()?.type
                        ?: throw IllegalArgumentException()
                val name =
                    nullablePropertyClassName(type, mappings, mapClassMapping, nestedClassSeparator)
                ClassMapping("$name[]")
            }
            Pair::class.qualifiedName -> {
                val a = t.element?.typeArguments ?: throw IllegalArgumentException()
                val t1 =
                    (a.firstOrNull()?.type ?: throw IllegalArgumentException()).let {
                        nullablePropertyClassName(
                            it,
                            mappings,
                            mapClassMapping,
                            nestedClassSeparator,
                        )
                    }
                val t2 =
                    (a.getOrNull(1)?.type ?: throw IllegalArgumentException()).let {
                        nullablePropertyClassName(
                            it,
                            mappings,
                            mapClassMapping,
                            nestedClassSeparator,
                        )
                    }
                ClassMapping("[$t1,$t2]")
            }
            // TODO[tmpl] Record vs Dict we have a problem
            // case by case
            // can specify an annotation ? which could be checked at serialization/deser
            // OR always loose, easier not to type it
            Map::class.qualifiedName -> {
                if (mapClassMapping == null) {
                    throw IllegalArgumentException()
                }
                // TODO t1 should be :
                // - a scalar (?)
                // - not nullable
                val t1 =
                    (t.element?.typeArguments?.firstOrNull()?.type
                            ?: throw IllegalArgumentException())
                        .let {
                            propertyClassMap(it, mappings, mapClassMapping, nestedClassSeparator)
                                .name
                        }
                val t2 =
                    (t.element?.typeArguments?.get(1)?.type ?: throw IllegalArgumentException())
                        .let {
                            nullablePropertyClassName(
                                it,
                                mappings,
                                mapClassMapping,
                                nestedClassSeparator,
                            )
                        }
                ClassMapping("${mapClassMapping.name}<$t1,$t2>", mapClassMapping.tsFile)
            }
            Any::class.qualifiedName -> ClassMapping("any")
            else -> null
        }
    }

    fun mapClass(
        d: KSClassDeclaration,
        nominalStringMappings: Set<String>,
        nominalStringImport: String?,
        nominalNumberMappings: Set<String>,
        nominalNumberImport: String?,
        mappings: Map<String, String> = emptyMap(),
        mapClassMapping: ClassMapping? = null,
        nestedClassSeparator: String = "$",
    ): ClassMapping? {
        val ancestry = recursiveAncestry(d).mapNotNull { it.qualifiedName?.asString() }
        nominalStringMappings.forEach {
            if (it in ancestry) {
                return ClassMapping(
                    "NominalString<'${d.simpleName.asString()}'>",
                    nominalStringImport ?: DEFAULT_NOMINAL_IMPORT,
                )
            }
        }
        nominalNumberMappings.forEach {
            if (it in ancestry) {
                return ClassMapping(
                    "NominalNumber<'${d.simpleName.asString()}'>",
                    nominalNumberImport ?: DEFAULT_NOMINAL_IMPORT,
                )
            }
        }
        // [doc] configured marker ancestries win, so a project that already declares one keeps its
        // exact previous output; a bare value class is inferred below without any configuration.
        return mapValueClass(
            d,
            nominalStringImport,
            nominalNumberImport,
            mappings,
            mapClassMapping,
            nestedClassSeparator,
        )
    }

    // [doc] `@JvmInline value class` (and the legacy `inline class`) are erased by Jackson: the
    // JSON carries the wrapped value, never an object. Detect them by modifier rather than by the
    // @JvmInline annotation, which a `value class` in a common source set does not carry.
    fun isValueClass(d: KSClassDeclaration) =
        Modifier.VALUE in d.modifiers || Modifier.INLINE in d.modifiers

    // [doc] the wrapped type is the single primary-constructor parameter. Read it there and not
    // from `declarations`, which also yields computed `val`s and would trip on a non-public
    // backing property (`value class PlainStringPassword(protected val password: String)`).
    fun valueClassUnderlying(d: KSClassDeclaration): KSTypeReference? =
        if (!isValueClass(d)) null else d.primaryConstructor?.parameters?.singleOrNull()?.type

    // [doc] value classes nest — UserAccountOperationToken wraps SecretString wraps String — and
    // Jackson unwraps all the way down, so resolve to the first non-value type. `seen` guards a
    // cycle that Kotlin would reject at compile time but that must not hang the processor.
    fun unwrapValueClass(t: KSTypeReference, seen: Set<String> = emptySet()): KSTypeReference {
        val d = t.resolve().declaration as? KSClassDeclaration ?: return t
        val qualifiedName = d.qualifiedName?.asString()
        if (qualifiedName != null && qualifiedName in seen) {
            return t
        }
        val underlying = valueClassUnderlying(d) ?: return t
        return unwrapValueClass(
            underlying,
            if (qualifiedName != null) seen + qualifiedName else seen,
        )
    }

    internal enum class NominalKind {
        STRING,
        NUMBER,
        BOOLEAN,
    }

    // [doc] Kotlin types a value class can wrap while staying a scalar on the wire. UUID sits on
    // the string side: it is the id case, and Jackson writes it as a string. Anything absent here
    // (a project class, a mapped LocalDate…) has no nominal helper to lean on and is aliased
    // transparently instead — see mapValueClass.
    internal fun nominalKind(underlyingQualifiedName: String?): NominalKind? =
        when (underlyingQualifiedName) {
            String::class.qualifiedName,
            Char::class.qualifiedName,
            CharSequence::class.qualifiedName,
            "java.util.UUID" -> NominalKind.STRING
            Int::class.qualifiedName,
            Long::class.qualifiedName,
            Short::class.qualifiedName,
            Byte::class.qualifiedName,
            Double::class.qualifiedName,
            Float::class.qualifiedName,
            "java.math.BigDecimal",
            "java.math.BigInteger" -> NominalKind.NUMBER
            Boolean::class.qualifiedName -> NominalKind.BOOLEAN
            else -> null
        }

    // [doc] a value class keeps its own nominal identity rather than collapsing to the type it
    // wraps: `UserId` must not be assignable from `UserSessionId` on the TS side, which is the
    // whole reason the Kotlin code declares it. Over a non-scalar (a project class, a mapped
    // LocalDate…) there is no nominal helper to lean on, so emit a transparent alias instead —
    // that is what the JSON actually looks like once Jackson has unwrapped it.
    fun mapValueClass(
        d: KSClassDeclaration,
        nominalStringImport: String?,
        nominalNumberImport: String?,
        mappings: Map<String, String>,
        mapClassMapping: ClassMapping?,
        nestedClassSeparator: String = "$",
    ): ClassMapping? {
        val underlying = valueClassUnderlying(d) ?: return null
        val unwrapped = unwrapValueClass(underlying)
        val qualifiedName = unwrapped.resolve().declaration.qualifiedName?.asString()
        val name = d.simpleName.asString()
        return when (nominalKind(qualifiedName)) {
            NominalKind.STRING ->
                ClassMapping(
                    "NominalString<'$name'>",
                    nominalStringImport ?: DEFAULT_NOMINAL_IMPORT,
                )
            NominalKind.NUMBER ->
                ClassMapping(
                    "NominalNumber<'$name'>",
                    nominalNumberImport ?: DEFAULT_NOMINAL_IMPORT,
                )
            NominalKind.BOOLEAN -> ClassMapping("boolean")
            null -> {
                val alias =
                    propertyClassMap(unwrapped, mappings, mapClassMapping, nestedClassSeparator)
                // [doc] a mapped alias (LocalDate → domain/datetime.ts) carries its own import; an
                // alias to a generated class has none, and relies on the usual property-dependency
                // imports — which the caller must therefore not skip.
                ClassMapping(
                    alias.name,
                    alias.tsFile,
                    referencesPropertyTypes = alias.tsFile == null,
                )
            }
        }
    }

    // [doc] resolves a class qualified name against the user-supplied mapping table. Exact-key
    // hits are preferred; otherwise any key containing `*` is treated as a glob (single `*`
    // matches one segment, i.e. `[^.]*`; `**` matches across dots). Among multiple matching
    // patterns, the longest pattern (the most specific) wins to make conflicts deterministic.
    internal fun lookupMapping(qualifiedName: String, mappings: Map<String, String>): String? =
        lookupEntry(qualifiedName, mappings)

    // [doc] same resolution for any table keyed by qualified name — the TS file table and the
    // parser table are configured together and must resolve a class the same way, patterns
    // included.
    internal fun <T> lookupEntry(qualifiedName: String, entries: Map<String, T>): T? {
        entries[qualifiedName]?.let {
            return it
        }
        return entries
            .filterKeys { it.contains('*') }
            .filterKeys { patternMatches(it, qualifiedName) }
            .maxByOrNull { it.key.length }
            ?.value
    }

    internal fun patternMatches(pattern: String, value: String): Boolean {
        val regex =
            buildString {
                    append('^')
                    var i = 0
                    while (i < pattern.length) {
                        val c = pattern[i]
                        when {
                            c == '*' && i + 1 < pattern.length && pattern[i + 1] == '*' -> {
                                append(".*")
                                i += 2
                            }
                            c == '*' -> {
                                append("[^.]*")
                                i++
                            }
                            else -> {
                                append(Regex.escape(c.toString()))
                                i++
                            }
                        }
                    }
                    append('$')
                }
                .let(::Regex)
        return regex.matches(value)
    }

    // TODO[tmpl] name
    fun recursiveAncestry(d: KSClassDeclaration): Set<KSClassDeclaration> =
        (listOf(d) +
                (d.superTypes.mapNotNull { it.resolve().declaration as? KSClassDeclaration })
                    .flatMap { recursiveAncestry(it) })
            .toSet()
}
