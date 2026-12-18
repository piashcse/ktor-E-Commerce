package com.piashcse.service

import com.piashcse.config.DotEnv
import com.piashcse.plugin.appSerializersModule
import com.piashcse.utils.common.AppClock
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import org.slf4j.LoggerFactory
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.TypeVariable
import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.full.starProjectedType

interface Cache : AutoCloseable {
    suspend fun getPayload(key: String): String?

    suspend fun setPayload(
        key: String,
        payload: String,
        ttlSeconds: Long = -1,
    )

    suspend fun invalidate(key: String)

    suspend fun invalidatePattern(pattern: String)

    /**
     * Typed JSON cache read. Existing callers use this signature; the payload
     * carries a type descriptor and is decoded with kotlinx.serialization.
     */
    suspend fun <T> get(key: String): T? {
        val payload =
            getPayload(key) ?: run {
                AppMetrics.cacheMisses.increment()
                return null
            }
        val decoded = CacheCodec.decode<T>(key, payload)
        if (decoded == null) {
            AppMetrics.cacheMisses.increment()
            invalidate(key)
        } else {
            AppMetrics.cacheHits.increment()
        }
        return decoded
    }

    suspend fun <T> set(
        key: String,
        value: T,
        ttlSeconds: Long = -1,
    ) {
        val payload = CacheCodec.encode(key, value)
        if (payload == null) {
            if (value != null) AppMetrics.cacheSerializationErrors.increment()
            return
        }
        setPayload(key, payload, ttlSeconds)
    }

    /** Serializer-explicit read for generic/non-reified DTOs. */
    suspend fun <T> get(
        key: String,
        serializer: KSerializer<T>,
    ): T? {
        val payload = getPayload(key) ?: return null
        return CacheCodec.decodeWith(serializer, payload)?.also { AppMetrics.cacheHits.increment() }
    }

    /** Serializer-explicit write; stores a JSON payload with the given serializer. */
    suspend fun <T> set(
        key: String,
        value: T,
        serializer: KSerializer<T>,
        ttlSeconds: Long = -1,
    ) {
        if (value == null) return
        val payload = CacheCodec.encodeWith(serializer, value)
        setPayload(key, payload, ttlSeconds)
    }

    override fun close() = Unit
}

object NoOpCache : Cache {
    override suspend fun getPayload(key: String): String? = null

    override suspend fun setPayload(
        key: String,
        payload: String,
        ttlSeconds: Long,
    ) = Unit

    override suspend fun invalidate(key: String) = Unit

    override suspend fun invalidatePattern(pattern: String) = Unit
}

class MemoryCache(
    private val defaultTtlSeconds: Long = 300,
    private val maxEntries: Int = 10_000,
) : Cache {
    private data class CacheEntry(
        val payload: String,
        val expiresAt: Long,
    )

    private val store = ConcurrentHashMap<String, CacheEntry>()

    override suspend fun getPayload(key: String): String? {
        val entry = store[key] ?: return null
        if (AppClock.now().toEpochMilli() > entry.expiresAt) {
            store.remove(key)
            return null
        }
        return entry.payload
    }

    override suspend fun setPayload(
        key: String,
        payload: String,
        ttlSeconds: Long,
    ) {
        val ttl = if (ttlSeconds > 0) ttlSeconds else defaultTtlSeconds
        store[key] = CacheEntry(payload, AppClock.now().toEpochMilli() + ttl * 1000)
        if (store.size > maxEntries) evict()
    }

    private fun evict() {
        val now = AppClock.now().toEpochMilli()
        store.entries.removeIf { it.value.expiresAt < now }
        if (store.size <= maxEntries) return
        // Still over the cap: drop arbitrary entries until under the limit.
        val iterator = store.keys.iterator()
        while (store.size > maxEntries && iterator.hasNext()) {
            store.remove(iterator.next())
        }
    }

    override suspend fun invalidate(key: String) {
        store.remove(key)
    }

    override suspend fun invalidatePattern(pattern: String) {
        val regex = pattern.toRegex()
        store.keys.removeAll { it.matches(regex) }
    }

    override fun close() {
        store.clear()
    }
}

