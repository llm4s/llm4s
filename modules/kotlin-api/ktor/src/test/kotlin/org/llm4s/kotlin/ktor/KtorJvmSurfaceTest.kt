package org.llm4s.kotlin.ktor

import java.lang.reflect.GenericArrayType
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.WildcardType
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Verifies no public method or constructor of `llm4s-ktor` exposes Scala or `ujson` types in bytecode, matching
 * `JvmSurfaceTest` in `llm4s-kotlin-api`.
 */
class KtorJvmSurfaceTest {

    private val classes: List<Class<*>> = listOf(
        Llm4sKtor::class.java,
        Llm4sInstance::class.java,
        Llm4sPluginConfig::class.java,
        Class.forName("org.llm4s.kotlin.ktor.Llm4sPluginKt"),
        Class.forName("org.llm4s.kotlin.ktor.ChatRoutesKt"),
    )

    private fun mentioned(t: Type): List<Class<*>> = when (t) {
        is Class<*> -> if (t.isArray) mentioned(t.componentType) else listOf(t)
        is ParameterizedType -> mentioned(t.rawType) + t.actualTypeArguments.flatMap { mentioned(it) }
        is WildcardType -> (t.upperBounds + t.lowerBounds).flatMap { mentioned(it) }
        is GenericArrayType -> mentioned(t.genericComponentType)
        else -> emptyList()
    }

    @Test
    fun `no public method or constructor of llm4s-ktor exposes Scala or ujson types`() {
        val offenders = classes.flatMap { cls ->
            val methods = cls.declaredMethods.filter { Modifier.isPublic(it.modifiers) }.map {
                "${cls.simpleName}.${it.name}" to (listOf(it.genericReturnType) + it.genericParameterTypes)
            }
            val constructors = cls.declaredConstructors.filter { Modifier.isPublic(it.modifiers) }.map {
                "${cls.simpleName}.<init>" to it.genericParameterTypes.toList()
            }
            (methods + constructors).flatMap { (name, types) ->
                types.flatMap { mentioned(it) }
                    .filter { it.name.startsWith("scala.") || it.name.startsWith("ujson.") }
                    .map { "$name: ${it.name}" }
            }
        }
        assertEquals(emptyList(), offenders)
    }
}
