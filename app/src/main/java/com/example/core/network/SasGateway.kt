package com.example.core.network

import com.example.core.model.AccountPackage

/**
 * Core SAS Gateway Provider Seam (com.example.core.network)
 *
 * Defines the minimal common provider abstraction representing shared product capabilities
 * across SAS providers (EarthLink and SAMM / Alamiry).
 *
 * Design Invariants:
 * 1. Provider-neutral subscriber operations (search, get, create, suspend, activate, renew, changePlan, changePassword).
 * 2. Provider-specific EarthLink operations (balance, refill, prepaid, statement, deposit) remain on
 *    EarthlinkGateway / EarthlinkNetwork and are never forced into this seam.
 * 3. Typed operation results (SasOperationResult) enforce explicit handling of synchronous application,
 *    asynchronous queuing, explicit provider rejection, inconclusive states, and unsupported operations.
 * 4. Operation-aware provider verification (verifyOperationOutcome) enables recovery sweeps to evaluate
 *    provider state against operation intent without blind redispatch or generic weak oracles.
 * 5. Strict fail-closed exception hierarchy (SasGatewayException) guarantees zero unverified ledger mutation.
 */

// ============================================================================
// 1. SAS Gateway Exception Hierarchy
// ============================================================================

/**
 * Base exception for all SAS gateway communication and business failures.
 * Root of the fail-closed network error taxonomy.
 */
