package com.example.core.network

import com.example.core.model.AccountPackage
import com.example.core.model.SasProviders
import com.example.core.model.UserDetail
import com.example.core.model.UserListItem
import com.example.core.model.UserListResponse
import com.example.domain.repository.EarthlinkGateway

import com.example.core.network.SasOperationResult

/**
 * EarthLink SAS Gateway Adapter (com.example.core.network)
 *
 * Implements [SasGateway] for the EARTHLINK provider by delegating common subscriber operations
 * to the existing [EarthlinkGateway] implementation without altering EarthLink-specific behavior
 * or methods (balance, prepaid, statement, test-user, deposit passwords).
 *
 * Design Invariants:
 * 1. Provider Identity: providerName is strictly [SasProviders.EARTHLINK].
 * 2. Identity Normalization:
 *    - Ingress: EarthLink integer userIndex normalized to domain String (SasSubscriberView.subscriberId = userIndex.toString()).
 *    - Egress: Mutations address the subscriber by username, which [resolveSubscriberId] turns into the
 *      EarthLink integer userIndex inside this adapter. A userIndex never crosses the seam: it is
 *      EarthLink-local and means nothing to the other provider.
 * 3. EarthLink-Only Operations Preserved:
 *    - Specialized portal operations (balance, statements, prepaid, test users, refill deposit passwords) remain directly on [EarthlinkGateway].
 * 4. Operation Oracles (verifyOperationOutcome):
 *    - ACTIVATION: Confirms subscriber existence via searchUsers or checkUsernameAvailable (taken -> VERIFIED_SUCCESS, available -> VERIFIED_FAILURE).
 *    - RENEWAL / REFILL: Confirms expiration advancement against baselineEvidence (changed -> VERIFIED_SUCCESS, unchanged -> VERIFIED_FAILURE).
 *    - TOGGLE_ACTIVE: Status equality comparison against target baseline status.
 *    - CHANGE_PLAN: Effective plan ID comparison against target baseline plan ID.
 *    - PASSWORD: Write-only; strictly INCONCLUSIVE.
 * 5. Fail-Closed Error Taxonomy:
 *    - EarthlinkGateway exceptions (inheriting from [SasGatewayException]) and unexpected Throwables are caught and propagated
 *      strictly within the typed [SasGatewayException] hierarchy.
 */