/**
 * Typed JSON serialization for cached values.
 *
 * The regular [Cache] API receives the value type at runtime, so the codec
 * derives a type descriptor from the concrete value (including the element type
 * of collections and type arguments of generic `@Serializable` DTOs). Explicit
 * [KSerializer] overloads are available for callers that already have one.
 */
@OptIn(ExperimentalSerializationApi::class)
@PublishedApi
internal object CacheCodec {
    private val log = LoggerFactory.getLogger(CacheCodec::class.java)
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            serializersModule = appSerializersModule
        }

    private const val V2_PREFIX = "v2|"
    private const val EMPTY_LIST = "empty:list"
    private const val EMPTY_SET = "empty:set"
    private const val EMPTY_MAP = "empty:map"
    private const val TYPED = "typed"

    private data class ResolvedType(
        val descriptor: String,
        val serializer: KSerializer<*>?,
    )

    @Suppress("UNCHECKED_CAST")
    private fun KSerializer<*>.asAnySerializer(): KSerializer<Any> = this as KSerializer<Any>

    private val descriptorCache = ConcurrentHashMap<String, KSerializer<*>>()
    private val classSerializerCache = ConcurrentHashMap<Class<*>, KSerializer<*>>()

    @Suppress("UNCHECKED_CAST")
    fun <T> encode(
        key: String,
        value: T,
    ): String? {
        if (value == null) return null
        return try {
            if (value is Collection<*> && value.isEmpty()) {
                val descriptor =
                    when (value) {
                        is Set<*> -> EMPTY_SET
                        else -> EMPTY_LIST
                    }
                return "$V2_PREFIX$descriptor|[]"
            }
            if (value is Map<*, *> && value.isEmpty()) return "${V2_PREFIX}$EMPTY_MAP|{}"
            val resolved = resolveType(value) ?: return null
            val serializer = resolved.serializer ?: return null
            val body = json.encodeToString(serializer.asAnySerializer(), value)
            "$V2_PREFIX${resolved.descriptor}|$body"
        } catch (e: Exception) {
            log.warn("Could not serialize cached value for key '$key': ${e.message}")
            null
        }
    }

    fun <T> encodeWith(
        serializer: KSerializer<T>,
        value: T,
    ): String {
        val body = json.encodeToString(serializer, value)
        return "$V2_PREFIX$TYPED|$body"
    }

    @Suppress("UNCHECKED_CAST")
    fun <T> decode(
        key: String,
        payload: String,
    ): T? =
        try {
            decodePayload(payload) as T?
        } catch (e: SerializationException) {
            log.warn("Could not deserialize cached value for key '$key': ${e.message}")
            null
        } catch (e: ClassCastException) {
            log.warn("Cached value type mismatch for key '$key': ${e.message}")
            null
        } catch (e: Exception) {
            log.warn("Could not decode cached value for key '$key': ${e.message}")
            null
        }

    fun <T> decodeWith(
        serializer: KSerializer<T>,
        payload: String,
    ): T? =
        try {
            if (payload.startsWith(V2_PREFIX)) {
                val body = payload.removePrefix(V2_PREFIX).substringAfter('|', "")
                json.decodeFromString(serializer, body)
            } else {
                null
            }
        } catch (e: Exception) {
            log.warn("Could not deserialize cached value with explicit serializer: ${e.message}")
            null
        }

    private fun decodePayload(payload: String): Any? {
        if (!payload.startsWith(V2_PREFIX)) return decodeLegacy(payload)
        val rest = payload.removePrefix(V2_PREFIX)
        val separator = rest.indexOf('|')
        if (separator <= 0) return null
        val descriptor = rest.substring(0, separator)
        val body = rest.substring(separator + 1)
        return when (descriptor) {
            EMPTY_LIST -> emptyList<Any>()
            EMPTY_SET -> emptySet<Any>()
            EMPTY_MAP -> emptyMap<Any, Any>()
            TYPED -> null // Only decodable through the serializer-explicit overload.
            else -> {
                val serializer = serializerForDescriptor(descriptor) ?: return null
                json.decodeFromString(serializer.asAnySerializer(), body)
            }
        }
    }

    private fun decodeLegacy(raw: String): Any? =
        when {
            raw.startsWith("b:") -> raw.removePrefix("b:").toBoolean()
            raw.startsWith("i:") -> raw.removePrefix("i:").toInt()
            raw.startsWith("l:") -> raw.removePrefix("l:").toLong()
            raw.startsWith("s:") -> raw.removePrefix("s:")
            raw.startsWith("set:") ->
                json.decodeFromString(ListSerializer(String.serializer()), raw.removePrefix("set:")).toSet()
            raw.startsWith("list:") -> json.decodeFromString(ListSerializer(String.serializer()), raw.removePrefix("list:"))
            else -> null
        }

    @Suppress("CyclomaticComplexMethod")
    private fun resolveType(value: Any?): ResolvedType? =
        when (value) {
            null -> null
            is Boolean -> ResolvedType("kotlin.Boolean", Boolean.serializer())
            is Byte -> ResolvedType("kotlin.Byte", Byte.serializer())
            is Short -> ResolvedType("kotlin.Short", Short.serializer())
            is Int -> ResolvedType("kotlin.Int", Int.serializer())
            is Long -> ResolvedType("kotlin.Long", Long.serializer())
            is Float -> ResolvedType("kotlin.Float", Float.serializer())
            is Double -> ResolvedType("kotlin.Double", Double.serializer())
            is Char -> ResolvedType("kotlin.Char", Char.serializer())
            is String -> ResolvedType("kotlin.String", String.serializer())
            is Set<*> -> {
                val element = value.firstNotNullOfOrNull { it } ?: return null
                val resolved = resolveType(element) ?: return null
                val serializer = resolved.serializer ?: return null
                ResolvedType("set<${resolved.descriptor}>", SetSerializer(serializer.asAnySerializer()))
            }
            is List<*> -> {
                val element = value.firstNotNullOfOrNull { it } ?: return null
                val resolved = resolveType(element) ?: return null
                val serializer = resolved.serializer ?: return null
                ResolvedType("list<${resolved.descriptor}>", ListSerializer(serializer.asAnySerializer()))
            }
            is Map<*, *> -> {
                val entry = value.entries.firstOrNull() ?: return null
                val keyType = resolveType(entry.key) ?: return null
                val valueType = resolveType(entry.value) ?: return null
                val keySerializer = keyType.serializer ?: return null
                val valueSerializer = valueType.serializer ?: return null
                ResolvedType(
                    "map<${keyType.descriptor},${valueType.descriptor}>",
                    MapSerializer(keySerializer.asAnySerializer(), valueSerializer.asAnySerializer()),
                )
            }
            else -> {
                val clazz = value.javaClass
                if (clazz.typeParameters.isNotEmpty()) {
                    val args = inferGenericArguments(clazz, value) ?: return null
                    val descriptor = "${clazz.name}<${args.joinToString(",") { it.descriptor }}>"
                    val serializer =
                        descriptorCache[descriptor] ?: companionSerializer(clazz, args.map { it.serializer ?: return null })
                            ?.also { descriptorCache[descriptor] = it }
                            ?: return null
                    ResolvedType(descriptor, serializer)
                } else {
                    val serializer =
                        classSerializerCache[clazz] ?: runCatching { serializer(value::class.starProjectedType) }
                            .getOrElse {
                                log.warn("No kotlinx serializer for cached class ${clazz.name}: ${it.message}")
                                return null
                            }.also { classSerializerCache[clazz] = it }
                    ResolvedType(clazz.name, serializer)
                }
            }
        }

    private fun inferGenericArguments(
        clazz: Class<*>,
        value: Any,
    ): List<ResolvedType>? {
        val paramNames = clazz.typeParameters.map { it.name }.toSet()
        val inferred = mutableMapOf<String, ResolvedType>()
        clazz.declaredFields.forEach { field ->
            if (Modifier.isStatic(field.modifiers) || field.isSynthetic) return@forEach
            field.isAccessible = true
            val fieldValue = runCatching { field.get(value) }.getOrNull() ?: return@forEach
            collectInferred(field.genericType, fieldValue, paramNames, inferred)
        }
        return clazz.typeParameters.map { inferred[it.name] ?: return null }
    }

    private fun collectInferred(
        type: Type,
        runtimeValue: Any,
        paramNames: Set<String>,
        inferred: MutableMap<String, ResolvedType>,
    ) {
        if (type is TypeVariable<*> && type.name in paramNames) {
            resolveType(runtimeValue)?.let { inferred.putIfAbsent(type.name, it) }
            return
        }
        if (type is ParameterizedType) {
            val raw = type.rawType as? Class<*> ?: return
            val args = type.actualTypeArguments
            when {
                Collection::class.java.isAssignableFrom(raw) && runtimeValue is Collection<*> -> {
                    val element = runtimeValue.firstNotNullOfOrNull { it } ?: return
                    val arg = args.firstOrNull()
                    if (arg is TypeVariable<*> && arg.name in paramNames) {
                        resolveType(element)?.let { inferred.putIfAbsent(arg.name, it) }
                    }
                }
                Map::class.java.isAssignableFrom(raw) && runtimeValue is Map<*, *> -> {
                    val entry = runtimeValue.entries.firstOrNull() ?: return
                    val keyArg = args.getOrNull(0)
                    val valueArg = args.getOrNull(1)
                    if (keyArg is TypeVariable<*> && keyArg.name in paramNames) {
                        entry.key?.let { resolveType(it) }?.let { inferred.putIfAbsent(keyArg.name, it) }
                    }
                    if (valueArg is TypeVariable<*> && valueArg.name in paramNames) {
                        entry.value?.let { resolveType(it) }?.let { inferred.putIfAbsent(valueArg.name, it) }
                    }
                }
            }
        }
    }

    @Suppress("SpreadOperator")
    private fun companionSerializer(
        clazz: Class<*>,
        args: List<KSerializer<*>>,
    ): KSerializer<*>? {
        val companion =
            runCatching {
                clazz.getDeclaredField("Companion").apply { isAccessible = true }.get(null)
            }.getOrNull() ?: return null
        val method =
            companion.javaClass.methods.firstOrNull { method ->
                method.name == "serializer" &&
                    method.parameterCount == args.size &&
                    method.parameterTypes.all { KSerializer::class.java.isAssignableFrom(it) }
            } ?: return null
        return runCatching { method.invoke(companion, *args.toTypedArray()) as? KSerializer<*> }.getOrNull()
    }

    private fun serializerForDescriptor(descriptor: String): KSerializer<*>? {
        descriptorCache[descriptor]?.let { return it }
        val serializer =
            when (descriptor) {
                "kotlin.Boolean" -> Boolean.serializer()
                "kotlin.Byte" -> Byte.serializer()
                "kotlin.Short" -> Short.serializer()
                "kotlin.Int" -> Int.serializer()
                "kotlin.Long" -> Long.serializer()
                "kotlin.Float" -> Float.serializer()
                "kotlin.Double" -> Double.serializer()
                "kotlin.Char" -> Char.serializer()
                "kotlin.String" -> String.serializer()
                else -> buildCompositeSerializer(descriptor)
            } ?: return null
        descriptorCache[descriptor] = serializer
        return serializer
    }

    private fun buildCompositeSerializer(descriptor: String): KSerializer<*>? {
        if (descriptor.startsWith("list<") && descriptor.endsWith(">")) {
            val inner = serializerForDescriptor(descriptor.substring(5, descriptor.length - 1)) ?: return null
            return ListSerializer(inner.asAnySerializer())
        }
        if (descriptor.startsWith("set<") && descriptor.endsWith(">")) {
            val inner = serializerForDescriptor(descriptor.substring(4, descriptor.length - 1)) ?: return null
            return SetSerializer(inner.asAnySerializer())
        }
        if (descriptor.startsWith("map<") && descriptor.endsWith(">")) {
            val args = splitTypeArguments(descriptor.substring(4, descriptor.length - 1))
            if (args.size != 2) return null
            val key = serializerForDescriptor(args[0]) ?: return null
            val value = serializerForDescriptor(args[1]) ?: return null
            return MapSerializer(key.asAnySerializer(), value.asAnySerializer())
        }
        val lt = descriptor.indexOf('<')
        val rawName = if (lt >= 0) descriptor.substring(0, lt) else descriptor
        val clazz = runCatching { Class.forName(rawName) }.getOrNull() ?: return null
        if (lt < 0) {
            return runCatching { serializer(clazz.kotlin.starProjectedType) }.getOrNull()
        }
        if (!descriptor.endsWith(">")) return null
        val argDescriptors = splitTypeArguments(descriptor.substring(lt + 1, descriptor.length - 1))
        val argSerializers = argDescriptors.map { serializerForDescriptor(it) ?: return null }
        return companionSerializer(clazz, argSerializers)
    }

    private fun splitTypeArguments(value: String): List<String> {
        val result = mutableListOf<String>()
        var depth = 0
        var start = 0
        value.forEachIndexed { index, char ->
            when (char) {
                '<' -> depth += 1
                '>' -> depth -= 1
                ',' ->
                    if (depth == 0) {
                        result.add(value.substring(start, index).trim())
                        start = index + 1
                    }
            }
        }
        result.add(value.substring(start).trim())
        return result
    }
}