open class SasGatewayException(
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

/**
 * Transport Uncertainty: Gateway call timed out or failed at transport layer.
 * The external state of the operation is unknown.
 * Semantic handling: PENDING (dispatchClaimCount = 1). Zero ledger mutation.
 */
class SasTransportException(
    message: String,
    cause: Throwable? = null
) : SasGatewayException(message, cause)

/**
 * Inconclusive Outcome: Gateway accepted request or returned an ambiguous response,
 * or vital payload data was missing.
 * Semantic handling: PENDING / recovery sweep required. Zero ledger mutation.
 */
class SasInconclusiveException(
    val statusCode: Int? = null,
    message: String,
    cause: Throwable? = null
) : SasGatewayException(message, cause)

/**
 * Definitive Business Rejection: Provider explicitly processed and rejected the request
 * (e.g. 422 Unprocessable Entity, 409 Conflict, validation failure).
 * Semantic handling: FAILED. Zero ledger mutation.
 */
class SasBusinessException(
    val statusCode: Int? = null,
    val errorMessage: String,
    cause: Throwable? = null
) : SasGatewayException(errorMessage, cause)

/**
 * Authentication / Session Failure: Invalid credentials, token expired, or unauthorized (401 / 403).
 * Semantic handling: FAILED. Clear cached credentials. Zero ledger mutation.
 */
class SasAuthException(
    message: String,
    cause: Throwable? = null
) : SasGatewayException(message, cause)

/**
 * Resource Not Found: Target subscriber or resource does not exist on provider (404).
 */
class SasNotFoundException(
    val statusCode: Int? = 404,
    message: String,
    cause: Throwable? = null
) : SasGatewayException(message, cause)

/**
 * Unsupported Operation: The targeted provider does not support this operation
 * (e.g. REFILL on SAMM). Fails closed immediately with zero ledger mutation.
 */
class SasUnsupportedOperationException(
    message: String,
    cause: Throwable? = null
) : SasGatewayException(message, cause)

// ============================================================================
// 2. Exception Mapping & Bridge
// ============================================================================

/**
 * Maps EarthlinkGatewayException instances cleanly to typed SasGatewayException counterparts
 * without losing root cause or status code.
 */
fun EarthlinkGatewayException.toSasGatewayException(): SasGatewayException = when (this) {
    is EarthlinkTransportException -> SasTransportException(message ?: "EarthLink transport failure", this)
    is EarthlinkInconclusiveException -> SasInconclusiveException(statusCode, message, this)
    is EarthlinkBusinessException -> SasBusinessException(statusCode, errorMessage, this)
    is EarthlinkAuthException -> SasAuthException(message ?: "EarthLink auth failure", this)
}

/**
 * Maps general throwables to safe, fail-closed SasGatewayException.
 */
fun Throwable.toSasGatewayException(): SasGatewayException = when (this) {
    is kotlinx.coroutines.CancellationException -> throw this
    is SasGatewayException -> this
    is EarthlinkGatewayException -> this.toSasGatewayException()
    is java.net.SocketTimeoutException,
    is java.net.UnknownHostException,
    is java.net.ConnectException,
    is java.io.IOException -> SasTransportException(message ?: "Network transport failure", this)
    else -> SasInconclusiveException(
        statusCode = null,
        message = message ?: "Unexpected gateway exception: ${this::class.java.simpleName}",
        cause = this
    )
}

// ============================================================================
// 3. Domain View Models
// ============================================================================

/**
 * Normalized live-session view for a subscriber, or null when the provider has no live session.
 *
 * Only providers that actually expose session state populate this; EarthLink carries it on the
 * subscriber payload itself, so the default is null.
 */
data class SasSubscriberSession(
    val isOnline: Boolean,
    val startedAt: String? = null,
    val onlineSeconds: Long? = null,
    val ip: String? = null,
    val mac: String? = null,
    val inputOctets: Long? = null,
    val outputOctets: Long? = null
)

/**
 * Normalized domain view of a subscriber across different SAS providers (EarthLink, SAMM).
 * Hides provider-specific wire schemas and types (e.g. numeric ID vs string ID).
 */
/**
 * What a provider directory search could actually establish about a username.
 *
 * [UNKNOWN] is not a weaker [ABSENT]. "The provider does not carry this subscriber" and "the lookup
 * never completed" are different facts about the world, and the app is allowed to say only the first
 * one. Collapsing the second into the first is how an offline device ends up telling an operator
 * that a subscriber is on neither ISP.
 */
enum class SasSubscriberPresence {
    /** The provider's own directory returned the exact row. */
    PRESENT,

    /** The provider was successfully asked and definitively does not carry this username. */
    ABSENT,

    /** The provider could not be asked, or answered in a way that does not establish presence. */
    UNKNOWN
}

data class SasSubscriberView(
    val subscriberId: String,
    val username: String,
    val displayName: String? = null,
    val status: String,
    val planId: String? = null,
    val planName: String? = null,
    val expiresAt: String? = null,
    val phone: String? = null,
    /** Providers that publish session state on the subscriber payload (EarthLink) supply it here. */
    val onlineStatus: String? = null
)

// ============================================================================
// 4. Typed Operation Results
// ============================================================================

/**
 * Typed outcome of a mutation dispatch against a SAS provider.
 * Eliminates lossy Boolean returns and enforces explicit handling of
 * asynchronous queuing, rejection reasons, inconclusive network states,
 * and unsupported capabilities.
 */
sealed class SasOperationResult {
    /** Operation was applied immediately and synchronously by the provider. */
    data class Applied(val evidence: String? = null) : SasOperationResult()

    /** Operation was accepted and queued by the provider for asynchronous execution. */
    data class Queued(val commandReference: String? = null) : SasOperationResult()

    /** Operation was explicitly rejected by the provider with a reason. */
    data class Rejected(val code: Int? = null, val reason: String) : SasOperationResult()

    /** Provider outcome could not be definitively confirmed (e.g. transport timeout). */
    data class Inconclusive(val reason: String) : SasOperationResult()

    /** Operation is not supported by this provider (e.g. REFILL on SAMM). Fail closed. */
    data class Unsupported(val reason: String) : SasOperationResult()

    val isApplied: Boolean get() = this is Applied
    val isQueued: Boolean get() = this is Queued
    val isRejected: Boolean get() = this is Rejected
    val isInconclusive: Boolean get() = this is Inconclusive
    val isUnsupported: Boolean get() = this is Unsupported
}

// ============================================================================
// 5. Verification Outcomes
// ============================================================================

/**
 * Outcome of an operation-aware verification check during recovery sweeps.
 * Used to evaluate provider state against operation intent without blind redispatch.
 */
enum class SasVerificationOutcome {
    /** Provider state definitively confirms the operation took effect. */
    VERIFIED_SUCCESS,

    /** Provider state definitively confirms the operation did NOT take effect. */
    VERIFIED_FAILURE,

    /** Provider state or transport error prevents definitive determination. */
    INCONCLUSIVE
}

// ============================================================================
// 6. SAS Gateway Provider Interface
// ============================================================================

/**
 * How many rows a [SasGateway.resolveSubscriberId] lookup asks for.
 *
 * Both provider user directories are searched with a SUBSTRING filter, so the exact row shares its
 * response with every username that merely contains the key. A short window lets the colliders crowd
 * the exact row out of the response entirely: `ahmed@sacx` is a substring of `ahmed2@sacx`,
 * `ahmed_ali@sacx` and many more, and the resolver would then return null for a subscriber who
 * exists and cannot be suspended, renewed or extended.
 *
 * Ordering makes it worse rather than better: EarthLink searches newest-first (orderDescending), so
 * the exact row is the one most likely to fall past the end of a short window.
 *
 * 100 is accepted by BOTH providers, at no extra cost on either: it is SAMM's own documented server
 * default (its hard ceiling is 1000, so it is never out of range), and it is exactly what SAMM's
 * verification oracle already gets today by sending no `limit` at all. On EarthLink it is 10x the
 * `rowCount = 10` that its verification oracle has always sent. The cost is one wider read per
 * mutation, which is not a hot path.
 */
internal const val SUBSCRIBER_LOOKUP_WINDOW = 100

/**
 * Minimal common provider seam representing real shared subscriber capabilities
 * across EarthLink and SAMM providers.
 *
 * Specific EarthLink-only capabilities (balance, refills, prepaid, statements, deposit)
 * remain on EarthlinkNetwork/EarthlinkGateway and are never forced into this interface.
 */
interface SasGateway {
    /** Canonical provider identifier (e.g. "EARTHLINK", "ALAMIRY"). */
    val providerName: String

    /**
     * Search subscribers matching query string.
     */
    suspend fun searchSubscribers(query: String, page: Int = 1, pageSize: Int = 20): List<SasSubscriberView>

    /**
     * Retrieve a subscriber by USERNAME. Returns null if the provider definitively does not carry it.
     *
     * Addressed by username for the same reason the mutation methods are: a provider id is local to
     * one ISP and is stale by design once the subscriber moves ISP, so a cached id read back from the
     * account would address a different customer or nobody at all.
     */
    suspend fun getSubscriber(username: String): SasSubscriberView?

    /**
     * Create a new subscriber account.
     */
    suspend fun createSubscriber(
        username: String,
        planId: String,
        password: String,
        firstName: String,
        lastName: String,
        phone: String? = null
    ): SasOperationResult

    /**
     * Suspend an active subscriber account, addressed by username.
     */
    suspend fun suspendSubscriber(username: String): SasOperationResult

    /**
     * Activate a suspended subscriber account, addressed by username.
     */
    suspend fun activateSubscriber(username: String): SasOperationResult

    /**
     * Renew an existing subscriber's current plan, addressed by username.
     */
    suspend fun renewSubscriber(username: String): SasOperationResult

    /**
     * Change a subscriber's plan to newPlanId, addressed by username.
     */
    suspend fun changePlan(username: String, newPlanId: String): SasOperationResult

    /**
     * Change a subscriber's password, addressed by username.
     */
    suspend fun changePassword(username: String, newPassword: String): SasOperationResult

    /**
     * Operation-aware verification for recovery sweeps.
     * Evaluates provider state against operation intent without blind redispatch.
     *
     * @param operationType Type of operation being verified (e.g. "ACTIVATION", "RENEWAL", "TOGGLE_ACTIVE", "CHANGE_PLAN")
     * @param targetIdentifier Identifier of target subscriber or username
     * @param baselineEvidence Baseline evidence captured prior to dispatch (e.g. previous expiration date)
     */
    suspend fun verifyOperationOutcome(
        operationType: String,
        targetIdentifier: String,
        baselineEvidence: String? = null
    ): SasVerificationOutcome

    /**
     * Check network connectivity and credentials with the provider gateway.
     */
    suspend fun checkConnection(): Boolean

    /**
     * Maps a username to this provider's own subscriber id, or null when the provider does not carry it.
     *
     * Username is the only identity both providers share. Provider ids are local to one ISP and mean
     * nothing on the other, so they must never cross the seam: after a subscriber changes provider, the
     * id stored on the account still belongs to the old ISP, and handing it to the new provider's API
     * addresses a different customer.
     *
     * Implementations must search with a window of at least [SUBSCRIBER_LOOKUP_WINDOW] rows: both
     * provider directories are substring-filtered, so a narrower window lets colliding usernames
     * push the exact row out of the response.
     */
    suspend fun resolveSubscriberId(username: String): String? = null

    /**
     * Whether this provider's directory carries [username], as a three-valued answer.
     *
     * [resolveSubscriberId] cannot serve this question because it maps BOTH "no such subscriber" and
     * "the lookup failed" to null, and those two answers must not reach an operator as the same
     * sentence. Implementations must answer [SasSubscriberPresence.UNKNOWN] — never
     * [SasSubscriberPresence.ABSENT] — whenever the provider could not be asked.
     *
     * Defaults to UNKNOWN so a provider that cannot answer reports the honest third state instead of
     * silently claiming the subscriber is absent. Implementations resolve through the same wide,
     * exact-guarded directory search as [resolveSubscriberId], so the two never disagree.
     */
    suspend fun resolveSubscriberPresence(username: String): SasSubscriberPresence =
        SasSubscriberPresence.UNKNOWN

    /**
     * Reads the subscriber's live session, when the provider exposes one.
     *
     * Defaults to null: a provider that carries session state on its subscriber payload (EarthLink)
     * needs no extra call, and a provider with no session concept must not be forced to implement one.
     */
    suspend fun getSubscriberSession(username: String): SasSubscriberSession? = null

    /**
     * Lower-cased usernames of every currently live subscriber, in one call.
     *
     * Defaults to empty: providers that carry session state per subscriber need no bulk read.
     */
    suspend fun listOnlineUsernames(): Set<String> = emptySet()

    /**
     * Map of live sessions keyed by lower-cased username, for providers exposing live session telemetry.
     */
    suspend fun listOnlineSessions(): Map<String, SasSubscriberSession> = emptyMap()

    /**
     * Reads the price of a plan, when the provider publishes one.
     *
     * Defaults to null: a provider with no notion of plan pricing must not be forced to implement
     * one. A returned 0.0 is a real price (a free plan) and is deliberately distinguishable from
     * null, which means "this provider does not price this plan".
     */
    suspend fun getPlanPrice(planId: String): Double? = null

    /**
     * Lists the plans this provider offers, with prices, for the change-plan picker.
     *
     * Defaults to empty: a provider that cannot list plans must not be forced to invent them.
     * An empty list is meaningful and callers must render it as "no plans available" rather than
     * substituting placeholder plans with placeholder prices.
     */
    suspend fun listPackages(): List<AccountPackage> = emptyList()

    /**
     * Renames a subscriber at the provider, addressed by username.
     *
     * Defaults to Unsupported so a provider that cannot rename cannot silently accept one. This
     * exists on the seam because the provider-neutral UI offers the action for every provider:
     * without it, an Alamiry rename fell through to the EarthLink gateway and wrote the SAMM
     * subscriber id to the wrong ISP.
     */
    suspend fun updateDisplayName(username: String, displayName: String): SasOperationResult =
        SasOperationResult.Unsupported("Renaming a subscriber is not supported by this provider")

    /**
     * Extends a subscriber's expiry by an exact number of days, addressed by username.
     *
     * Defaults to Unsupported. A provider whose extension is a deposit-authorised operation with
     * its own duration semantics (EarthLink) must keep using that path rather than this one.
     *
     * [days] must be strictly positive; zero or negative is rejected rather than silently
     * shortening a subscriber's expiry.
     */
    suspend fun extendSubscriberByDays(username: String, days: Int, nowMs: Long = System.currentTimeMillis()): SasOperationResult =
        SasOperationResult.Unsupported("Extending by a number of days is not supported by this provider")

    /**
     * The currency label this provider reports (e.g. "IQD"), or null when it does not report one.
     * Display must follow the provider rather than assume a currency.
     */
    suspend fun getCurrencyLabel(): String? = null

    /**
     * Optional read-only provider financial summary for [fromYmd]..[toYmd] (`yyyy-MM-dd`).
     * Defaults to null for providers without a server-side financial report endpoint.
     */
    suspend fun getFinancialReport(fromYmd: String, toYmd: String): SasFinancialReportSnapshot? = null

    /**
     * Optional read-only provider activations summary for [fromYmd]..[toYmd] (`yyyy-MM-dd`).
     * Defaults to null for providers without a server-side activations report endpoint.
     */
    suspend fun getActivationsReport(fromYmd: String, toYmd: String): SasActivationsReportSnapshot? = null

    /**
     * Optional per-branch wholesale (`cardPrice`) and retail (`price`) plan price list.
     * Defaults to empty for providers without branch price-list endpoints.
     */
    suspend fun getPlanPriceList(): List<SasPlanPriceListItem> = emptyList()

    /** Clears the MAC address bound to a subscriber login (CoA/AAA binding reset). */
    suspend fun resetSubscriberMac(username: String): SasOperationResult =
        SasOperationResult.Unsupported("MAC reset is not supported by this provider")

    /** Disconnects all live sessions for a subscriber (CoA Disconnect-Request). */
    suspend fun disconnectSubscriberSession(username: String): SasOperationResult =
        SasOperationResult.Unsupported("Session disconnect is not supported by this provider")

    /** Pushes current plan speed / refreshes live sessions (CoA-Update). */
    suspend fun reconnectSubscriberSession(username: String): SasOperationResult =
        SasOperationResult.Unsupported("Session reconnect is not supported by this provider")

    /** Fetches optional live usage counters and AP wireless signal telemetry. */
    suspend fun getSubscriberTelemetry(username: String): SasSubscriberTelemetry? = null
}

data class SasSubscriberTelemetry(
    val todayDownBytes: Long? = null,
    val todayUpBytes: Long? = null,
    val todaySeconds: Long? = null,
    val totalDownBytes: Long? = null,
    val totalUpBytes: Long? = null,
    val totalSeconds: Long? = null,
    val wirelessSignalDbm: Int? = null,
    val wirelessSignalLabel: String? = null,
    val wirelessTxRate: String? = null,
    val wirelessRxRate: String? = null,
    val wirelessCcq: Int? = null,
    val wirelessApName: String? = null,
    val wirelessChecked: Boolean = false
)

data class SasPlanPriceListItem(
    val planId: Int,
    val planName: String,
    val cardPrice: Double,
    val price: Double
)

data class SasFinancialReportSnapshot(
    val from: String?,
    val to: String?,
    val income: Double,
    val expenses: Double,
    val netProfit: Double,
    val owedToUs: Double
)

data class SasPlanActivationItem(
    val plan: String,
    val count: Int,
    val renewals: Int,
    val newUsers: Int,
    val changes: Int,
    val sharePct: Double
)

data class SasActivationsReportSnapshot(
    val total: Int,
    val previousTotal: Int,
    val changePct: Double?,
    val renewals: Int,
    val newUsers: Int,
    val changes: Int,
    val byPlan: List<SasPlanActivationItem>
)
