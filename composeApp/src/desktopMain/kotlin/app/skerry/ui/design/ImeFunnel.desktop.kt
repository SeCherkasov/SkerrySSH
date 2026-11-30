package app.skerry.ui.design

import androidx.compose.ui.text.TextRange
import java.lang.reflect.Method

/** A resolved lookup, so an absent accessor is cached as firmly as a found one. */
private class ResolvedAccessor(val method: Method?)

private val compositionAccessors = mutableMapOf<Class<*>, ResolvedAccessor>()

/**
 * The composition accessor of [clazz]'s runtime shape, or `null` when it has none.
 *
 * Foundation carries the composing region on the edit buffer itself; both the buffer-side
 * composition APIs and the accessor on it are internal, and 1.9.3 has no public API for them at
 * all. The accessor is public on the JVM though (an internal-in-file property compiles to a public
 * method), so it is found by shape — no parameters, a `getComposition` name prefix, a `TextRange`
 * return — and cached per class. Every lookup failure degrades to `null`.
 */
internal fun compositionAccessorOrNull(clazz: Class<*>): Method? =
    compositionAccessors.getOrPut(clazz) {
        ResolvedAccessor(
            runCatching {
                clazz.methods.firstOrNull {
                    it.parameterCount == 0 &&
                        it.name.startsWith("getComposition") &&
                        it.returnType == TextRange::class.java
                }
            }.getOrNull()
        )
    }.method

internal actual fun Any.compositionRangeOrNull(): TextRange? {
    val method = compositionAccessorOrNull(javaClass) ?: return null
    return runCatching { method.invoke(this) as? TextRange }.getOrNull()
}