/**
 * Pluggable cache service.
 *
 * Default backend: [MemoryCache] (in-memory, single-instance).
 * Set `REDIS_URL` to use [RedisCache] for multi-instance deployments. If Redis
 * is configured but unreachable at startup, the app logs and falls back to the
 * in-memory cache so a cache outage does not take the API down. A running
 * [RedisCache] also degrades to its local memory cache per operation.
 */
object CacheService {
    private val log = LoggerFactory.getLogger(CacheService::class.java)
    private const val DEFAULT_TTL_SECONDS = 300L

    val redisConfigured: Boolean = !DotEnv.get("REDIS_URL", "").isBlank()

    val cache: Cache =
        DotEnv
            .get("REDIS_URL", "")
            .takeIf { it.isNotBlank() }
            ?.let { url ->
                runCatching {
                    val redis = RedisCache(url)
                    try {
                        redis.ping()
                        redis
                    } catch (e: Throwable) {
                        runCatching { redis.close() }
                        throw e
                    }
                }.onFailure {
                    log.warn("Redis cache unavailable; falling back to in-memory cache", it)
                    AppMetrics.cacheFallbacks.increment()
                }.getOrNull()
            } ?: MemoryCache(defaultTtlSeconds = DEFAULT_TTL_SECONDS)

    fun close() {
        runCatching { cache.close() }
    }

    /** Backend connectivity summary for readiness probes. */
    suspend fun healthStatus(): String {
        val redisUrl = DotEnv.get("REDIS_URL", "")
        if (redisUrl.isBlank()) return "DISABLED"
        val redis = cache as? RedisCache ?: return "DEGRADED"
        return if (redis.pingOrNull()) "UP" else "DEGRADED"
    }
}
