package com.piashcse.plugin

import com.piashcse.constants.Message
import com.piashcse.feature.i18n.I18nService
import com.piashcse.service.AppMetrics
import com.piashcse.utils.common.ApiError
import com.piashcse.utils.common.ApiErrorCode
import com.piashcse.utils.common.FieldError
import com.piashcse.utils.db.isCheckViolation
import com.piashcse.utils.db.isDataException
import com.piashcse.utils.db.isForeignKeyViolation
import com.piashcse.utils.db.isNotNullViolation
import com.piashcse.utils.db.isUniqueViolation
import com.piashcse.utils.validator.AppException
import com.piashcse.utils.validator.FieldValidationException
import com.piashcse.utils.validator.InvalidEnumValueException
import com.piashcse.utils.validator.MissingParameterException
import io.ktor.http.*
import io.ktor.serialization.JsonConvertException
import io.ktor.server.application.*
import io.ktor.server.plugins.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.response.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import org.slf4j.LoggerFactory
import org.valiktor.ConstraintViolationException
import org.valiktor.i18n.mapToMessage
import java.util.*

private inline fun <reified T : Throwable> Throwable.firstCause(): T? =
    generateSequence(this) { it.cause }.filterIsInstance<T>().firstOrNull()

/** Rethrows wrapped coroutine cancellation before any 500/circuit-breaker accounting. */
internal fun Throwable.rethrowIfCancellation() {
    firstCause<CancellationException>()?.let { throw it }
}

private fun recordHttpError(status: HttpStatusCode) {
    if (status.value >= 500) {
        AppMetrics.httpServerErrors.increment()
    } else if (status.value >= 400) {
        AppMetrics.httpClientErrors.increment()
    }
}

private suspend fun ApplicationCall.respondAppException(error: AppException) {
    when (error) {
        is FieldValidationException -> {
            statusPageLog.warn("Validation failed: ${error.violations.joinToString { it.field }}")
            respond(
                HttpStatusCode.BadRequest,
                errorResponse(error.message ?: "Validation failed", HttpStatusCode.BadRequest, error.errorCode)
                    .copy(errors = error.violations.map { FieldError(it.field, it.message) }),
            )
        }
        is MissingParameterException -> {
            respond(
                HttpStatusCode.BadRequest,
                errorResponse(error.message ?: "Missing parameter", HttpStatusCode.BadRequest, error.errorCode)
                    .copy(errors = listOf(FieldError(error.parameterName, error.message ?: "Missing parameter"))),
            )
        }
        is InvalidEnumValueException -> {
            respond(
                HttpStatusCode.BadRequest,
                errorResponse(error.message ?: "Invalid value", HttpStatusCode.BadRequest, error.errorCode)
                    .copy(errors = error.fieldName?.let { listOf(FieldError(it, error.message ?: "Invalid value")) }),
            )
        }
        else -> {
            statusPageLog.warn("${error::class.simpleName}: ${error.message}")
            respond(error.code, errorResponse(error.message ?: Message.Errors.INTERNAL, error.code, error.errorCode))
        }
    }
}

private suspend fun ApplicationCall.respondValidationError(exception: ConstraintViolationException) {
    val fieldErrors =
        exception.constraintViolations
            .mapToMessage(baseName = "messages", locale = Locale.ENGLISH)
            .map { FieldError(field = it.property, message = it.message) }
    recordHttpError(HttpStatusCode.BadRequest)
    respond(
        HttpStatusCode.BadRequest,
        ApiError.of(
            message = "Validation failed",
            code = ApiErrorCode.VALIDATION_FAILED,
            status = HttpStatusCode.BadRequest,
            requestId = requestId(),
            errors = fieldErrors,
        ),
    )
}

private fun ApplicationCall.errorResponse(
    message: String,
    code: HttpStatusCode = HttpStatusCode.BadRequest,
    errorCode: String = ApiErrorCode.BAD_REQUEST,
): ApiError {
    val translated = i18n.translate(locale, message)
    recordHttpError(code)
    return ApiError.of(
        message = translated,
        code = errorCode,
        status = code,
        requestId = requestId(),
    )
}

private suspend fun ApplicationCall.respondError(
    status: HttpStatusCode,
    message: String,
    errorCode: String,
) = respond(status, errorResponse(message, status, errorCode))

private val statusPageLog = LoggerFactory.getLogger("com.piashcse.plugin.ConfigureStatusPage")
private val i18n = I18nService()

