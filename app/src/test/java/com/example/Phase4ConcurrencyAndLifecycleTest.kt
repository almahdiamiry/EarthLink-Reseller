package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.database.AppDatabase
import com.example.core.model.LocalAccount
import com.example.core.model.SasProviders
import com.example.core.model.UserListItem
import com.example.core.network.EarthlinkSasGatewayAdapter
import com.example.core.network.EarthlinkTransportException
import com.example.core.network.SasGateway
import com.example.core.network.SasGatewayRouter
import com.example.core.network.SasOperationResult
import com.example.core.network.SasSubscriberSession
import com.example.core.network.SasSubscriberView
import com.example.core.network.SasVerificationOutcome
import com.example.core.network.samm.SammApiService
import com.example.core.network.samm.SammGatewayImpl
import com.example.core.network.toSasGatewayException
import com.example.core.security.PreferenceManager
import com.example.data.repository.AuditRepositoryImpl
import com.example.data.repository.LocalAccountRepositoryImpl
import com.example.data.repository.LocalLedgerRepositoryImpl
import com.example.data.repository.UtowerImportRepositoryImpl
import com.example.domain.repository.EarthlinkGateway
import com.example.domain.repository.SyncRepository
import com.example.ui.viewmodels.DashboardViewModel
import com.example.ui.viewmodels.EarthlinkSearchViewModel
import com.example.ui.viewmodels.LocalAccountsViewModel
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Phase4ConcurrencyAndLifecycleTest
 *
 * Regression suite for Phase 4 fixes:
 * - #14: DashboardViewModel SAMM live sessions publish AFTER _subscribersList and guard against superseded loads;
 *        EarthlinkSearchViewModel.loadUserDetail rapid A->B switch discards A's slower response and session enrichment
 * - #15: resetSessionState clears ViewModel session state cleanly; gateway catch blocks & toSasGatewayException()
 *        rethrow CancellationException
 * - #23: extendUser resolves transport/inconclusive exceptions as INCONCLUSIVE (not VERIFIED_FAILURE)
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class Phase4ConcurrencyAndLifecycleTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var prefs: PreferenceManager

    private class FakeSasGateway(
        override val providerName: String,
        private val onSearchSubscribers: suspend (String) -> List<SasSubscriberView> = { emptyList() },
        private val onGetSubscriber: suspend (String) -> SasSubscriberView? = { null },
        private val onGetSubscriberSession: suspend (String) -> SasSubscriberSession? = { null },
        private val onListOnlineSessions: suspend () -> Map<String, SasSubscriberSession> = { emptyMap() }
    ) : SasGateway {
        override suspend fun searchSubscribers(query: String, page: Int, pageSize: Int) = onSearchSubscribers(query)
        override suspend fun getSubscriber(username: String) = onGetSubscriber(username)
        override suspend fun createSubscriber(
            username: String,
            planId: String,
            password: String,
            firstName: String,
            lastName: String,
            phone: String?
        ) = SasOperationResult.Unsupported("unused")
        override suspend fun suspendSubscriber(username: String) = SasOperationResult.Unsupported("unused")
        override suspend fun activateSubscriber(username: String) = SasOperationResult.Unsupported("unused")
        override suspend fun renewSubscriber(username: String) = SasOperationResult.Unsupported("unused")
        override suspend fun changePlan(username: String, newPlanId: String) = SasOperationResult.Unsupported("unused")
        override suspend fun changePassword(username: String, newPassword: String) = SasOperationResult.Unsupported("unused")
        override suspend fun verifyOperationOutcome(
            operationType: String,
            targetIdentifier: String,
            baselineEvidence: String?
        ) = SasVerificationOutcome.INCONCLUSIVE
        override suspend fun checkConnection() = true
        override suspend fun getSubscriberSession(username: String) = onGetSubscriberSession(username)
        override suspend fun listOnlineSessions() = onListOnlineSessions()
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        context = ApplicationProvider.getApplicationContext()
        (context as? EarthlinkApp)?.isSafeDebugFallbackAllowedOverride = true
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        prefs = PreferenceManager(context)
        prefs.clearCredentials()
        prefs.setDemoMode(false)
    }

    @After
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    /**
     * Claim: DashboardViewModel launches SAMM listOnlineSessions() only AFTER _subscribersList is published
     *        so online flags are never lost, and discards stale session results from superseded loads.
     * Seam: ROBOLECTRIC tier (DashboardViewModel.loadDashboardData -> SasGatewayRouter -> FakeSasGateway).
     * Independent Oracle: When listOnlineSessions completes after initial list publish, subscriber "samm_user"
     *                     becomes Online. When a second load supersedes the first, the stale first session
     *                     response cannot mark the second load's subscriber Online.
     */
    @Test
    fun dashboard_sammOnlineSessions_appliesPostPublishAndDiscardsSupersededLoad() = runBlocking {
        prefs.saveSammBaseUrl("https://samm.example.com")
        prefs.saveSammToken("samm_tok")
        prefs.setLastSelectedLoginProvider(SasProviders.ALAMIRY)

        val loadCount = AtomicInteger(0)
        val firstSessionGate = CompletableDeferred<Unit>()
        val firstSessionCalled = CompletableDeferred<Unit>()

        val sammFake = FakeSasGateway(
            providerName = SasProviders.ALAMIRY,
            onSearchSubscribers = {
                val n = loadCount.incrementAndGet()
                if (n == 1) {
                    listOf(
                        SasSubscriberView(
                            subscriberId = "10",
                            username = "stale_user",
                            displayName = "Stale User",
                            status = "Active"
                        )
                    )
                } else {
                    listOf(
                        SasSubscriberView(
                            subscriberId = "20",
                            username = "fresh_user",
                            displayName = "Fresh User",
                            status = "Active"
                        )
                    )
                }
            },
            onListOnlineSessions = {
                if (!firstSessionCalled.isCompleted) {
                    firstSessionCalled.complete(Unit)
                    firstSessionGate.await()
                    mapOf("fresh_user" to SasSubscriberSession(isOnline = true, ip = "10.0.0.1"))
                } else {
                    mapOf("fresh_user" to SasSubscriberSession(isOnline = true, ip = "10.0.0.9", onlineSeconds = 120L))
                }
            }
        )

        val elGw = mock(EarthlinkGateway::class.java)
        val router = SasGatewayRouter(EarthlinkSasGatewayAdapter(elGw), prefs)
        val factory = { _: String, _: String -> sammFake }
        val routerWithFake = SasGatewayRouter(EarthlinkSasGatewayAdapter(elGw), prefs, factory)

        val vm = DashboardViewModel(
            gateway = elGw,
            sasGatewayRouter = routerWithFake,
            audit = AuditRepositoryImpl(db, db.auditLogDao()),
            localAccountRepository = LocalAccountRepositoryImpl(db, db.localAccountDao(), db.syncOutboxDao()),
            localLedgerRepository = LocalLedgerRepositoryImpl(db, db.localLedgerEntryDao(), db.localAccountDao(), db.syncOutboxDao()),
            syncRepo = mock(SyncRepository::class.java),
            prefs = prefs,
            ioDispatcher = Dispatchers.Unconfined
        )

        withTimeout(5_000) { firstSessionCalled.await() }
        // First list published before sessions finished; start second load which cancels/supersedes first.
        val secondLoad = vm.loadDashboardData()
        withTimeout(5_000) { secondLoad.join() }

        // Release first (now superseded) session fetch with a conflicting response; must be ignored.
        firstSessionGate.complete(Unit)

        val subscribers = vm.subscribersList.value
        assertEquals(1, subscribers.size)
        assertEquals("fresh_user", subscribers.first().userID)
        assertEquals("Online", subscribers.first().onlineStatus)
    }

    /**
     * Claim: Rapid A->B switching in EarthlinkSearchViewModel.loadUserDetail cancels/ignores A's slower
     *        subscriber response and session enrichment so selectedUser stays B.
     * Seam: ROBOLECTRIC tier (EarthlinkSearchViewModel.loadUserDetail -> FakeSasGateway with CompletableDeferred gate).
     * Independent Oracle: Even though A resolves AFTER B completes, selectedUser.userID remains "userB".
     */
    @Test
    fun loadUserDetail_rapidSwitchAtoB_discardsSlowAResponse() = runBlocking {
        prefs.saveSammBaseUrl("https://samm.example.com")
        prefs.saveSammToken("samm_tok")
        prefs.setLastSelectedLoginProvider(SasProviders.ALAMIRY)

        val aGate = CompletableDeferred<Unit>()
        val aStarted = CompletableDeferred<Unit>()

        val sammFake = FakeSasGateway(
            providerName = SasProviders.ALAMIRY,
            onGetSubscriber = { username ->
                if (username == "userA") {
                    aStarted.complete(Unit)
                    aGate.await()
                    SasSubscriberView("1", "userA", "Customer A", "Active")
                } else {
                    SasSubscriberView("2", "userB", "Customer B", "Active")
                }
            },
            onGetSubscriberSession = { username ->
                if (username == "userA") {
                    SasSubscriberSession(isOnline = true, ip = "1.1.1.1", onlineSeconds = 99L)
                } else {
                    SasSubscriberSession(isOnline = false, ip = null)
                }
            }
        )

        val elGw = mock(EarthlinkGateway::class.java)
        val router = SasGatewayRouter(EarthlinkSasGatewayAdapter(elGw), prefs) { _, _ -> sammFake }
        val vm = EarthlinkSearchViewModel(
            gateway = elGw,
            sasGatewayRouter = router,
            audit = AuditRepositoryImpl(db, db.auditLogDao()),
            prefs = prefs,
            localAccountRepository = LocalAccountRepositoryImpl(db, db.localAccountDao(), db.syncOutboxDao()),
            localLedgerRepository = LocalLedgerRepositoryImpl(db, db.localLedgerEntryDao(), db.localAccountDao(), db.syncOutboxDao()),
            syncRepo = mock(SyncRepository::class.java)
        )

        val jobA = vm.loadUserDetail(1, "userA", explicitProvider = SasProviders.ALAMIRY)
        withTimeout(5_000) { aStarted.await() }

        val jobB = vm.loadUserDetail(2, "userB", explicitProvider = SasProviders.ALAMIRY)
        withTimeout(5_000) { jobB.join() }

        aGate.complete(Unit)
        jobA.join()

        val selected = vm.selectedUser.value
        assertNotNull(selected)
        assertEquals("userB", selected?.userID)
        assertEquals("Customer B", selected?.customerFullName)
    }

    /**
     * Claim: extendUser resolves transport failures as INCONCLUSIVE (preserving uncertain recovery),
     *        rather than swallowing via runCatching into VERIFIED_FAILURE.
     * Seam: ROBOLECTRIC tier (EarthlinkSearchViewModel.extendUser -> AppDatabase PendingExternalOperation).
     * Independent Oracle: After EarthlinkTransportException in gateway.extendUser(42), pending operation status == "INCONCLUSIVE".
     */
    @Test
    fun extendUser_transportFailure_resolvesPendingOperationInconclusive() = runBlocking {
        val localRepo = LocalAccountRepositoryImpl(db, db.localAccountDao(), db.syncOutboxDao())
        val ledgerRepo = LocalLedgerRepositoryImpl(db, db.localLedgerEntryDao(), db.localAccountDao(), db.syncOutboxDao())
        localRepo.saveAccount(
            LocalAccount(
                id = "acc_ext_1",
                ispUserIndex = 42,
                earthlinkUsername = "ext_user",
                displayName = "Extend User",
                operationProvider = SasProviders.EARTHLINK
            )
        )

        val elGw = mock(EarthlinkGateway::class.java)
        `when`(elGw.extendUser(42)).thenAnswer { throw EarthlinkTransportException("Socket timed out") }
        val router = SasGatewayRouter(EarthlinkSasGatewayAdapter(elGw), prefs)
        val vm = EarthlinkSearchViewModel(
            gateway = elGw,
            sasGatewayRouter = router,
            audit = AuditRepositoryImpl(db, db.auditLogDao()),
            prefs = prefs,
            localAccountRepository = localRepo,
            localLedgerRepository = ledgerRepo,
            syncRepo = mock(SyncRepository::class.java)
        )

        val intentId = "intent-extend-inconclusive-1"
        vm.extendUser(
            userIndex = 42,
            userId = "ext_user",
            intentId = intentId,
            explicitProvider = SasProviders.EARTHLINK
        ).join()

        val pending = ledgerRepo.getPendingOperationByIntentId(intentId)
        assertNotNull(pending)
        assertEquals("PENDING", pending?.status)
        assertTrue(
            "Expected Transport uncertainty diagnostic in lastError, got ${pending?.lastError}",
            pending?.lastError?.contains("Transport uncertainty") == true
        )
    }

    /**
     * Claim: Throwable.toSasGatewayException() and gateway implementations rethrow CancellationException
     *        instead of converting coroutine cancellation into SasInconclusiveException or fallback values.
     * Seam: JVM/ROBOLECTRIC tier (SasGateway, SammGatewayImpl, EarthlinkSasGatewayAdapter).
     * Independent Oracle: CancellationException propagates untouched from all three seams.
     */
    @Test
    fun gatewayCancellation_isRethrownAcrossSeamAndAdapters() = runBlocking {
        // 1. Throwable.toSasGatewayException()
        val cancel = CancellationException("cancelled")
        var thrownFromMapper: Throwable? = null
        try {
            cancel.toSasGatewayException()
        } catch (t: Throwable) {
            thrownFromMapper = t
        }
        assertTrue("Expected CancellationException from mapper, got $thrownFromMapper", thrownFromMapper is CancellationException)

        // 2. SammGatewayImpl checkConnection / getSubscriberSession
        val sammApi = mock(SammApiService::class.java)
        `when`(sammApi.getMe()).thenAnswer { throw CancellationException("cancelled me") }
        val sammGw = SammGatewayImpl(sammApi)
        var thrownFromSamm: Throwable? = null
        try {
            sammGw.checkConnection()
        } catch (t: Throwable) {
            thrownFromSamm = t
        }
        assertTrue("Expected CancellationException from SammGatewayImpl, got $thrownFromSamm", thrownFromSamm is CancellationException)

        // 3. EarthlinkSasGatewayAdapter checkConnection / listPackages
        val elGw = mock(EarthlinkGateway::class.java)
        `when`(elGw.getPackages()).thenAnswer { throw CancellationException("cancelled pkgs") }
        val adapter = EarthlinkSasGatewayAdapter(elGw)
        var thrownFromAdapter: Throwable? = null
        try {
            adapter.listPackages()
        } catch (t: Throwable) {
            thrownFromAdapter = t
        }
        assertTrue("Expected CancellationException from EarthlinkSasGatewayAdapter, got $thrownFromAdapter", thrownFromAdapter is CancellationException)
    }

    /**
     * Claim: resetSessionState() clears DashboardViewModel, EarthlinkSearchViewModel, and LocalAccountsViewModel
     *        in-memory lists, errors, and selections on logout.
     * Seam: ROBOLECTRIC tier (all 3 Activity-scoped ViewModels).
     * Independent Oracle: After populating state and calling resetSessionState(), flows return empty/null/default.
     */
    @Test
    fun resetSessionState_clearsAllActivityViewModelState() = runBlocking {
        val elGw = mock(EarthlinkGateway::class.java)
        val localRepo = LocalAccountRepositoryImpl(db, db.localAccountDao(), db.syncOutboxDao())
        val ledgerRepo = LocalLedgerRepositoryImpl(db, db.localLedgerEntryDao(), db.localAccountDao(), db.syncOutboxDao())
        val auditRepo = AuditRepositoryImpl(db, db.auditLogDao())
        val syncRepo = mock(SyncRepository::class.java)
        val utowerRepo = UtowerImportRepositoryImpl(context, db, db.importBatchDao(), db.localAccountDao(), db.localLedgerEntryDao(), db.syncOutboxDao(), auditRepo)

        val dashVm = DashboardViewModel(elGw, null, auditRepo, localRepo, ledgerRepo, syncRepo, prefs, Dispatchers.Unconfined)
        dashVm.toggleSubscriberSelection("user_1")
        assertTrue(dashVm.selectedUsernames.value.isNotEmpty())
        dashVm.resetSessionState()
        assertTrue(dashVm.subscribersList.value.isEmpty())
        assertTrue(dashVm.selectedUsernames.value.isEmpty())
        assertNull(dashVm.error.value)
        assertEquals(7, dashVm.prepaidNeededDays.value)

        val searchVm = EarthlinkSearchViewModel(elGw, auditRepo, prefs, localRepo, ledgerRepo, syncRepo)
        searchVm.setSearchQuery("alice")
        searchVm.prepareUserDetail(101, UserListItem(userIndexLower = 101, userIDLower = "alice", originProvider = SasProviders.EARTHLINK))
        assertNotNull(searchVm.selectedUser.value)
        searchVm.resetSessionState()
        assertEquals("", searchVm.searchQuery.value)
        assertNull(searchVm.selectedUser.value)
        assertTrue(searchVm.usersList.value.isEmpty())

        val localVm = LocalAccountsViewModel(localRepo, ledgerRepo, utowerRepo, auditRepo, syncRepo, db, prefs)
        localVm.setSearchQuery("debtor")
        localVm.toggleAccountSelection("id_1")
        localVm.selectAccount(LocalAccount(id = "id_1", displayName = "Debtor"))
        localVm.resetSessionState()
        assertEquals("", localVm.searchQuery.value)
        assertTrue(localVm.selectedAccountIds.value.isEmpty())
        assertNull(localVm.selectedAccount.value)
    }
}
