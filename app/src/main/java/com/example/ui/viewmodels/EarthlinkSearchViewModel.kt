package com.example.ui.viewmodels
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.EarthlinkApp
import com.example.core.model.*
import com.example.core.network.*
import com.example.domain.repository.SyncStatusState
import com.example.domain.repository.UtowerImportPreview
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class EarthlinkSearchViewModel(
    private val gateway: com.example.domain.repository.EarthlinkGateway,
    private val sasGatewayRouter: com.example.core.network.SasGatewayRouter,
    private val audit: com.example.domain.repository.AuditRepository,
    val prefs: com.example.core.security.PreferenceManager,
    private val localAccountRepository: com.example.domain.repository.LocalAccountRepository,
    private val localLedgerRepository: com.example.domain.repository.LocalLedgerRepository,
    private val syncRepo: com.example.domain.repository.SyncRepository? = null
) : ViewModel() {

    constructor(
        gateway: com.example.domain.repository.EarthlinkGateway,
        audit: com.example.domain.repository.AuditRepository,
        prefs: com.example.core.security.PreferenceManager,
        localAccountRepository: com.example.domain.repository.LocalAccountRepository,
        localLedgerRepository: com.example.domain.repository.LocalLedgerRepository,
        syncRepo: com.example.domain.repository.SyncRepository? = null
    ) : this(
        gateway = gateway,
        sasGatewayRouter = com.example.core.network.SasGatewayRouter(
            com.example.core.network.EarthlinkSasGatewayAdapter(gateway),
            prefs
        ),
        audit = audit,
        prefs = prefs,
        localAccountRepository = localAccountRepository,
        localLedgerRepository = localLedgerRepository,
        syncRepo = syncRepo
    )

    companion object {
        /** An extension is one day unless the operator asks for more. */
        const val DEFAULT_EXTEND_DAYS = 1
        private val isoFormat = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
        private val bghFormat = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("Asia/Baghdad") }
        private val bghFormatFull = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("Asia/Baghdad") }

        @Synchronized fun parseIsoDate(str: String): java.util.Date? = try { isoFormat.parse(str) } catch (_: Exception) { null }
        @Synchronized fun parseBghDate(str: String): java.util.Date? = try { bghFormat.parse(str) } catch (_: Exception) { null }
        @Synchronized fun formatBghFullDate(date: java.util.Date): String = try { bghFormatFull.format(date) } catch (_: Exception) { "" }
    }

    private val _selectedProvider = MutableStateFlow(
        prefs.getLastSelectedLoginProvider()?.takeIf { com.example.core.model.SasProviders.isValid(it) }
            ?: com.example.core.model.SasProviders.EARTHLINK
    )
    val selectedProvider: StateFlow<String> = _selectedProvider.asStateFlow()

    fun setSelectedProvider(provider: String) {
        if (_selectedProvider.value == provider) return
        _selectedProvider.value = provider
        // The operator's provider choice has to outlive this object: leaving the user page and
        // closing/reopening the app both rebuild the ViewModel, and a lost choice silently
        // retargets every later search back to the login provider.
        prefs.setLastSelectedLoginProvider(provider)
        // Immediately drop stale packages & cost preview from the previous provider so the UI
        // never submits old plan IDs or old prices while the new provider's list loads.
        _packages.value = _packagesByProvider.value[provider].orEmpty()
        _costPreview.value = null
        // Each provider publishes its own plan list, so the picker must follow the selection.
        loadPackages()
    }

    private val _searchQuery = MutableStateFlow("")
    val searchQuery = _searchQuery.asStateFlow()

    private val _usersList = MutableStateFlow<List<UserListItem>>(emptyList())
    val usersList = _usersList.asStateFlow()

    private val _selectedUser = MutableStateFlow<UserDetail?>(null)
    val selectedUser = _selectedUser.asStateFlow()

    private val _subscriberTelemetry = MutableStateFlow<com.example.core.network.SasSubscriberTelemetry?>(null)
    val subscriberTelemetry = _subscriberTelemetry.asStateFlow()

    private val _packagesByProvider = MutableStateFlow<Map<String, List<AccountPackage>>>(emptyMap())
    val packagesByProvider = _packagesByProvider.asStateFlow()
    private val packageLoadJobs = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()
    private var detailLoadJob: kotlinx.coroutines.Job? = null
    private val activeDetailRequestId = java.util.concurrent.atomic.AtomicLong(0L)

    private val _packages = MutableStateFlow<List<AccountPackage>>(emptyList())
    val packages = _packages.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading = _isLoading.asStateFlow()

    private val _isRefreshingDetail = MutableStateFlow(false)
    val isRefreshingDetail = _isRefreshingDetail.asStateFlow()

    private val _isActionLoading = MutableStateFlow(false)
    val isActionLoading = _isActionLoading.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error = _error.asStateFlow()

    private val _actionSuccess = MutableStateFlow<String?>(null)
    val actionSuccess = _actionSuccess.asStateFlow()

    private val _costPreview = MutableStateFlow<Double?>(null)
    val costPreview = _costPreview.asStateFlow()

    init {
        loadPackages()
    }

    fun setSearchQuery(query: String) { _searchQuery.value = query }
    fun clearErrorAndSuccess() { _error.value = null; _actionSuccess.value = null }

    fun clearUserDetail() {
        detailLoadJob?.cancel()
        activeDetailRequestId.incrementAndGet()
        _error.value = null
        _actionSuccess.value = null
        _selectedUser.value = null
        _isLoading.value = true
    }

    fun resetSessionState() {
        detailLoadJob?.cancel()
        activeDetailRequestId.incrementAndGet()
        packageLoadJobs.values.forEach { it.cancel() }
        packageLoadJobs.clear()
        _selectedProvider.value = prefs.getLastSelectedLoginProvider()?.takeIf { com.example.core.model.SasProviders.isValid(it) }
            ?: com.example.core.model.SasProviders.EARTHLINK
        _searchQuery.value = ""
        _usersList.value = emptyList()
        _selectedUser.value = null
        _subscriberTelemetry.value = null
        _packagesByProvider.value = emptyMap()
        _packages.value = emptyList()
        _isLoading.value = false
        _isRefreshingDetail.value = false
        _isActionLoading.value = false
        _error.value = null
        _actionSuccess.value = null
        _costPreview.value = null
        _revealedUserPass.value = null
        _revealedAccountPass.value = null
    }

    @androidx.annotation.VisibleForTesting
    internal suspend fun cancelAndJoinActiveJobs() {
        val children = viewModelScope.coroutineContext[kotlinx.coroutines.Job]?.children?.toList().orEmpty()
        children.forEach { it.cancel() }
        children.forEach { it.join() }
    }

    fun hasDepositPassword(): Boolean = !prefs.getDepositPassword().isNullOrBlank()

    fun getAccountByUsernameOrId(username: String, provider: String? = null): Flow<LocalAccount?> =
        if (!provider.isNullOrBlank()) {
            localAccountRepository.getActiveAccountByUsernameOrIdPreferringProvider(username, provider)
        } else {
            localAccountRepository.getActiveAccountByUsernameOrId(username)
        }

    fun getAccountByUsernameOrIdForUser(userIndex: Int?, username: String, provider: String? = null): Flow<LocalAccount?> =
        localAccountRepository.observeAccountBySubscriberIdentity(userIndex, username, provider)

    fun getLedgerForAccount(accountId: String): Flow<List<com.example.core.model.LocalLedgerEntry>> =
        localLedgerRepository.getLedgerForAccount(accountId)

    fun getUnifiedLedgerForSubscriber(
        userIndex: Int?,
        username: String?,
        fallbackAccountId: String? = null,
        provider: String? = null
    ): Flow<List<com.example.core.model.LocalLedgerEntry>> = flow {
        val isSamm = provider == com.example.core.model.SasProviders.ALAMIRY
        val effectiveIndex = if (isSamm) null else userIndex
        val peerAccounts = localAccountRepository.findActiveAccountsBySubscriberIdentity(effectiveIndex, username, provider)
        val accountIds = peerAccounts.map { it.id }.toMutableList()
        if (!fallbackAccountId.isNullOrBlank() && fallbackAccountId !in accountIds) {
            val fallbackAcc = localAccountRepository.getAccountByIdOneShot(fallbackAccountId)
            if (fallbackAcc != null) {
                val matches = if (!isSamm && userIndex != null && userIndex > 0) {
                    if (fallbackAcc.ispUserIndex != null) {
                        fallbackAcc.ispUserIndex == userIndex
                    } else {
                        !username.isNullOrBlank() && fallbackAcc.earthlinkUsername?.equals(username, ignoreCase = true) == true
                    }
                } else if (!username.isNullOrBlank()) {
                    fallbackAcc.earthlinkUsername?.equals(username, ignoreCase = true) == true
                } else {
                    fallbackAcc.id == fallbackAccountId
                }
                if (matches) {
                    accountIds.add(fallbackAccountId)
                }
            }
        }
        val distinctIds = accountIds.filter { it.isNotBlank() }.distinct()
        if (distinctIds.isEmpty()) {
            emit(emptyList())
        } else {
            emitAll(localLedgerRepository.getLedgerForAccounts(distinctIds))
        }
    }

    private suspend fun isSyntheticLocalIspIdentity(
        userIndex: Int,
        userId: String
    ): Boolean {
        if (userId.isBlank()) return false
        if (userId.startsWith("local_")) {
            val localId = userId.removePrefix("local_")
            val candidate = localAccountRepository.getAccountByIdOneShot(localId)
            if (candidate != null && candidate.ispUserIndex == null && candidate.id.hashCode() == userIndex) {
                return true
            }
        }
        val candidates = localAccountRepository.findActiveAccountsBySubscriberIdentity(
            null,
            userId
        )
        return candidates.any { it.ispUserIndex == null && it.id.hashCode() == userIndex }
    }

    suspend fun getResellerBalance(): Double = withContext(Dispatchers.IO) {
        gateway.getBalance()
    }

    suspend fun getAccountCost(accountIndex: Int): Double = withContext(Dispatchers.IO) {
        gateway.getAccountCost(accountIndex)
    }

    /**
     * Resolves a plan's price from whichever provider owns [planId], or null when that provider
     * does not publish one. A returned 0.0 is a real price (a free plan), never a stand-in for
     * "unknown" - conflating the two is what made a free plan display as a fabricated amount.
     */
    suspend fun getProviderPlanCost(planId: String?, provider: String? = null): Double? {
        val id = planId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val targetProvider = provider ?: _selectedProvider.value
        if (targetProvider == com.example.core.model.SasProviders.ALAMIRY) {
            return withContext(Dispatchers.IO) {
                runCatching {
                    sasGatewayRouter.getGateway(com.example.core.model.SasProviders.ALAMIRY)
                        .getPlanPrice(id)
                }.getOrNull()
            }
        }
        val index = id.toIntOrNull() ?: return null
        return if (index > 0) getAccountCost(index).takeIf { it > 0.0 } else null
    }


    fun searchUsers() = search()

    fun search() {
        if (_searchQuery.value.isEmpty()) return
        val currentProvider = _selectedProvider.value
        val isDemo = prefs.getDemoMode()
        val isCredentialsEmpty = if (currentProvider == com.example.core.model.SasProviders.ALAMIRY) {
            false
        } else {
            !isDemo && (prefs.getIspAdminUsername().isNullOrBlank() || prefs.getIspAdminPassword().isNullOrBlank())
        }

        viewModelScope.launch {
            _isLoading.value = true
            _error.value = null
            _usersList.value = emptyList()

            if (isCredentialsEmpty) {
                try {
                    val q = _searchQuery.value.trim().lowercase()
                    val filtered = withContext(Dispatchers.IO) {
                        localAccountRepository.searchAccounts(q, limit = 200, offset = 0)
                    }
                    _usersList.value = filtered.map { acc ->
                        com.example.core.model.UserListItem(
                            userIndexLower = acc.id.hashCode(),
                            userIDLower = acc.earthlinkUsername ?: "local_${acc.id}",
                            customerNameLower = acc.displayName.ifBlank { acc.earthlinkUsername ?: "Unknown" },
                            mobileNumberLower = acc.phone1,
                            accountStatusLower = if (acc.expiresAt != null) {
                                try {
                                    val expireDate = if (acc.expiresAt.endsWith("Z") && acc.expiresAt.contains("T")) {
                                        parseIsoDate(acc.expiresAt)
                                    } else {
                                        parseBghDate(acc.expiresAt)
                                    }
                                    if (expireDate != null && expireDate.before(java.util.Date())) "Expired" else "Active"
                                } catch(e: Exception) {
                                    if (e is kotlinx.coroutines.CancellationException) throw e
                                    "Active" 
                                }
                            } else "Active",
                            expirationDateLower = if (acc.expiresAt?.endsWith("Z") == true) {
                                try {
                                    val p = parseIsoDate(acc.expiresAt)
                                    if (p != null) formatBghFullDate(p) else acc.expiresAt
                                } catch (e: Exception) {
                                    if (e is kotlinx.coroutines.CancellationException) throw e
                                    acc.expiresAt 
                                }
                            } else acc.expiresAt ?: "",
                            displayNameLower = acc.displayName,
                            accountNameLower = acc.packageName,
                            originProvider = currentProvider
                        )
                    }
                } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e;
                    _error.value = e.message
                } finally {
                    _isLoading.value = false
                }
                return@launch
            }

            try {
                val targetGateway = sasGatewayRouter.getGateway(currentProvider)
                val subscribers = targetGateway.searchSubscribers(query = _searchQuery.value, page = 1, pageSize = 200)
                _usersList.value = subscribers.map { sub ->
                    val numIndex = sub.subscriberId.toIntOrNull() ?: sub.subscriberId.hashCode()
                    com.example.core.model.UserListItem(
                        userIndexLower = numIndex,
                        userIDLower = sub.username,
                        customerNameLower = sub.displayName ?: sub.username,
                        mobileNumberLower = sub.phone,
                        accountStatusLower = sub.status,
                        expirationDateLower = sub.expiresAt,
                        accountExpirationDateLower = sub.expiresAt,
                        displayNameLower = sub.displayName,
                        accountNameLower = sub.planName,
                        onlineStatusLower = sub.onlineStatus ?: "Offline",
                        originProvider = currentProvider
                    )
                }
                // Sessions are a second round-trip and never gate the paint: the list shows first,
                // then live dots fill in. Live sessions are global, not query-scoped, so a late
                // arrival still marks the right rows in whatever list is current.
                viewModelScope.launch {
                    val onlineSessions = try {
                        targetGateway.listOnlineSessions()
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        emptyMap()
                    }
                    if (onlineSessions.isEmpty()) return@launch
                    _usersList.value = com.example.ui.screens.SubscriberDisplayRules
                        .markOnlineWithSessions(_usersList.value, onlineSessions)
                }
            } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e;
                val isNetworkIssue = e.message?.contains("Network unavailable", ignoreCase = true) == true || 
                                     e.message?.contains("Connection error", ignoreCase = true) == true || 
                                     e.message?.contains("ConnectException", ignoreCase = true) == true || 
                                     e.message?.contains("UnknownHostException", ignoreCase = true) == true || 
                                     e.message?.contains("SocketTimeoutException", ignoreCase = true) == true ||
                                     e is com.example.core.network.SasTransportException

                if (isNetworkIssue) {
                    try {
                        val q = _searchQuery.value.trim().lowercase()
                        val filtered = withContext(Dispatchers.IO) {
                            localAccountRepository.searchAccounts(q, limit = 200, offset = 0)
                        }
                        _usersList.value = filtered.map { acc ->
                            com.example.core.model.UserListItem(
                                userIndexLower = acc.id.hashCode(),
                                userIDLower = acc.earthlinkUsername ?: "local_${acc.id}",
                                customerNameLower = acc.displayName.ifBlank { acc.earthlinkUsername ?: "Unknown" },
                                mobileNumberLower = acc.phone1,
                                accountStatusLower = if (acc.expiresAt != null) {
                                    try {
                                        val expireDate = if (acc.expiresAt.endsWith("Z") && acc.expiresAt.contains("T")) {
                                            parseIsoDate(acc.expiresAt)
                                        } else {
                                            parseBghDate(acc.expiresAt)
                                        }
                                        if (expireDate != null && expireDate.before(java.util.Date())) "Expired" else "Active"
                                    } catch(ex: Exception) { if (ex is kotlinx.coroutines.CancellationException) throw ex; "Active" }
                                } else "Active",
                                expirationDateLower = if (acc.expiresAt?.endsWith("Z") == true) {
                                try {
                                    val p = parseIsoDate(acc.expiresAt)
                                    if (p != null) formatBghFullDate(p) else acc.expiresAt
                                } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; acc.expiresAt }
                            } else acc.expiresAt ?: "",
                                displayNameLower = acc.displayName,
                                accountNameLower = acc.packageName,
                                originProvider = currentProvider
                            )
                        }
                        _error.value = if (prefs.getLanguage() == "ar") {
                            "أنت في وضع الأوفلاين. تم عرض نتائج البحث من السجل المحلي."
                        } else {
                            "You are offline. Showing search results from local accounts database."
                        }
                    } catch (ex: Exception) { if (ex is kotlinx.coroutines.CancellationException) throw ex;
                        _error.value = e.message
                    }
                } else {
                    _error.value = e.message
                }
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun prepareUserDetail(
        userIndex: Int,
        externalPartialItem: com.example.core.model.UserListItem? = null,
        expectedProvider: String? = null
    ) {
        _error.value = null
        _actionSuccess.value = null

        val existing = _selectedUser.value
        val resolvedProvider = expectedProvider ?: externalPartialItem?.originProvider
        if (existing != null && existing.userIndex == userIndex &&
            (resolvedProvider == null || existing.originProvider == null || existing.originProvider == resolvedProvider) &&
            (externalPartialItem == null || existing.userID.equals(externalPartialItem.userID, ignoreCase = true))
        ) return

        _subscriberTelemetry.value = null

        val partialItem = externalPartialItem ?: _usersList.value.find {
            it.userIndex == userIndex && (resolvedProvider == null || it.originProvider == null || it.originProvider == resolvedProvider)
        }
        if (partialItem != null) {
            _selectedUser.value = com.example.core.model.UserDetail(
                userIndexLower = partialItem.userIndex,
                userIDLower = partialItem.userID,
                customerNameLower = partialItem.customerName,
                customerFullNameLower = partialItem.customerName,
                mobileNumberLower = partialItem.mobileNumber,
                accountStatusLower = partialItem.accountStatus,
                expirationDateLower = partialItem.expirationDate,
                accountExpirationDateLower = partialItem.accountExpirationDate,
                activeDaysLeftLower = partialItem.activeDaysLeft,
                displayNameLower = partialItem.displayName,
                packageNameLower = partialItem.packageName ?: partialItem.displayName,
                originProvider = partialItem.originProvider
            )
            _isLoading.value = false
        } else {
            _selectedUser.value = null
            _isLoading.value = true
        }
    }

    suspend fun getUserDetail(
        userIndex: Int,
        username: String,
        accountProvider: String? = null
    ): com.example.core.model.UserDetail? {
        val targetProvider = accountProvider ?: _selectedUser.value?.originProvider ?: _selectedProvider.value
        val targetGateway = sasGatewayRouter.getGateway(targetProvider)
        // Addressed by username, never by the caller-held userIndex: that index belongs to whichever
        // ISP served the account before it moved, so reading it back can return the wrong customer
        // or none at all.
        val sub = targetGateway.getSubscriber(username) ?: return null
        return com.example.core.model.UserDetail(
            userIndexLower = sub.subscriberId.toIntOrNull() ?: userIndex,
            userIDLower = sub.username,
            customerFullNameLower = sub.displayName,
            customerNameLower = sub.displayName ?: sub.username,
            displayNameLower = sub.displayName,
            mobileNumberLower = sub.phone,
            packageNameLower = sub.planName,
            accountIndexLower = sub.planId?.toIntOrNull(),
            accountStatusLower = sub.status,
            expirationDateLower = sub.expiresAt,
            accountExpirationDateLower = sub.expiresAt,
            originProvider = targetProvider
        )
    }

    fun loadUserDetail(
        userIndex: Int,
        knownUserId: String? = null,
        explicitProvider: String? = null
    ): kotlinx.coroutines.Job {
        detailLoadJob?.cancel()
        val requestId = activeDetailRequestId.incrementAndGet()
        val currentProvider = explicitProvider ?: _selectedProvider.value
        val sanitizedUserId = knownUserId?.trim()?.takeIf {
            it.isNotBlank() && !it.equals("null", ignoreCase = true)
        }
        val job = viewModelScope.launch {
            _error.value = null
            
            if (sanitizedUserId != null && _selectedUser.value?.userID?.isNotBlank() == true && 
                (!_selectedUser.value?.userID.equals(sanitizedUserId, ignoreCase = true) ||
                    (explicitProvider != null && _selectedUser.value?.originProvider != null && _selectedUser.value?.originProvider != explicitProvider))
            ) {
                _selectedUser.value = null
            }

            // Prepare instant optimistic detail if available
            prepareUserDetail(userIndex, expectedProvider = explicitProvider)

            var foundLocal: LocalAccount? = null
            // If still null, try finding in local DB via targeted lookup
            if (_selectedUser.value == null) {
                try {
                    foundLocal = withContext(Dispatchers.IO) {
                        if (!sanitizedUserId.isNullOrBlank()) {
                            if (sanitizedUserId.startsWith("local_")) {
                                val localId = sanitizedUserId.removePrefix("local_")
                                val candidate = localAccountRepository.getAccountByIdOneShot(localId)
                                if (candidate != null && candidate.ispUserIndex == null && candidate.id.hashCode() == userIndex) {
                                    return@withContext candidate
                                }
                            }
                            val syntheticCandidate = localAccountRepository.findActiveAccountsBySubscriberIdentity(null, sanitizedUserId)
                                .firstOrNull { it.ispUserIndex == null && it.id.hashCode() == userIndex }
                            if (syntheticCandidate != null) {
                                return@withContext syntheticCandidate
                            }
                            val matches = if (userIndex > 0 && currentProvider != com.example.core.model.SasProviders.ALAMIRY) {
                                localAccountRepository.findActiveAccountsBySubscriberIdentity(userIndex, sanitizedUserId, currentProvider)
                            } else if (!sanitizedUserId.isNullOrBlank()) {
                                localAccountRepository.findActiveAccountsBySubscriberIdentity(null, sanitizedUserId, currentProvider)
                            } else {
                                emptyList()
                            }
                            if (matches.size == 1) {
                                matches.single()
                            } else if (matches.isEmpty() && userIndex <= 0) {
                                localAccountRepository.findActiveAccountByUsernameOrIdOneShot(sanitizedUserId)
                            } else {
                                null
                            }
                        } else {
                            // Target lookup via search instead of full table scan
                            localAccountRepository.searchAccounts("", limit = 200, offset = 0).find { 
                                (it.earthlinkUsername != null && it.earthlinkUsername.hashCode() == userIndex) || 
                                (it.id.hashCode() == userIndex)
                            }
                        }
                    }
                    // findActive* lookups exclude history-only containers on purpose. An
                    // archived card tapped by username would otherwise resolve to nothing,
                    // fall through to the live refresh, and end at the retirement branch
                    // that erases its stored package/status/expiry. Resolve the archived
                    // row itself so the seeding below (and the refresh skip) apply to it.
                    if (foundLocal == null && !sanitizedUserId.isNullOrBlank()) {
                        foundLocal = try {
                            localAccountRepository.findAccountByUsernameOrIdOneShot(sanitizedUserId)
                                ?.takeIf { it.isHistoryOnlySubscriber }
                        } catch (ex: Exception) { if (ex is kotlinx.coroutines.CancellationException) throw ex; null }
                    }
                    if (foundLocal != null && activeDetailRequestId.get() == requestId) {
                        _selectedUser.value = com.example.core.model.UserDetail(
                            userIndexLower = userIndex,
                            userIDLower = foundLocal.earthlinkUsername ?: "local_${foundLocal.id}",
                            customerNameLower = foundLocal.displayName.ifBlank { foundLocal.earthlinkUsername ?: "Unknown" },
                            customerFullNameLower = foundLocal.displayName,
                            mobileNumberLower = foundLocal.phone1,
                            accountStatusLower = if (foundLocal.expiresAt != null) {
                                try {
                                    val expireDate = if (foundLocal.expiresAt.endsWith("Z") && foundLocal.expiresAt.contains("T")) {
                                        parseIsoDate(foundLocal.expiresAt)
                                    } else {
                                        parseBghDate(foundLocal.expiresAt)
                                    }
                                    if (expireDate != null && expireDate.before(java.util.Date())) "Expired" else "Active"
                                } catch (ex: Exception) { if (ex is kotlinx.coroutines.CancellationException) throw ex; "Active" }
                            } else "Active",
                            expirationDateLower = if (foundLocal.expiresAt?.endsWith("Z") == true) {
                                try {
                                    val p = parseIsoDate(foundLocal.expiresAt)
                                    if (p != null) formatBghFullDate(p) else foundLocal.expiresAt
                                } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; foundLocal.expiresAt }
                            } else foundLocal.expiresAt ?: "",
                            packageNameLower = foundLocal.packageName,
                            displayNameLower = foundLocal.displayName,
                            originProvider = foundLocal.operationProvider
                        )
                        _isLoading.value = false
                    }
                } catch (ex: Exception) { if (ex is kotlinx.coroutines.CancellationException) throw ex;
                    // Ignore
                }
            }

            val currentUserId = _selectedUser.value?.userID?.takeIf { it.isNotBlank() } ?: sanitizedUserId
            val isSyntheticLocal = if (!currentUserId.isNullOrBlank()) {
                isSyntheticLocalIspIdentity(userIndex, currentUserId)
            } else {
                false
            }
            val hasIspLinkage = if (foundLocal != null) {
                foundLocal.earthlinkUsername?.isNotBlank() == true || foundLocal.ispUserIndex != null || foundLocal.ispSubscriberId != null
            } else {
                currentUserId != null && !currentUserId.startsWith("local_") && currentUserId.isNotBlank()
            }
            if (hasIspLinkage && !isSyntheticLocal) {
                if (activeDetailRequestId.get() == requestId) {
                    _isRefreshingDetail.value = true
                }
                try {
                    // Which provider owns this account is a property of the local account row, never
                    // of the search/dashboard row the operator happened to tap. That row is
                    // provider-scoped, so re-entering the page through a SAMM row would otherwise
                    // re-target the detail to SAMM while the provider badge still reads the local
                    // row. The username carried by the navigation route is provider-neutral, so it
                    // is the safe key for resolving that authority.
                    val authorityAccount = sanitizedUserId
                        ?.let { id -> localAccountRepository.findActiveAccountsBySubscriberIdentity(null, id).firstOrNull() }
                    val identityOwner = foundLocal ?: authorityAccount
                    // Archived (history-only) subscriber: the ISP authoritatively holds no
                    // record, so the live refresh can only reach the "no record" retirement
                    // branch and erase the stored package/status/expiry. Keep the seeded
                    // snapshot exactly as displayed; do not fetch.
                    if (identityOwner?.isHistoryOnlySubscriber == true) {
                        return@launch
                    }
                    val accountProvider = identityOwner?.operationProvider
                    val targetProvider = accountProvider
                        ?: explicitProvider
                        ?: _selectedUser.value?.originProvider
                        ?: (if (userIndex > 0) com.example.core.model.SasProviders.EARTHLINK else null)
                        ?: currentProvider
                    val targetGateway = sasGatewayRouter.getGateway(targetProvider)
                    // "The provider has no such subscriber" and "we could not reach the provider" are
                    // different answers. Only the former may retire the previous provider's display
                    // snapshot; a transport failure must leave the operator's context untouched.
                    // Start session fetch concurrently with subscriber fetch so network latency
                    // is max(T_sub, T_session) rather than T_sub + T_session.
                    val sessionDeferred = if (!currentUserId.isNullOrBlank()) {
                        async {
                            try {
                                targetGateway.getSubscriberSession(currentUserId)
                            } catch (e: Exception) {
                                if (e is kotlinx.coroutines.CancellationException) throw e
                                null
                            }
                        }
                    } else null

                    var transportFailed = false
                    var sub = if (!currentUserId.isNullOrBlank()) {
                        try {
                            // Read the account's own provider by the provider-neutral username.
                            // identityOwner.ispUserIndex / ispSubscriberId are deliberately NOT used:
                            // they are stale by design the moment the subscriber moves ISP, which is
                            // exactly the transition this branch made possible, and the tapped row's
                            // userIndex belongs to whichever provider that row came from.
                            targetGateway.getSubscriber(currentUserId)
                        } catch (e: com.example.core.network.SasNotFoundException) {
                            null
                        } catch (e: com.example.core.network.SasBusinessException) {
                            null
                        } catch (e: com.example.core.network.SasGatewayException) {
                            transportFailed = true
                            null
                        }
                    } else null
                    if (sub == null && !transportFailed && !currentUserId.isNullOrBlank()) {
                        try {
                            val candidates = targetGateway.searchSubscribers(query = currentUserId, page = 1, pageSize = 20)
                            val matched = candidates.find { it.username.equals(currentUserId, ignoreCase = true) }
                            if (matched != null) {
                                sub = try { targetGateway.getSubscriber(matched.username) ?: matched }
                                    catch (_: com.example.core.network.SasNotFoundException) { matched }
                            }
                        } catch (e: com.example.core.network.SasGatewayException) {
                            transportFailed = e !is com.example.core.network.SasNotFoundException &&
                                e !is com.example.core.network.SasBusinessException
                        }
                    }
                    if (sub != null) {
                        val numIdx = sub.subscriberId.toIntOrNull() ?: userIndex
                        val daysLeft = if (!sub.expiresAt.isNullOrBlank()) {
                            val expTime = (parseIsoDate(sub.expiresAt) ?: parseBghDate(sub.expiresAt))?.time
                            if (expTime != null) {
                                ((expTime - System.currentTimeMillis()) / (1000 * 60 * 60 * 24.0)).coerceAtLeast(0.0)
                            } else null
                        } else null

                        val expirationMillis = sub.expiresAt?.let { com.example.ui.screens.SubscriberDisplayRules.parseInstantMillis(it) }
                        val providerPkgs = _packagesByProvider.value[targetProvider].orEmpty()
                        val resolvedPkg = sub.planName?.takeIf { it.isNotBlank() && !it.equals("Unknown", ignoreCase = true) }
                            ?: providerPkgs.find { it.accountIndex.toString() == sub.planId || it.accountIndex == sub.planId?.toIntOrNull() }?.accountName
                            ?: foundLocal?.packageName?.takeIf { it.isNotBlank() && !it.equals("Unknown", ignoreCase = true) }
                            ?: _selectedUser.value?.packageName?.takeIf { it.isNotBlank() && !it.equals("Unknown", ignoreCase = true) }

                        val detail = com.example.core.model.UserDetail(
                            userIndexLower = numIdx,
                            userIDLower = sub.username,
                            customerFullNameLower = sub.displayName,
                            customerNameLower = sub.displayName ?: sub.username,
                            displayNameLower = sub.displayName,
                            mobileNumberLower = sub.phone,
                            packageNameLower = resolvedPkg,
                            accountIndexLower = sub.planId?.toIntOrNull(),
                            accountStatusLower = com.example.ui.screens.SubscriberDisplayRules
                                .effectiveAccountStatus(sub.status, expirationMillis),
                            expirationDateLower = sub.expiresAt,
                            accountExpirationDateLower = sub.expiresAt,
                            activeDaysLeftLower = daysLeft,
                            onlineSessionTimeLower = _selectedUser.value?.onlineSessionTime,
                            currentIPLower = _selectedUser.value?.currentIP,
                            onlineSessionLower = _selectedUser.value?.onlineSession,
                            originProvider = targetProvider
                        )
                        // A slower earlier request must not clobber a newer operator selection.
                        // The activity-scoped _selectedUser is shared across navigation, so a late
                        // response for an abandoned subscriber would otherwise resurrect it.
                        val stillSelected = _selectedUser.value
                        if (activeDetailRequestId.get() == requestId &&
                            (stillSelected == null || stillSelected.userIndex == userIndex || stillSelected.userID.equals(sub.username, ignoreCase = true))
                        ) {
                            _selectedUser.value = detail
                        }
                        if (activeDetailRequestId.get() == requestId) {
                            // Drop the top progress indicator immediately now that core subscriber info is displayed
                            _isRefreshingDetail.value = false
                            _isLoading.value = false
                        }

                        // Asynchronously enrich online session without blocking the screen
                        if (sessionDeferred != null) {
                            launch {
                                try {
                                    val liveSession = if (sub.username.equals(currentUserId, ignoreCase = true)) {
                                        sessionDeferred.await()
                                    } else {
                                        try {
                                            targetGateway.getSubscriberSession(sub.username)
                                        } catch (e: Exception) {
                                            if (e is kotlinx.coroutines.CancellationException) throw e
                                            null
                                        }
                                    }
                                    if (liveSession != null && activeDetailRequestId.get() == requestId) {
                                        val current = _selectedUser.value
                                        if (current != null &&
                                            (current.userIndex == userIndex || current.userID.equals(sub.username, ignoreCase = true)) &&
                                            (current.originProvider == null || current.originProvider == targetProvider)
                                        ) {
                                            _selectedUser.value = current.copy(
                                                onlineSessionTimeLower = liveSession.onlineSeconds
                                                    ?.let { com.example.ui.screens.SubscriberDisplayRules.formatOnlineDuration(it) },
                                                currentIPLower = liveSession.ip,
                                                onlineSessionLower = com.example.core.model.OnlineSession(
                                                    onlineStatusLower = if (liveSession.isOnline) "Online" else "Offline",
                                                    onlineSinceLower = liveSession.startedAt,
                                                    ipAddressLower = liveSession.ip
                                                )
                                            )
                                        }
                                    }
                                } catch (e: Exception) {
                                    if (e is kotlinx.coroutines.CancellationException) throw e
                                    Log.w("EarthlinkSearchVM", "Async session fetch skipped: ${e.message}")
                                }
                            }
                        }
                        if (targetProvider == com.example.core.model.SasProviders.ALAMIRY) {
                            launch {
                                try {
                                    val telemetry = targetGateway.getSubscriberTelemetry(sub.username)
                                    if (telemetry != null && activeDetailRequestId.get() == requestId) {
                                        _subscriberTelemetry.value = telemetry
                                    }
                                } catch (e: Exception) {
                                    if (e is kotlinx.coroutines.CancellationException) throw e
                                    Log.w("EarthlinkSearchVM", "Async telemetry fetch skipped: ${e.message}")
                                }
                            }
                        }
                        if (foundLocal != null) {
                            try {
                                if (targetProvider == com.example.core.model.SasProviders.EARTHLINK && detail.userIndex > 0) {
                                    // The identity guard is independent of the provider-scoped field
                                    // refresh: an ISP identity that was re-created after a departure
                                    // must not block the plan/type update below.
                                    try {
                                        localAccountRepository.bindIspIdentity(foundLocal.id, detail.userIndex)
                                    } catch (e: Exception) {
                                        if (e is kotlinx.coroutines.CancellationException) throw e
                                        Log.w("EarthlinkSearchVM", "ISP identity re-bind skipped: ${e.message}")
                                    }
                                    if (resolvedPkg != null && resolvedPkg != foundLocal.packageName) {
                                        localAccountRepository.saveAccount(foundLocal.copy(packageName = resolvedPkg))
                                    }
                                } else if (targetProvider == com.example.core.model.SasProviders.ALAMIRY) {
                                    localAccountRepository.saveAccount(foundLocal.copy(
                                        ispSubscriberId = sub.subscriberId,
                                        packageName = resolvedPkg ?: foundLocal.packageName
                                    ))
                                }
                            } catch (e: Exception) {
                                if (e is kotlinx.coroutines.CancellationException) throw e
                                Log.w("EarthlinkSearchVM", "ISP identity binding skipped: ${e.message}")
                            }
                        }
                    } else if (!transportFailed && activeDetailRequestId.get() == requestId) {
                        // The target provider authoritatively holds no live record for this subscriber.
                        // Keep the local container active and display stored local info without destroying the account.
                        val still = _selectedUser.value
                        if (still != null && (still.userIndex == userIndex || still.userID.equals(currentUserId, ignoreCase = true))) {
                            _selectedUser.value = still.copy(
                                packageNameLower = foundLocal?.packageName,
                                accountIndexLower = null,
                                accountStatusLower = if (foundLocal?.expiresAt != null) "Active" else null,
                                expirationDateLower = foundLocal?.expiresAt,
                                accountExpirationDateLower = foundLocal?.expiresAt,
                                activeDaysLeftLower = null,
                                originProvider = targetProvider
                            )
                        }
                    }
                } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e;
                    if (activeDetailRequestId.get() == requestId && _selectedUser.value == null) {
                        _error.value = e.message
                    }
                } finally {
                    if (activeDetailRequestId.get() == requestId) {
                        _isLoading.value = false
                        _isRefreshingDetail.value = false
                    }
                }
            } else {
                if (activeDetailRequestId.get() == requestId) {
                    _isLoading.value = false
                    _isRefreshingDetail.value = false
                }
            }
        }
        detailLoadJob = job
        return job
    }

    fun ensurePackagesLoaded(provider: String, forceRefresh: Boolean = false) {
        if (!forceRefresh && !_packagesByProvider.value[provider].isNullOrEmpty()) return
        loadPackagesForProvider(provider)
    }

    private fun loadPackages() {
        loadPackagesForProvider(_selectedProvider.value)
    }

    private fun loadPackagesForProvider(provider: String) {
        packageLoadJobs[provider]?.cancel()
        if (provider == com.example.core.model.SasProviders.ALAMIRY) {
            // Alamiry's credential is the SAMM API token, not the EarthLink one, so the EarthLink
            // credential guard below must not gate it: an Alamiry-only login still needs its real
            // plan list, otherwise the change-plan picker falls back to placeholder plans.
            if (prefs.getSammToken().isNullOrBlank()) {
                _packagesByProvider.value = _packagesByProvider.value + (provider to emptyList())
                if (_selectedProvider.value == provider) {
                    _packages.value = emptyList()
                }
                return
            }
            packageLoadJobs[provider] = viewModelScope.launch {
                val pkgs = runCatching {
                    sasGatewayRouter.getGateway(com.example.core.model.SasProviders.ALAMIRY).listPackages()
                }.getOrElse { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Log.e("EarthlinkSearchVM", "Failed to load Alamiry packages: ${e.message}")
                    emptyList()
                }
                _packagesByProvider.value = _packagesByProvider.value + (provider to pkgs)
                if (_selectedProvider.value == provider) {
                    _packages.value = pkgs
                }
            }
            return
        }

        val token = prefs.getAuthToken()
        val isDemo = prefs.getDemoMode()
        if (token.isNullOrEmpty() && !isDemo) {
            _packagesByProvider.value = _packagesByProvider.value + (provider to emptyList())
            if (_selectedProvider.value == provider) {
                _packages.value = emptyList()
            }
            return
        }

        packageLoadJobs[provider] = viewModelScope.launch {
            try {
                val pkgs = gateway.getPackages()
                _packagesByProvider.value = _packagesByProvider.value + (provider to pkgs)
                if (_selectedProvider.value == provider) {
                    _packages.value = pkgs
                }
            } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e;
                if (e.message?.contains("Session expired") == true) {
                    Log.w("EarthlinkSearchVM", "Session expired. Skipping packages load.")
                } else {
                    Log.e("EarthlinkSearchVM", "Failed to load packages options: ${e.message}")
                }
            }
            // If SAMM is also configured, pre-warm SAMM packages in the background so its
            // plansCache is primed and entering subscriber detail incurs zero first-visit lag.
            if (!prefs.getSammToken().isNullOrBlank()) {
                runCatching {
                    val sammPkgs = sasGatewayRouter.getGateway(com.example.core.model.SasProviders.ALAMIRY).listPackages()
                    _packagesByProvider.value = _packagesByProvider.value + (com.example.core.model.SasProviders.ALAMIRY to sammPkgs)
                }
            }
        }
    }

    /**
     * The currency label the target provider reports, or null when it reports none.
     * Display follows the provider; nothing here assumes a currency.
     */
    suspend fun getProviderCurrency(provider: String? = null): String? {
        val targetProvider = provider ?: _selectedProvider.value
        if (targetProvider != com.example.core.model.SasProviders.ALAMIRY) return null
        return withContext(Dispatchers.IO) {
            runCatching {
                sasGatewayRouter.getGateway(com.example.core.model.SasProviders.ALAMIRY).getCurrencyLabel()
            }.getOrNull()
        }
    }

    fun previewPackageCost(pkgIndex: Int, provider: String? = null) {
        _costPreview.value = null
        viewModelScope.launch {
            val targetProvider = (provider ?: _selectedProvider.value)
                ?.takeIf { com.example.core.model.SasProviders.isValid(it) }
                ?: com.example.core.model.SasProviders.EARTHLINK
            if (targetProvider == com.example.core.model.SasProviders.ALAMIRY) {
                val cached = _packagesByProvider.value[targetProvider]?.find { it.accountIndex == pkgIndex }?.price
                if (cached != null) {
                    if (_selectedProvider.value == targetProvider) _costPreview.value = cached
                } else {
                    try {
                        val pkgs = sasGatewayRouter.getGateway(com.example.core.model.SasProviders.ALAMIRY).listPackages()
                        _packagesByProvider.value = _packagesByProvider.value + (targetProvider to pkgs)
                        if (_selectedProvider.value == targetProvider) {
                            _costPreview.value = pkgs.find { it.accountIndex == pkgIndex }?.price
                        }
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        _error.value = "Failed package cost preview: ${e.message}"
                    }
                }
            } else {
                try {
                    val cost = gateway.getAccountCost(pkgIndex)
                    if (_selectedProvider.value == targetProvider) {
                        _costPreview.value = cost
                    }
                } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e;
                    _error.value = "Failed package cost preview: ${e.message}"
                }
            }
        }
    }

    private val inflightAccountLocks = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()
    private fun getAccountLock(accountId: String): kotlinx.coroutines.sync.Mutex =
        inflightAccountLocks.computeIfAbsent(accountId) { kotlinx.coroutines.sync.Mutex() }

    fun createTestUser(username: String, phone: String, fullName: String, pkgIndex: Int, intentId: String? = null): kotlinx.coroutines.Job {
        val lock = getAccountLock("${username}:TEST_USER")

        return viewModelScope.launch(Dispatchers.IO) {
            if (!lock.tryLock()) {
                Log.w("EarthlinkSearchVM", "Duplicate test user creation suppressed: account $username has an active inflight operation")
                _error.value = "Operation already in progress or awaiting verification."
                return@launch
            }
            val opIntentId = intentId ?: java.util.UUID.randomUUID().toString()
            val businessTxId = "tx_" + opIntentId

            try {
                _isActionLoading.value = true
                _error.value = null
                // Clear the previous attempt's success too - see createUserUsingDeposit.
                _actionSuccess.value = null

                val existingOp = localLedgerRepository.getPendingOperationByIntentId(opIntentId)
                if (existingOp != null && existingOp.status == "COMPLETED") {
                    _actionSuccess.value = "Test subscriber $username created successfully."
                    return@launch
                }

                val available = gateway.checkUsernameAvailable(username)
                if (!available) {
                    _error.value = "Username $username is already taken."
                    return@launch
                }

                localLedgerRepository.recordPendingOperation(
                    PendingExternalOperation(
                        businessTransactionId = businessTxId,
                        operationIntentId = opIntentId,
                        accountId = username,
                        operationType = "TEST_USER",
                        amountIqd = 0L,
                        payloadJson = "{\"username\":\"$username\",\"phone\":\"$phone\",\"fullName\":\"$fullName\",\"pkgIndex\":$pkgIndex,\"isTest\":true}",
                        status = "PENDING",
                        dispatchClaimCount = 0
                    )
                )

                val claimGranted = localLedgerRepository.claimDispatchAuthorization(businessTxId)
                if (!claimGranted) {
                    _error.value = "Operation is already processing or awaiting verification."
                    return@launch
                }

                val generatedPassword = gateway.createTestUser(username, phone, fullName, pkgIndex)
                if (generatedPassword != null) {
                    localLedgerRepository.resolvePendingOperationVerifiedSuccess(businessTxId, "[TEST_USER]")
                    _actionSuccess.value = "Test subscriber $username created successfully.\nPassword: $generatedPassword"
                    audit.logAction("CREATE_TEST_USER", "USER", username, "Created test user successfully")
                } else {
                    localLedgerRepository.resolvePendingOperationVerifiedFailure(businessTxId, "Test user creation failed")
                    _error.value = "Test user creation failed."
                }
            } catch (e: EarthlinkBusinessException) {
                localLedgerRepository.resolvePendingOperationVerifiedFailure(businessTxId, e.errorMessage)
                _error.value = e.errorMessage
            } catch (e: EarthlinkAuthException) {
                localLedgerRepository.resolvePendingOperationVerifiedFailure(businessTxId, "Auth failed: ${e.message}")
                _error.value = "Session expired. Please log in again."
            } catch (e: EarthlinkTransportException) {
                localLedgerRepository.resolvePendingOperationInconclusive(businessTxId, "Transport uncertainty: ${e.message}")
                _error.value = "Network uncertain. Operation stored for verification."
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                localLedgerRepository.resolvePendingOperationInconclusive(businessTxId, "Unexpected error: ${e.message}")
                _error.value = "Operation pending verification."
            } finally {
                _isActionLoading.value = false
                lock.unlock()
            }
        }
    }

    fun createUserUsingDeposit(username: String, phone: String, fullName: String, pkgIndex: Int, depositPass: String, intentId: String? = null): kotlinx.coroutines.Job {
        val targetProvider = _selectedProvider.value?.takeIf { com.example.core.model.SasProviders.isValid(it) }
            ?: com.example.core.model.SasProviders.EARTHLINK
        val lock = getAccountLock("${username}:ACTIVATION")

        return viewModelScope.launch(Dispatchers.IO) {
            if (!lock.tryLock()) {
                Log.w("EarthlinkSearchVM", "Duplicate activation suppressed: account $username has an active inflight operation")
                _error.value = "Operation already in progress or awaiting verification."
                return@launch
            }
            val opIntentId = intentId ?: java.util.UUID.randomUUID().toString()
            val businessTxId = "tx_" + opIntentId

            try {
                _isActionLoading.value = true
                _error.value = null
                // Clear the previous attempt's success too. This ViewModel is Activity-scoped and
                // shared by every destination, so a stale success banner (which carries the live
                // subscriber password) would otherwise sit next to this attempt's error banner.
                _actionSuccess.value = null

                val existingOp = localLedgerRepository.getPendingOperationByIntentId(opIntentId)
                if (existingOp != null && existingOp.status == "COMPLETED") {
                    _actionSuccess.value = "Paid subscriber $username created successfully."
                    return@launch
                }

                val isSamm = targetProvider == com.example.core.model.SasProviders.ALAMIRY
                val sammGateway = if (isSamm) sasGatewayRouter.getGateway(targetProvider) else null

                val available = if (isSamm) {
                    try {
                        val existingSub = sammGateway!!.getSubscriber(username)
                        existingSub == null
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        _error.value = "Failed to verify username availability on SAMM: ${e.message}"
                        return@launch
                    }
                } else {
                    gateway.checkUsernameAvailable(username)
                }

                if (!available) {
                    _error.value = "Username $username is already taken."
                    return@launch
                }

                val cost = if (isSamm) {
                    val cachedCost = _packagesByProvider.value[com.example.core.model.SasProviders.ALAMIRY]
                        ?.find { it.accountIndex == pkgIndex }?.price
                    val authoritativeCost = cachedCost ?: try {
                        val sammPkgs = sammGateway!!.listPackages()
                        _packagesByProvider.value = _packagesByProvider.value + (com.example.core.model.SasProviders.ALAMIRY to sammPkgs)
                        sammPkgs.find { it.accountIndex == pkgIndex }?.price
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        null
                    }
                    if (authoritativeCost == null) {
                        _error.value = "Failed to determine package cost for SAMM plan. Operation aborted."
                        return@launch
                    }
                    authoritativeCost
                } else {
                    try {
                        gateway.getAccountCost(pkgIndex)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: EarthlinkGatewayException) {
                        _error.value = "Failed to determine package cost: ${e.message ?: "API error"}. Operation aborted."
                        return@launch
                    } catch (e: Exception) {
                        _error.value = "Failed to determine package cost: ${e.message ?: "error"}. Operation aborted."
                        return@launch
                    }
                }

                if (!cost.isFinite() || cost <= 0.0 || cost % 1.0 != 0.0 || cost % 250.0 != 0.0) {
                    _error.value = "Failed to determine a valid IQD package cost. Operation aborted."
                    return@launch
                }
                val exactAmountIqd = cost.toLong()

                val existingPayload = existingOp?.payloadJson?.let {
                    try { org.json.JSONObject(it) } catch (_: Exception) { null }
                }
                val activationLocalAccountId = existingPayload?.optString("localAccountId")?.trim()?.takeIf { it.isNotBlank() }
                    ?: java.util.UUID.randomUUID().toString()

                val payloadJson = org.json.JSONObject().apply {
                    put("username", username)
                    put("phone", phone)
                    put("fullName", fullName)
                    put("pkgIndex", pkgIndex)
                    put("localAccountId", activationLocalAccountId)
                    put("operationProvider", targetProvider)
                }.toString()

                localLedgerRepository.recordPendingOperation(
                    PendingExternalOperation(
                        businessTransactionId = businessTxId,
                        operationIntentId = opIntentId,
                        accountId = username,
                        operationType = "ACTIVATION",
                        amountIqd = exactAmountIqd,
                        payloadJson = payloadJson,
                        status = "PENDING",
                        dispatchClaimCount = 0,
                        operationProvider = targetProvider
                    )
                )

                val claimGranted = localLedgerRepository.claimDispatchAuthorization(businessTxId)
                if (!claimGranted) {
                    _error.value = "Operation is already processing or awaiting verification."
                    return@launch
                }

                val parts = fullName.trim().split("\\s+".toRegex(), limit = 2)
                val firstName = parts.getOrNull(0) ?: fullName
                val lastName = parts.getOrNull(1) ?: ""
                val dispatchGateway = sammGateway ?: sasGatewayRouter.getGateway(targetProvider)
                val opResult = dispatchGateway.createSubscriber(
                    username = username,
                    planId = pkgIndex.toString(),
                    password = depositPass,
                    firstName = firstName,
                    lastName = lastName,
                    phone = phone
                )

                if (opResult is com.example.core.network.SasOperationResult.Applied) {
                    val generatedPassword = if (targetProvider == com.example.core.model.SasProviders.EARTHLINK) {
                        opResult.evidence ?: depositPass
                    } else {
                        depositPass
                    }
                    localLedgerRepository.resolvePendingOperationVerifiedSuccess(businessTxId, "[VERIFIED ACTIVATION]")
                    _actionSuccess.value = "Paid subscriber $username created successfully.\nPassword: $generatedPassword"
                    audit.logAction("CREATE_PAID_USER", "USER", username, "Created subscriber using reseller deposit")
                } else if (opResult is com.example.core.network.SasOperationResult.Rejected) {
                    localLedgerRepository.resolvePendingOperationVerifiedFailure(businessTxId, opResult.reason)
                    _error.value = opResult.reason
                } else if (opResult is com.example.core.network.SasOperationResult.Inconclusive) {
                    localLedgerRepository.resolvePendingOperationInconclusive(businessTxId, opResult.reason)
                    _error.value = "Subscriber created on gateway with missing ID payload. Operation stored for verification."
                } else {
                    localLedgerRepository.resolvePendingOperationVerifiedFailure(businessTxId, "Subscriber creation failed")
                    _error.value = "Subscriber creation failed."
                }
            } catch (e: com.example.core.network.SasInconclusiveException) {
                localLedgerRepository.resolvePendingOperationInconclusive(businessTxId, e.message ?: "Inconclusive outcome")
                _error.value = "Subscriber created on gateway with missing ID payload. Operation stored for verification."
            } catch (e: EarthlinkInconclusiveException) {
                localLedgerRepository.resolvePendingOperationInconclusive(businessTxId, e.message)
                _error.value = "Subscriber created on gateway with missing ID payload. Operation stored for verification."
            } catch (e: com.example.core.network.SasBusinessException) {
                localLedgerRepository.resolvePendingOperationVerifiedFailure(businessTxId, e.errorMessage)
                _error.value = e.errorMessage
            } catch (e: EarthlinkBusinessException) {
                localLedgerRepository.resolvePendingOperationVerifiedFailure(businessTxId, e.errorMessage)
                _error.value = e.errorMessage
            } catch (e: com.example.core.network.SasAuthException) {
                localLedgerRepository.resolvePendingOperationVerifiedFailure(businessTxId, "Auth failed: ${e.message ?: "Auth failed"}")
                _error.value = "Session expired. Please log in again."
            } catch (e: EarthlinkAuthException) {
                localLedgerRepository.resolvePendingOperationVerifiedFailure(businessTxId, "Auth failed: ${e.message}")
                _error.value = "Session expired. Please log in again."
            } catch (e: com.example.core.network.SasTransportException) {
                localLedgerRepository.resolvePendingOperationInconclusive(businessTxId, "Transport uncertainty: ${e.message ?: "Transport error"}")
                _error.value = "Network uncertain. Operation stored for verification."
            } catch (e: EarthlinkTransportException) {
                localLedgerRepository.resolvePendingOperationInconclusive(businessTxId, "Transport uncertainty: ${e.message}")
                _error.value = "Network uncertain. Operation stored for verification."
            } catch (e: com.example.core.network.SasUnsupportedOperationException) {
                localLedgerRepository.resolvePendingOperationVerifiedFailure(businessTxId, "Unsupported: ${e.message ?: "Unsupported"}")
                _error.value = e.message ?: "Unsupported operation"
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                localLedgerRepository.resolvePendingOperationInconclusive(businessTxId, "Unexpected error: ${e.message ?: "Unknown error"}")
                _error.value = "Operation pending verification."
            } finally {
                _isActionLoading.value = false
                lock.unlock()
            }
        }
    }

    fun recordPayment(
        account: LocalAccount,
        amount: Double,
        note: String? = null,
        idempotencyKey: String? = null,
        onSuccess: (() -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ): kotlinx.coroutines.Job = viewModelScope.launch(Dispatchers.IO) {
        try {
            val noteVal = note?.trim() ?: ""
            val baseNote = if (account.debtIqd > 0) "[PAYMENT]" else "[DEPOSIT]"
            val payNote = if (noteVal.isNotBlank()) "$baseNote $noteVal" else null

            localLedgerRepository.recordAccountPayment(
                account = account,
                amount = amount,
                note = payNote,
                idempotencyKey = idempotencyKey
            )
            syncRepo?.requestSync(com.example.domain.repository.SyncReason.USER_ACTION)
            try {
                audit.logAction(
                    action = "DEPOSIT_PAYMENT",
                    entityType = "USER",
                    entityId = account.earthlinkUsername ?: account.id,
                    summary = "Recorded payment amount $amount. Note: $payNote"
                )
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
            }
            withContext(Dispatchers.Main) {
                onSuccess?.invoke()
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e("EarthlinkSearchVM", "Failed to add deposit/payment", e)
            withContext(Dispatchers.Main) {
                onError?.invoke(e.localizedMessage ?: e.message ?: "Unknown error")
            }
        }
    }

    fun recordDebt(
        account: LocalAccount,
        amount: Double,
        note: String? = null,
        idempotencyKey: String? = null,
        onSuccess: (() -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ): kotlinx.coroutines.Job = viewModelScope.launch(Dispatchers.IO) {
        try {
            val noteVal = note?.trim() ?: ""
            val debtNote = if (noteVal.isNotBlank()) "[DEBT] $noteVal" else null

            localLedgerRepository.recordAccountDebt(
                account = account,
                amount = amount,
                note = debtNote,
                idempotencyKey = idempotencyKey
            )
            syncRepo?.requestSync(com.example.domain.repository.SyncReason.USER_ACTION)
            try {
                audit.logAction(
                    action = "ADD_DEBT",
                    entityType = "USER",
                    entityId = account.earthlinkUsername ?: account.id,
                    summary = "Added debt amount $amount. Note: $debtNote"
                )
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
            }
            withContext(Dispatchers.Main) {
                onSuccess?.invoke()
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e("EarthlinkSearchVM", "Failed to add debt", e)
            withContext(Dispatchers.Main) {
                onError?.invoke(e.localizedMessage ?: e.message ?: "Unknown error")
            }
        }
    }

    fun saveCustomerNote(account: LocalAccount, note: String): kotlinx.coroutines.Job =
        viewModelScope.launch(Dispatchers.IO) {
            val updated = account.copy(
                note = note,
                updatedAt = System.currentTimeMillis()
            )
            localAccountRepository.saveAccount(updated)
        }

    fun saveCustomNanoIp(account: LocalAccount, nanoIp: String?): kotlinx.coroutines.Job =
        viewModelScope.launch(Dispatchers.IO) {
            val updated = account.copy(
                nanoIp = nanoIp?.trim()?.ifEmpty { null },
                updatedAt = System.currentTimeMillis()
            )
            localAccountRepository.saveAccount(updated)
        }

    fun refillUserDeposit(
        userId: String,
        depositPass: String? = null,
        price: Double? = null,
        note: String? = null,
        intentId: String? = null,
        isWasil: Boolean = false,
        account: LocalAccount? = null,
        onSuccessCallback: (suspend (String) -> Unit)? = null
    ): kotlinx.coroutines.Job = refillUser(userId, depositPass, price, note, intentId, isWasil, account, onSuccessCallback)

    fun refillUser(
        userId: String,
        depositPass: String? = null,
        price: Double? = null,
        note: String? = null,
        intentId: String? = null,
        isWasil: Boolean = false,
        account: LocalAccount? = null,
        onSuccessCallback: (suspend (String) -> Unit)? = null
    ): kotlinx.coroutines.Job {
        val targetProvider = account?.operationProvider ?: _selectedProvider.value
        val lock = getAccountLock("${userId}:REFILL")

        return viewModelScope.launch(Dispatchers.IO) {
            if (targetProvider == com.example.core.model.SasProviders.ALAMIRY) {
                _error.value = "Refill is not supported for ALAMIRY provider."
                return@launch
            }
            if (!lock.tryLock()) {
                Log.w("EarthlinkSearchVM", "Duplicate financial operation suppressed: account $userId has an active inflight operation")
                _error.value = "Operation already in progress or awaiting verification."
                return@launch
            }
            val opIntentId = intentId ?: java.util.UUID.randomUUID().toString()
            val businessTxId = "charge_" + opIntentId
            val finalNote = note ?: ""

            try {
                _isActionLoading.value = true
                _error.value = null

                val existingOp = localLedgerRepository.getPendingOperationByIntentId(opIntentId)
                if (existingOp != null && existingOp.status == "COMPLETED") {
                    _actionSuccess.value = if (prefs.getLanguage() == "ar") {
                        "تم تجديد اشتراك المشترك $userId بنجاح."
                    } else {
                        "Subscriber $userId was renewed successfully."
                    }
                    return@launch
                }

                val resolvedPass = if (!depositPass.isNullOrBlank()) depositPass else prefs.getDepositPassword()
                if (resolvedPass.isNullOrBlank()) {
                    _error.value = if (prefs.getLanguage() == "ar") {
                        "الرجاء ضبط كلمة مرور الصندوق في الإعدادات أولاً!"
                    } else {
                        "Please set your deposit password in settings first!"
                    }
                    return@launch
                }

                val authoritativePrice = price
                if (authoritativePrice == null || !authoritativePrice.isFinite() || authoritativePrice <= 0.0 ||
                    authoritativePrice % 1.0 != 0.0 || authoritativePrice % 250.0 != 0.0) {
                    _error.value = "Invalid, non-authoritative, or missing package price. Operation aborted."
                    return@launch
                }
                val exactAmountIqd = authoritativePrice.toLong()

                val selectedIndex = _selectedUser.value?.userIndex?.takeIf { it > 0 }
                val effectiveAcc = if (account != null) {
                    val existing = localAccountRepository.getAccountByIdOneShot(account.id)?.takeIf { !it.isHistoryOnlySubscriber }
                    if (existing != null) {
                        if (selectedIndex != null && existing.ispUserIndex != null && existing.ispUserIndex != selectedIndex) {
                            _error.value = "Local account identity is conflicting with selected subscriber. Operation aborted."
                            return@launch
                        }
                        existing
                    } else if (selectedIndex != null && account.ispUserIndex != null && account.ispUserIndex != selectedIndex) {
                        _error.value = "Local account identity is conflicting with selected subscriber. Operation aborted."
                        return@launch
                    } else {
                        val toSave = if (selectedIndex != null && account.ispUserIndex == null) {
                            account.copy(currentPriceIqd = exactAmountIqd.toDouble(), ispUserIndex = selectedIndex)
                        } else {
                            account.copy(currentPriceIqd = exactAmountIqd.toDouble())
                        }
                        localAccountRepository.saveAccount(toSave)
                    }
                } else {
                    val matches = localAccountRepository.findActiveAccountsBySubscriberIdentity(selectedIndex, userId, com.example.core.model.SasProviders.EARTHLINK)
                    when {
                        matches.size > 1 -> {
                            _error.value = "Multiple local accounts found for subscriber. Operation aborted to prevent ambiguous financial assignment."
                            return@launch
                        }
                        matches.size == 1 -> matches.single()
                        else -> {
                            val snapshotUser = _selectedUser.value?.takeIf { it.userID.equals(userId, ignoreCase = true) }
                            val snapshotListItem = _usersList.value.find { it.userID.equals(userId, ignoreCase = true) }
                            val displayName = snapshotUser?.customerFullName
                                ?: snapshotListItem?.customerName
                                ?: userId
                            val phone = snapshotUser?.mobileNumber ?: snapshotListItem?.mobileNumber
                            val pkgName = snapshotUser?.packageName ?: snapshotListItem?.packageName ?: "Default"
                            val resolvedId = if (localAccountRepository.getAccountByIdOneShot(userId) == null) {
                                userId
                            } else {
                                java.util.UUID.randomUUID().toString()
                            }
                            val newAcc = LocalAccount(
                                id = resolvedId,
                                earthlinkUsername = userId,
                                displayName = displayName.ifBlank { userId },
                                phone1 = phone,
                                packageName = pkgName,
                                currentPriceIqd = exactAmountIqd.toDouble(),
                                debtIqd = 0.0,
                                ispUserIndex = selectedIndex
                            )
                            localAccountRepository.saveAccount(newAcc)
                            newAcc
                        }
                    }
                }

                if (effectiveAcc.operationProvider == com.example.core.model.SasProviders.ALAMIRY) {
                    _error.value = "Refill is not supported for ALAMIRY provider."
                    return@launch
                }

                val payloadJson = org.json.JSONObject().apply {
                    put("userId", userId)
                    put("localAccountId", effectiveAcc.id)
                    put("price", authoritativePrice)
                    put("note", finalNote)
                    put("isWasil", isWasil)
                }.toString()

                localLedgerRepository.recordPendingOperation(
                    PendingExternalOperation(
                        businessTransactionId = businessTxId,
                        operationIntentId = opIntentId,
                        accountId = userId,
                        operationType = "REFILL",
                        amountIqd = exactAmountIqd,
                        payloadJson = payloadJson,
                        status = "PENDING",
                        dispatchClaimCount = 0
                    )
                )

                val claimGranted = localLedgerRepository.claimDispatchAuthorization(businessTxId)
                if (!claimGranted) {
                    _error.value = "Operation is already processing or awaiting verification."
                    return@launch
                }

                val success = gateway.refillUserDeposit(userId, resolvedPass)
                if (success) {
                    try {
                        val chargeNote = finalNote.trim().ifEmpty { null }
                        localLedgerRepository.resolvePendingOperationVerifiedSuccess(businessTxId, chargeNote)

                        try {
                            val chargeNoteToUse = finalNote.trim()
                            val payNoteToUse = if (isWasil) finalNote.trim() else null
                            localLedgerRepository.recordAccountRenewal(
                                account = effectiveAcc,
                                newPriceIqd = exactAmountIqd.toDouble(),
                                chargeNote = chargeNoteToUse,
                                payNote = payNoteToUse,
                                idempotencyKey = businessTxId
                            )
                            // Reuse the identity captured BEFORE the gateway suspend. Re-reading
                            // _selectedUser here would pick up whichever subscriber the operator
                            // navigated to while the HTTP call was in flight and would bind this
                            // account to a foreign ISP identity.
                            val confirmedUserIndex = selectedIndex
                            if (confirmedUserIndex != null) {
                                try {
                                    localAccountRepository.bindIspIdentity(effectiveAcc.id, confirmedUserIndex)
                                } catch (e: Exception) {
                                    if (e is kotlinx.coroutines.CancellationException) throw e
                                    Log.w("EarthlinkSearchVM", "ISP identity binding on refill skipped: ${e.message}")
                                }
                            }
                            syncRepo?.requestSync(com.example.domain.repository.SyncReason.USER_ACTION)
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            Log.e("EarthlinkSearchVM", "Failed to add ledger entry", e)
                            try {
                                audit.logAction(
                                    action = "RECONCILIATION_REQUIRED",
                                    entityType = "USER",
                                    entityId = userId,
                                    summary = "Refill succeeded on API, but local ledger persistence failed: ${e.message}"
                                )
                            } catch (ex: Exception) { if (ex is kotlinx.coroutines.CancellationException) throw ex }
                        }

                        onSuccessCallback?.invoke(businessTxId)

                        _actionSuccess.value = if (prefs.getLanguage() == "ar") {
                            "تم تجديد اشتراك المشترك $userId بنجاح."
                        } else {
                            "Subscriber $userId was renewed successfully."
                        }
                        
                        val sdf = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                        val dateStr = sdf.format(java.util.Date())
                        val noteText = if (finalNote.isNotBlank()) {
                            "تجديد اشتراك بسعر $authoritativePrice - $finalNote"
                        } else {
                            "تجديد اشتراك بسعر $authoritativePrice"
                        }
                        
                        val currentBalance = try { gateway.getBalance() } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; 0.0 }
                        
                        val statementItem = com.example.core.model.AccountStatementItem(
                            occurredAt = dateStr,
                            operation = "RENEW_SUBSCRIBER",
                            depositAmount = 0.0,
                            withdrawalAmount = authoritativePrice,
                            balanceAfter = currentBalance,
                            note = noteText
                        )

                        audit.logAction(
                            action = "REFILL_USER",
                            entityType = "USER",
                            entityId = userId,
                            summary = "Renewed subscription at price $authoritativePrice. Note: $finalNote"
                        )
                        _selectedUser.value?.userIndex?.let { loadUserDetail(it, _selectedUser.value?.userID) }
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        android.util.Log.e("EarthlinkSearchViewModel", "Failed to execute atomic post-call materialization after renewal", e)
                        _error.value = if (prefs.getLanguage() == "ar") {
                            "تم تجديد الاشتراك ولكن فشل تسجيل القيد المحلي. العملية محفوظة للتحقق."
                        } else {
                            "Renewal succeeded on server but local record confirmation is pending verification."
                        }
                    }
                } else {
                    localLedgerRepository.resolvePendingOperationVerifiedFailure(businessTxId, "Refill action failed on server")
                    _error.value = "Refill action failed."
                }
            } catch (e: EarthlinkBusinessException) {
                localLedgerRepository.resolvePendingOperationVerifiedFailure(businessTxId, e.errorMessage)
                _error.value = e.errorMessage
            } catch (e: EarthlinkAuthException) {
                localLedgerRepository.resolvePendingOperationVerifiedFailure(businessTxId, "Auth failed: ${e.message}")
                _error.value = "Session expired. Please log in again."
            } catch (e: EarthlinkTransportException) {
                localLedgerRepository.resolvePendingOperationInconclusive(businessTxId, "Transport uncertainty: ${e.message}")
                _error.value = if (prefs.getLanguage() == "ar") {
                    "فشل الاتصال بالشبكة: تعذر تجديد الاشتراك على خوادم إيرثلنك. تم حفظ العملية للتحقق."
                } else {
                    "Network connection uncertain: Renewal stored for verification."
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                localLedgerRepository.resolvePendingOperationInconclusive(businessTxId, "Unexpected error: ${e.message}")
                _error.value = if (prefs.getLanguage() == "ar") {
                    "فشل الاتصال بالشبكة: تعذر تجديد الاشتراك على خوادم إيرثلنك. تم حفظ العملية للتحقق."
                } else {
                    "Operation pending verification."
                }
            } finally {
                _isActionLoading.value = false
                lock.unlock()
            }
        }
    }

    fun extendUser(
        userIndex: Int,
        userId: String,
        intentId: String? = null,
        days: Int = DEFAULT_EXTEND_DAYS,
        explicitProvider: String? = null
    ): kotlinx.coroutines.Job {
        val lock = getAccountLock("${userId}:EXTEND")

        return viewModelScope.launch(Dispatchers.IO) {
            if (isSyntheticLocalIspIdentity(userIndex, userId)) {
                _error.value = "Action unavailable for local-only account."
                return@launch
            }
            if (!lock.tryLock()) {
                Log.w("EarthlinkSearchVM", "Duplicate extension suppressed: account $userId has an active inflight operation")
                _error.value = "Operation already in progress or awaiting verification."
                return@launch
            }
            val opIntentId = intentId ?: java.util.UUID.randomUUID().toString()
            val businessTxId = "tx_" + opIntentId

            try {
                _isActionLoading.value = true
                _error.value = null

                val existingOp = localLedgerRepository.getPendingOperationByIntentId(opIntentId)
                if (existingOp != null && existingOp.status == "COMPLETED") {
                    _actionSuccess.value = "Subscription for $userId extended successfully."
                    return@launch
                }

                val preferredFallback = explicitProvider
                    ?: _selectedUser.value?.takeIf { it.userID.equals(userId, ignoreCase = true) }?.originProvider
                    ?: _selectedProvider.value
                val account = withContext(Dispatchers.IO) {
                    localAccountRepository.findActiveAccountByUsernameOrIdPreferringProviderOneShot(userId, preferredFallback)
                        ?: localAccountRepository.findAccountByUsernameOrIdOneShot(userId)
                }
                val accountProvider = account?.operationProvider ?: preferredFallback

                localLedgerRepository.recordPendingOperation(
                    PendingExternalOperation(
                        businessTransactionId = businessTxId,
                        operationIntentId = opIntentId,
                        accountId = userId,
                        operationType = "EXTEND",
                        amountIqd = 0L,
                        payloadJson = "{\"userIndex\":$userIndex,\"userId\":\"$userId\"}",
                        status = "PENDING",
                        dispatchClaimCount = 0,
                        operationProvider = accountProvider
                    )
                )

                val claimGranted = localLedgerRepository.claimDispatchAuthorization(businessTxId)
                if (!claimGranted) {
                    _error.value = "Operation is already processing or awaiting verification."
                    return@launch
                }

                val success = if (accountProvider == com.example.core.model.SasProviders.EARTHLINK) {
                    // EarthLink renewal is deposit-authorized and lives outside the SAS seam
                    // (EarthlinkSasGatewayAdapter.renewSubscriber fails closed by contract). It
                    // also has its own duration, so it takes no day count.
                    gateway.extendUser(userIndex)
                } else {
                    // SAMM's /renew applies the PLAN's duration (a month) and accepts no day
                    // count, so it cannot satisfy "give them N days". extendSubscriberByDays
                    // sets the absolute expiry instead. The username is what identifies the
                    // subscriber: the account's stored provider id belongs to whichever ISP it
                    // last used, which is not necessarily this one.
                    val targetGateway = sasGatewayRouter.getGateway(accountProvider)
                    targetGateway.extendSubscriberByDays(userId, days).isApplied
                }
                if (success) {
                    localLedgerRepository.resolvePendingOperationVerifiedSuccess(businessTxId, "[EXTEND]")
                    _actionSuccess.value = "Subscription for $userId extended successfully."
                    audit.logAction("EXTEND_USER", "USER", userId, "Extended subscriber duration")
                    loadUserDetail(userIndex, _selectedUser.value?.userID ?: userId, explicitProvider = accountProvider)
                } else {
                    // Surface the real reason. A generic "Extension failed" is undiagnosable in the
                    // field and turns an intermittent provider error into guesswork.
                    val reason = "the provider did not confirm the change"
                    localLedgerRepository.resolvePendingOperationVerifiedFailure(businessTxId, reason)
                    _error.value = if (prefs.getLanguage() == "ar") {
                        "فشل التمديد: $reason"
                    } else {
                        "Extension failed: $reason"
                    }
                }
            } catch (e: EarthlinkBusinessException) {
                localLedgerRepository.resolvePendingOperationVerifiedFailure(businessTxId, e.errorMessage)
                _error.value = e.errorMessage
            } catch (e: com.example.core.network.SasBusinessException) {
                localLedgerRepository.resolvePendingOperationVerifiedFailure(businessTxId, e.errorMessage)
                _error.value = e.errorMessage
            } catch (e: EarthlinkAuthException) {
                localLedgerRepository.resolvePendingOperationVerifiedFailure(businessTxId, "Auth failed: ${e.message}")
                _error.value = "Session expired. Please log in again."
            } catch (e: com.example.core.network.SasAuthException) {
                localLedgerRepository.resolvePendingOperationVerifiedFailure(businessTxId, "Auth failed: ${e.message}")
                _error.value = "Session expired. Please log in again."
            } catch (e: EarthlinkTransportException) {
                localLedgerRepository.resolvePendingOperationInconclusive(businessTxId, "Transport uncertainty: ${e.message}")
                _error.value = if (prefs.getLanguage() == "ar") {
                    "فشل الاتصال بالشبكة: تعذر تمديد الاشتراك على خوادم إيرثلنك. تم حفظ العملية للتحقق."
                } else {
                    "Network connection uncertain: Extension stored for verification."
                }
            } catch (e: com.example.core.network.SasTransportException) {
                localLedgerRepository.resolvePendingOperationInconclusive(businessTxId, "Transport uncertainty: ${e.message}")
                _error.value = if (prefs.getLanguage() == "ar") {
                    "فشل الاتصال بالشبكة: تعذر تمديد الاشتراك. تم حفظ العملية للتحقق."
                } else {
                    "Network connection uncertain: Extension stored for verification."
                }
            } catch (e: EarthlinkInconclusiveException) {
                localLedgerRepository.resolvePendingOperationInconclusive(businessTxId, "Inconclusive error: ${e.message}")
                _error.value = if (prefs.getLanguage() == "ar") {
                    "فشل الاتصال بالشبكة: تعذر تمديد الاشتراك. تم حفظ العملية للتحقق."
                } else {
                    "Network connection uncertain: Extension stored for verification."
                }
            } catch (e: com.example.core.network.SasInconclusiveException) {
                localLedgerRepository.resolvePendingOperationInconclusive(businessTxId, "Inconclusive error: ${e.message}")
                _error.value = if (prefs.getLanguage() == "ar") {
                    "فشل الاتصال بالشبكة: تعذر تمديد الاشتراك. تم حفظ العملية للتحقق."
                } else {
                    "Network connection uncertain: Extension stored for verification."
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                localLedgerRepository.resolvePendingOperationInconclusive(businessTxId, "Unexpected error: ${e.message}")
                _error.value = if (prefs.getLanguage() == "ar") {
                    "فشل الاتصال بالشبكة: تعذر تمديد الاشتراك على خوادم إيرثلنك. تم حفظ العملية للتحقق."
                } else {
                    "Operation pending verification."
                }
            } finally {
                _isActionLoading.value = false
                lock.unlock()
            }
        }
    }

    fun resetSammMac(
        userIndex: Int,
        userId: String,
        explicitProvider: String? = null
    ): kotlinx.coroutines.Job = executeSammQuickAction(
        actionKey = "RESET_MAC",
        auditAction = "SAMM_RESET_MAC",
        userIndex = userIndex,
        userId = userId,
        explicitProvider = explicitProvider,
        successAr = "تم تصفير الماك أدرس للمشترك $userId بنجاح.",
        successEn = "MAC address reset successfully for $userId.",
        failPrefixAr = "فشل تصفير الماك",
        failPrefixEn = "MAC reset failed"
    ) { gw, username -> gw.resetSubscriberMac(username) }

    fun disconnectSammSession(
        userIndex: Int,
        userId: String,
        explicitProvider: String? = null
    ): kotlinx.coroutines.Job = executeSammQuickAction(
        actionKey = "DISCONNECT",
        auditAction = "SAMM_DISCONNECT_SESSION",
        userIndex = userIndex,
        userId = userId,
        explicitProvider = explicitProvider,
        successAr = "تم إرسال أمر فصل الجلسة للمشترك $userId.",
        successEn = "Session disconnect request sent for $userId.",
        failPrefixAr = "فشل فصل الجلسة",
        failPrefixEn = "Session disconnect failed"
    ) { gw, username -> gw.disconnectSubscriberSession(username) }

    fun reconnectSammSession(
        userIndex: Int,
        userId: String,
        explicitProvider: String? = null
    ): kotlinx.coroutines.Job = executeSammQuickAction(
        actionKey = "RECONNECT",
        auditAction = "SAMM_RECONNECT_SESSION",
        userIndex = userIndex,
        userId = userId,
        explicitProvider = explicitProvider,
        successAr = "تم إرسال أمر تحديث السرعة وإعادة الربط للمشترك $userId.",
        successEn = "Speed refresh / reconnect request sent for $userId.",
        failPrefixAr = "فشل تحديث السرعة",
        failPrefixEn = "Session reconnect failed"
    ) { gw, username -> gw.reconnectSubscriberSession(username) }

    private fun executeSammQuickAction(
        actionKey: String,
        auditAction: String,
        userIndex: Int,
        userId: String,
        explicitProvider: String?,
        successAr: String,
        successEn: String,
        failPrefixAr: String,
        failPrefixEn: String,
        call: suspend (com.example.core.network.SasGateway, String) -> com.example.core.network.SasOperationResult
    ): kotlinx.coroutines.Job {
        val lock = getAccountLock("${userId}:$actionKey")
        return viewModelScope.launch(Dispatchers.IO) {
            if (isSyntheticLocalIspIdentity(userIndex, userId)) {
                _error.value = "Action unavailable for local-only account."
                return@launch
            }
            if (!lock.tryLock()) {
                _error.value = "Operation already in progress."
                return@launch
            }
            val targetProvider = explicitProvider
                ?: _selectedUser.value?.takeIf { it.userID.equals(userId, ignoreCase = true) }?.originProvider
                ?: com.example.core.model.SasProviders.ALAMIRY
            try {
                _isActionLoading.value = true
                _error.value = null
                val gw = sasGatewayRouter.getGateway(targetProvider)
                when (val result = call(gw, userId)) {
                    is com.example.core.network.SasOperationResult.Applied,
                    is com.example.core.network.SasOperationResult.Queued -> {
                        _actionSuccess.value = if (prefs.getLanguage() == "ar") successAr else successEn
                        audit.logAction(auditAction, "USER", userId, successEn)
                        loadUserDetail(userIndex, _selectedUser.value?.userID ?: userId, explicitProvider = targetProvider)
                    }
                    is com.example.core.network.SasOperationResult.Rejected -> {
                        _error.value = if (prefs.getLanguage() == "ar") "$failPrefixAr: ${result.reason}" else "$failPrefixEn: ${result.reason}"
                    }
                    is com.example.core.network.SasOperationResult.Unsupported -> {
                        _error.value = if (prefs.getLanguage() == "ar") "$failPrefixAr: غير مدعوم" else "$failPrefixEn: ${result.reason}"
                    }
                    is com.example.core.network.SasOperationResult.Inconclusive -> {
                        _error.value = if (prefs.getLanguage() == "ar") "$failPrefixAr: ${result.reason}" else "$failPrefixEn: ${result.reason}"
                    }
                }
            } catch (e: com.example.core.network.SasGatewayException) {
                _error.value = if (prefs.getLanguage() == "ar") "$failPrefixAr: ${e.message}" else "$failPrefixEn: ${e.message}"
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _error.value = if (prefs.getLanguage() == "ar") "$failPrefixAr: ${e.message}" else "$failPrefixEn: ${e.message}"
            } finally {
                _isActionLoading.value = false
                lock.unlock()
            }
        }
    }

    fun resolvePendingOperation(
        businessTransactionId: String,
        baselineExpirationDate: String? = null,
        onResolved: ((PendingOperationResolution) -> Unit)? = null
    ): kotlinx.coroutines.Job {
        return viewModelScope.launch(Dispatchers.IO) {
            try {
                _isActionLoading.value = true
                _error.value = null
                val resolution = localLedgerRepository.resolvePendingOperationSerialized(
                    businessTransactionId = businessTransactionId,
                    gateway = gateway,
                    baselineExpirationDate = baselineExpirationDate
                )
                when (resolution.result) {
                    UnknownOutcomeResolutionResult.VERIFIED_SUCCESS -> {
                        _actionSuccess.value = "Operation verified and resolved successfully: ${resolution.diagnosticMessage}"
                    }
                    UnknownOutcomeResolutionResult.VERIFIED_FAILURE -> {
                        _error.value = "Operation verified not executed: ${resolution.diagnosticMessage}"
                    }
                    UnknownOutcomeResolutionResult.INCONCLUSIVE -> {
                        _error.value = "Verification inconclusive: ${resolution.diagnosticMessage}. Operation remains pending."
                    }
                }
                onResolved?.invoke(resolution)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _error.value = "Resolution error: ${e.message}"
            } finally {
                _isActionLoading.value = false
            }
        }
    }

    fun toggleUserActive(
        userIndex: Int,
        userId: String,
        active: Boolean,
        explicitProvider: String? = null
    ): kotlinx.coroutines.Job =
        viewModelScope.launch {
            val fallbackProvider = explicitProvider
                ?: _selectedUser.value?.takeIf { it.userID.equals(userId, ignoreCase = true) }?.originProvider
                ?: _selectedProvider.value
            var actionProvider = fallbackProvider
            if (isSyntheticLocalIspIdentity(userIndex, userId)) {
                _error.value = "Action unavailable for local-only account."
                return@launch
            }
            _isActionLoading.value = true
            _error.value = null
            try {
                val localAcc = withContext(Dispatchers.IO) {
                    localAccountRepository.findActiveAccountsBySubscriberIdentity(userIndex, userId, fallbackProvider).firstOrNull()
                        ?: localAccountRepository.findActiveAccountByUsernameOrIdPreferringProviderOneShot(userId, fallbackProvider)
                }
                val accountProvider = localAcc?.operationProvider ?: _selectedUser.value?.originProvider ?: fallbackProvider
                actionProvider = accountProvider
                val targetGateway = sasGatewayRouter.getGateway(accountProvider)
                val opResult = if (active) {
                    targetGateway.activateSubscriber(userId)
                } else {
                    targetGateway.suspendSubscriber(userId)
                }
                val success = opResult.isApplied
                if (success) {
                    val msg = if (active) "Status for $userId updated successfully." else "Subscriber $userId suspended successfully."
                    _actionSuccess.value = msg
                    audit.logAction(
                        if (active) "RESUME_USER" else "SUSPEND_USER",
                        "USER",
                        userId,
                        if (active) "Resumed subscriber account" else "Suspended subscriber account"
                    )
                    // The status change already succeeded. A failed refresh must not be reported as a
                    // failed suspend, or the operator is told their action did nothing when it did.
                    runCatching { loadUserDetail(userIndex, userId, explicitProvider = accountProvider) }
                } else {
                    _error.value = "Status update failed."
                }
            } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e;
                val isNetworkIssue = e.message?.contains("Network unavailable", ignoreCase = true) == true || 
                                     e.message?.contains("Connection error", ignoreCase = true) == true || 
                                     e.message?.contains("ConnectException", ignoreCase = true) == true || 
                                     e.message?.contains("UnknownHostException", ignoreCase = true) == true || 
                                     e.message?.contains("SocketTimeoutException", ignoreCase = true) == true ||
                                     e is com.example.core.network.SasTransportException

                if (isNetworkIssue) {
                    val actionTextAr = if (active) "تفعيل الحساب" else "إيقاف الحساب"
                    val actionTextEn = if (active) "Account activation" else "Account suspension"
                    val onSamm = actionProvider == com.example.core.model.SasProviders.ALAMIRY
                    _error.value = if (prefs.getLanguage() == "ar") {
                        if (onSamm) "فشل الاتصال بالشبكة: تعذر $actionTextAr على خادم سام. يرجى التأكد من الاتصال بالإنترنت وإعادة المحاولة."
                        else "فشل الاتصال بالشبكة: تعذر $actionTextAr على خوادم إيرثلنك. يرجى التأكد من الاتصال بالإنترنت وإعادة المحاولة."
                    } else {
                        if (onSamm) "Network connection failed: $actionTextEn could not be processed on the SAMM server. Please check your internet connection and try again."
                        else "Network connection failed: $actionTextEn could not be processed on Earthlink servers. Please check your internet connection and try again."
                    }
                } else {
                    _error.value = e.message
                }
            } finally {
                _isActionLoading.value = false
            }
        }

    fun changeAccountType(
        userIndex: Int,
        userId: String,
        accountIndex: Int,
        accountName: String,
        account: LocalAccount? = null,
        newPriceIqd: Double? = null,
        explicitProvider: String? = null
    ): kotlinx.coroutines.Job =
        viewModelScope.launch {
            val fallbackProvider = explicitProvider
                ?: _selectedUser.value?.takeIf { it.userID.equals(userId, ignoreCase = true) }?.originProvider
                ?: _selectedProvider.value
            if (isSyntheticLocalIspIdentity(userIndex, userId)) {
                _error.value = "Action unavailable for local-only account."
                return@launch
            }
            _isActionLoading.value = true
            _error.value = null
            try {
                val localAcc = if (account == null) {
                    withContext(Dispatchers.IO) {
                        localAccountRepository.findActiveAccountsBySubscriberIdentity(userIndex, userId, fallbackProvider).firstOrNull()
                            ?: localAccountRepository.findActiveAccountByUsernameOrIdPreferringProviderOneShot(userId, fallbackProvider)
                    }
                } else null
                val accountProvider = account?.operationProvider ?: localAcc?.operationProvider ?: fallbackProvider
                val targetGateway = sasGatewayRouter.getGateway(accountProvider)
                val opResult = targetGateway.changePlan(userId, accountIndex.toString())
                val success = opResult.isApplied
                if (success) {
                    val effectiveAccount = account ?: localAcc
                    if (effectiveAccount != null) {
                        val updated = effectiveAccount.copy(
                            packageName = accountName,
                            currentPriceIqd = newPriceIqd ?: effectiveAccount.currentPriceIqd,
                            updatedAt = System.currentTimeMillis()
                        )
                        withContext(Dispatchers.IO) {
                            localAccountRepository.saveAccount(updated)
                        }
                    }
                    _actionSuccess.value = "Package changed to $accountName successfully."
                    audit.logAction(
                        "CHANGE_PACKAGE",
                        "USER",
                        userId,
                        "Changed subscriber package/account status to $accountName"
                    )
                    loadUserDetail(userIndex, _selectedUser.value?.userID ?: userId, explicitProvider = accountProvider)
                } else {
                    _error.value = "Failed to update package."
                }
            } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e;
                _error.value = e.message
            } finally {
                _isActionLoading.value = false
            }
        }

    // --- Password Tools ---
    private val _revealedUserPass = MutableStateFlow<String?>(null)
    val revealedUserPass = _revealedUserPass.asStateFlow()

    private val _revealedAccountPass = MutableStateFlow<String?>(null)
    val revealedAccountPass = _revealedAccountPass.asStateFlow()

    fun clearRevealedPasswords() {
        _revealedUserPass.value = null
        _revealedAccountPass.value = null
    }

    fun revealUserPassword(userIndex: Int, userId: String, explicitProvider: String? = null): kotlinx.coroutines.Job =
        viewModelScope.launch {
            if (isSyntheticLocalIspIdentity(userIndex, userId)) {
                _revealedUserPass.value = null
                _error.value = "Action unavailable for local-only account."
                return@launch
            }
            val fallbackProvider = explicitProvider
                ?: _selectedUser.value?.takeIf { it.userID.equals(userId, ignoreCase = true) }?.originProvider
                ?: _selectedProvider.value
            // Only EarthLink's API ever returns a stored password. SAMM never echoes one back and
            // exposes no reveal endpoint, so calling the EarthLink gateway with a SAMM username
            // could only ever fail.
            val localAcc = localAccountRepository
                .findActiveAccountByUsernameOrIdPreferringProviderOneShot(userId, fallbackProvider)
            val accountProvider = localAcc?.operationProvider ?: fallbackProvider
            if (accountProvider != com.example.core.model.SasProviders.EARTHLINK) {
                _revealedUserPass.value = null
                _error.value = if (prefs.getLanguage() == "ar")
                    "لا يمكن عرض كلمة المرور لمشتركي سام."
                else "Showing a password is not supported for SAMM accounts."
                return@launch
            }
            try {
                val resolvedIdx = localAcc?.ispUserIndex ?: userIndex
                val pass = gateway.showUserPassword(resolvedIdx, userId)
                if (pass.isNullOrBlank()) {
                    _revealedUserPass.value = null
                    _error.value = "Failed to reveal user password."
                } else {
                    _revealedUserPass.value = pass
                    audit.logAction("REVEAL_PASSWORD_USER", "USER", userId, "Revealed user portal password")
                }
            } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e;
                _revealedUserPass.value = null
                _error.value = e.message ?: "Failed to reveal user password."
            }
        }

    fun revealAccountPassword(userIndex: Int, userId: String, explicitProvider: String? = null): kotlinx.coroutines.Job =
        viewModelScope.launch {
            if (isSyntheticLocalIspIdentity(userIndex, userId)) {
                _revealedAccountPass.value = null
                _error.value = "Action unavailable for local-only account."
                return@launch
            }
            val fallbackProvider = explicitProvider
                ?: _selectedUser.value?.takeIf { it.userID.equals(userId, ignoreCase = true) }?.originProvider
                ?: _selectedProvider.value
            val localAcc = localAccountRepository
                .findActiveAccountByUsernameOrIdPreferringProviderOneShot(userId, fallbackProvider)
            val accountProvider = localAcc?.operationProvider ?: fallbackProvider
            if (accountProvider != com.example.core.model.SasProviders.EARTHLINK) {
                _revealedAccountPass.value = null
                _error.value = if (prefs.getLanguage() == "ar")
                    "لا يمكن عرض كلمة المرور لمشتركي سام."
                else "Showing a password is not supported for SAMM accounts."
                return@launch
            }
            try {
                val resolvedIdx = localAcc?.ispUserIndex ?: userIndex
                val pass = gateway.showAccountPassword(resolvedIdx, userId)
                if (pass.isNullOrBlank()) {
                    _revealedAccountPass.value = null
                    _error.value = "Failed to reveal broadband account password."
                } else {
                    _revealedAccountPass.value = pass
                    audit.logAction("REVEAL_PASSWORD_ACCOUNT", "USER", userId, "Revealed broadband account password")
                }
            } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e;
                _revealedAccountPass.value = null
                _error.value = e.message ?: "Failed to reveal broadband account password."
            }
        }

    fun changeUserPassword(userIndex: Int, userId: String, newPass: String, explicitProvider: String? = null): kotlinx.coroutines.Job =
        viewModelScope.launch {
            val fallbackProvider = explicitProvider
                ?: _selectedUser.value?.takeIf { it.userID.equals(userId, ignoreCase = true) }?.originProvider
                ?: _selectedProvider.value
            if (isSyntheticLocalIspIdentity(userIndex, userId)) {
                _error.value = "Action unavailable for local-only account."
                return@launch
            }
            _isActionLoading.value = true
            _error.value = null
            try {
                val localAcc = withContext(Dispatchers.IO) {
                    localAccountRepository.findActiveAccountsBySubscriberIdentity(userIndex, userId, fallbackProvider).firstOrNull()
                        ?: localAccountRepository.findActiveAccountByUsernameOrIdPreferringProviderOneShot(userId, fallbackProvider)
                }
                val accountProvider = localAcc?.operationProvider ?: fallbackProvider
                val targetGateway = sasGatewayRouter.getGateway(accountProvider)
                val opResult = targetGateway.changePassword(userId, newPass)
                val success = opResult.isApplied
                if (success) {
                    _revealedUserPass.value = newPass
                    _actionSuccess.value = if (prefs.getLanguage() == "ar") "تم تغيير كلمة مرور البوابة بنجاح." else "User password changed successfully."
                    audit.logAction("CHANGE_PASSWORD_USER", "USER", userId, "Modified user password")
                } else {
                    _error.value = "Failed to change user password."
                }
            } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e;
                _error.value = e.message
            } finally {
                _isActionLoading.value = false
            }
        }

    fun changeAccountPassword(userIndex: Int, userId: String, newPass: String, explicitProvider: String? = null): kotlinx.coroutines.Job =
        viewModelScope.launch {
            if (isSyntheticLocalIspIdentity(userIndex, userId)) {
                _error.value = "Action unavailable for local-only account."
                return@launch
            }
            val fallbackProvider = explicitProvider
                ?: _selectedUser.value?.takeIf { it.userID.equals(userId, ignoreCase = true) }?.originProvider
                ?: _selectedProvider.value
            _isActionLoading.value = true
            _error.value = null
            try {
                val localAcc = withContext(Dispatchers.IO) {
                    localAccountRepository.findActiveAccountsBySubscriberIdentity(userIndex, userId, fallbackProvider).firstOrNull()
                        ?: localAccountRepository.findActiveAccountByUsernameOrIdPreferringProviderOneShot(userId, fallbackProvider)
                }
                // Route through the provider seam. On EarthLink, PPPoE broadband line password
                // uses changeAccountPassword (distinct from portal password changeUserPassword).
                val accountProvider = localAcc?.operationProvider ?: fallbackProvider
                val success = if (accountProvider == com.example.core.model.SasProviders.EARTHLINK) {
                    val resolvedIdx = localAcc?.ispUserIndex ?: userIndex
                    gateway.changeAccountPassword(resolvedIdx, userId, newPass)
                } else {
                    val targetGateway = sasGatewayRouter.getGateway(accountProvider)
                    targetGateway.changePassword(userId, newPass).isApplied
                }
                if (success) {
                    _revealedAccountPass.value = newPass
                    _actionSuccess.value = if (prefs.getLanguage() == "ar") "تم تغيير كلمة مرور الاشتراك بنجاح." else "Broadband account password changed successfully."
                    audit.logAction("CHANGE_PASSWORD_ACCOUNT", "USER", userId, "Modified broadband PPPoE password")
                } else {
                    _error.value = "Failed to change PPPoE password."
                }
            } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e;
                _error.value = e.message
            } finally {
                _isActionLoading.value = false
        }
    }

    fun updateUserDisplayName(userIndex: Int, newName: String, account: LocalAccount? = null): kotlinx.coroutines.Job =
        viewModelScope.launch {
            _isActionLoading.value = true
            _error.value = null
            try {
                if (account != null) {
                    // Reseller-owned field: persisted locally regardless of gateway API update outcome.
                    val updated = account.copy(
                        displayName = newName,
                        updatedAt = System.currentTimeMillis()
                    )
                    withContext(Dispatchers.IO) {
                        localAccountRepository.saveAccount(updated)
                    }
                }
val targetUserId = account?.earthlinkUsername ?: _selectedUser.value?.userID ?: ""
            if (isSyntheticLocalIspIdentity(userIndex, targetUserId)) {
                _actionSuccess.value = if (prefs.getLanguage() == "ar") {
                    "تم تحديث اسم المشترك بنجاح."
                } else {
                    "Subscriber display name updated successfully."
                }
                audit.logAction("UPDATE_DISPLAY_NAME", "USER", userIndex.toString(), "Updated display name to $newName")
                loadUserDetail(userIndex, targetUserId)
                return@launch
            }

            // Route through the provider seam: this action is offered for every provider, and
            // calling the EarthLink gateway directly sent Alamiry subscriber ids to the wrong ISP.
            val accountProvider = (account ?: localAccountRepository.findAccountByUsernameOrIdOneShot(targetUserId))
                ?.operationProvider
                ?: _selectedUser.value?.takeIf { it.userID.equals(targetUserId, ignoreCase = true) }?.originProvider
                ?: _selectedProvider.value
            val targetGateway = sasGatewayRouter.getGateway(accountProvider)
            val opResult = targetGateway.updateDisplayName(targetUserId, newName)
            if (opResult.isApplied) {
                    _actionSuccess.value = if (prefs.getLanguage() == "ar") {
                        "تم تعديل اسم المشترك بنجاح."
                    } else {
                        "Subscriber display name updated successfully."
                    }
                    audit.logAction("UPDATE_DISPLAY_NAME", "USER", userIndex.toString(), "Updated display name to $newName")
                    loadUserDetail(userIndex, _selectedUser.value?.userID ?: targetUserId, explicitProvider = accountProvider)
                } else {
                    _error.value = "Failed to update the display name on $accountProvider."
                }
            } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e;
                _error.value = e.message
            } finally {
                _isActionLoading.value = false
            }
        }

    suspend fun hasActivePendingOperation(accountId: String, username: String? = null): Boolean {
        if (accountId.isBlank() && username.isNullOrBlank()) return false
        return withContext(Dispatchers.IO) {
            localLedgerRepository.getActivePendingOperationForAccount(accountId, username) != null
        }
    }

    /**
     * Which providers actually carry this username, queried once when the provider dialog opens.
     *
     * Moving an account to a provider that does not have the subscriber leaves it pointing at a dead
     * identity, so the dialog greys out what is not there rather than only what is unconfigured.
     *
     * The answer is three-valued on purpose. A provider that could not be asked (offline, expired
     * token, 500) reports [SasSubscriberPresence.UNKNOWN], never [SasSubscriberPresence.ABSENT]: a
     * failed lookup is not evidence that the subscriber moved, and rendering it as a confirmed
     * absence is how both rows end up greyed out with the dialog asserting the subscriber is on
     * neither ISP.
     */
    suspend fun checkProviderPresence(username: String): Map<String, SasSubscriberPresence> {
        val id = username.trim()
        if (id.isEmpty()) return emptyMap()
        val present = mutableMapOf<String, SasSubscriberPresence>()
        for (prov in listOf(
            com.example.core.model.SasProviders.EARTHLINK,
            com.example.core.model.SasProviders.ALAMIRY
        )) {
            present[prov] = try {
                // The seam owns the lookup, so the directory window and the exact-username guard are
                // the ones every other username-addressed operation uses. Re-searching here with a
                // short window is what previously let colliding usernames hide a subscriber that
                // actually exists.
                sasGatewayRouter.getGateway(prov).resolveSubscriberPresence(id)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                // Includes "provider not configured", which the dialog already renders as
                // "Not logged in" from the credentials state, so it must not read as absence here.
                SasSubscriberPresence.UNKNOWN
            }
        }
        return present
    }

    fun updateAccountProvider(
        account: LocalAccount,
        newProvider: String,
        onSuccess: () -> Unit = {},
        onError: (String) -> Unit = {}
    ): kotlinx.coroutines.Job = viewModelScope.launch {
        _isActionLoading.value = true
        _error.value = null
        try {
            if (hasActivePendingOperation(account.id, account.earthlinkUsername)) {
                val msg = "Cannot change provider: account has an active in-flight operation."
                _error.value = msg
                onError(msg)
                return@launch
            }
            val isProviderChanged = account.operationProvider != newProvider
            val updated = account.copy(
                operationProvider = newProvider,
                isHistoryOnlySubscriber = false,
                packageName = if (isProviderChanged) null else account.packageName,
                updatedAt = System.currentTimeMillis()
            )
            withContext(Dispatchers.IO) {
                localAccountRepository.saveAccount(updated)
            }
            _selectedProvider.value = newProvider
            _selectedUser.value = _selectedUser.value?.copy(originProvider = newProvider)
            // The plan picker must offer the NEW provider's plans, not the old provider's list.
            loadPackages()

            _actionSuccess.value = if (prefs.getLanguage() == "ar") {
                "تم تغيير مزود الخدمة بنجاح."
            } else {
                "Account provider updated successfully."
            }
            onSuccess()

            val username = account.earthlinkUsername ?: _selectedUser.value?.userID ?: ""
            if (username.isNotBlank()) {
                val userIndexToUse = if (newProvider == com.example.core.model.SasProviders.EARTHLINK) {
                    updated.ispUserIndex ?: 0
                } else {
                    updated.ispSubscriberId?.toIntOrNull() ?: 0
                }
                loadUserDetail(userIndexToUse, knownUserId = username, explicitProvider = newProvider)
                if (newProvider == com.example.core.model.SasProviders.EARTHLINK) {
                    loadPackages()
                }
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            val msg = e.message ?: "Failed to update account provider"
            _error.value = msg
            onError(msg)
        } finally {
            _isActionLoading.value = false
        }
    }

    fun renewSammUser(
        userId: String,
        price: Double? = null,
        note: String? = null,
        isWasil: Boolean = false,
        account: LocalAccount? = null,
        onSuccessCallback: (suspend (String) -> Unit)? = null
    ): kotlinx.coroutines.Job {
        val lock = getAccountLock("${userId}:REFILL")

        return viewModelScope.launch(Dispatchers.IO) {
            if (!lock.tryLock()) {
                Log.w("EarthlinkSearchVM", "Duplicate financial operation suppressed: account $userId has an active inflight operation")
                _error.value = "Operation already in progress or awaiting verification."
                return@launch
            }
            val opIntentId = java.util.UUID.randomUUID().toString()
            val businessTxId = "charge_" + opIntentId
            val finalNote = note ?: ""

            try {
                _isActionLoading.value = true
                _error.value = null

                val authoritativePrice = price ?: account?.currentPriceIqd
                if (authoritativePrice == null || !authoritativePrice.isFinite() || authoritativePrice <= 0.0 ||
                    authoritativePrice % 1.0 != 0.0 || authoritativePrice % 250.0 != 0.0) {
                    _error.value = "Invalid, non-authoritative, or missing package price. Operation aborted."
                    return@launch
                }
                val exactAmountIqd = authoritativePrice.toLong()

                val effectiveAcc = if (account != null) {
                    val existing = localAccountRepository.getAccountByIdOneShot(account.id)?.takeIf { !it.isHistoryOnlySubscriber }
                    if (existing != null) {
                        existing
                    } else {
                        val toSave = account.copy(currentPriceIqd = exactAmountIqd.toDouble(), operationProvider = com.example.core.model.SasProviders.ALAMIRY)
                        localAccountRepository.saveAccount(toSave)
                    }
                } else {
                    val existing = localAccountRepository.findActiveAccountByUsernameOrIdPreferringProviderOneShot(userId, com.example.core.model.SasProviders.ALAMIRY)
                    if (existing != null) {
                        existing
                    } else {
                        val snapshotUser = _selectedUser.value?.takeIf { it.userID.equals(userId, ignoreCase = true) }
                        val snapshotListItem = _usersList.value.find { it.userID.equals(userId, ignoreCase = true) }
                        val displayName = snapshotUser?.customerFullName
                            ?: snapshotListItem?.customerName
                            ?: userId
                        val phone = snapshotUser?.mobileNumber ?: snapshotListItem?.mobileNumber
                        val pkgName = snapshotUser?.packageName ?: snapshotListItem?.packageName ?: "Default"
                        val resolvedId = if (localAccountRepository.getAccountByIdOneShot(userId) == null) {
                            userId
                        } else {
                            java.util.UUID.randomUUID().toString()
                        }
                        val newAcc = LocalAccount(
                            id = resolvedId,
                            earthlinkUsername = userId,
                            displayName = displayName.ifBlank { userId },
                            phone1 = phone,
                            packageName = pkgName,
                            currentPriceIqd = exactAmountIqd.toDouble(),
                            debtIqd = 0.0,
                            operationProvider = com.example.core.model.SasProviders.ALAMIRY
                        )
                        localAccountRepository.saveAccount(newAcc)
                        newAcc
                    }
                }

                val sammGateway = sasGatewayRouter.getGateway(com.example.core.model.SasProviders.ALAMIRY)
                val preSubscriber = try {
                    sammGateway.getSubscriber(userId)
                } catch (e: com.example.core.network.SasNotFoundException) {
                    _error.value = "Subscriber not found on SAMM."
                    return@launch
                } catch (e: com.example.core.network.SasGatewayException) {
                    _error.value = e.message ?: "Failed to read subscriber details from SAMM."
                    return@launch
                }
                if (preSubscriber == null) {
                    _error.value = "Subscriber not found on SAMM."
                    return@launch
                }

                val payloadJson = org.json.JSONObject().apply {
                    put("userId", userId)
                    put("subscriberId", preSubscriber.subscriberId)
                    put("baselineExpirationDate", preSubscriber.expiresAt)
                    put("localAccountId", effectiveAcc.id)
                    put("price", authoritativePrice)
                    put("note", finalNote)
                    put("isWasil", isWasil)
                    put("provider", com.example.core.model.SasProviders.ALAMIRY)
                }.toString()

                localLedgerRepository.recordPendingOperation(
                    PendingExternalOperation(
                        businessTransactionId = businessTxId,
                        operationIntentId = opIntentId,
                        accountId = userId,
                        operationType = "RENEWAL",
                        amountIqd = exactAmountIqd,
                        payloadJson = payloadJson,
                        status = "PENDING",
                        dispatchClaimCount = 0,
                        operationProvider = com.example.core.model.SasProviders.ALAMIRY
                    )
                )

                val claimGranted = localLedgerRepository.claimDispatchAuthorization(businessTxId)
                if (!claimGranted) {
                    _error.value = "Operation is already processing or awaiting verification."
                    return@launch
                }

                val opResult = sammGateway.renewSubscriber(userId)
                if (opResult.isApplied) {
                    try {
                        val chargeNote = finalNote.trim().ifEmpty { null }
                        localLedgerRepository.resolvePendingOperationVerifiedSuccess(businessTxId, chargeNote)

                        try {
                            val chargeNoteToUse = finalNote.trim()
                            val payNoteToUse = if (isWasil) finalNote.trim() else null
                            localLedgerRepository.recordAccountRenewal(
                                account = effectiveAcc,
                                newPriceIqd = exactAmountIqd.toDouble(),
                                chargeNote = chargeNoteToUse,
                                payNote = payNoteToUse,
                                idempotencyKey = businessTxId
                            )
                            syncRepo?.requestSync(com.example.domain.repository.SyncReason.USER_ACTION)
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            Log.e("EarthlinkSearchVM", "Failed to add ledger entry for SAMM renewal", e)
                        }

                        onSuccessCallback?.invoke(businessTxId)

                        _actionSuccess.value = if (prefs.getLanguage() == "ar") {
                            "تم تجديد اشتراك المشترك $userId بنجاح."
                        } else {
                            "Subscriber $userId was renewed successfully."
                        }

                        audit.logAction(
                            action = "REFILL_USER",
                            entityType = "USER",
                            entityId = userId,
                            summary = "Renewed subscription on SAMM at price $authoritativePrice. Note: $finalNote"
                        )

                        // Refresh subscriber detail from SAMM. The refresh is a read, and like every other
                        // username-addressed call it re-resolves the identity rather than reusing an id
                        // cached on the account, which is stale once the subscriber moves ISP.
                        try {
                            val refreshed = sammGateway.getSubscriber(userId)
                            if (refreshed != null) {
                                val current = _selectedUser.value
                                if (current == null ||
                                    (current.userID.equals(refreshed.username, ignoreCase = true) &&
                                        (current.originProvider == null || current.originProvider == com.example.core.model.SasProviders.ALAMIRY))
                                ) {
                                    val numIdx = refreshed.subscriberId.toIntOrNull() ?: refreshed.subscriberId.hashCode()
                                    _selectedUser.value = com.example.core.model.UserDetail(
                                        userIndexLower = numIdx,
                                        userIDLower = refreshed.username,
                                        customerFullNameLower = refreshed.displayName,
                                        customerNameLower = refreshed.displayName ?: refreshed.username,
                                        displayNameLower = refreshed.displayName,
                                        mobileNumberLower = refreshed.phone,
                                        packageNameLower = refreshed.planName,
                                        accountIndexLower = refreshed.planId?.toIntOrNull(),
                                        accountStatusLower = refreshed.status,
                                        expirationDateLower = refreshed.expiresAt,
                                        accountExpirationDateLower = refreshed.expiresAt,
                                        originProvider = com.example.core.model.SasProviders.ALAMIRY
                                    )
                                }
                            }
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                        }
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        Log.e("EarthlinkSearchVM", "Failed to execute atomic post-call materialization after SAMM renewal", e)
                        _error.value = if (prefs.getLanguage() == "ar") {
                            "تم تجديد الاشتراك ولكن فشل تسجيل القيد المحلي."
                        } else {
                            "Renewal succeeded on server but local record confirmation failed."
                        }
                    }
                } else {
                    val failureReason = when (opResult) {
                        is com.example.core.network.SasOperationResult.Rejected -> opResult.reason
                        is com.example.core.network.SasOperationResult.Inconclusive -> opResult.reason
                        is com.example.core.network.SasOperationResult.Unsupported -> opResult.reason
                        else -> "SAMM renewal failed"
                    }
                    if (opResult is com.example.core.network.SasOperationResult.Inconclusive) {
                        localLedgerRepository.resolvePendingOperationInconclusive(businessTxId, failureReason)
                    } else {
                        localLedgerRepository.resolvePendingOperationVerifiedFailure(businessTxId, failureReason)
                    }
                    _error.value = failureReason
                }
            } catch (e: com.example.core.network.SasBusinessException) {
                localLedgerRepository.resolvePendingOperationVerifiedFailure(businessTxId, e.errorMessage)
                _error.value = e.errorMessage
            } catch (e: com.example.core.network.SasAuthException) {
                localLedgerRepository.resolvePendingOperationVerifiedFailure(businessTxId, "Auth failed: ${e.message}")
                _error.value = "Session expired. Please log in again."
            } catch (e: com.example.core.network.SasTransportException) {
                localLedgerRepository.resolvePendingOperationInconclusive(businessTxId, "Transport uncertainty: ${e.message}")
                _error.value = if (prefs.getLanguage() == "ar") {
                    "فشل الاتصال بالشبكة: تعذر تجديد الاشتراك على خوادم سامم. تم حفظ العملية للتحقق."
                } else {
                    "Network connection uncertain: Renewal stored for verification."
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                localLedgerRepository.resolvePendingOperationInconclusive(businessTxId, "Unexpected error: ${e.message}")
                _error.value = e.message ?: "Failed to renew SAMM subscriber"
            } finally {
                _isActionLoading.value = false
                lock.unlock()
            }
        }
    }
}
