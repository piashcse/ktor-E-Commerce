package com.piashcse.feature.policy

import com.piashcse.constants.PolicyType
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.model.request.CreatePolicyRequest
import com.piashcse.model.request.UpdatePolicyRequest
import com.piashcse.model.response.PolicyDocumentResponse
import com.piashcse.utils.common.PaginatedResponse
import java.time.LocalDateTime

interface PolicyRepository {
    /**
     * Creates a new policy document
     */
    suspend fun createPolicy(createPolicyRequest: CreatePolicyRequest): PolicyDocumentResponse

    /**
     * Updates an existing policy document
     */
    suspend fun updatePolicy(
        id: String,
        updatePolicyRequest: UpdatePolicyRequest,
    ): PolicyDocumentResponse

    /**
     * Gets a policy document by type, returning the latest active version
     */
    suspend fun getPolicyByType(type: PolicyType): PolicyDocumentResponse

    /**
     * Gets a policy document by ID
     */
    suspend fun getPolicyById(id: String): PolicyDocumentResponse

    /**
     * Gets all policy documents, optionally filtered by type
     */
    suspend fun getAllPolicies(
        type: PolicyType? = null,
        limit: Int = 20,
        offset: Int = 0,
    ): PaginatedResponse<PolicyDocumentResponse>

    /**
     * Deactivates a policy document (doesn't delete, just marks as inactive)
     */
    suspend fun deactivatePolicy(id: String): Boolean

    /**
     * Activates future-effective policies whose effective date has arrived and
     * deactivates the previous active version for that policy type. Returns the
     * number of policies activated.
     */
    suspend fun activateDuePolicies(now: LocalDateTime = currentUtc()): Int = 0
}
