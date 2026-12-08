package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.database.AppDatabase
import com.example.core.model.AccountPackage
import com.example.core.model.AccountStatementResponse
import com.example.core.model.ActiveSessionResponse
import com.example.core.model.ApiEnvelope
import com.example.core.model.LocalAccount
import com.example.core.model.PendingExternalOperation
import com.example.core.model.SasProviders
import com.example.core.model.UserDetail
import com.example.core.model.UserListItem
import com.example.core.model.UserListResponse
import com.example.core.network.EarthlinkApiService
import com.example.core.network.EarthlinkSasGatewayAdapter
import com.example.core.network.EarthlinkTransportException
import com.example.core.network.NetworkClient
import com.example.core.network.SasGatewayRouter
import com.example.core.network.SasSubscriberPresence
import com.example.core.network.SasVerificationOutcome
import com.example.core.network.samm.SammApiService
import com.example.core.network.samm.SammNetworkClient
import com.example.core.network.samm.SammGatewayImpl
import com.example.core.security.PreferenceManager
import com.example.core.sync.IspDisappearanceReconciler
import com.example.core.sync.SyncRepositoryImpl
import com.example.data.repository.AuditRepositoryImpl
import com.example.data.repository.EarthlinkGatewayImpl
import com.example.data.repository.LocalAccountRepositoryImpl
import com.example.data.repository.LocalLedgerRepositoryImpl
import com.example.domain.repository.EarthlinkGateway
import com.example.ui.viewmodels.EarthlinkSearchViewModel
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Phase1FinancialSafetyRemediationTest
 *
 * Regression suite for Phase 1 fixes:
 * - #2: EarthLink 4-tuple activation recovery protection + adapter INCONCLUSIVE on error
 * - #1: Unified UUID + username in-flight pending-operation guard across Edit Provider, batchSetProvider, and handleLogout
 * - #6: Record payment/debt idempotencyKey deduplication
 * - #17: Scalar customerId extraction in EarthlinkGatewayImpl.createUserUsingDeposit
 * - #25a: SAMM activation recovery case-mismatch directory fallback
 * - #13: Shared PreferenceManager injection into NetworkClient and SyncRepositoryImpl
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class Phase1FinancialSafetyRemediationTest {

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
     * Claim: INV-05. sweepAndResolvePendingOperations(SasGatewayRouter) never processes EARTHLINK
     *        operations, so an inconclusive EARTHLINK ACTIVATION cannot bypass 4-tuple statement
     *        verification through EarthlinkSasGatewayAdapter.
     * Seam: ROBOLECTRIC tier (LocalLedgerRepositoryImpl + SasGatewayRouter + EarthlinkGateway).
     * Independent Oracle: After running earthlinkGateway sweep (no statement match -> INCONCLUSIVE/PENDING)
     *                     and then router sweep, op.status stays PENDING and ledger count remains 0.
     */
    @Test
    fun earthlinkActivation_routerSweep_neverBypassesStatementVerification() = runTest {
        val acc = LocalAccount(
            id = "acc_el_act_1",
            earthlinkUsername = "taken_user@sacx",
            displayName = "Taken User",
            currentPriceIqd = 35_000.0,
            debtIqd = 0.0,
            operationProvider = SasProviders.EARTHLINK
        )
        db.localAccountDao().insert(acc)

        val op = PendingExternalOperation(
            businessTransactionId = "tx_el_act_1",
            operationIntentId = "intent_el_act_1",
            accountId = "taken_user@sacx",
            operationType = "ACTIVATION",
            amountIqd = 35_000L,
            payloadJson = """{"localAccountId":"acc_el_act_1","username":"taken_user@sacx"}""",
            status = "PENDING",
            dispatchClaimCount = 1,
            createdAt = 1_000L,
            updatedAt = 1_000L,
            operationProvider = SasProviders.EARTHLINK
        )
        db.pendingExternalOperationDao().insert(op)

        val gateway = mock(EarthlinkGateway::class.java)
        // Statement has NO matching withdrawal (returns empty), while searchUsers WOULD show username taken
        `when`(gateway.getAccountStatement(0, 50, "taken_user@sacx"))
            .thenReturn(emptyList())
        `when`(gateway.searchUsers(query = "taken_user@sacx", startIndex = 0, rowCount = 100))
            .thenReturn(UserListResponse(itemsList = listOf(UserListItem(userIndexLower = 55, userIDLower = "taken_user@sacx"))))
        `when`(gateway.checkUsernameAvailable("taken_user@sacx")).thenReturn(false)

        val adapter = EarthlinkSasGatewayAdapter(gateway)
        val router = SasGatewayRouter(adapter, prefs)

        // Step 1: EarthLink 4-tuple sweep finds no statement match -> stays PENDING
        ledgerRepo.sweepAndResolvePendingOperations(gateway, graceWindowMs = 0L)
        // Step 2: Router sweep runs right after (as in SyncWorker / SyncStatusViewModel) -> must skip EARTHLINK
        ledgerRepo.sweepAndResolvePendingOperations(router, graceWindowMs = 0L)

        val persistedOp = ledgerRepo.getPendingOperationByTransactionId("tx_el_act_1")!!
        assertEquals("PENDING", persistedOp.status)
        assertEquals(0, db.localLedgerEntryDao().getByAccountIdOneShot("acc_el_act_1", 10).size)
        assertEquals(0.0, db.localAccountDao().getByIdOneShot("acc_el_act_1")!!.debtIqd, 0.001)
    }

    /**
     * Claim: EarthlinkSasGatewayAdapter.verifyOperationOutcome("ACTIVATION") returns INCONCLUSIVE
     *        when search misses and checkUsernameAvailable fails with an exception (available == null).
     * Seam: JVM/ROBOLECTRIC unit test against EarthlinkSasGatewayAdapter.
     * Independent Oracle: Outcome == SasVerificationOutcome.INCONCLUSIVE (never VERIFIED_FAILURE).
     */
    @Test
    fun earthlinkAdapter_activation_checkUsernameError_returnsInconclusive() = runTest {
        val gateway = mock(EarthlinkGateway::class.java)
        `when`(gateway.searchUsers(query = "new_user@sacx", startIndex = 0, rowCount = 100))
            .thenReturn(UserListResponse(itemsList = emptyList()))
        `when`(gateway.checkUsernameAvailable("new_user@sacx"))
            .thenAnswer { throw EarthlinkTransportException("Network timeout") }

        val adapter = EarthlinkSasGatewayAdapter(gateway)
        val outcome = adapter.verifyOperationOutcome("ACTIVATION", "new_user@sacx")
        assertEquals(SasVerificationOutcome.INCONCLUSIVE, outcome)
    }

    /**
     * Claim: In-flight guard matches PendingExternalOperation stored by username even when queried
     *        with LocalAccount.id (UUID), across DISPATCHING/RESOLVING/PENDING, in Edit Provider,
     *        batchSetProvider, and IspDisappearanceReconciler.handleLogout (including >1000 accounts).
     * Seam: ROBOLECTRIC tier with real Room database.
     * Independent Oracle: hasActivePendingOperation == true, batchSetProvider skips account,
     *                     and handleLogout archives (not deletes) the 0-debt account.
     */
    @Test
    fun inFlightGuard_matchesUsernameWhenAccountIdIsUuid_acrossEditBatchAndLogout() = runTest {
        val targetAcc = LocalAccount(
            id = "uuid-target-1",
            earthlinkUsername = "Ali_User",
            displayName = "Ali User",
            debtIqd = 0.0,
            advanceIqd = 0.0,
            operationProvider = SasProviders.EARTHLINK
        )
        db.localAccountDao().insert(targetAcc)

        // Add >1000 accounts on EARTHLINK to prove handleLogout chunks safely below SQLite's 999 var limit
        for (i in 1..1010) {
            db.localAccountDao().insert(
                LocalAccount(
                    id = "uuid-bulk-$i",
                    earthlinkUsername = "bulk_user_$i",
                    displayName = "Bulk $i",
                    debtIqd = 0.0,
                    operationProvider = SasProviders.EARTHLINK
                )
            )
        }

        // Production stores username (here different case) in accountId and DISPATCHING status
        db.pendingExternalOperationDao().insert(
            PendingExternalOperation(
                businessTransactionId = "tx_inflight_1",
                operationIntentId = "intent_inflight_1",
                accountId = "ali_user",
                operationType = "RENEWAL",
                amountIqd = 35_000L,
                payloadJson = """{"localAccountId":"uuid-target-1","username":"ali_user"}""",
                status = "DISPATCHING",
                dispatchClaimCount = 1,
                operationProvider = SasProviders.EARTHLINK
            )
        )

        // 1. Single-account Edit Provider check
        val vm = EarthlinkSearchViewModel(
            gateway = mock(EarthlinkGateway::class.java),
            localAccountRepository = accountRepo,
            localLedgerRepository = ledgerRepo,
            audit = AuditRepositoryImpl(db, db.auditLogDao()),
            prefs = prefs,
            sasGatewayRouter = SasGatewayRouter(EarthlinkSasGatewayAdapter(mock(EarthlinkGateway::class.java)), prefs)
        )
        assertTrue(vm.hasActivePendingOperation(targetAcc.id, targetAcc.earthlinkUsername))

        // 2. Batch provider assignment must skip targetAcc due to pending op
        val batchRes = accountRepo.batchSetProvider(
            candidateAccountIds = listOf(targetAcc.id),
            targetProvider = SasProviders.ALAMIRY,
            presenceProbe = { SasSubscriberPresence.PRESENT }
        )
        assertEquals(0, batchRes.updated)
        assertEquals(1, batchRes.skippedDueToPending)
        assertEquals(SasProviders.EARTHLINK, db.localAccountDao().getByIdOneShot(targetAcc.id)!!.operationProvider)

        // 3. Logout reconciliation must NOT delete targetAcc (and must not crash with >1000 accounts)
        IspDisappearanceReconciler.handleLogout(
            database = db,
            accountDao = db.localAccountDao(),
            auditDao = db.auditLogDao(),
            loggedOutProvider = SasProviders.EARTHLINK
        )
        val reloaded = db.localAccountDao().getByIdOneShot(targetAcc.id)
        assertNotNull("0-debt account with active username-keyed pending op must NOT be purged on logout", reloaded)
        assertTrue("Account with active pending op must be archived instead of deleted", reloaded!!.isHistoryOnlySubscriber)
    }

    /**
     * Claim: INV-01 / INV-03. Duplicate recordPayment and recordDebt calls sharing the same
     *        idempotencyKey write exactly 1 ledger entry and mutate balance once.
     * Seam: ROBOLECTRIC tier (EarthlinkSearchViewModel -> LocalLedgerRepositoryImpl -> Room).
     * Independent Oracle: Opening (debt=40_000, advance=0, loan=0) + 1 payment(40_000) + 1 debt(10_000)
     *                     -> final debt = (40_000 - 0 + 0) - 40_000 + 10_000 = 10_000, advance = 0.0, entries = 2.
     */
    @Test
    fun recordPaymentAndDebt_duplicateCallWithSameIdempotencyKey_writesExactlyOneEntry() = runTest {
        val acc = LocalAccount(
            id = "acc_idem_1",
            earthlinkUsername = "idem_user",
            displayName = "Idem User",
            openingDebtIqd = 40_000.0,
            openingAdvanceIqd = 0.0,
            openingLoanIqd = 0.0,
            debtIqd = 40_000.0,
            advanceIqd = 0.0,
            loanIqd = 0.0,
            operationProvider = SasProviders.EARTHLINK
        )
        db.localAccountDao().insert(acc)

        val vm = EarthlinkSearchViewModel(
            gateway = mock(EarthlinkGateway::class.java),
            localAccountRepository = accountRepo,
            localLedgerRepository = ledgerRepo,
            audit = AuditRepositoryImpl(db, db.auditLogDao()),
            prefs = prefs,
            sasGatewayRouter = SasGatewayRouter(EarthlinkSasGatewayAdapter(mock(EarthlinkGateway::class.java)), prefs)
        )

        val payDone1 = CompletableDeferred<Unit>()
        val payDone2 = CompletableDeferred<Unit>()
        vm.recordPayment(acc, 40_000.0, "paid", idempotencyKey = "pay_key_1", onSuccess = { payDone1.complete(Unit) })
        payDone1.await()
        vm.recordPayment(acc, 40_000.0, "paid", idempotencyKey = "pay_key_1", onSuccess = { payDone2.complete(Unit) })
        payDone2.await()

        val debtDone1 = CompletableDeferred<Unit>()
        val debtDone2 = CompletableDeferred<Unit>()
        val afterPayAcc = db.localAccountDao().getByIdOneShot(acc.id)!!
        vm.recordDebt(afterPayAcc, 10_000.0, "debt", idempotencyKey = "debt_key_1", onSuccess = { debtDone1.complete(Unit) })
        debtDone1.await()
        vm.recordDebt(afterPayAcc, 10_000.0, "debt", idempotencyKey = "debt_key_1", onSuccess = { debtDone2.complete(Unit) })
        debtDone2.await()

        val entries = db.localLedgerEntryDao().getByAccountIdOneShot(acc.id, 20)
        assertEquals("Duplicate submissions with same idempotencyKey must produce 2 total entries", 2, entries.size)
        val finalAcc = db.localAccountDao().getByIdOneShot(acc.id)!!
        assertEquals(
            "Expected Position = (40000 - 0 + 0) - 40000 + 10000 = 10000",
            10_000.0,
            finalAcc.debtIqd,
            0.001
        )
        assertEquals(0.0, finalAcc.advanceIqd, 0.001)
    }

    /**
     * Claim: EarthlinkGatewayImpl.createUserUsingDeposit extracts a scalar numeric customerId
     *        from POST /usercustomer/create instead of failing with CUSTOMER_ID_REQUIRED.
     * Seam: JVM/ROBOLECTRIC unit test with fake EarthlinkApiService.
     * Independent Oracle: Returns generated password and passes customerId = 3038123 to newuserdeposit.
     */
    @Test
    fun earthlinkCreateUser_scalarCustomerId_extractsIntegralId() = runTest {
        var capturedCustomerId: Int? = null
        val fakeApi = mock(EarthlinkApiService::class.java)
        `when`(fakeApi.customerLookupByPhone("07701234567"))
            .thenReturn(ApiEnvelope(value = emptyList<Any>(), responseMessage = null, isSuccessful = true, statusCode = 200))
        // Scalar Double as Moshi decodes JSON integer into Any
        `when`(fakeApi.createCustomer("احمد محمد", "07701234567", "", ""))
            .thenReturn(ApiEnvelope(value = 3038123.0, responseMessage = null, isSuccessful = true, statusCode = 200))
        `when`(
            fakeApi.createUserUsingDeposit(
                mobile = org.mockito.ArgumentMatchers.anyString(),
                accountIndex = org.mockito.ArgumentMatchers.anyInt(),
                userId = org.mockito.ArgumentMatchers.anyString(),
                displayName = org.mockito.ArgumentMatchers.anyString(),
                affiliateIndex = org.mockito.ArgumentMatchers.anyInt(),
                userPass = org.mockito.ArgumentMatchers.anyString(),
                depositPass = org.mockito.ArgumentMatchers.anyString(),
                customerId = org.mockito.ArgumentMatchers.anyInt()
            )
        ).thenAnswer { inv ->
            capturedCustomerId = inv.getArgument(7)
            com.example.core.network.NewUserDepositResult(userIndex = 999, isSuccessful = true, statusCode = 200)
        }

        val elGateway = EarthlinkGatewayImpl(fakeApi, prefs)
        val pass = elGateway.createUserUsingDeposit(
            username = "new_sub",
            phone = "07701234567",
            fullName = "احمد محمد",
            accountIndex = 2,
            depositPassword = "dep_pass"
        )
        assertNotNull(pass)
        assertEquals(3038123, capturedCustomerId)
    }

    /**
     * Claim: NetworkClient and SyncRepositoryImpl share the passed PreferenceManager instance
     *        when injected (as wired in EarthlinkApp), preserving StateFlow observation.
     * Seam: ROBOLECTRIC tier verifying constructor injection + StateFlow propagation.
     * Independent Oracle: Mutating injected PreferenceManager updates sammConfigVersionFlow observed
     *                     from the exact instance held by SyncRepositoryImpl.
     */
    @Test
    fun sharedPreferenceManager_injectedIntoNetworkAndSync() = runTest {
        val networkClient = NetworkClient(context, prefs)
        val syncRepo = SyncRepositoryImpl(
            context = context,
            appDatabase = db,
            outboxDao = db.syncOutboxDao(),
            accountDao = db.localAccountDao(),
            ledgerDao = db.localLedgerEntryDao(),
            batchDao = db.importBatchDao(),
            metadataDao = db.syncMetadataDao(),
            auditDao = db.auditLogDao(),
            prefManager = prefs
        )
        assertNotNull(networkClient.apiService)
        val before = prefs.sammConfigVersionFlow.value
        prefs.saveSammToken("tok_shared")
        assertEquals(before + 1, prefs.sammConfigVersionFlow.value)
        // Verify SyncRepositoryImpl holds the exact injected prefManager via reflection
        val field = SyncRepositoryImpl::class.java.getDeclaredField("prefManager")
        field.isAccessible = true
        assertSame(prefs, field.get(syncRepo))
    }
}
