package kt2ts.kspgenerator.utils

import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.KSTypeReference

// [doc] an override that lets Kotlin infer its type from the initializer carries no usable type:
// `= null` gives `Nothing?`, `= emptyList()` gives `List<T>` with T never bound. Emitted verbatim
// they produce undefined TS types (`Nothing`, `<ERROR TYPE: T>`). The intended type lives on the
// overridden declaration in the parent class/interface, so walk the override chain up until a
// usable type is found. Without this, consumers have to annotate such overrides explicitly just
// to satisfy kt2ts.
object PropertyTypes {

    private const val NOTHING = "kotlin.Nothing"

    // [doc] a chain of inferred overrides is one or two levels deep in practice; the bound only
    // guarantees a cycle in findOverridee() (which should not happen) cannot hang the processor.
    private const val MAX_OVERRIDE_DEPTH = 20

    // [doc] the type to generate for a property: its own, unless inference left it unusable, in
    // which case the nearest overridden declaration that says something.
    fun typeOf(p: KSPropertyDeclaration): KSTypeReference {
        var current = p
        repeat(MAX_OVERRIDE_DEPTH) {
            if (!carriesNoType(current.type)) {
                return current.type
            }
            current = current.findOverridee() ?: return current.type
        }
        return current.type
    }

    // [doc] the unusable type can hide inside type arguments — `= emptyList()` resolves to a
    // perfectly good List whose only argument is the unresolved T of emptyList's own signature.
    fun carriesNoType(t: KSTypeReference): Boolean {
        val resolved = t.resolve()
        return resolved.isError ||
            resolved.declaration.qualifiedName?.asString() == NOTHING ||
            t.element?.typeArguments?.mapNotNull { it.type }?.any { carriesNoType(it) } == true
    }
}
