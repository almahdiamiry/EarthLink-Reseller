package com.example.ui.viewmodels

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.core.ledger.FinancialReportCalculator
import com.example.core.ledger.FinancialReportResult
import com.example.core.ledger.PlanActivationSummary
import com.example.core.ledger.RemoteProviderFinancialData
import com.example.core.ledger.ReportPeriodResolver
import com.example.core.ledger.ReportPeriodSelection
import com.example.core.ledger.ReportProviderScope
import com.example.core.model.LocalAccount
import com.example.core.model.LocalLedgerEntry
import com.example.core.model.SasProviders
import com.example.core.network.SasGatewayRouter
import com.example.core.security.PreferenceManager
import com.example.domain.repository.EarthlinkGateway
import com.example.domain.repository.LocalAccountRepository
import com.example.domain.repository.LocalLedgerRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class FinancialReportUiState(
    val selectedPeriod: ReportPeriodSelection = ReportPeriodSelection.CurrentMonth,
    val resolvedPeriod: com.example.core.ledger.ResolvedReportPeriod = ReportPeriodResolver.resolve(ReportPeriodSelection.CurrentMonth),
    val providerScope: ReportProviderScope = ReportProviderScope.ALL,
    val report: FinancialReportResult? = null,
    val isLoadingLocal: Boolean = false,
    val isLoadingRemote: Boolean = false,
    val remoteStatusAr: String? = null,
    val remoteStatusEn: String? = null,
    val manualExtraCostIqd: Double = 0.0
)

