package com.piashcse.feature.profile

import com.piashcse.database.entities.UserProfileDAO
import com.piashcse.database.entities.UserProfileTable
import com.piashcse.event.AdminAudit
import com.piashcse.mapper.toUserProfileResponse
import com.piashcse.model.request.UserProfileRequest
import com.piashcse.model.response.UserProfileResponse
import com.piashcse.utils.extension.query
import com.piashcse.utils.extension.throwNotFound
import org.jetbrains.exposed.v1.core.eq

class ProfileRepositoryImpl : ProfileRepository {
    private fun findProfile(userId: String): UserProfileDAO =
        UserProfileDAO.find { UserProfileTable.userId eq userId }.firstOrNull() ?: userId.throwNotFound("User")

    override suspend fun getProfile(userId: String): UserProfileResponse = query { findProfile(userId).toUserProfileResponse() }

    override suspend fun updateProfile(
        userId: String,
        userProfile: UserProfileRequest?,
    ): UserProfileResponse =
        query {
            val entity = findProfile(userId)
            entity.firstName = userProfile?.firstName ?: entity.firstName
            entity.lastName = userProfile?.lastName ?: entity.lastName
            entity.mobile = userProfile?.mobile ?: entity.mobile
            entity.faxNumber = userProfile?.faxNumber ?: entity.faxNumber
            entity.streetAddress = userProfile?.streetAddress ?: entity.streetAddress
            entity.city = userProfile?.city ?: entity.city
            entity.identificationType = userProfile?.identificationType ?: entity.identificationType
            entity.identificationNo = userProfile?.identificationNo ?: entity.identificationNo
            entity.occupation = userProfile?.occupation ?: entity.occupation
            entity.postCode = userProfile?.postCode ?: entity.postCode
            entity.gender = userProfile?.gender ?: entity.gender
            AdminAudit.publish(userId, "PROFILE_UPDATED", "PROFILE", userId)
            entity.toUserProfileResponse()
        }

    override suspend fun updateProfileImage(
        userId: String,
        imageUrl: String?,
    ): UserProfileResponse =
        query {
            val entity = findProfile(userId)
            entity.image = imageUrl ?: entity.image
            entity.toUserProfileResponse()
        }
}
