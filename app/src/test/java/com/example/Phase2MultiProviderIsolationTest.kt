package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.database.AppDatabase
import com.example.core.model.AccountPackage
import com.example.core.model.LocalAccount
import com.example.core.model.LocalLedgerEntry
import com.example.core.model.SasProviders
import com.example.core.network.EarthlinkSasGatewayAdapter
import com.example.core.network.SasGateway
import com.example.core.network.SasGatewayException
import com.example.core.network.SasGatewayRouter
import com.example.core.network.SasOperationResult
import com.example.core.network.SasSubscriberPresence
import com.example.core.network.SasSubscriberView
import com.example.core.network.SasVerificationOutcome
import com.example.core.network.samm.SammGatewayImpl
import com.example.core.network.samm.SammNetworkClient
import com.example.core.security.PreferenceManager
import com.example.core.sync.RemoteEntityValidationResult
import com.example.core.sync.RemoteEntityValidator
import com.example.data.repository.AuditRepositoryImpl
import com.example.data.repository.LocalAccountRepositoryImpl
import com.example.data.repository.LocalLedgerRepositoryImpl
import com.example.domain.repository.EarthlinkGateway
import com.example.ui.viewmodels.EarthlinkSearchViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Phase2MultiProviderIsolationTest
 *
 * Regression suite for Phase 2 fixes:
 * - #3: Scoped ispUserIndex to EARTHLINK so migrated SAMM subscribers keep full history and never collide
 * - #5: EarthLink PPPoE password endpoint + provider-aware extendUser on unlinked subscribers
 * - #4: Provider-keyed packages, costs, and currency isolation across EarthLink and SAMM
 * - #7: batchSetProvider enqueues SyncOutbox entries for every updated account
 * - #10: SAMM multi-page roster search throws on page 2+ HTTP failure instead of truncating
 * - #19: Cross-provider migration allows un-archiving while same-provider stays monotonic
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class Phase2MultiProviderIsolationTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var prefs: PreferenceManager
    private lateinit var accountRepo: LocalAccountRepositoryImpl
    private lateinit var ledgerRepo: LocalLedgerRepositoryImpl

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        prefs = PreferenceManager(context).apply {
            clearCredentials()
            setDemoMode(false)
            saveIspAdminUsername("el_admin")
            saveIspAdminPassword("el_pass")
            saveSammBaseUrl("https://samm.example.com")
            saveSammToken("samm_tok")
            setLastSelectedLoginProvider(SasProviders.EARTHLINK)
        }
        accountRepo = LocalAccountRepositoryImpl(db, db.localAccountDao(), db.syncOutboxDao())
        ledgerRepo = LocalLedgerRepositoryImpl(
            database = db,
            ledgerDao = db.localLedgerEntryDao(),
            accountDao = db.localAccountDao(),
            outboxDao = db.syncOutboxDao(),
            pendingDao = db.pendingExternalOperationDao()
        )
    }

    @After
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    /**
     * Claim: Migrated SAMM subscriber carrying an old EarthLink ispUserIndex retains full unified
     *        ledger history and never collides with an EarthLink subscriber whose ispUserIndex equals
     *        the SAMM customer's numeric ID.
     * Seam: ROBOLECTRIC tier (AppDatabase + LocalAccountRepositoryImpl + EarthlinkSearchViewModel).
     * Independent Oracle: getUnifiedLedgerForSubscriber(42, "ali@sacx", accAli.id, ALAMIRY)
     *                     returns Ali's entry only ("tx_ali"), zero entries from Charlie ("tx_charlie").
     */
    @Test
    fun migratedSubscriber_sammNumericId_retainsFullLedgerHistory_andNeverCollidesWithEarthlinkIndex() = runTest {
        val accAli = LocalAccount(
            id = "acc_ali_migrated",
            earthlinkUsername = "ali@sacx",
            displayName = "Ali Migrated",
            ispUserIndex = 36328246,
            ispSubscriberId = "42",
            operationProvider = SasProviders.ALAMIRY
        )
        val accCharlie = LocalAccount(
            id = "acc_charlie_el",
            earthlinkUsername = "charlie@sacx",
            displayName = "Charlie EL",
            ispUserIndex = 42,
            operationProvider = SasProviders.EARTHLINK
        )
        db.localAccountDao().insert(accAli)
        db.localAccountDao().insert(accCharlie)
        db.localLedgerEntryDao().insert(
            LocalLedgerEntry(
                id = "tx_ali",
                accountId = accAli.id,
                typeRaw = "took",
                amountIqd = 35_000.0,
                debtAfterIqd = 35_000.0,
                createdAt = 1000L
            )
        )
        db.localLedgerEntryDao().insert(
            LocalLedgerEntry(
                id = "tx_charlie",
                accountId = accCharlie.id,
                typeRaw = "took",
                amountIqd = 50_000.0,
                debtAfterIqd = 50_000.0,
                createdAt = 2000L
            )
        )

        val elGw = mock(EarthlinkGateway::class.java)
        val vm = EarthlinkSearchViewModel(
            gateway = elGw,
            localAccountRepository = accountRepo,
            localLedgerRepository = ledgerRepo,
            audit = AuditRepositoryImpl(db, db.auditLogDao()),
            prefs = prefs,
            sasGatewayRouter = SasGatewayRouter(EarthlinkSasGatewayAdapter(elGw), prefs)
        )

        val aliEntries = vm.getUnifiedLedgerForSubscriber(
            userIndex = 42,
            username = "ali@sacx",
            fallbackAccountId = accAli.id,
            provider = SasProviders.ALAMIRY
        ).first()

        assertEquals(listOf("tx_ali"), aliEntries.map { it.id })
    }

    /**
     * Claim: EarthlinkSearchViewModel.changeAccountPassword calls EarthlinkGateway.changeAccountPassword
     *        (PPPoE line password) and NEVER changeUserPassword (portal password) for EARTHLINK subscribers.
     * Seam: ROBOLECTRIC tier (EarthlinkSearchViewModel -> EarthlinkGateway).
     * Independent Oracle: changeAccountPassword called once; changeUserPassword called zero times.
     */
    @Test
    fun changeAccountPassword_earthlink_callsPppoeEndpointNotPortalPassword() = runTest {
        val acc = LocalAccount(
            id = "acc_pppoe",
            earthlinkUsername = "pppoe_user",
            displayName = "PPPoE User",
            ispUserIndex = 777,
            operationProvider = SasProviders.EARTHLINK
        )
        db.localAccountDao().insert(acc)

        val elGw = mock(EarthlinkGateway::class.java)
        `when`(elGw.changeAccountPassword(777, "pppoe_user", "new_line_pass")).thenReturn(true)
        val vm = EarthlinkSearchViewModel(
            gateway = elGw,
            localAccountRepository = accountRepo,
            localLedgerRepository = ledgerRepo,
            audit = AuditRepositoryImpl(db, db.auditLogDao()),
            prefs = prefs,
            sasGatewayRouter = SasGatewayRouter(EarthlinkSasGatewayAdapter(elGw), prefs)
        )

        vm.changeAccountPassword(777, "pppoe_user", "new_line_pass", explicitProvider = SasProviders.EARTHLINK).join()

        verify(elGw, times(1)).changeAccountPassword(777, "pppoe_user", "new_line_pass")
        verify(elGw, never()).changeUserPassword(anyInt(), anyString(), anyString())
    }

    /**
     * Claim: extendUser on an unlinked SAMM subscriber routes to SAMM even when global selectedProvider is EARTHLINK.
     * Seam: ROBOLECTRIC tier (EarthlinkSearchViewModel -> SasGatewayRouter).
     * Independent Oracle: SAMM extendSubscriberByDays called once; EarthLink extendUser called zero times.
     */
    @Test
    fun extendUser_unlinkedSammSubscriber_routesToSammEvenWhenGlobalProviderIsEarthlink() = runTest {
        val elGw = mock(EarthlinkGateway::class.java)
        val extendCalls = mutableListOf<Pair<String, Int>>()
        val sammGw = object : SasGateway {
            override val providerName: String = SasProviders.ALAMIRY
            override suspend fun checkConnection(): Boolean = true
            override suspend fun searchSubscribers(query: String, page: Int, pageSize: Int): List<SasSubscriberView> = emptyList()
            override suspend fun getSubscriber(username: String): SasSubscriberView? = null
            override suspend fun createSubscriber(username: String, planId: String, password: String, firstName: String, lastName: String, phone: String?) = SasOperationResult.Applied()
            override suspend fun suspendSubscriber(username: String) = SasOperationResult.Applied()
            override suspend fun activateSubscriber(username: String) = SasOperationResult.Applied()
            override suspend fun renewSubscriber(username: String) = SasOperationResult.Applied()
            override suspend fun extendSubscriberByDays(username: String, days: Int, nowMillis: Long): SasOperationResult {
                extendCalls.add(username to days)
                return SasOperationResult.Applied()
            }
            override suspend fun changePlan(username: String, newPlanId: String) = SasOperationResult.Applied()
            override suspend fun changePassword(username: String, newPassword: String) = SasOperationResult.Applied()
            override suspend fun verifyOperationOutcome(operationType: String, targetIdentifier: String, baselineEvidence: String?) = SasVerificationOutcome.VERIFIED_SUCCESS
        }

        val vm = EarthlinkSearchViewModel(
            gateway = elGw,
            localAccountRepository = accountRepo,
            localLedgerRepository = ledgerRepo,
            audit = AuditRepositoryImpl(db, db.auditLogDao()),
            prefs = prefs,
            sasGatewayRouter = SasGatewayRouter(EarthlinkSasGatewayAdapter(elGw), prefs) { _, _ -> sammGw }
        )
        vm.setSelectedProvider(SasProviders.EARTHLINK)

        vm.extendUser(userIndex = 42, userId = "samm_new", days = 3, explicitProvider = SasProviders.ALAMIRY).join()

        assertEquals(listOf("samm_new" to 3), extendCalls)
        verify(elGw, never()).extendUser(anyInt())
    }

    /**
     * Claim: packagesByProvider, getProviderPlanCost, and getProviderCurrency isolate SAMM from
     *        EARTHLINK even when global selectedProvider is EARTHLINK.
     * Seam: ROBOLECTRIC tier (EarthlinkSearchViewModel).
     * Independent Oracle: packagesByProvider[ALAMIRY] holds SAMM plans (canTest=false),
     *                     getProviderPlanCost("10", ALAMIRY) == 0.0, getProviderCurrency(ALAMIRY) == "IQD".
     */
    @Test
    fun providerScopedPackagesAndCost_isolatedBetweenEarthlinkAndSamm() = runTest {
        prefs.saveAuthToken("el_token")
        val elGw = mock(EarthlinkGateway::class.java)
        `when`(elGw.getPackages()).thenReturn(
            listOf(AccountPackage(1, "EL-Standard", canTest = true, price = 35_000.0))
        )
        val sammGw = object : SasGateway {
            override val providerName: String = SasProviders.ALAMIRY
            override suspend fun checkConnection(): Boolean = true
            override suspend fun searchSubscribers(query: String, page: Int, pageSize: Int): List<SasSubscriberView> = emptyList()
            override suspend fun getSubscriber(username: String): SasSubscriberView? = null
            override suspend fun createSubscriber(username: String, planId: String, password: String, firstName: String, lastName: String, phone: String?) = SasOperationResult.Applied()
            override suspend fun suspendSubscriber(username: String) = SasOperationResult.Applied()
            override suspend fun activateSubscriber(username: String) = SasOperationResult.Applied()
            override suspend fun renewSubscriber(username: String) = SasOperationResult.Applied()
            override suspend fun changePlan(username: String, newPlanId: String) = SasOperationResult.Applied()
            override suspend fun changePassword(username: String, newPassword: String) = SasOperationResult.Applied()
            override suspend fun verifyOperationOutcome(operationType: String, targetIdentifier: String, baselineEvidence: String?) = SasVerificationOutcome.VERIFIED_SUCCESS
            override suspend fun listPackages() = listOf(AccountPackage(10, "Owner", canTest = false, price = 0.0))
            override suspend fun getPlanPrice(planId: String): Double? = if (planId == "10") 0.0 else null
            override suspend fun getCurrencyLabel(): String? = "IQD"
        }

        val vm = EarthlinkSearchViewModel(
            gateway = elGw,
            localAccountRepository = accountRepo,
            localLedgerRepository = ledgerRepo,
            audit = AuditRepositoryImpl(db, db.auditLogDao()),
            prefs = prefs,
            sasGatewayRouter = SasGatewayRouter(EarthlinkSasGatewayAdapter(elGw), prefs) { _, _ -> sammGw }
        )
        vm.ensurePackagesLoaded(SasProviders.EARTHLINK, forceRefresh = true)
        vm.ensurePackagesLoaded(SasProviders.ALAMIRY, forceRefresh = true)

        assertEquals(listOf("EL-Standard"), vm.packagesByProvider.value[SasProviders.EARTHLINK]?.map { it.accountName })
        assertEquals(listOf("Owner"), vm.packagesByProvider.value[SasProviders.ALAMIRY]?.map { it.accountName })
        assertEquals(0.0, vm.getProviderPlanCost("10", SasProviders.ALAMIRY)!!, 0.001)
        assertEquals("IQD", vm.getProviderCurrency(SasProviders.ALAMIRY))
        verify(elGw, never()).getAccountCost(anyInt())
    }

    /**
     * Claim: batchSetProvider enqueues SyncOutbox entries for every updated account and clears stale packageName.
     * Seam: ROBOLECTRIC tier (LocalAccountRepositoryImpl -> Room + SyncOutboxDao).
     * Independent Oracle: 2 updated accounts -> 2 local_accounts outbox entries with operationProvider = ALAMIRY and packageName = null.
     */
    @Test
    fun batchSetProvider_enqueuesSyncOutboxForEveryUpdatedAccount() = runTest {
        val a1 = LocalAccount(id = "b_1", earthlinkUsername = "u1", displayName = "U1", packageName = "EL-Pkg", operationProvider = SasProviders.EARTHLINK)
        val a2 = LocalAccount(id = "b_2", earthlinkUsername = "u2", displayName = "U2", packageName = "EL-Pkg", operationProvider = SasProviders.EARTHLINK)
        db.localAccountDao().insert(a1)
        db.localAccountDao().insert(a2)

        val res = accountRepo.batchSetProvider(
            candidateAccountIds = listOf("b_1", "b_2"),
            targetProvider = SasProviders.ALAMIRY,
            presenceProbe = { SasSubscriberPresence.PRESENT }
        )
        assertEquals(2, res.updated)

        val outboxItems = db.syncOutboxDao().getAllOneShot().filter { it.entityType == "local_accounts" }
        assertEquals(2, outboxItems.size)
        assertEquals(setOf("b_1", "b_2"), outboxItems.map { it.entityId }.toSet())
        assertNull(db.localAccountDao().getByIdOneShot("b_1")!!.packageName)
    }

    /**
     * Claim: SammGatewayImpl.searchSubscribers throws SasGatewayException on page 2+ HTTP failure
     *        instead of returning a partial list that would falsely trigger disappearance archival.
     * Seam: MockWebServer -> SammGatewayImpl.
     * Independent Oracle: 1000-item page 1 (total=1500) + HTTP 500 on page 2 -> throws SasGatewayException.
     */
    @Test
    fun sammSearchSubscribers_page2HttpError_throwsInsteadOfReturningPartialRoster() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val itemsJson = (1..1000).joinToString(",") { i ->
                """{"id":$i,"username":"user_$i","firstname":"U","lastname":"$i"}"""
            }
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"total":1500,"items":[$itemsJson]}"""))
            server.enqueue(MockResponse().setResponseCode(500).setBody("""{"detail":"Internal Error"}"""))

            val gateway = SammGatewayImpl(SammNetworkClient(server.url("/").toString(), "tok").apiService)
            var thrown: Throwable? = null
            try {
                gateway.searchSubscribers("", page = 1, pageSize = 5000)
            } catch (t: Throwable) {
                thrown = t
            }
            assertTrue("Expected SasGatewayException on page 2 HTTP 500, got $thrown", thrown is SasGatewayException)
        } finally {
            server.shutdown()
        }
    }

    /**
     * Claim: RemoteEntityValidator accepts explicit isHistoryOnlySubscriber = false when
     *        operationProvider changes (migration), while keeping true monotonic on the same provider.
     * Seam: JVM headless unit test on RemoteEntityValidator.validateAndMapAccount.
     * Independent Oracle: Same provider -> true; cross-provider (EARTHLINK -> ALAMIRY) -> false.
     */
    @Test
    fun remoteEntityValidator_crossProviderMigration_allowsUnarchive_whileSameProviderStaysMonotonic() {
        val existingEl = LocalAccount(
            id = "acc_mig_1",
            displayName = "Mig User",
            operationProvider = SasProviders.EARTHLINK,
            isHistoryOnlySubscriber = true
        )

        val sameProvRes = RemoteEntityValidator.validateAndMapAccount(
            id = "acc_mig_1",
            d = mapOf(
                "displayName" to "Mig User",
                "operationProvider" to SasProviders.EARTHLINK,
                "isHistoryOnlySubscriber" to false
            ),
            remoteUpdatedAt = 2000L,
            existingLocalAccount = existingEl
        ) as RemoteEntityValidationResult.Valid
        assertTrue("Same-provider unarchive must remain blocked", sameProvRes.entity.isHistoryOnlySubscriber)

        val crossProvRes = RemoteEntityValidator.validateAndMapAccount(
            id = "acc_mig_1",
            d = mapOf(
                "displayName" to "Mig User",
                "operationProvider" to SasProviders.ALAMIRY,
                "isHistoryOnlySubscriber" to false
            ),
            remoteUpdatedAt = 3000L,
            existingLocalAccount = existingEl
        ) as RemoteEntityValidationResult.Valid
        assertFalse("Cross-provider migration must allow unarchive", crossProvRes.entity.isHistoryOnlySubscriber)
    }
}
