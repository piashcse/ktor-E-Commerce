package com.piashcse.feature.featureflag

import com.piashcse.config.DotEnv
import com.piashcse.database.entities.FeatureFlagDAO
import com.piashcse.database.entities.FeatureFlagTable
import com.piashcse.service.CacheService
import com.piashcse.utils.common.DateTimes.toUtcString
import com.piashcse.utils.extension.query
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll

interface FeatureFlagRepository {
    suspend fun isEnabled(key: String): Boolean

    suspend fun list(): List<FeatureFlagResponse>

    suspend fun upsert(
        key: String,
        request: FeatureFlagUpdateRequest,
    ): FeatureFlagResponse
}

class FeatureFlagRepositoryImpl : FeatureFlagRepository {
    private val json = Json { ignoreUnknownKeys = true }
    private val cacheTtlSeconds: Long = DotEnv.getInt("FEATURE_FLAG_CACHE_SECONDS", 60).toLong().coerceAtLeast(1L)
    private val listCacheKey = "feature_flags:list"

    private fun keyCacheKey(key: String): String = "feature_flag:$key"

    override suspend fun isEnabled(key: String): Boolean {
        runCatching { CacheService.cache.get<Boolean>(keyCacheKey(key)) }
            .getOrNull()
            ?.let { return it }
        val enabled =
            query {
                FeatureFlagDAO.find { FeatureFlagTable.key eq key }.firstOrNull()?.enabled ?: false
            }
        runCatching { CacheService.cache.set(keyCacheKey(key), enabled, cacheTtlSeconds) }
        return enabled
    }

    override suspend fun list(): List<FeatureFlagResponse> {
        runCatching {
            CacheService.cache.get<String>(listCacheKey)?.let {
                json.decodeFromString<List<FeatureFlagResponse>>(it)
            }
        }.getOrNull()?.let { return it }
        val flags =
            query {
                FeatureFlagTable
                    .selectAll()
                    .orderBy(FeatureFlagTable.key to SortOrder.ASC)
                    .map { FeatureFlagDAO.wrapRow(it).toResponse() }
            }
        runCatching { CacheService.cache.set(listCacheKey, json.encodeToString(flags), cacheTtlSeconds) }
        return flags
    }

    override suspend fun upsert(
        key: String,
        request: FeatureFlagUpdateRequest,
    ): FeatureFlagResponse {
        val response =
            query {
                val dao =
                    FeatureFlagDAO.find { FeatureFlagTable.key eq key }.firstOrNull()
                        ?: FeatureFlagDAO.new {
                            this.key = key
                            enabled = request.enabled
                            description = request.description
                        }
                dao.enabled = request.enabled
                request.description?.let { dao.description = it }
                dao.toResponse()
            }
        runCatching {
            CacheService.cache.set(keyCacheKey(key), response.enabled, cacheTtlSeconds)
            CacheService.cache.invalidate(listCacheKey)
        }
        return response
    }

    private fun FeatureFlagDAO.toResponse() =
        FeatureFlagResponse(
            key = key,
            enabled = enabled,
            description = description,
            updatedAt = updatedAt?.toUtcString(),
        )
}