@Suppress("LongMethod")
fun Application.configureStatusPage() {
    install(StatusPages) {
        exception<Throwable> { call, error ->
            // Cancellation is control flow (client disconnect/shutdown), never a 500.
            error.rethrowIfCancellation()

            error.firstCause<PayloadTooLargeException>()?.let {
                statusPageLog.warn("Payload too large: ${it.message}")
                call.respondError(HttpStatusCode.PayloadTooLarge, "Request payload is too large", "PAYLOAD_TOO_LARGE")
                return@exception
            }

            error.firstCause<ConstraintViolationException>()?.let {
                call.respondValidationError(it)
                return@exception
            }

            // DB constraint violations → deterministic client errors, not 500s.
            if (error.isUniqueViolation()) {
                statusPageLog.warn("Duplicate key: ${error.message}")
                call.respondError(HttpStatusCode.Conflict, "Resource already exists", ApiErrorCode.CONFLICT)
                return@exception
            }

            if (error.isForeignKeyViolation()) {
                statusPageLog.warn("Foreign-key violation: ${error.message}")
                call.respondError(
                    HttpStatusCode.Conflict,
                    "Resource is still referenced by other records",
                    ApiErrorCode.CONFLICT,
                )
                return@exception
            }

            if (error.isNotNullViolation() || error.isCheckViolation() || error.isDataException()) {
                statusPageLog.warn("Constraint violation: ${error.message}")
                call.respondError(HttpStatusCode.BadRequest, Message.Errors.VALIDATION_FAILED, ApiErrorCode.VALIDATION_FAILED)
                return@exception
            }

            // DTO validation can be wrapped by Ktor's body-conversion exception; unwrap it
            // so field-level errors survive.
            error.firstCause<AppException>()?.let { appError ->
                call.respondAppException(appError)
                return@exception
            }

            when (error) {
                // MissingRequestParameterException extends BadRequestException — must come first.
                is MissingRequestParameterException -> {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        call
                            .errorResponse("Missing parameter: ${error.parameterName}", HttpStatusCode.BadRequest, "MISSING_PARAMETER")
                            .copy(errors = listOf(FieldError(error.parameterName, "Missing required parameter"))),
                    )
                }
                is BadRequestException -> {
                    call.respondError(
                        HttpStatusCode.BadRequest,
                        error.message ?: Message.Errors.VALIDATION_FAILED,
                        ApiErrorCode.VALIDATION_FAILED,
                    )
                }
                is JsonConvertException,
                is SerializationException,
                -> {
                    call.respondError(HttpStatusCode.BadRequest, Message.Errors.VALIDATION_FAILED, ApiErrorCode.VALIDATION_FAILED)
                }
                is NumberFormatException -> {
                    call.respondError(HttpStatusCode.BadRequest, Message.Validation.invalidFormat("number"), "INVALID_FORMAT")
                }
                is IllegalArgumentException -> {
                    // `require(...)` leftovers are programming/config errors, not client input.
                    statusPageLog.error("Unmapped IllegalArgumentException", error)
                    call.respondError(HttpStatusCode.InternalServerError, Message.Errors.INTERNAL, "INTERNAL")
                }
                else -> {
                    statusPageLog.error("Unhandled exception: ${error::class.simpleName}", error)
                    call.respondError(HttpStatusCode.InternalServerError, Message.Errors.INTERNAL, "INTERNAL")
                }
            }
        }

        status(HttpStatusCode.Unauthorized) { call, _ ->
            call.respondError(HttpStatusCode.Unauthorized, Message.Errors.UNAUTHORIZED, "UNAUTHORIZED")
        }
        status(HttpStatusCode.NotFound) { call, _ ->
            call.respondError(HttpStatusCode.NotFound, Message.Errors.NOT_FOUND, "NOT_FOUND")
        }
        status(HttpStatusCode.MethodNotAllowed) { call, _ ->
            call.respondError(HttpStatusCode.MethodNotAllowed, "Method not allowed", "METHOD_NOT_ALLOWED")
        }
        status(HttpStatusCode.TooManyRequests) { call, _ ->
            call.respondError(
                HttpStatusCode.TooManyRequests,
                "Rate limit exceeded. Please try again later.",
                "RATE_LIMITED",
            )
        }
        status(HttpStatusCode.PayloadTooLarge) { call, _ ->
            call.respondError(HttpStatusCode.PayloadTooLarge, "Request payload is too large", "PAYLOAD_TOO_LARGE")
        }
        status(HttpStatusCode.UnsupportedMediaType) { call, _ ->
            call.respondError(HttpStatusCode.UnsupportedMediaType, "Unsupported media type", "UNSUPPORTED_MEDIA_TYPE")
        }
    }
}
