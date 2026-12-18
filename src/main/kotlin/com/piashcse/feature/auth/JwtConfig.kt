package com.piashcse.feature.auth

import com.auth0.jwt.JWT
import com.auth0.jwt.JWTVerifier
import com.auth0.jwt.algorithms.Algorithm
import com.piashcse.config.DotEnvConfig
import com.piashcse.model.request.JwtTokenRequest
import com.piashcse.utils.common.AppClock
import java.util.*

object JwtConfig {
    private val secret = DotEnvConfig.jwtSecret
    private val issuer = DotEnvConfig.jwtIssuer
    private val audience = DotEnvConfig.jwtAudience
    private val algorithm = Algorithm.HMAC512(secret)
    private const val VALIDITY_MS = 15 * 60 * 1000L

    val verifier: JWTVerifier =
        JWT
            .require(algorithm)
            .withIssuer(issuer)
            .withAudience(audience)
            .build()

    fun tokenProvider(
        jwtTokenBody: JwtTokenRequest,
        tokenVersion: Int = 0,
    ): String =
        JWT
            .create()
            .withSubject("Authentication")
            .withIssuer(issuer)
            .withAudience(audience)
            .withClaim("email", jwtTokenBody.email)
            .withClaim("userId", jwtTokenBody.userId)
            .withClaim("userType", jwtTokenBody.userType)
            .withClaim("tokenVersion", tokenVersion)
            .withExpiresAt(Date(AppClock.now().toEpochMilli() + VALIDITY_MS))
            .sign(algorithm)
}
