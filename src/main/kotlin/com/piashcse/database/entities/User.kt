package com.piashcse.database.entities

import com.piashcse.constants.UserType
import com.piashcse.database.entities.base.BaseEntity
import com.piashcse.database.entities.base.BaseEntityClass
import com.piashcse.database.entities.base.BaseIdTable
import com.piashcse.mapper.toSellerResponse
import kotlinx.serialization.Contextual
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.javatime.datetime
import java.time.LocalDateTime

object UserTable : BaseIdTable("user") {
    val email = varchar("email", 255)
    val userType = enumerationByName<UserType>("user_type", 100)
    val password = varchar("password", 200)

    // SHA-256 hex digest (64 chars), not the raw six-digit code.
    val otpCode = varchar("otp_code", 64).nullable()
    val otpExpiry = datetime("otp_expiry").nullable()
    val resetOtpCode = varchar("reset_otp_code", 64).nullable()
    val resetOtpExpiry = datetime("reset_otp_expiry").nullable()
    val isVerified = bool("is_verified").default(false)
    val isActive = bool("is_active").default(true)
    val isGuest = bool("is_guest").default(false)
    val mfaSecret = varchar("mfa_secret", 255).nullable()
    val mfaEnabled = bool("mfa_enabled").default(false)
    val socialProvider = varchar("social_provider", 30).nullable()
    val socialSubject = varchar("social_subject", 255).nullable()
    val mfaLastUsedStep = long("mfa_last_used_step").nullable()

    /** Comma-separated SHA-256 hashes of single-use MFA recovery codes. */
    val mfaRecoveryCodes = text("mfa_recovery_codes").nullable()

    /** Incremented on credential changes; access tokens carrying an older version are rejected. */
    val tokenVersion = integer("token_version").default(0)

    /** Incremented on role/permission changes; cached authorization state is keyed by it. */
    val authzVersion = integer("authz_version").default(0)

    init {
        uniqueIndex("email_userType_idx", email, userType)
    }
}

class UserDAO(
    id: EntityID<String>,
) : BaseEntity(id, UserTable) {
    companion object : BaseEntityClass<UserDAO>(UserTable, UserDAO::class.java)

    var email by UserTable.email
    var userType by UserTable.userType
    var password by UserTable.password
    var otpCode by UserTable.otpCode
    var otpExpiry by UserTable.otpExpiry
    var resetOtpCode by UserTable.resetOtpCode
    var resetOtpExpiry by UserTable.resetOtpExpiry
    var isVerified by UserTable.isVerified
    var isActive by UserTable.isActive
    var isGuest by UserTable.isGuest
    var mfaSecret by UserTable.mfaSecret
    var mfaEnabled by UserTable.mfaEnabled
    var socialProvider by UserTable.socialProvider
    var socialSubject by UserTable.socialSubject
    var mfaLastUsedStep by UserTable.mfaLastUsedStep
    var mfaRecoveryCodes by UserTable.mfaRecoveryCodes
    var tokenVersion by UserTable.tokenVersion
    var authzVersion by UserTable.authzVersion

    /**
     * Get the seller information if the user is a seller
     */
    fun getSellerInfo(): SellerResponse? {
        if (userType != UserType.SELLER) return null
        val seller = SellerDAO.find { SellerTable.userId eq id }.singleOrNull()
        return seller?.toSellerResponse()
    }

    /**
     * Check if user is active and verified
     */
    fun isActiveAndVerified(): Boolean = isVerified && isActive
}

@Serializable
data class UserResponse(
    val id: String,
    val email: String,
    val isVerified: Boolean?,
    val userType: UserType,
    val isActive: Boolean,
    val mfaEnabled: Boolean = false,
    val createdAt: @Contextual LocalDateTime?,
    val updatedAt: @Contextual LocalDateTime?,
)

@Serializable
data class LoginResponse(
    val user: UserResponse?,
    val accessToken: String,
    val refreshToken: String = "",
    val expiresIn: Long = 900,
    val tokenType: String = "Bearer",
)

@Serializable
data class ChangePassword(
    val oldPassword: String,
    val newPassword: String,
)
