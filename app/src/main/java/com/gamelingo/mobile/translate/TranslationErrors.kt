package com.gamelingo.mobile.translate

import java.io.IOException

/**
 * ONLINE mode was selected but the setup is incomplete (no API key or no
 * cloud consent). The user picked online explicitly, so this surfaces as a
 * visible failure instead of silently translating on-device.
 */
class OnlineNotConfiguredException : IOException("online mode selected but key or consent missing")

/**
 * The provider rejected the request for quota or rate reasons (HTTP 429).
 * [retryAfterMs] carries the provider's Retry-After hint when it sent one,
 * so the cooldown respects it instead of guessing.
 */
class QuotaExceededException(
    message: String,
    val retryAfterMs: Long? = null,
    /** Whitelisted provider fields (status, quota id); never the message text. */
    val provider: ProviderErrorInfo = ProviderErrorInfo(),
    /** True when the local cooldown refused the call and no request was sent. */
    val fromCooldown: Boolean = false,
    /** True when the app's own per-minute request budget refused the call: no request was sent, the provider did not limit anything. */
    val localBudget: Boolean = false,
) : IOException(message)

/** The provider is temporarily unavailable (HTTP 5xx). */
open class ProviderUnavailableException(message: String) : IOException(message)

/**
 * The provider answered but refused the line (safety block and friends).
 * Still a provider failure for routing, but reported as its own state
 * instead of being mislabelled as a network problem. A refusal is about
 * THIS line: it is never retried automatically and never cools the online
 * engine down for the lines behind it.
 */
open class ProviderRefusedException(message: String) : ProviderUnavailableException(message)

/**
 * The provider cut the answer off at the output-token limit (MAX_TOKENS).
 * Half a sentence is not a translation, and asking again with the same
 * budget would truncate again: no automatic retry, no online cooldown.
 */
class ProviderTruncatedException(message: String) : ProviderRefusedException(message)

/** The API key was rejected (HTTP 401/403): wrong, expired or blocked. */
class ApiAuthException(message: String) : IOException(message)

/**
 * The provider rejected the REQUEST itself (HTTP 400 INVALID_ARGUMENT):
 * a malformed or unsupported request, not a key problem. Telling the user
 * to fix their key would send them to the wrong place, and retrying the
 * identical request cannot heal it.
 */
class ProviderBadRequestException(message: String) : IOException(message)

/**
 * The engine answered twice (the second time with reduced context) and both
 * answers looked corrupted. The line fails visibly; nothing is cached,
 * published as a translation or written to history.
 */
class RejectedOutputException : Exception("translation output rejected by the quality gate")
