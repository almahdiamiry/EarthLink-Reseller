package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.database.AppDatabase
import com.example.core.model.LocalAccount
import com.example.core.model.LocalLedgerEntry
import com.example.core.model.SasProviders
import com.example.core.network.EarthlinkSasGatewayAdapter
import com.example.core.network.SasGateway
import com.example.core.network.SasGatewayRouter
import com.example.core.network.SasOperationResult
import com.example.core.network.SasSubscriberView
import com.example.core.network.SasVerificationOutcome
import com.example.core.security.PreferenceManager
import com.example.data.repository.AuditRepositoryImpl
import com.example.data.repository.LocalAccountRepositoryImpl
import com.example.data.repository.LocalLedgerRepositoryImpl
import com.example.data.repository.UtowerImportRepositoryImpl
import com.example.domain.repository.EarthlinkGateway
import com.example.domain.repository.SyncRepository
import com.example.ui.viewmodels.AuthViewModel
import com.example.ui.viewmodels.EarthlinkSearchViewModel
import com.example.ui.viewmodels.LocalAccountsViewModel
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Phase6AuditGapRemediationTest
 *
 * Regression suite for the 6 post-remediation audit gaps:
 * - #1: AuthViewModel.saveIspAdminCredentials saves ISP admin credentials before clearing direct KEY_TOKEN,
 *       so prefs.isLoggedInFlow never dips to false mid-call.
 * - #2: EarthlinkSearchViewModel.renewSammUser fails closed when price & account are null instead of
 *       fabricating a 40,000 IQD charge.
 * - #3: LocalAccountsViewModel.selectAccount isolates ledger history by account.operationProvider when a
 *       username exists on both EARTHLINK and ALAMIRY.
 * - #4: EarthlinkSearchViewModel.refillUser passes SasProviders.EARTHLINK to findActiveAccountsBySubscriberIdentity
 *       so an EarthLink-only renewal does not collide with an ALAMIRY row sharing the same username.
 * - #5: EarthlinkSearchViewModel.toggleUserActive forwards explicitProvider = accountProvider into loadUserDetail
 *       so post-toggle refresh queries the account's actual provider even when global selectedProvider differs.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class Phase6AuditGapRemediationTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var prefs: PreferenceManager
    private val activeViewModels = mutableListOf<EarthlinkSearchViewModel>()

    private class FakeSasGateway(
        override val providerName: String,
        private val onGetSubscriber: suspend (String) -> SasSubscriberView? = { null },
        private val onSuspendSubscriber: suspend (String) -> SasOperationResult = { SasOperationResult.Applied() },
        private val onRenewSubscriber: suspend (String) -> SasOperationResult = { SasOperationResult.Applied() }
    ) : SasGateway {
        override suspend fun searchSubscribers(query: String, page: Int, pageSize: Int) = emptyList<SasSubscriberView>()
        override suspend fun getSubscriber(username: String) = onGetSubscriber(username)
        override suspend fun createSubscriber(
            username: String,
            planId: String,
            password: String,
            firstName: String,
            lastName: String,
            phone: String?
        ) = SasOperationResult.Unsupported("unused")
        override suspend fun suspendSubscriber(username: String) = onSuspendSubscriber(username)
        override suspend fun activateSubscriber(username: String) = SasOperationResult.Applied()
        override suspend fun renewSubscriber(username: String) = onRenewSubscriber(username)
        override suspend fun changePlan(username: String, newPlanId: String) = SasOperationResult.Unsupported("unused")
        override suspend fun changePassword(username: String, newPassword: String) = SasOperationResult.Unsupported("unused")
        override suspend fun verifyOperationOutcome(
            operationType: String,
            targetIdentifier: String,
            baselineEvidence: String?
        ) = SasVerificationOutcome.INCONCLUSIVE
        override suspend fun checkConnection() = true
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
        runBlocking { activeViewModels.forEach { it.cancelAndJoinActiveJobs() } }
        activeViewModels.clear()
        db.close()
        Dispatchers.resetMain()
    }

    /**
     * Claim: Saving ISP admin credentials for the first time while signed in with a direct EarthLink JWT
     *        must never emit `false` on isLoggedInFlow, while still clearing direct KEY_TOKEN and cached API token.
     * Seam: ROBOLECTRIC tier (AuthViewModel.saveIspAdminCredentials -> PreferenceManager.isLoggedInFlow).
     * Independent Oracle: Observed emissions contain zero `false` values, getAuthToken() == null,
     *                     getEarthlinkApiToken() == null, and isEarthlinkConfigured() == true.
     */
    @Test
    fun saveIspAdminCredentials_directEarthlinkUser_neverDropsIsLoggedInToFalse() = runBlocking {
        prefs.saveAuthToken("direct_jwt_token")
        prefs.saveEarthlinkApiToken("cached_direct_api_tok")
        assertNull(prefs.getIspAdminUsername())
        assertFalse(prefs.isSammConfigured())
        assertTrue(prefs.isLoggedInFlow.value)

        val elGw = mock(EarthlinkGateway::class.java)
        val syncRepo = mock(SyncRepository::class.java)
        val authVm = AuthViewModel(
            gateway = elGw,
            prefs = prefs,
            audit = AuditRepositoryImpl(db, db.auditLogDao()),
            syncRepo = syncRepo
        )

        val emissions = mutableListOf<Boolean>()
        val collectJob = launch {
            prefs.isLoggedInFlow.collect { emissions.add(it) }
        }

        authVm.saveIspAdminCredentials("isp_admin_user", "isp_admin_pass")
        collectJob.cancel()

        assertFalse("isLoggedInFlow must never dip to false during credential save: $emissions", emissions.contains(false))
        assertNull(prefs.getAuthToken())
        assertNull(prefs.getEarthlinkApiToken())
        assertEquals("isp_admin_user", prefs.getIspAdminUsername())
        assertTrue(prefs.isEarthlinkConfigured())
    }

    /**
     * Claim: EarthlinkSearchViewModel.renewSammUser fails closed when both explicit `price` and `account`
     *        are null rather than fabricating a 40,000 IQD charge.
     * Seam: ROBOLECTRIC tier (EarthlinkSearchViewModel.renewSammUser -> AppDatabase / FakeSasGateway).
     * Independent Oracle: Error mentions "missing package price", gateway renewSubscriber called 0 times,
     *                     and pending_external_operations + local_ledger_entries remain empty.
     */
    @Test
    fun renewSammUser_missingPriceAndAccount_failsClosedWithoutFabricating40000() = runBlocking {
        prefs.saveSammBaseUrl("https://samm.example.com")
        prefs.saveSammToken("samm_tok")

        val renewCalls = AtomicInteger(0)
        val sammFake = FakeSasGateway(
            providerName = SasProviders.ALAMIRY,
            onGetSubscriber = { SasSubscriberView("10", "samm_no_price", "No Price", "Active") },
            onRenewSubscriber = {
                renewCalls.incrementAndGet()
                SasOperationResult.Applied()
            }
        )

        val elGw = mock(EarthlinkGateway::class.java)
        val router = SasGatewayRouter(EarthlinkSasGatewayAdapter(elGw), prefs) { _, _ -> sammFake }
        val localRepo = LocalAccountRepositoryImpl(db, db.localAccountDao(), db.syncOutboxDao())
        val ledgerRepo = LocalLedgerRepositoryImpl(db, db.localLedgerEntryDao(), db.localAccountDao(), db.syncOutboxDao())
        val vm = EarthlinkSearchViewModel(
            gateway = elGw,
            sasGatewayRouter = router,
            audit = AuditRepositoryImpl(db, db.auditLogDao()),
            prefs = prefs,
            localAccountRepository = localRepo,
            localLedgerRepository = ledgerRepo,
            syncRepo = mock(SyncRepository::class.java)
        ).also { activeViewModels += it }

        vm.renewSammUser(userId = "samm_no_price", price = null, account = null).join()

        assertTrue(
            "Expected missing package price error, got: ${vm.error.value}",
            vm.error.value?.contains("missing package price", ignoreCase = true) == true
        )
        assertEquals(0, renewCalls.get())
        assertTrue(ledgerRepo.getAllPendingOperations().isEmpty())
        assertTrue(db.localLedgerEntryDao().getAllOneShot().isEmpty())
    }

    /**
     * Claim: LocalAccountsViewModel.selectAccount filters peer accounts by account.operationProvider
     *        so shared usernames across EARTHLINK and ALAMIRY do not leak ledger rows into each other.
     * Seam: ROBOLECTRIC tier (LocalAccountsViewModel.selectAccount -> LocalAccountRepository -> AppDatabase).
     * Independent Oracle: Selecting the ALAMIRY account yields only the ALAMIRY ledger entry (count = 1).
     */
    @Test
    fun localAccountsSelectAccount_isolatesLedgersByProviderWhenUsernameShared() = runBlocking {
        val localRepo = LocalAccountRepositoryImpl(db, db.localAccountDao(), db.syncOutboxDao())
        val ledgerRepo = LocalLedgerRepositoryImpl(db, db.localLedgerEntryDao(), db.localAccountDao(), db.syncOutboxDao())
        val auditRepo = AuditRepositoryImpl(db, db.auditLogDao())
        val utowerRepo = UtowerImportRepositoryImpl(
            context, db, db.importBatchDao(), db.localAccountDao(), db.localLedgerEntryDao(), db.syncOutboxDao(), auditRepo
        )

        val elAcc = LocalAccount(
            id = "acc_el_shared",
            earthlinkUsername = "shared_u",
            displayName = "Shared EL",
            debtIqd = 10_000.0,
            operationProvider = SasProviders.EARTHLINK
        )
        val sammAcc = LocalAccount(
            id = "acc_samm_shared",
            earthlinkUsername = "shared_u",
            displayName = "Shared SAMM",
            debtIqd = 25_000.0,
            operationProvider = SasProviders.ALAMIRY
        )
        db.localAccountDao().insert(elAcc)
        db.localAccountDao().insert(sammAcc)
        db.localLedgerEntryDao().insert(
            LocalLedgerEntry(
                id = "led_el_1",
                accountId = "acc_el_shared",
                typeRaw = "took",
                amountIqd = 10_000.0,
                debtAfterIqd = 10_000.0,
                note = "EarthLink renewal"
            )
        )
        db.localLedgerEntryDao().insert(
            LocalLedgerEntry(
                id = "led_samm_1",
                accountId = "acc_samm_shared",
                typeRaw = "took",
                amountIqd = 25_000.0,
                debtAfterIqd = 25_000.0,
                note = "SAMM renewal"
            )
        )

        val localVm = LocalAccountsViewModel(
            localRepo = localRepo,
            ledgerRepo = ledgerRepo,
            utowerRepo = utowerRepo,
            audit = auditRepo,
            syncRepo = mock(SyncRepository::class.java),
            appDatabase = db,
            prefs = prefs
        )

        localVm.selectAccount(sammAcc)
        val entries = withTimeout(5_000) { localVm.ledgerEntries.first { it.isNotEmpty() } }

        assertEquals(1, entries.size)
        assertEquals("led_samm_1", entries.single().id)
        assertEquals("acc_samm_shared", entries.single().accountId)
    }

    /**
     * Claim: EarthlinkSearchViewModel.refillUser resolves strictly to the active EARTHLINK account when an
     *        active ALAMIRY account shares the same username and neither selectedUser nor account holds an index.
     * Seam: ROBOLECTRIC tier (EarthlinkSearchViewModel.refillUser -> LocalAccountRepositoryImpl -> AppDatabase).
     * Independent Oracle: refillUser succeeds (error == null) and writes the ledger entry under "acc_el_dual"
     *                     with 0 entries written to "acc_samm_dual".
     */
    @Test
    fun refillUser_earthlinkAccountWithSharedSammUsername_resolvesEarthlinkAccountWithoutAmbiguity() = runBlocking {
        prefs.saveDepositPassword("dep_secret")
        prefs.setLastSelectedLoginProvider(SasProviders.EARTHLINK)

        val localRepo = LocalAccountRepositoryImpl(db, db.localAccountDao(), db.syncOutboxDao())
        val ledgerRepo = LocalLedgerRepositoryImpl(db, db.localLedgerEntryDao(), db.localAccountDao(), db.syncOutboxDao())
        db.localAccountDao().insert(
            LocalAccount(
                id = "acc_el_dual",
                ispUserIndex = null,
                earthlinkUsername = "dual_u",
                displayName = "Dual EL",
                currentPriceIqd = 35_000.0,
                operationProvider = SasProviders.EARTHLINK
            )
        )
        db.localAccountDao().insert(
            LocalAccount(
                id = "acc_samm_dual",
                ispUserIndex = null,
                earthlinkUsername = "dual_u",
                displayName = "Dual SAMM",
                currentPriceIqd = 35_000.0,
                operationProvider = SasProviders.ALAMIRY
            )
        )

        val elGw = mock(EarthlinkGateway::class.java)
        `when`(elGw.refillUserDeposit("dual_u", "dep_secret")).thenReturn(true)
        val router = SasGatewayRouter(EarthlinkSasGatewayAdapter(elGw), prefs)
        val vm = EarthlinkSearchViewModel(
            gateway = elGw,
            sasGatewayRouter = router,
            audit = AuditRepositoryImpl(db, db.auditLogDao()),
            prefs = prefs,
            localAccountRepository = localRepo,
            localLedgerRepository = ledgerRepo,
            syncRepo = mock(SyncRepository::class.java)
        ).also { activeViewModels += it }

        vm.refillUser(userId = "dual_u", price = 35_000.0, account = null).join()

        assertNull("Expected refillUser to disambiguate EARTHLINK row, got error=${vm.error.value}", vm.error.value)
        val elLedger = db.localLedgerEntryDao().getByAccountIdOneShot("acc_el_dual")
        val sammLedger = db.localLedgerEntryDao().getByAccountIdOneShot("acc_samm_dual")
        assertEquals(1, elLedger.size)
        assertEquals(0, sammLedger.size)
    }

    /**
     * Claim: EarthlinkSearchViewModel.toggleUserActive passes explicitProvider = accountProvider when refreshing
     *        loadUserDetail, so an ALAMIRY toggle refreshes from SAMM even while global selectedProvider is EARTHLINK.
     * Seam: ROBOLECTRIC tier (EarthlinkSearchViewModel.toggleUserActive -> loadUserDetail -> SasGatewayRouter).
     * Independent Oracle: SAMM FakeSasGateway.getSubscriber("samm_toggle_u") is invoked and
     *                     EarthlinkGateway.getUserDetail(99) is never invoked.
     */
    @Test
    fun toggleUserActive_refreshesDetailAgainstAccountProviderNotGlobalSelectedProvider(): Unit = runBlocking {
        prefs.saveAuthToken("el_tok")
        prefs.saveSammBaseUrl("https://samm.example.com")
        prefs.saveSammToken("samm_tok")
        prefs.setLastSelectedLoginProvider(SasProviders.EARTHLINK)

        val localRepo = LocalAccountRepositoryImpl(db, db.localAccountDao(), db.syncOutboxDao())
        val ledgerRepo = LocalLedgerRepositoryImpl(db, db.localLedgerEntryDao(), db.localAccountDao(), db.syncOutboxDao())
        localRepo.saveAccount(
            LocalAccount(
                id = "acc_samm_toggle",
                earthlinkUsername = "samm_toggle_u",
                displayName = "SAMM Toggle",
                operationProvider = SasProviders.ALAMIRY
            )
        )

        val suspendCalled = CompletableDeferred<Unit>()
        val getSubscriberCalled = CompletableDeferred<Unit>()
        val sammFake = FakeSasGateway(
            providerName = SasProviders.ALAMIRY,
            onSuspendSubscriber = {
                suspendCalled.complete(Unit)
                SasOperationResult.Applied()
            },
            onGetSubscriber = { username ->
                if (username == "samm_toggle_u") {
                    getSubscriberCalled.complete(Unit)
                }
                SasSubscriberView("99", "samm_toggle_u", "SAMM Toggle", "Suspended")
            }
        )

        val elGw = mock(EarthlinkGateway::class.java)
        val router = SasGatewayRouter(EarthlinkSasGatewayAdapter(elGw), prefs) { _, _ -> sammFake }
        val vm = EarthlinkSearchViewModel(
            gateway = elGw,
            sasGatewayRouter = router,
            audit = AuditRepositoryImpl(db, db.auditLogDao()),
            prefs = prefs,
            localAccountRepository = localRepo,
            localLedgerRepository = ledgerRepo,
            syncRepo = mock(SyncRepository::class.java)
        ).also { activeViewModels += it }
        assertEquals(SasProviders.EARTHLINK, vm.selectedProvider.value)

        vm.toggleUserActive(
            userIndex = 99,
            userId = "samm_toggle_u",
            active = false,
            explicitProvider = SasProviders.ALAMIRY
        ).join()

        withTimeout(5_000) { suspendCalled.await() }
        withTimeout(5_000) { getSubscriberCalled.await() }
        verify(elGw, never()).getUserDetail(99)
    }
}