class EarthlinkSasGatewayAdapter(
    private val delegate: EarthlinkGateway
) : SasGateway {

    override val providerName: String = SasProviders.EARTHLINK

    // ========================================================================
    // ID Normalization & Safe Call Helpers
    // ========================================================================

    /**
     * The directory row a mutation must be addressed by, resolved from the username that crossed the
     * seam. Fails closed: an unresolvable username stops before any gateway mutation is dispatched,
     * because the alternative is dispatching against a guessed customer.
     *
     * A failed lookup surfaces as [SasNotFoundException] here, exactly as it did when this went
     * through [resolveSubscriberId]. That is deliberate and unchanged: the mutation path has always
     * reported "could not resolve" with this one signal, and the presence read (which must keep the
     * two apart) goes through [findDirectoryRow] directly instead.
     */
    private suspend fun requireDirectoryRow(username: String): UserListItem {
        val key = username.trim().takeIf { it.isNotEmpty() }
            ?: throw SasBusinessException(
                statusCode = null,
                errorMessage = "A username is required to address an EarthLink subscriber"
            )
        val row = try { findDirectoryRow(key) } catch (_: SasGatewayException) { null }
            ?: throw SasNotFoundException(
                statusCode = null,
                message = "Could not resolve the EarthLink user index for $key"
            )
        return row
    }

    private suspend fun requireUserIndex(username: String): Int = requireDirectoryRow(username).userIndex

    private fun parsePlanId(planId: String): Int {
        return planId.toIntOrNull()
            ?: throw SasBusinessException(
                statusCode = null,
                errorMessage = "Invalid EarthLink plan ID integer: '$planId'"
            )
    }

    private suspend fun <T> safeGatewayCall(block: suspend () -> T): T {
        return try {
            block()
        } catch (e: EarthlinkGatewayException) {
            throw e.toSasGatewayException()
        } catch (e: SasGatewayException) {
            throw e
        } catch (t: Throwable) {
            throw t.toSasGatewayException()
        }
    }

    // ========================================================================
    // Domain Mapping Helpers (Ingress Normalization)
    // ========================================================================

    private fun UserListItem.toSasSubscriberView(): SasSubscriberView {
        val fullName = listOfNotNull(displayName?.trim(), customerName?.trim())
            .firstOrNull { it.isNotEmpty() }
        val statusStr = accountStatus ?: if (userActive == true) "Active" else if (userActive == false) "Suspended" else "UNKNOWN"
        val expiry = expirationDate ?: manualExpirationDate ?: accountExpirationDate
        return SasSubscriberView(
            subscriberId = userIndex.toString(),
            username = userID,
            displayName = fullName,
            status = statusStr,
            planId = null,
            planName = packageName,
            expiresAt = expiry,
            phone = mobileNumber,
            onlineStatus = onlineStatus
        )
    }

    private val packagesCache = java.util.concurrent.ConcurrentHashMap<Int, String>()

    private suspend fun resolvePackageName(accountIndex: Int?): String? {
        if (accountIndex == null) return null
        packagesCache[accountIndex]?.let { return it }
        try {
            val pkgs = delegate.getPackages()
            for (p in pkgs) {
                packagesCache[p.accountIndex] = p.accountName
            }
            return packagesCache[accountIndex]
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            return null
        }
    }

    override suspend fun listPackages(): List<AccountPackage> = try {
        delegate.getPackages()
    } catch (t: Throwable) {
        if (t is kotlinx.coroutines.CancellationException) throw t
        emptyList()
    }

    override suspend fun updateDisplayName(
        username: String,
        displayName: String
    ): SasOperationResult =
        if (delegate.updateUserDisplayName(requireUserIndex(username), displayName)) {
            SasOperationResult.Applied()
        } else {
            SasOperationResult.Rejected(reason = "EarthLink rejected the display name update")
        }

    private suspend fun UserDetail.toSasSubscriberView(): SasSubscriberView {
        val fullName = listOfNotNull(customerFullName?.trim(), displayNameLower?.trim(), displayNameUpper?.trim())
            .firstOrNull { it.isNotEmpty() }
        val statusStr = accountStatus ?: if (userActive == true) "Active" else if (userActive == false) "Suspended" else "UNKNOWN"
        val expiry = expirationDate ?: manualExpirationDate ?: accountExpirationDate
        val resolvedPlanName = packageName?.takeIf { it.isNotBlank() } ?: resolvePackageName(accountIndex)
        return SasSubscriberView(
            subscriberId = userIndex.toString(),
            username = userID,
            displayName = fullName,
            status = statusStr,
            planId = accountIndex?.toString(),
            planName = resolvedPlanName,
            expiresAt = expiry,
            phone = mobileNumber
        )
    }

    // ========================================================================
    // Read Operations
    // ========================================================================

    override suspend fun searchSubscribers(
        query: String,
        page: Int,
        pageSize: Int
    ): List<SasSubscriberView> {
        val startIndex = if (page <= 1) 0 else (page - 1) * pageSize
        val response = safeGatewayCall {
            delegate.searchUsers(query = query.trim(), startIndex = startIndex, rowCount = pageSize)
        }
        return response.itemsList?.map { it.toSasSubscriberView() } ?: emptyList()
    }

    /**
     * The one directory read every username-addressed operation goes through.
     *
     * EarthLink's user search is a substring filter, so the guard below is what makes this exact, and
     * the window must be wide enough that the colliders cannot push the exact row out of the response.
     * Searches come back newest-first, which puts the colliders first and the exact row last.
     *
     * Returns null only when the provider was successfully asked and definitively has no such row;
     * a failed read propagates as [SasGatewayException] so callers can tell the two apart.
     */
    private suspend fun findDirectoryRow(key: String): UserListItem? =
        safeGatewayCall {
            delegate.searchUsers(query = key, startIndex = 0, rowCount = SUBSCRIBER_LOOKUP_WINDOW)
        }.itemsList.orEmpty()
            .firstOrNull { it.userID.trim().equals(key, ignoreCase = true) }

    override suspend fun resolveSubscriberId(username: String): String? {
        val key = username.trim().takeIf { it.isNotEmpty() } ?: return null
        return try {
            findDirectoryRow(key)?.userIndex?.toString()
        } catch (e: SasGatewayException) {
            null
        }
    }

    override suspend fun resolveSubscriberPresence(username: String): SasSubscriberPresence {
        val key = username.trim().takeIf { it.isNotEmpty() } ?: return SasSubscriberPresence.UNKNOWN
        return try {
            if (findDirectoryRow(key) != null) SasSubscriberPresence.PRESENT
            else SasSubscriberPresence.ABSENT
        } catch (e: SasGatewayException) {
            // A transport failure, a 401 and a 500 are all "we could not ask", never "not there".
            SasSubscriberPresence.UNKNOWN
        }
    }

    override suspend fun getSubscriber(username: String): SasSubscriberView? {
        // Resolved, never parsed: an account's cached userIndex is stale by design after an ISP move,
        // so it must not be able to address a live subscriber here.
        // findDirectoryRow is used directly rather than resolveSubscriberId so that a FAILED lookup
        // propagates: this method returns null for "the provider definitively has no such
        // subscriber", and returning null for "we could not ask" would say the same thing twice.
        val key = username.trim().takeIf { it.isNotEmpty() } ?: return null
        val userIndex = findDirectoryRow(key)?.userIndex ?: return null
        return try {
            val detail = delegate.getUserDetail(userIndex)
            detail.toSasSubscriberView()
        } catch (e: SasNotFoundException) {
            null
        } catch (e: EarthlinkBusinessException) {
            if (e.statusCode == 404) null else throw e.toSasGatewayException()
        } catch (e: EarthlinkGatewayException) {
            throw e.toSasGatewayException()
        } catch (e: SasGatewayException) {
            throw e
        } catch (t: Throwable) {
            throw t.toSasGatewayException()
        }
    }

    override suspend fun getSubscriberSession(username: String): SasSubscriberSession? {
        val key = username.trim().takeIf { it.isNotEmpty() } ?: return null
        return try {
            val sessionsResponse = delegate.getActiveSessions(0, 200)
            val sessions = sessionsResponse?.itemsList.orEmpty()
            val match = sessions.firstOrNull { it.userID.trim().equals(key, ignoreCase = true) }
                ?: sessions.firstOrNull {
                    val user = it.userID.trim()
                    if (user.contains("@") && key.contains("@")) {
                        false
                    } else {
                        val userPrefix = user.substringBefore("@")
                        val targetPrefix = key.substringBefore("@")
                        userPrefix.isNotEmpty() && userPrefix.equals(targetPrefix, ignoreCase = true)
                    }
                } ?: return null

            SasSubscriberSession(
                isOnline = true,
                startedAt = match.onlineSince,
                onlineSeconds = parseDurationSeconds(match.onlineTime),
                ip = match.userIP,
                mac = match.callerMAC
            )
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            null
        }
    }

    override suspend fun checkConnection(): Boolean {
        return try {
            delegate.getBalance()
            true
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            false
        }
    }

    // ========================================================================
    // Mutation Operations
    // ========================================================================

    override suspend fun createSubscriber(
        username: String,
        planId: String,
        password: String,
        firstName: String,
        lastName: String,
        phone: String?
    ): SasOperationResult {
        val accountIndex = parsePlanId(planId)
        val fullName = listOfNotNull(firstName.trim(), lastName.trim())
            .filter { it.isNotEmpty() }
            .joinToString(" ")
            .ifEmpty { username }
        val result = safeGatewayCall {
            delegate.createUserUsingDeposit(
                username = username,
                phone = phone.orEmpty(),
                fullName = fullName,
                accountIndex = accountIndex,
                depositPassword = password
            )
        }
        return if (result != null) {
            SasOperationResult.Applied(evidence = result)
        } else {
            SasOperationResult.Rejected(reason = "EarthLink subscriber creation rejected")
        }
    }

    override suspend fun suspendSubscriber(username: String): SasOperationResult {
        val userIndex = requireUserIndex(username)
        val success = safeGatewayCall {
            delegate.toggleUserActive(userIndex, false)
        }
        return if (success) {
            SasOperationResult.Applied()
        } else {
            SasOperationResult.Rejected(reason = "EarthLink toggleUserActive(false) rejected")
        }
    }

    override suspend fun activateSubscriber(username: String): SasOperationResult {
        val userIndex = requireUserIndex(username)
        val success = safeGatewayCall {
            delegate.toggleUserActive(userIndex, true)
        }
        return if (success) {
            SasOperationResult.Applied()
        } else {
            SasOperationResult.Rejected(reason = "EarthLink toggleUserActive(true) rejected")
        }
    }

    override suspend fun renewSubscriber(username: String): SasOperationResult {
        // EarthLink subscriber renewal requires deposit password authorization via EarthlinkGateway.refillUserDeposit.
        // Fails closed as SasUnsupportedOperationException per product contract. Nothing is dispatched, so no
        // userIndex is resolved: the parameter is unused and resolving it would be unreachable work.
        throw SasUnsupportedOperationException(
            "EarthLink subscriber renewal requires deposit password authorization via EarthlinkGateway.refillUserDeposit"
        )
    }

    override suspend fun changePlan(username: String, newPlanId: String): SasOperationResult {
        val row = requireDirectoryRow(username)
        val accountIndex = parsePlanId(newPlanId)
        val success = safeGatewayCall {
            // The pair must describe ONE row: userIndex and userId both come from the resolved
            // directory row. Sending the caller's spelling of the username alongside a provider index
            // would describe two different strings whenever local and provider casing differ.
            delegate.changeAccountType(row.userIndex, row.userID, accountIndex)
        }
        return if (success) {
            SasOperationResult.Applied()
        } else {
            SasOperationResult.Rejected(reason = "EarthLink changeAccountType rejected")
        }
    }

    override suspend fun changePassword(username: String, newPassword: String): SasOperationResult {
        val row = requireDirectoryRow(username)
        val success = safeGatewayCall {
            delegate.changeUserPassword(row.userIndex, row.userID, newPassword)
        }
        return if (success) {
            SasOperationResult.Applied()
        } else {
            SasOperationResult.Rejected(reason = "EarthLink changeUserPassword rejected")
        }
    }

    // ========================================================================
    // Operation Verification Oracle (Recovery Sweeps)
    // ========================================================================

    override suspend fun verifyOperationOutcome(
        operationType: String,
        targetIdentifier: String,
        baselineEvidence: String?
    ): SasVerificationOutcome {
        return when (operationType.uppercase()) {
            "ACTIVATION" -> {
                val userIndex = targetIdentifier.toIntOrNull()
                if (userIndex != null) {
                    try {
                        delegate.getUserDetail(userIndex)
                        SasVerificationOutcome.VERIFIED_SUCCESS
                    } catch (e: SasNotFoundException) {
                        SasVerificationOutcome.VERIFIED_FAILURE
                    } catch (e: EarthlinkBusinessException) {
                        if (e.statusCode == 404) SasVerificationOutcome.VERIFIED_FAILURE
                        else SasVerificationOutcome.INCONCLUSIVE
                    } catch (t: Throwable) {
                        if (t is kotlinx.coroutines.CancellationException) throw t
                        SasVerificationOutcome.INCONCLUSIVE
                    }
                } else {
                    try {
                        val search = delegate.searchUsers(query = targetIdentifier, startIndex = 0, rowCount = SUBSCRIBER_LOOKUP_WINDOW)
                        val match = search.itemsList?.any { it.userID.equals(targetIdentifier, ignoreCase = true) } == true
                        if (match) {
                            SasVerificationOutcome.VERIFIED_SUCCESS
                        } else {
                            val available = try {
                                delegate.checkUsernameAvailable(targetIdentifier)
                            } catch (e: Throwable) {
                                if (e is kotlinx.coroutines.CancellationException) throw e
                                null
                            }
                            when (available) {
                                false -> SasVerificationOutcome.VERIFIED_SUCCESS
                                true -> SasVerificationOutcome.VERIFIED_FAILURE
                                null -> SasVerificationOutcome.INCONCLUSIVE
                            }
                        }
                    } catch (t: Throwable) {
                        if (t is kotlinx.coroutines.CancellationException) throw t
                        SasVerificationOutcome.INCONCLUSIVE
                    }
                }
            }
            "RENEWAL", "REFILL" -> {
                if (baselineEvidence.isNullOrBlank()) {
                    return SasVerificationOutcome.INCONCLUSIVE
                }
                val userIndex = targetIdentifier.toIntOrNull()
                try {
                    val detail = if (userIndex != null) {
                        delegate.getUserDetail(userIndex)
                    } else {
                        val search = delegate.searchUsers(query = targetIdentifier, startIndex = 0, rowCount = SUBSCRIBER_LOOKUP_WINDOW)
                        val item = search.itemsList?.find { it.userID.equals(targetIdentifier, ignoreCase = true) }
                            ?: return SasVerificationOutcome.VERIFIED_FAILURE
                        delegate.getUserDetail(item.userIndex)
                    }
                    val currentExpiry = detail.expirationDate ?: detail.manualExpirationDate ?: detail.accountExpirationDate
                    val currentMillis = currentExpiry?.let { com.example.ui.screens.SubscriberDisplayRules.parseInstantMillis(it) }
                    val baselineMillis = com.example.ui.screens.SubscriberDisplayRules.parseInstantMillis(baselineEvidence)
                    if (currentMillis != null && baselineMillis != null) {
                        if (currentMillis > baselineMillis) {
                            SasVerificationOutcome.VERIFIED_SUCCESS
                        } else {
                            SasVerificationOutcome.VERIFIED_FAILURE
                        }
                    } else if (currentExpiry != null && currentExpiry != baselineEvidence) {
                        SasVerificationOutcome.VERIFIED_SUCCESS
                    } else {
                        SasVerificationOutcome.VERIFIED_FAILURE
                    }
                } catch (e: SasNotFoundException) {
                    SasVerificationOutcome.VERIFIED_FAILURE
                } catch (e: EarthlinkBusinessException) {
                    if (e.statusCode == 404) SasVerificationOutcome.VERIFIED_FAILURE
                    else SasVerificationOutcome.INCONCLUSIVE
                } catch (t: Throwable) {
                    if (t is kotlinx.coroutines.CancellationException) throw t
                    SasVerificationOutcome.INCONCLUSIVE
                }
            }
            "TOGGLE_ACTIVE" -> {
                if (baselineEvidence.isNullOrBlank()) {
                    return SasVerificationOutcome.INCONCLUSIVE
                }
                val userIndex = targetIdentifier.toIntOrNull()
                try {
                    val detail = if (userIndex != null) {
                        delegate.getUserDetail(userIndex)
                    } else {
                        val search = delegate.searchUsers(query = targetIdentifier, startIndex = 0, rowCount = SUBSCRIBER_LOOKUP_WINDOW)
                        val item = search.itemsList?.find { it.userID.equals(targetIdentifier, ignoreCase = true) }
                            ?: return SasVerificationOutcome.VERIFIED_FAILURE
                        delegate.getUserDetail(item.userIndex)
                    }
                    val currentStatus = detail.accountStatus ?: if (detail.userActive == true) "Active" else "Suspended"
                    if (currentStatus.equals(baselineEvidence, ignoreCase = true)) {
                        SasVerificationOutcome.VERIFIED_SUCCESS
                    } else {
                        SasVerificationOutcome.VERIFIED_FAILURE
                    }
                } catch (e: SasNotFoundException) {
                    SasVerificationOutcome.VERIFIED_FAILURE
                } catch (e: EarthlinkBusinessException) {
                    if (e.statusCode == 404) SasVerificationOutcome.VERIFIED_FAILURE
                    else SasVerificationOutcome.INCONCLUSIVE
                } catch (t: Throwable) {
                    if (t is kotlinx.coroutines.CancellationException) throw t
                    SasVerificationOutcome.INCONCLUSIVE
                }
            }
            "CHANGE_PLAN" -> {
                if (baselineEvidence.isNullOrBlank()) {
                    return SasVerificationOutcome.INCONCLUSIVE
                }
                val userIndex = targetIdentifier.toIntOrNull()
                try {
                    val detail = if (userIndex != null) {
                        delegate.getUserDetail(userIndex)
                    } else {
                        val search = delegate.searchUsers(query = targetIdentifier, startIndex = 0, rowCount = SUBSCRIBER_LOOKUP_WINDOW)
                        val item = search.itemsList?.find { it.userID.equals(targetIdentifier, ignoreCase = true) }
                            ?: return SasVerificationOutcome.VERIFIED_FAILURE
                        delegate.getUserDetail(item.userIndex)
                    }
                    val currentPlanId = detail.accountIndex?.toString()
                    if (currentPlanId != null && currentPlanId == baselineEvidence) {
                        SasVerificationOutcome.VERIFIED_SUCCESS
                    } else {
                        SasVerificationOutcome.VERIFIED_FAILURE
                    }
                } catch (e: SasNotFoundException) {
                    SasVerificationOutcome.VERIFIED_FAILURE
                } catch (e: EarthlinkBusinessException) {
                    if (e.statusCode == 404) SasVerificationOutcome.VERIFIED_FAILURE
                    else SasVerificationOutcome.INCONCLUSIVE
                } catch (t: Throwable) {
                    if (t is kotlinx.coroutines.CancellationException) throw t
                    SasVerificationOutcome.INCONCLUSIVE
                }
            }
            "PASSWORD" -> {
                SasVerificationOutcome.INCONCLUSIVE
            }
            else -> {
                SasVerificationOutcome.INCONCLUSIVE
            }
        }
    }
}

internal fun parseDurationSeconds(duration: String?): Long? {
    if (duration.isNullOrBlank()) return null
    val trimmed = duration.trim()
    var days = 0L
    var rest = trimmed
    val dIndex = rest.indexOfAny(charArrayOf('d', 'D'))
    if (dIndex >= 0) {
        days = rest.substring(0, dIndex).trim().toLongOrNull() ?: 0L
        rest = rest.substring(dIndex + 1).trim()
    }
    val tokens = rest.split(':')
    return try {
        when (tokens.size) {
            3 -> {
                val h = tokens[0].trim().toLongOrNull() ?: return null
                val m = tokens[1].trim().toLongOrNull() ?: return null
                val s = tokens[2].trim().toLongOrNull() ?: return null
                days * 86400L + h * 3600L + m * 60L + s
            }
            2 -> {
                val m = tokens[0].trim().toLongOrNull() ?: return null
                val s = tokens[1].trim().toLongOrNull() ?: return null
                days * 86400L + m * 60L + s
            }
            1 -> {
                val s = tokens[0].trim().toLongOrNull() ?: return null
                days * 86400L + s
            }
            else -> null
        }
    } catch (_: Exception) {
        null
    }
}
