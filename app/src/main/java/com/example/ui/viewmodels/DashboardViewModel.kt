package com.example.ui.viewmodels
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.EarthlinkApp
import com.example.core.model.*
import com.example.domain.repository.SyncStatusState
import com.example.domain.repository.UtowerImportPreview
import java.security.MessageDigest
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

class DashboardViewModel(
    private val gateway: com.example.domain.repository.EarthlinkGateway,
    private val sasGatewayRouter: com.example.core.network.SasGatewayRouter? = null,
    private val audit: com.example.domain.repository.AuditRepository,
    private val localAccountRepository: com.example.domain.repository.LocalAccountRepository,
    private val localLedgerRepository: com.example.domain.repository.LocalLedgerRepository,
    private val syncRepo: com.example.domain.repository.SyncRepository,
    val prefs: com.example.core.security.PreferenceManager,
    private val ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.IO
) : ViewModel() {

    constructor(
        gateway: com.example.domain.repository.EarthlinkGateway,
        audit: com.example.domain.repository.AuditRepository,
        localAccountRepository: com.example.domain.repository.LocalAccountRepository,
        localLedgerRepository: com.example.domain.repository.LocalLedgerRepository,
        syncRepo: com.example.domain.repository.SyncRepository,
        prefs: com.example.core.security.PreferenceManager,
        ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.IO
    ) : this(
        gateway = gateway,
        sasGatewayRouter = null,
        audit = audit,
        localAccountRepository = localAccountRepository,
        localLedgerRepository = localLedgerRepository,
        syncRepo = syncRepo,
        prefs = prefs,
        ioDispatcher = ioDispatcher
    )

    private fun getEffectiveRouter(): com.example.core.network.SasGatewayRouter? {
        if (sasGatewayRouter != null) return sasGatewayRouter
        return try {
            com.example.core.network.SasGatewayRouter(
                com.example.core.network.EarthlinkSasGatewayAdapter(gateway),
                prefs
            )
        } catch (_: Exception) {
            null
        }
    }

    val localAccounts = localAccountRepository.getAllAccounts()

    private val _balance = MutableStateFlow(0.0)
    val balance = _balance.asStateFlow()

    private val _prepaidNeeded = MutableStateFlow(0.0)
    val prepaidNeeded = _prepaidNeeded.asStateFlow()

    private val _prepaidNeededDays = MutableStateFlow(7)
    val prepaidNeededDays = _prepaidNeededDays.asStateFlow()

    private val _isPrepaidLoading = MutableStateFlow(false)
    val isPrepaidLoading = _isPrepaidLoading.asStateFlow()

    private val _testCount = MutableStateFlow<Int?>(null)
    val testCount = _testCount.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading = _isLoading.asStateFlow()

    private val _isCredentialsEmpty = MutableStateFlow(false)
    val isCredentialsEmpty = _isCredentialsEmpty.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error = _error.asStateFlow()

    private val _subscribersList = MutableStateFlow<List<UserListItem>>(emptyList())
    val subscribersList = _subscribersList.asStateFlow()

    private val _selectedSort = MutableStateFlow(prefs.getDashboardSortOption())
    val selectedSort = _selectedSort.asStateFlow()

    private val dashboardLoadGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    private var dashboardLoadJob: kotlinx.coroutines.Job? = null
    private var sammSessionsJob: kotlinx.coroutines.Job? = null
    private var prepaidDaysJob: kotlinx.coroutines.Job? = null
    private var batchJob: kotlinx.coroutines.Job? = null
    @Volatile
    private var lastLoadedProviderState: com.example.core.model.ProviderAccessState? = null
    @Volatile
    private var lastLoadedDemoMode: Boolean? = null
    @Volatile
    private var lastLoadedSammConfigVersion: Int? = null

    fun setDashboardSortOption(sort: String) {
        _selectedSort.value = sort
        prefs.setDashboardSortOption(sort)
    }

    // --- Batch provider change (Dashboard selection surface) ---
    // Selection keys are subscriber usernames (same identity key the list dedupes on).
    private val _selectedUsernames = MutableStateFlow<Set<String>>(emptySet())
    val selectedUsernames = _selectedUsernames.asStateFlow()

    val isBatchSelectionMode = _selectedUsernames.map { it.isNotEmpty() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _batchResult = MutableStateFlow<com.example.core.model.BatchProviderResult?>(null)
    val batchResult = _batchResult.asStateFlow()
    fun clearBatchResult() { _batchResult.value = null }

    private val _batchIsRunning = MutableStateFlow(false)
    val batchIsRunning = _batchIsRunning.asStateFlow()

    private val _batchPresenceProgress = MutableStateFlow<Pair<Int, Int>?>(null)
    val batchPresenceProgress = _batchPresenceProgress.asStateFlow()

    fun toggleSubscriberSelection(username: String) {
        val current = _selectedUsernames.value
        _selectedUsernames.value = if (username in current) current - username else current + username
    }

    fun selectVisibleSubscribers(usernames: List<String>) {
        _selectedUsernames.value = _selectedUsernames.value + usernames
    }

    fun clearSubscriberSelection() {
        _selectedUsernames.value = emptySet()
    }

    suspend fun executeBatchProviderAssignment(
        targetProvider: String,
        presenceProbe: (suspend (username: String) -> com.example.core.network.SasSubscriberPresence?)?
    ): com.example.core.model.BatchProviderResult? {
        val selected = _selectedUsernames.value.toList()
        if (selected.isEmpty()) return null
        _batchIsRunning.value = true
        _batchPresenceProgress.value = null
        return try {
            val accounts = localAccountRepository.getAllAccounts().first()
            val matcher = com.example.ui.screens.LocalAccountMatcher(accounts)
            val accountIds = LinkedHashSet<String>()
            val notOnAccountNames = mutableListOf<String>()
            for (username in selected) {
                val acc = matcher.findMatchingByUsername(username)
                if (acc == null) notOnAccountNames.add(username) else accountIds.add(acc.id)
            }
            if (accountIds.isEmpty()) {
                val result = com.example.core.model.BatchProviderResult(
                    totalSelected = selected.size,
                    updated = 0, alreadyTarget = 0, skippedDueToPending = 0,
                    notOnAccountNames = notOnAccountNames
                )
                _batchResult.value = result
                clearSubscriberSelection()
                return result
            }
            val result = localAccountRepository.batchSetProvider(accountIds.toList(), targetProvider, presenceProbe) { done, total ->
                _batchPresenceProgress.value = done to total
            }
            val merged = if (notOnAccountNames.isNotEmpty()) {
                result.copy(notOnAccountNames = result.notOnAccountNames + notOnAccountNames)
            } else result
            _batchResult.value = merged
            audit.logAction(
                "BATCH_SET_PROVIDER",
                "LOCAL_ACCOUNT",
                "BATCH",
                "Dashboard batch set provider to $targetProvider: updated ${merged.updated}/${merged.totalSelected}, alreadyTarget ${merged.alreadyTarget}, skippedDueToPending ${merged.skippedDueToPending}, notOnTarget ${merged.notOnTargetNames.size}, notOnAccount ${merged.notOnAccountNames.size}"
            )
            clearSubscriberSelection()
            syncRepo.requestSync(com.example.domain.repository.SyncReason.USER_ACTION)
            merged
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            _error.value = "Batch provider assignment failed: ${e.message}"
            null
        } finally {
            _batchIsRunning.value = false
            _batchPresenceProgress.value = null
        }
    }

    init {
        loadDashboardData()
    }

    private fun resolveProviderAccessState(): com.example.core.model.ProviderAccessState {
        val state = try { prefs.getProviderAccessState() } catch (_: Exception) { null }
        if (state != null) return state
        val hasEl = !prefs.getAuthToken().isNullOrEmpty() || prefs.getDemoMode()
        val hasSamm = try { prefs.isSammConfigured() } catch (_: Exception) { false }
        return when {
            hasEl && hasSamm -> com.example.core.model.ProviderAccessState.BOTH
            hasEl -> com.example.core.model.ProviderAccessState.EARTHLINK_ONLY
            hasSamm -> com.example.core.model.ProviderAccessState.SAMM_ONLY
            else -> com.example.core.model.ProviderAccessState.NONE
        }
    }

    private fun resolveSammConfigVersion(): Int? =
        try { prefs.sammConfigVersionFlow.value } catch (_: Exception) { null }

    fun refreshIfProviderStateChanged(isDemoOn: Boolean = prefs.getDemoMode()) {
        val currentProviderState = resolveProviderAccessState()
        val currentSammConfigVersion = resolveSammConfigVersion()
        if (lastLoadedProviderState == currentProviderState &&
            lastLoadedDemoMode == isDemoOn &&
            lastLoadedSammConfigVersion == currentSammConfigVersion
        ) {
            return
        }
        loadDashboardData()
    }

    fun startBatchProviderAssignment(
        targetProvider: String,
        router: com.example.core.network.SasGatewayRouter? = null
    ): kotlinx.coroutines.Job? {
        if (_batchIsRunning.value || batchJob?.isActive == true) return batchJob
        val effectiveRouter = router ?: getEffectiveRouter()
        val job = viewModelScope.launch {
            try {
                val gw = effectiveRouter?.getGateway(targetProvider)
                    ?: throw com.example.core.network.SasBusinessException(null, "Provider is not configured.")
                val probe: suspend (String) -> com.example.core.network.SasSubscriberPresence? =
                    { username -> gw.resolveSubscriberPresence(username) }
                executeBatchProviderAssignment(targetProvider, probe)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _error.value = e.message ?: "Provider is not configured."
            }
        }
        batchJob = job
        return job
    }

    fun loadDashboardData(): kotlinx.coroutines.Job {
        dashboardLoadJob?.cancel()
        sammSessionsJob?.cancel()
        val loadGen = dashboardLoadGeneration.incrementAndGet()
        val providerState = resolveProviderAccessState()
        val isDemo = prefs.getDemoMode()
        lastLoadedProviderState = providerState
        lastLoadedDemoMode = isDemo
        lastLoadedSammConfigVersion = resolveSammConfigVersion()

        if (providerState == com.example.core.model.ProviderAccessState.NONE && !isDemo) {
            _isCredentialsEmpty.value = true
            _isLoading.value = false
            _error.value = null
            _subscribersList.value = emptyList()
            return kotlinx.coroutines.Job().apply { complete() }
        }

        if (providerState == com.example.core.model.ProviderAccessState.EARTHLINK_ONLY && !isDemo) {
            if (prefs.getIspAdminUsername().isNullOrBlank() || prefs.getIspAdminPassword().isNullOrBlank()) {
                _isCredentialsEmpty.value = true
                _isLoading.value = false
                _error.value = null
                _subscribersList.value = emptyList()
                return kotlinx.coroutines.Job().apply { complete() }
            }
        }

        _isCredentialsEmpty.value = false

        val job = viewModelScope.launch {
            _isLoading.value = true
            _error.value = null
            
            coroutineScope {
                // Parallel fetch 1: Balance (EarthLink only)
                val balanceJob = async {
                    if (providerState.hasEarthlink || isDemo) {
                        try {
                            val bal = gateway.getBalance()
                            _balance.value = bal
                        } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e;
                            if (e.message?.contains("Session expired") == true) {
                                val isGoogle = prefs.getAuthToken()?.startsWith("google_oauth_session_") == true
                                if (prefs.isSammConfigured() || isGoogle) {
                                    android.util.Log.w("DashboardViewModel", "EarthLink session expired; prompting credential update.")
                                    prefs.clearAuthToken()
                                    _error.value = if (prefs.getLanguage() == "ar") {
                                        "انتهت صلاحية جلسة إيرثلنك أو رُفضت بيانات الدخول. يرجى تحديث بيانات إيرثلنك في الإعدادات."
                                    } else {
                                        "EarthLink session expired or credentials rejected. Please update EarthLink credentials in Settings."
                                    }
                                } else {
                                    android.util.Log.w("DashboardViewModel", "Session expired. Clearing EarthLink credentials to redirect to login.")
                                    prefs.clearEarthlinkCredentials()
                                }
                            } else {
                                android.util.Log.e("DashboardViewModel", "Balance fetch failed: ${e.message}")
                                _error.value = e.message ?: "Failed to refresh balance indicator."
                            }
                        }
                    }
                }

                // Parallel fetch 2: Subscribers (Multi-Provider)
                // Roster captures. null means "not trustworthy", which is different from "empty":
                // an unverified or failed fetch must never be read as an ISP with no subscribers.
                var elAuthoritative: Set<String>? = null
                var sammAuthoritative: Set<String>? = null
                val subJob = async {
                    coroutineScope {
                        val elSubJob = async {
                            if (providerState.hasEarthlink || isDemo) {
                                try {
                                    val subListRes = gateway.searchUsers(query = "", startIndex = 0, rowCount = 5000)
                                    val rawItems = subListRes.itemsList ?: emptyList()
                                    val items = rawItems.map { it.copy(originProvider = com.example.core.model.SasProviders.EARTHLINK) }

                                    val total = subListRes.totalCount
                                    val isComplete = subListRes.itemsList != null && total != null && total > 0 && items.isNotEmpty() && items.size >= total
                                    if (isComplete) {
                                        val allItemsHaveValidUserId = items.all { it.userID.isNotBlank() }
                                        if (allItemsHaveValidUserId) {
                                            elAuthoritative = items.map { it.userID.trim() }.toSet()
                                        } else {
                                            android.util.Log.w("DashboardViewModel", "ISP disappearance reconciliation skipped: snapshot contains item with blank/invalid userID")
                                        }
                                    }
                                    items
                                } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e;
                                    if (e.message?.contains("Session expired") == true) {
                                        android.util.Log.w("DashboardViewModel", "Subscribers fetch canceled due to session expiration.")
                                    } else {
                                        android.util.Log.e("DashboardViewModel", "Subscribers fetch on dashboard failed: ${e.message}")
                                    }
                                    emptyList<UserListItem>()
                                }
                            } else {
                                emptyList<UserListItem>()
                            }
                        }

                        var resolvedSammGateway: com.example.core.network.SasGateway? = null
                        val sammSubJob = async {
                            if (providerState.hasSamm) {
                                try {
                                    val effectiveRouter = getEffectiveRouter()
                                    if (effectiveRouter != null) {
                                        val sammGateway = effectiveRouter.getGateway(com.example.core.model.SasProviders.ALAMIRY)
                                        resolvedSammGateway = sammGateway
                                        val subscribers = sammGateway.searchSubscribers(query = "", page = 1, pageSize = 5000)
                                        val items = subscribers.map { sub ->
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
                                                originProvider = com.example.core.model.SasProviders.ALAMIRY
                                            )
                                        }
                                        if (items.isNotEmpty()) {
                                            val isRosterLikelyComplete = items.size < 5000
                                            val allItemsHaveValidUserId = items.all { it.userID.isNotBlank() }
                                            if (allItemsHaveValidUserId && isRosterLikelyComplete) {
                                                sammAuthoritative = items.map { it.userID.trim() }.toSet()
                                            } else if (!isRosterLikelyComplete) {
                                                android.util.Log.w("DashboardViewModel", "SAMM ISP disappearance reconciliation skipped: snapshot reached 5000 ceiling, may be incomplete")
                                            } else {
                                                android.util.Log.w("DashboardViewModel", "SAMM ISP disappearance reconciliation skipped: snapshot contains item with blank/invalid userID")
                                            }
                                        }
                                        items
                                    } else {
                                        emptyList<UserListItem>()
                                    }
                                } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e;
                                    android.util.Log.e("DashboardViewModel", "SAMM subscribers fetch on dashboard failed: ${e.message}", e)
                                    emptyList<UserListItem>()
                                }
                            } else {
                                emptyList<UserListItem>()
                            }
                        }

                        val elItems = elSubJob.await()
                        val sammItems = sammSubJob.await()

                        // Reconciliation runs only now, with BOTH rosters in hand. Doing it inside each
                        // fetch job meant the EarthLink pass fired before SAMM's roster existed, so a
                        // subscriber who moved ISP was indistinguishable from one who vanished - and
                        // monotonicity would have locked in the wrong answer.
                        val sammRoster = sammAuthoritative
                        val elRoster = elAuthoritative

                        // User decision (Q1): when BOTH ISPs are configured but only one roster is
                        // trusted, archive passes are deferred entirely. A trusted roster proves
                        // presence; absence while the other ISP is dark does NOT prove deletion -
                        // running the pass there is how a restore buried علي العكيلي and 149 SAMM
                        // rows the moment EarthLink synced alone.
                        val oneIspDark = (providerState.hasEarthlink && providerState.hasSamm) &&
                            (elRoster == null || sammRoster == null)
                        if (oneIspDark) {
                            android.util.Log.w(
                                "DashboardViewModel",
                                "Archive reconcile deferred: a configured provider roster is untrusted (hasEarthlink=${providerState.hasEarthlink}, hasSamm=${providerState.hasSamm}, elRoster=${elRoster != null}, sammRoster=${sammRoster != null})"
                            )
                        } else {
                        kotlinx.coroutines.withContext(ioDispatcher) {
                            try {
                                elRoster?.let { el ->
                                    localAccountRepository.reconcileIspDisappearance(
                                        authoritativeIspUserIds = el,
                                        isFetchComplete = true,
                                        targetProvider = com.example.core.model.SasProviders.EARTHLINK,
                                        migrationUsernames = sammRoster ?: emptySet(),
                                        migrationTargetProvider = if (sammRoster != null) {
                                            com.example.core.model.SasProviders.ALAMIRY
                                        } else {
                                            null
                                        }
                                    )
                                }
                                sammRoster?.let { samm ->
                                    localAccountRepository.reconcileIspDisappearance(
                                        authoritativeIspUserIds = samm,
                                        isFetchComplete = true,
                                        targetProvider = com.example.core.model.SasProviders.ALAMIRY,
                                        migrationUsernames = elRoster ?: emptySet(),
                                        migrationTargetProvider = if (elRoster != null) {
                                            com.example.core.model.SasProviders.EARTHLINK
                                        } else {
                                            null
                                        }
                                    )
                                }
                            } catch (e: Exception) {
                                if (e is kotlinx.coroutines.CancellationException) throw e
                                android.util.Log.e("DashboardViewModel", "ISP disappearance reconciliation failed: ${e.message}", e)
                            }
                        }
                        }

                        // Guard against transient network failures wiping cached subscribers to 0
                        val effectiveEl = if (elItems.isEmpty() && (providerState.hasEarthlink || isDemo) && _subscribersList.value.any { it.originProvider == com.example.core.model.SasProviders.EARTHLINK }) {
                            _subscribersList.value.filter { it.originProvider == com.example.core.model.SasProviders.EARTHLINK }
                        } else {
                            elItems
                        }
                        val effectiveSamm = if (sammItems.isEmpty() && providerState.hasSamm && _subscribersList.value.any { it.originProvider == com.example.core.model.SasProviders.ALAMIRY }) {
                            _subscribersList.value.filter { it.originProvider == com.example.core.model.SasProviders.ALAMIRY }
                        } else {
                            sammItems
                        }

                        val activeLoginProvider = prefs.getLastSelectedLoginProvider() ?: com.example.core.model.SasProviders.EARTHLINK
                        val primaryList = if (activeLoginProvider == com.example.core.model.SasProviders.ALAMIRY) effectiveSamm else effectiveEl
                        val secondaryList = if (activeLoginProvider == com.example.core.model.SasProviders.ALAMIRY) effectiveEl else effectiveSamm

                        val combined = ArrayList<com.example.core.model.UserListItem>(primaryList.size + secondaryList.size)
                        val seenKeys = HashSet<Pair<String, String>>()

                        for (item in primaryList) {
                            val prov = item.originProvider ?: activeLoginProvider
                            val key = Pair(prov, item.userID.trim().lowercase(java.util.Locale.US))
                            if (key.second.isNotEmpty() && seenKeys.add(key)) {
                                combined.add(item.copy(originProvider = prov))
                            }
                        }
                        for (item in secondaryList) {
                            val fallbackProv = if (activeLoginProvider == com.example.core.model.SasProviders.ALAMIRY) com.example.core.model.SasProviders.EARTHLINK else com.example.core.model.SasProviders.ALAMIRY
                            val prov = item.originProvider ?: fallbackProv
                            val key = Pair(prov, item.userID.trim().lowercase(java.util.Locale.US))
                            if (key.second.isNotEmpty() && seenKeys.add(key)) {
                                combined.add(item.copy(originProvider = prov))
                            }
                        }
                        _subscribersList.value = combined
                        // Launch live RADIUS session enrichment only AFTER _subscribersList is published
                        // and guard with loadGen so a superseded load never overwrites newer state.
                        val sammGwForSessions = resolvedSammGateway
                        if (sammGwForSessions != null) {
                            sammSessionsJob = viewModelScope.launch {
                                try {
                                    val liveSessions = sammGwForSessions.listOnlineSessions()
                                    if (liveSessions.isNotEmpty() && dashboardLoadGeneration.get() == loadGen) {
                                        _subscribersList.value = com.example.ui.screens.SubscriberDisplayRules
                                            .markOnlineWithSessions(_subscribersList.value, liveSessions)
                                    }
                                } catch (e: Exception) {
                                    if (e is kotlinx.coroutines.CancellationException) throw e
                                    android.util.Log.w("DashboardViewModel", "SAMM background live sessions fetch failed: ${e.message}")
                                }
                            }
                        }
                    }
                }

                // Parallel fetch 3: Prepaid Needed (EarthLink only)
                val prepaidJob = async {
                    if (providerState.hasEarthlink || isDemo) {
                        val days = _prepaidNeededDays.value
                        try {
                            var needed = gateway.getPrepaidNeeded(days)
                            if (days == 7) {
                                val accounts = kotlinx.coroutines.withContext(ioDispatcher) {
                                    try {
                                        localAccountRepository.getAllAccountsOneShot()
                                    } catch (ex: Exception) { if (ex is kotlinx.coroutines.CancellationException) throw ex;
                                        emptyList()
                                    }
                                }
                                if (needed == 0.0 && accounts.isNotEmpty()) {
                                    needed = accounts.sumOf { acc ->
                                        val diff = acc.currentPriceIqd - acc.advanceIqd
                                        if (diff > 0.0) diff else 0.0
                                    }
                                }
                            }
                            _prepaidNeeded.value = needed
                        } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e;
                            android.util.Log.w("DashboardViewModel", "PrepaidNeeded fetch fell back: ${e.message}", e)
                            if (days == 7) {
                                try {
                                    val accounts = kotlinx.coroutines.withContext(ioDispatcher) {
                                        try {
                                            localAccountRepository.getAllAccountsOneShot()
                                        } catch (ex: Exception) { if (ex is kotlinx.coroutines.CancellationException) throw ex;
                                            emptyList()
                                        }
                                    }
                                    _prepaidNeeded.value = accounts.sumOf { acc ->
                                        val diff = acc.currentPriceIqd - acc.advanceIqd
                                        if (diff > 0.0) diff else 0.0
                                    }
                                } catch (ex: Exception) { if (ex is kotlinx.coroutines.CancellationException) throw ex;
                                    _prepaidNeeded.value = 0.0
                                }
                            }
                        }
                    }
                }

                // Parallel fetch 4: Active Test Users count (EarthLink only)
                val testCountJob = async {
                    if (providerState.hasEarthlink || isDemo) {
                        try {
                            val tests = gateway.getTestUsersCount()
                            _testCount.value = tests
                        } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e;
                            android.util.Log.w("DashboardViewModel", "TestCount fetch fell back: ${e.message}", e)
                            _testCount.value = null
                        }
                    }
                }

                awaitAll(balanceJob, subJob, prepaidJob, testCountJob)
            }

            _isLoading.value = false
        }
        dashboardLoadJob = job
        return job
    }

    fun setPrepaidNeededDays(days: Int) {
        if (days <= 0) return
        _prepaidNeededDays.value = days
        val providerState = resolveProviderAccessState()
        val isDemo = prefs.getDemoMode()
        if (!providerState.hasEarthlink && !isDemo) return
        prepaidDaysJob?.cancel()
        prepaidDaysJob = viewModelScope.launch {
            _isPrepaidLoading.value = true
            try {
                val needed = gateway.getPrepaidNeeded(days)
                if (_prepaidNeededDays.value == days) {
                    _prepaidNeeded.value = needed
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (_prepaidNeededDays.value == days) {
                    android.util.Log.w("DashboardViewModel", "PrepaidNeeded for days $days failed: ${e.message}", e)
                    _error.value = e.message ?: "Failed to fetch prepaid needed forecast"
                }
            } finally {
                if (_prepaidNeededDays.value == days) {
                    _isPrepaidLoading.value = false
                }
            }
        }
    }

    fun resetSessionState() {
        dashboardLoadJob?.cancel()
        sammSessionsJob?.cancel()
        prepaidDaysJob?.cancel()
        batchJob?.cancel()
        dashboardLoadGeneration.incrementAndGet()
        lastLoadedProviderState = null
        lastLoadedDemoMode = null
        lastLoadedSammConfigVersion = null
        _balance.value = 0.0
        _prepaidNeeded.value = 0.0
        _prepaidNeededDays.value = 7
        _isPrepaidLoading.value = false
        _testCount.value = null
        _isLoading.value = false
        _isCredentialsEmpty.value = false
        _error.value = null
        _subscribersList.value = emptyList()
        _selectedUsernames.value = emptySet()
        _batchResult.value = null
        _batchIsRunning.value = false
        _batchPresenceProgress.value = null
    }

    fun clearLocalData(
        force: Boolean = false,
        onSuccess: () -> Unit = {},
        onError: (String) -> Unit = {}
    ) {
        viewModelScope.launch {
            try {
                com.example.core.sync.DataOperationCoordinator.withOperation(com.example.core.sync.DataOperationMode.CLEAR_DATA) {
                    if (!force) {
                        val pendingCount = syncRepo.getPendingOutboxCount()
                        if (pendingCount > 0) {
                            onError("UNSYNCED_CHANGES:$pendingCount")
                            return@withOperation
                        }
                    }
                    Log.d("ViewModels", "Clearing local data")
                    localAccountRepository.deleteAllAccounts()
                    syncRepo.requestSync(com.example.domain.repository.SyncReason.MANUAL)
                    Log.d("ViewModels", "Local data cleared")
                    onSuccess()
                }
            } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e;
                Log.e("ViewModels", "Error clearing local data: ${e.message}", e)
                onError(e.message ?: "Failed to clear local data")
            }
        }
    }
}
