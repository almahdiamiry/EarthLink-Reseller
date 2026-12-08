package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import com.example.core.database.AppDatabase
import com.example.core.model.ApiEnvelope
import com.example.core.model.SasProviders
import com.example.core.network.EarthlinkApiService
import com.example.core.network.EarthlinkBusinessException
import com.example.core.security.PreferenceManager
import com.example.core.sync.SyncRepositoryImpl
import com.example.core.sync.SyncWorker
import com.example.data.repository.AuditRepositoryImpl
import com.example.data.repository.EarthlinkGatewayImpl
import com.example.data.repository.LocalAccountRepositoryImpl
import com.example.domain.repository.EarthlinkGateway
import com.example.domain.repository.SyncRepository
import com.example.ui.viewmodels.AuthViewModel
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
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Phase3AuthSyncIsolationTest
 *
 * Regression suite for Phase 3 fixes:
 * - #9: SyncWorker runs in SAMM-only mode without requiring EarthLink auth token
 * - #11: Sign-out clears SAMM credentials from AuthViewModel & does not poison hasSettingsLocalMutation;
 *        Google account switch wipes SAMM token, deposit password, and EarthLink API token
 * - #12: Changing EarthLink ISP Admin credentials invalidates cached EarthLink API token
 * - #16: Business error messages containing "expired" (e.g. "Subscription is not expired") throw
 *        EarthlinkBusinessException instead of wiping session tokens
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class Phase3AuthSyncIsolationTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var prefs: PreferenceManager

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        context = ApplicationProvider.getApplicationContext()
        (context as? EarthlinkApp)?.isSafeDebugFallbackAllowedOverride = true
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        prefs = (context as? EarthlinkApp)?.preferenceManager ?: PreferenceManager(context)
        prefs.clearCredentials()
        prefs.setDemoMode(false)
    }

    @After
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    /**
     * Claim: SyncWorker.doWork() proceeds past the auth gate in SAMM-only mode when
     *        KEY_TOKEN is empty (never returning immediate failure for missing EarthLink token).
     * Seam: ROBOLECTRIC tier (SyncWorker.doWork() on EarthlinkApp with SAMM configured).
     * Independent Oracle: With SAMM configured and KEY_TOKEN = null, SyncWorker.doWork()
     *                     reaches syncRepo (returns Result.retry() or Result.success(), NOT early failure).
     */
    @Test
    fun syncWorker_sammOnlyMode_doesNotAbortOnMissingEarthlinkToken() = runBlocking {
        val app = context.applicationContext as EarthlinkApp
        app.preferenceManager.clearCredentials()
        app.preferenceManager.saveSammBaseUrl("https://samm.example.com")
        app.preferenceManager.saveSammToken("samm_only_token")
        assertNull(app.preferenceManager.getAuthToken())
        assertTrue(app.preferenceManager.isAnyProviderConfigured())

        val taskExecutor = mock(androidx.work.impl.utils.taskexecutor.TaskExecutor::class.java)
        val serialExecutor = androidx.work.impl.utils.SerialExecutorImpl(java.util.concurrent.Executor { it.run() })
        `when`(taskExecutor.serialTaskExecutor).thenReturn(serialExecutor)
        val workerParams = mock(WorkerParameters::class.java)
        `when`(workerParams.taskExecutor).thenReturn(taskExecutor)
        val worker = SyncWorker(app, workerParams)
        val result = worker.doWork()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

        // Pre-fix line 13 checked getAuthToken().isNullOrEmpty() and returned Result.failure() immediately
        // without ever reaching syncRepository.triggerSyncOneShot().
        // Post-fix, SAMM-only mode proceeds into triggerSyncOneShot(), which sets syncProgress.lastError
        // ("Auth required" or "Offline" when Firebase is not signed in).
        val progress = app.syncRepository.syncProgress.value
        assertNotNull(
            "Expected triggerSyncOneShot() to execute in SAMM-only mode (result=$result, state=${app.syncRepository.syncState.value})",
            progress.lastError
        )
    }

    /**
     * Claim: SyncRepositoryImpl.signOut() and AuthViewModel.logout() do NOT poison
     *        hasSettingsLocalMutation or isSammClearPendingForSync, and clear SAMM fields in AuthViewModel.
     * Seam: ROBOLECTRIC tier (SyncRepositoryImpl + AuthViewModel + PreferenceManager).
     * Independent Oracle: After logout, hasSettingsLocalMutation == false, isSammClearPendingForSync == false,
     *                     sammApiToken == "", sammBaseUrl == "".
     */
    @Test
    fun signOut_doesNotPoisonLocalMutationFlag_andClearsSammTokenFromAuthVm() = runBlocking {
        prefs.saveSammBaseUrl("https://samm.example.com")
        prefs.saveSammToken("samm_secret_tok")
        prefs.saveDepositPassword("dep_secret")
        prefs.saveIspAdminUsername("isp_a")
        prefs.saveIspAdminPassword("isp_pass_a")
        // Simulate prior SAMM clear before sign-out
        prefs.clearSammCredentials()
        assertTrue(prefs.isSammClearPendingForSync())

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
        val authVm = AuthViewModel(
            gateway = mock(EarthlinkGateway::class.java),
            prefs = prefs,
            audit = AuditRepositoryImpl(db, db.auditLogDao()),
            syncRepo = syncRepo,
            localAccountRepo = LocalAccountRepositoryImpl(db, db.localAccountDao(), db.syncOutboxDao())
        )
        authVm.setSammBaseUrl("https://samm.example.com")
        authVm.setSammApiToken("samm_secret_tok")

        val completed = CompletableDeferred<Unit>()
        authVm.logout(force = true, onSuccess = { completed.complete(Unit) })
        withTimeout(5_000) { completed.await() }
        assertFalse("signOut must not mark hasSettingsLocalMutation", prefs.hasSettingsLocalMutation())
        assertFalse("signOut must reset sammClearPendingForSync", prefs.isSammClearPendingForSync())
        assertEquals("", authVm.sammApiToken.value)
        assertEquals("", authVm.sammBaseUrl.value)
        assertEquals("", prefs.getDepositPassword())
    }

    /**
     * Claim: Google account switch wipes Account A's SAMM token, SAMM URL, deposit password,
     *        and cached EarthLink API token so Account B cannot inherit or upload them.
     * Seam: ROBOLECTRIC tier (AuthViewModel.signInWithGoogle + PreferenceManager).
     * Independent Oracle: All Account A secrets are null/blank after Account B signs in.
     */
    @Test
    fun googleAccountSwitch_clearsSammTokenDepositPasswordAndEarthlinkApiToken() = runBlocking {
        prefs.saveAuthToken("google_oauth_session_uidA")
        prefs.saveIspAdminUsername("admin_A")
        prefs.saveIspAdminPassword("pass_A")
        prefs.saveEarthlinkApiToken("el_api_tok_A")
        prefs.saveDepositPassword("dep_A")
        prefs.saveSammBaseUrl("https://samm-a.example.com")
        prefs.saveSammToken("samm_tok_A")

        val syncRepo = mock(SyncRepository::class.java)
        `when`(syncRepo.googleSignIn("idTokenB")).thenReturn("uidB")
        val authVm = AuthViewModel(
            gateway = mock(EarthlinkGateway::class.java),
            prefs = prefs,
            audit = AuditRepositoryImpl(db, db.auditLogDao()),
            syncRepo = syncRepo
        )

        val success = CompletableDeferred<Unit>()
        authVm.signInWithGoogle("idTokenB", "b@example.com") { success.complete(Unit) }
        withTimeout(5_000) { success.await() }
        assertNull(prefs.getIspAdminUsername())
        assertNull(prefs.getIspAdminPassword())
        assertNull(prefs.getEarthlinkApiToken())
        assertEquals("", prefs.getDepositPassword())
        assertNull(prefs.getSammToken())
        assertNull(prefs.getSammBaseUrl())
        assertEquals("", authVm.sammApiToken.value)
        assertEquals("", authVm.sammBaseUrl.value)
        assertFalse(prefs.hasSettingsLocalMutation())
    }

    /**
     * Claim: Changing EarthLink ISP Admin credentials via AuthViewModel.saveIspAdminCredentials
     *        immediately clears cached EarthLink API token (and direct auth token if non-Google).
     * Seam: ROBOLECTRIC tier (AuthViewModel + PreferenceManager).
     * Independent Oracle: KEY_EARTHLINK_API_TOKEN is null after credential update.
     */
    @Test
    fun saveIspAdminCredentials_changedUsernameOrPassword_invalidatesCachedEarthlinkApiToken() = runBlocking {
        prefs.saveAuthToken("google_oauth_session_uidA")
        prefs.saveIspAdminUsername("old_admin")
        prefs.saveIspAdminPassword("old_pass")
        prefs.saveEarthlinkApiToken("cached_old_el_token")

        val syncRepo = mock(SyncRepository::class.java)
        val elGw = mock(EarthlinkGateway::class.java)
        val authVm = AuthViewModel(
            gateway = elGw,
            prefs = prefs,
            audit = AuditRepositoryImpl(db, db.auditLogDao()),
            syncRepo = syncRepo
        )

        authVm.saveIspAdminCredentials("new_admin", "new_pass")
        assertNull(prefs.getEarthlinkApiToken())
        assertEquals("new_admin", prefs.getIspAdminUsername())
        verify(elGw).invalidateBalanceCache()
    }

    /**
     * Claim: EarthlinkGatewayImpl treats HTTP 200 business rejections containing "expired"
     *        (e.g. "Subscription is not expired") as EarthlinkBusinessException, preserving the auth token.
     * Seam: JVM/ROBOLECTRIC unit test (EarthlinkGatewayImpl -> fake EarthlinkApiService).
     * Independent Oracle: Throws EarthlinkBusinessException and prefs.getAuthToken() stays intact.
     */
    @Test
    fun earthlinkSafeApiCall_businessErrorSayingSubscriptionNotExpired_throwsBusinessNotAuth() = runBlocking {
        prefs.saveAuthToken("valid_session_token")
        val fakeApi = mock(EarthlinkApiService::class.java)
        `when`(fakeApi.extendUser(123)).thenReturn(
            ApiEnvelope(
                value = false,
                responseMessage = "Subscription is not expired",
                statusCode = 200,
                isSuccessful = false
            )
        )
        val gateway = EarthlinkGatewayImpl(fakeApi, prefs)

        var thrown: Throwable? = null
        try {
            gateway.extendUser(123)
        } catch (t: Throwable) {
            thrown = t
        }
        assertTrue("Expected EarthlinkBusinessException, got $thrown", thrown is EarthlinkBusinessException)
        assertEquals("valid_session_token", prefs.getAuthToken())
    }
}
