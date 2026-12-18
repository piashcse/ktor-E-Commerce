package com.piashcse.feature.policy

import com.piashcse.constants.Message
import com.piashcse.constants.PolicyType
import com.piashcse.database.entities.PolicyConsentDAO
import com.piashcse.database.entities.PolicyConsentTable
import com.piashcse.database.entities.PolicyDocumentDAO
import com.piashcse.database.entities.PolicyDocumentTable
import com.piashcse.database.entities.base.currentUtc
import com.piashcse.mapper.toPolicyDocumentResponse
import com.piashcse.model.request.CreatePolicyRequest
import com.piashcse.model.request.UpdatePolicyRequest
import com.piashcse.model.response.PolicyDocumentResponse
import com.piashcse.utils.common.DateTimes
import com.piashcse.utils.common.PaginatedResponse
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.throwNotFound
import com.piashcse.utils.extension.toPaginatedResponse
import com.piashcse.utils.validator.ValidationException
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.time.LocalDateTime

class PolicyRepositoryImpl : PolicyRepository {
    override suspend fun createPolicy(createPolicyRequest: CreatePolicyRequest): PolicyDocumentResponse =
        query {
            val effectiveDate = DateTimes.parseFlexible(createPolicyRequest.effectiveDate, "effectiveDate")
            val shouldBeActive = !effectiveDate.isAfter(currentUtc())

            // Deactivate before inserting when this policy becomes live, otherwise the
            // partial unique index on (type) WHERE is_active would reject the insert.
            if (shouldBeActive) deactivateActivePolicies(createPolicyRequest.type)

            val policyDocument =
                PolicyDocumentDAO.new {
                    title = createPolicyRequest.title
                    type = createPolicyRequest.type
                    content = createPolicyRequest.content
                    version = createPolicyRequest.version
                    this.effectiveDate = effectiveDate
                    isActive = shouldBeActive
                }

            policyDocument.toPolicyDocumentResponse()
        }

    override suspend fun updatePolicy(
        id: String,
        updatePolicyRequest: UpdatePolicyRequest,
    ): PolicyDocumentResponse =
        query {
            val policyDocument = PolicyDocumentDAO.findById(id) ?: id.throwNotFound("Policy")

            val contentChanged =
                (updatePolicyRequest.content != null && updatePolicyRequest.content != policyDocument.content) ||
                    (updatePolicyRequest.version != null && updatePolicyRequest.version != policyDocument.version)
            updatePolicyRequest.title?.let { policyDocument.title = it }
            updatePolicyRequest.content?.let { policyDocument.content = it }
            updatePolicyRequest.version?.let { policyDocument.version = it }
            if (contentChanged) {
                // Existing signatures must not count for text they never saw.
                PolicyConsentDAO
                    .find {
                        PolicyConsentTable.policyId eq policyDocument.id
                    }.forEach { it.revokedAt = currentUtc() }
            }
            updatePolicyRequest.effectiveDate?.let {
                policyDocument.effectiveDate = DateTimes.parseFlexible(it, "effectiveDate")
            }
            updatePolicyRequest.isActive?.let {
                if (it && policyDocument.effectiveDate.isAfter(currentUtc())) {
                    throw ValidationException("Cannot activate a policy before its effective date")
                }
                if (it) {
                    // Deactivate siblings before flipping this row active to satisfy
                    // the one-active-policy-per-type partial unique index.
                    deactivateActivePolicies(policyDocument.type, except = policyDocument)
                }
                policyDocument.isActive = it
            }
            policyDocument.toPolicyDocumentResponse()
        }

    override suspend fun getPolicyByType(type: PolicyType): PolicyDocumentResponse =
        query {
            activateDueForTypeTx(type, currentUtc())
            val policyDocument =
                PolicyDocumentDAO
                    .find {
                        (PolicyDocumentTable.type eq type) and
                            (PolicyDocumentTable.isActive eq true) and
                            (PolicyDocumentTable.effectiveDate lessEq currentUtc())
                    }.orderBy(PolicyDocumentTable.effectiveDate to SortOrder.DESC)
                    .firstOrNull() ?: throw ValidationException(Message.Policy.noActivePolicy(type.name))

            policyDocument.toPolicyDocumentResponse()
        }

    override suspend fun getPolicyById(id: String): PolicyDocumentResponse =
        query {
            val policyDocument = PolicyDocumentDAO.findById(id) ?: id.throwNotFound("Policy")
            policyDocument.toPolicyDocumentResponse()
        }

    override suspend fun getAllPolicies(
        type: PolicyType?,
        limit: Int,
        offset: Int,
    ): PaginatedResponse<PolicyDocumentResponse> =
        query {
            val query = PolicyDocumentTable.selectAll()
            type?.let { query.andWhere { PolicyDocumentTable.type eq it } }
            query
                .orderBy(PolicyDocumentTable.effectiveDate to SortOrder.DESC)
                .toPaginatedResponse(limit, offset) { PolicyDocumentDAO.wrapRow(it).toPolicyDocumentResponse() }
        }

    override suspend fun deactivatePolicy(id: String): Boolean =
        query {
            val policyDocument = PolicyDocumentDAO.findById(id) ?: id.throwNotFound("Policy")
            policyDocument.isActive = false
            true
        }

    override suspend fun activateDuePolicies(now: LocalDateTime): Int =
        query {
            var activated = 0
            PolicyType.entries.forEach { type ->
                if (activateDueForTypeTx(type, now)) activated += 1
            }
            activated
        }

    /**
     * Activates the newest scheduled policy for [type] whose effective date is
     * due. Policies explicitly deactivated by an admin (updated after their
     * effective date) are left inactive.
     */
    private fun activateDueForTypeTx(
        type: PolicyType,
        now: LocalDateTime,
    ): Boolean {
        val currentActive =
            PolicyDocumentDAO
                .find {
                    (PolicyDocumentTable.type eq type) and
                        (PolicyDocumentTable.isActive eq true)
                }.orderBy(PolicyDocumentTable.effectiveDate to SortOrder.DESC)
                .firstOrNull()
        val candidate =
            PolicyDocumentDAO
                .find {
                    (PolicyDocumentTable.type eq type) and
                        (PolicyDocumentTable.isActive eq false) and
                        (PolicyDocumentTable.effectiveDate lessEq now)
                }.orderBy(PolicyDocumentTable.effectiveDate to SortOrder.DESC)
                .toList()
                .firstOrNull { policy ->
                    isScheduledForActivation(policy) &&
                        (currentActive == null || policy.effectiveDate.isAfter(currentActive.effectiveDate))
                } ?: return false
        deactivateActivePolicies(type, except = candidate)
        candidate.isActive = true
        return true
    }

    private fun deactivateActivePolicies(
        type: PolicyType,
        except: PolicyDocumentDAO? = null,
    ) {
        val exceptId = except?.id
        val rows =
            if (exceptId == null) {
                PolicyDocumentDAO.find {
                    (PolicyDocumentTable.type eq type) and
                        (PolicyDocumentTable.isActive eq true)
                }
            } else {
                PolicyDocumentDAO.find {
                    (PolicyDocumentTable.type eq type) and
                        (PolicyDocumentTable.isActive eq true) and
                        (PolicyDocumentTable.id neq exceptId)
                }
            }
        rows.forEach { it.isActive = false }
    }

    private fun isScheduledForActivation(policy: PolicyDocumentDAO): Boolean {
        val updatedAt = policy.updatedAt ?: return true
        return updatedAt.isBefore(policy.effectiveDate)
    }
}