class FinancialReportViewModel(
    private val gateway: EarthlinkGateway,
    private val sasGatewayRouter: SasGatewayRouter,
    private val localAccountRepository: LocalAccountRepository,
    private val localLedgerRepository: LocalLedgerRepository,
    val prefs: PreferenceManager
) : ViewModel() {

    private val _uiState = MutableStateFlow(FinancialReportUiState())
    val uiState: StateFlow<FinancialReportUiState> = _uiState.asStateFlow()

    private val _statusSummaryState = MutableStateFlow(FinancialReportUiState())
    val statusSummaryState: StateFlow<FinancialReportUiState> = _statusSummaryState.asStateFlow()

    private var reportLoadJob: Job? = null
    private var statusLoadJob: Job? = null

    private var lastLoadedAccounts: List<LocalAccount> = emptyList()
    private var lastLoadedEntries: List<LocalLedgerEntry> = emptyList()
    private var lastLoadedRoots: List<LocalLedgerEntry> = emptyList()
    private var lastLoadedRemote: RemoteProviderFinancialData = RemoteProviderFinancialData()

    fun initializeForRoute(initialProvider: String?) {
        val access = prefs.getProviderAccessState()
        val isDemo = prefs.getDemoMode()
        val hasEl = access.hasEarthlink || isDemo
        val hasSamm = access.hasSamm
        val scope = when {
            initialProvider == SasProviders.ALAMIRY && hasSamm -> ReportProviderScope.ALAMIRY
            initialProvider == SasProviders.EARTHLINK && hasEl -> ReportProviderScope.EARTHLINK
            hasEl && hasSamm -> ReportProviderScope.ALL
            hasSamm -> ReportProviderScope.ALAMIRY
            hasEl -> ReportProviderScope.EARTHLINK
            else -> ReportProviderScope.ALL
        }
        val current = _uiState.value
        val period = ReportPeriodResolver.resolve(current.selectedPeriod)
        _uiState.value = current.copy(providerScope = scope, resolvedPeriod = period)
        refresh()
    }

    fun selectPeriod(selection: ReportPeriodSelection) {
        val resolved = ReportPeriodResolver.resolve(selection)
        _uiState.value = _uiState.value.copy(
            selectedPeriod = selection,
            resolvedPeriod = resolved
        )
        refresh()
    }

    fun selectProviderScope(scope: ReportProviderScope) {
        if (_uiState.value.providerScope == scope) return
        _uiState.value = _uiState.value.copy(providerScope = scope)
        refresh()
    }

    fun saveManualExtraCost(amountIqd: Double) {
        val current = _uiState.value
        val safeAmount = if (amountIqd.isFinite() && amountIqd > 0.0) amountIqd else 0.0
        prefs.setManualPeriodCostIqd(current.providerScope.key, current.resolvedPeriod.periodStorageKey, safeAmount)
        val recomputed = FinancialReportCalculator.compute(
            period = current.resolvedPeriod,
            providerScope = current.providerScope,
            accounts = lastLoadedAccounts,
            entriesInPeriod = lastLoadedEntries,
            referencedRootEntries = lastLoadedRoots,
            remoteData = lastLoadedRemote,
            manualExtraCostIqd = safeAmount
        )
        _uiState.value = current.copy(
            manualExtraCostIqd = safeAmount,
            report = recomputed
        )
        // If status summary card is showing the same provider & current month, refresh its local math too
        val status = _statusSummaryState.value
        if (status.providerScope == current.providerScope &&
            status.resolvedPeriod.periodStorageKey == current.resolvedPeriod.periodStorageKey
        ) {
            loadStatusCardSummary(status.providerScope.key)
        }
    }

    fun refresh() {
        reportLoadJob?.cancel()
        val scope = _uiState.value.providerScope
        val period = ReportPeriodResolver.resolve(_uiState.value.selectedPeriod)
        val manualCost = prefs.getManualPeriodCostIqd(scope.key, period.periodStorageKey)

        _uiState.value = _uiState.value.copy(
            resolvedPeriod = period,
            manualExtraCostIqd = manualCost,
            isLoadingLocal = true,
            isLoadingRemote = false,
            remoteStatusAr = null,
            remoteStatusEn = null
        )

        reportLoadJob = viewModelScope.launch {
            val (accounts, entries, roots) = loadLocalSnapshot(period)
            lastLoadedAccounts = accounts
            lastLoadedEntries = entries
            lastLoadedRoots = roots
            lastLoadedRemote = RemoteProviderFinancialData()

            val localReport = FinancialReportCalculator.compute(
                period = period,
                providerScope = scope,
                accounts = accounts,
                entriesInPeriod = entries,
                referencedRootEntries = roots,
                remoteData = RemoteProviderFinancialData(),
                manualExtraCostIqd = manualCost
            )

            _uiState.value = _uiState.value.copy(
                report = localReport,
                isLoadingLocal = false,
                isLoadingRemote = true
            )

            val (remoteData, statusAr, statusEn) = fetchRemoteData(scope, period)
            lastLoadedRemote = remoteData

            val finalReport = FinancialReportCalculator.compute(
                period = period,
                providerScope = scope,
                accounts = accounts,
                entriesInPeriod = entries,
                referencedRootEntries = roots,
                remoteData = remoteData,
                manualExtraCostIqd = manualCost
            )

            _uiState.value = _uiState.value.copy(
                report = finalReport,
                isLoadingRemote = false,
                remoteStatusAr = statusAr,
                remoteStatusEn = statusEn
            )
        }
    }

    fun loadStatusCardSummary(provider: String) {
        statusLoadJob?.cancel()
        val scope = ReportProviderScope.fromProvider(provider)
        val period = ReportPeriodResolver.resolve(ReportPeriodSelection.CurrentMonth)
        val manualCost = prefs.getManualPeriodCostIqd(scope.key, period.periodStorageKey)

        _statusSummaryState.value = _statusSummaryState.value.copy(
            selectedPeriod = ReportPeriodSelection.CurrentMonth,
            resolvedPeriod = period,
            providerScope = scope,
            manualExtraCostIqd = manualCost,
            isLoadingLocal = true,
            isLoadingRemote = false
        )

        statusLoadJob = viewModelScope.launch {
            val (accounts, entries, roots) = loadLocalSnapshot(period)
            val localReport = FinancialReportCalculator.compute(
                period = period,
                providerScope = scope,
                accounts = accounts,
                entriesInPeriod = entries,
                referencedRootEntries = roots,
                remoteData = RemoteProviderFinancialData(),
                manualExtraCostIqd = manualCost
            )
            _statusSummaryState.value = _statusSummaryState.value.copy(
                report = localReport,
                isLoadingLocal = false,
                isLoadingRemote = true
            )

            val (remoteData, statusAr, statusEn) = fetchRemoteData(scope, period)
            val finalReport = FinancialReportCalculator.compute(
                period = period,
                providerScope = scope,
                accounts = accounts,
                entriesInPeriod = entries,
                referencedRootEntries = roots,
                remoteData = remoteData,
                manualExtraCostIqd = manualCost
            )
            _statusSummaryState.value = _statusSummaryState.value.copy(
                report = finalReport,
                isLoadingRemote = false,
                remoteStatusAr = statusAr,
                remoteStatusEn = statusEn
            )
        }
    }

    fun resetSessionState() {
        reportLoadJob?.cancel()
        statusLoadJob?.cancel()
        lastLoadedAccounts = emptyList()
        lastLoadedEntries = emptyList()
        lastLoadedRoots = emptyList()
        lastLoadedRemote = RemoteProviderFinancialData()
        _uiState.value = FinancialReportUiState()
        _statusSummaryState.value = FinancialReportUiState()
    }

    private suspend fun loadLocalSnapshot(
        period: com.example.core.ledger.ResolvedReportPeriod
    ): Triple<List<LocalAccount>, List<LocalLedgerEntry>, List<LocalLedgerEntry>> = withContext(Dispatchers.IO) {
        val accounts = try {
            localAccountRepository.getAllAccountsOneShot()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            emptyList()
        }
        val entries = try {
            localLedgerRepository.getEntriesInRangeOneShot(period.startMs, period.endMs)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            emptyList()
        }
        val missingRootIds = entries.mapNotNull { it.correctsEntryId }
            .distinct()
            .filter { rootId -> entries.none { it.id == rootId } }
        val roots = if (missingRootIds.isNotEmpty()) {
            try {
                localLedgerRepository.getEntriesByIdsOneShot(missingRootIds)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                emptyList()
            }
        } else {
            emptyList()
        }
        Triple(accounts, entries, roots)
    }

    private suspend fun fetchRemoteData(
        scope: ReportProviderScope,
        period: com.example.core.ledger.ResolvedReportPeriod
    ): Triple<RemoteProviderFinancialData, String?, String?> = withContext(Dispatchers.IO) {
        val access = prefs.getProviderAccessState()
        val isDemo = prefs.getDemoMode()
        val shouldFetchEl = (scope == ReportProviderScope.ALL || scope == ReportProviderScope.EARTHLINK) &&
            (access.hasEarthlink || isDemo)
        val shouldFetchSamm = (scope == ReportProviderScope.ALL || scope == ReportProviderScope.ALAMIRY) &&
            access.hasSamm

        coroutineScope {
            val elDeferred = async {
                if (!shouldFetchEl) return@async null
                try {
                    val items = gateway.getAccountStatement(startIndex = 0, rowCount = 2000, query = "")
                    FinancialReportCalculator.aggregateEarthlinkStatement(items, period.startMs, period.endMs)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    null
                }
            }

            val sammDeferred = async {
                if (!shouldFetchSamm) return@async null
                try {
                    val sammGw = sasGatewayRouter.getGateway(SasProviders.ALAMIRY)
                    val finDeferred = async { sammGw.getFinancialReport(period.fromYmd, period.toYmd) }
                    val actDeferred = async { sammGw.getActivationsReport(period.fromYmd, period.toYmd) }
                    val priceListDeferred = async { sammGw.getPlanPriceList() }
                    Triple(finDeferred.await(), actDeferred.await(), priceListDeferred.await())
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    null
                }
            }

            val elAgg = elDeferred.await()
            val sammTriple = sammDeferred.await()
            val sammFin = sammTriple?.first
            val sammAct = sammTriple?.second
            val sammPriceList = sammTriple?.third.orEmpty()

            val rawPlans = sammAct?.byPlan.orEmpty().map {
                PlanActivationSummary(
                    planName = it.plan,
                    count = it.count,
                    renewals = it.renewals,
                    newUsers = it.newUsers,
                    changes = it.changes,
                    sharePct = it.sharePct
                )
            }
            val priceMap = sammPriceList.associate {
                it.planName.trim().lowercase(java.util.Locale.US) to (it.cardPrice to it.price)
            }
            val (sammCardCost, enrichedPlans) = FinancialReportCalculator.computeSammCardCosts(rawPlans, priceMap)

            val data = RemoteProviderFinancialData(
                earthlinkWithdrawalsIqd = elAgg?.first ?: 0.0,
                earthlinkDepositsIqd = elAgg?.second ?: 0.0,
                earthlinkWithdrawalCount = elAgg?.third ?: 0,
                earthlinkLoaded = elAgg != null,
                sammIncomeIqd = sammFin?.income,
                sammExpensesIqd = sammFin?.expenses,
                sammNetProfitIqd = sammFin?.netProfit,
                sammOwedToUsIqd = sammFin?.owedToUs,
                sammActivationsTotal = sammAct?.total,
                sammActivationsPrevTotal = sammAct?.previousTotal,
                sammActivationsChangePct = sammAct?.changePct,
                sammActivationsRenewals = sammAct?.renewals,
                sammActivationsNew = sammAct?.newUsers,
                sammActivationsChanges = sammAct?.changes,
                sammActivationsByPlan = enrichedPlans,
                sammCardCostIqd = sammCardCost,
                sammPriceListLoaded = sammPriceList.isNotEmpty(),
                sammLoaded = (sammFin != null || sammAct != null || sammPriceList.isNotEmpty())
            )

            val partsAr = mutableListOf<String>()
            val partsEn = mutableListOf<String>()
            if (shouldFetchEl) {
                if (data.earthlinkLoaded) {
                    partsAr.add("إيرثلنك: بيانات مباشرة")
                    partsEn.add("EarthLink: live")
                } else {
                    partsAr.add("إيرثلنك: تعذّر الجلب (محلي فقط)")
                    partsEn.add("EarthLink: offline (local only)")
                }
            }
            if (shouldFetchSamm) {
                if (data.sammLoaded) {
                    partsAr.add("SAMM: تقرير حي")
                    partsEn.add("SAMM: live report")
                } else {
                    partsAr.add("SAMM: تعذّر الجلب (محلي فقط)")
                    partsEn.add("SAMM: offline (local only)")
                }
            }
            val statusAr = if (partsAr.isEmpty()) "بيانات محلية فقط" else partsAr.joinToString(" • ")
            val statusEn = if (partsEn.isEmpty()) "Local data only" else partsEn.joinToString(" • ")

            Triple(data, statusAr, statusEn)
        }
    }
}
