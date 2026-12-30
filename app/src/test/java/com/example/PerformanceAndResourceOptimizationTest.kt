package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.core.backup.BackupManager
import com.example.core.database.AppDatabase
import com.example.core.model.LocalAccount
import com.example.core.model.LocalLedgerEntry
import com.example.core.model.SasProviders
import com.example.core.sync.SyncRepositoryImpl
import com.example.ui.screens.SubscriberDisplayRules
import com.example.ui.screens.parseExpirationTimestamp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * PerformanceAndResourceOptimizationTest
 *
 * Core Triad Specification:
 * 1. Claim:
 *    - Streaming AES-GCM backup encryption/decryption in [BackupManager] preserves exact
 *      account and ledger data across a password-protected round-trip, fails closed on a
 *      wrong password without overwriting live data, and cleans up partial temp files (INV-06).
 *    - [SyncRepositoryImpl.pauseRealtimeSyncForBackground] clears realtime sync active state
 *      and [SyncRepositoryImpl.resumeRealtimeSyncForForeground] completes safely when offline/signed out.
 *    - ThreadLocal-cached `SimpleDateFormat` instances in [SubscriberDisplayRules] and
 *      [parseExpirationTimestamp] produce exact, race-free results under concurrent multi-threaded access.
 *
 * 2. Seam / Environment:
 *    - ROBOLECTRIC tier (real [BackupManager] AES/GCM/NoPadding streaming cipher path,
 *      real [SyncRepositoryImpl] lifecycle hooks, real concurrent thread pool for date parsers).
 *
 * 3. Independent Oracle:
 *    - Backup oracle uses literal account/ledger values inserted prior to backup and asserted
 *      after wiping and restoring (expected debt = 25000.0 from opening 0.0 + took 25000.0).
 *    - Date oracle uses independently calculated UTC epoch milliseconds and literal formatted
 *      Baghdad timestamps (`Asia/Baghdad`, UTC+3).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class PerformanceAndResourceOptimizationTest {

    private lateinit var context: Context
    private lateinit var app: EarthlinkApp

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        context = ApplicationProvider.getApplicationContext()
        app = context as EarthlinkApp
        app.isSafeDebugFallbackAllowedOverride = true
    }

    @After
    fun tearDown() {
        AppDatabase.closeAndRemoveInstance("earthlink_reseller_db")
        Dispatchers.resetMain()
    }

    @Test
    fun streamingAesGcmBackup_roundTripAndWrongPasswordFailClosed() = runBlocking {
        val db = app.database
        db.localLedgerEntryDao().deleteAll()
        db.localAccountDao().deleteAll()

        val seededAccount = LocalAccount(
            id = "opt_acc_1",
            displayName = "Stream Backup User",
            earthlinkUsername = "stream_user_1",
            operationProvider = SasProviders.EARTHLINK,
            debtIqd = 25000.0,
            advanceIqd = 0.0
        )
        val seededLedger = LocalLedgerEntry(
            id = "opt_led_1",
            accountId = "opt_acc_1",
            typeRaw = "took",
            amountIqd = 25000.0,
            debtAfterIqd = 25000.0,
            note = "Streaming AES-GCM test entry",
            occurredAt = 1767052800000L
        )
        db.localAccountDao().insert(seededAccount)
        db.localLedgerEntryDao().insert(seededLedger)

        val backupPassword = "Strong!TestPassword#2026"
        val backupZip: File = BackupManager.createLocalBackupZip(context, password = backupPassword)
        try {
            assertTrue("Backup zip must exist and be non-empty", backupZip.exists() && backupZip.length() > 0L)
            assertTrue("Backup zip must report password protection", BackupManager.isBackupPasswordProtected(backupZip))

            // Replace live DB contents with a sentinel row to prove wrong password does not overwrite
            db.localLedgerEntryDao().deleteAll()
            db.localAccountDao().deleteAll()
            val sentinel = LocalAccount(
                id = "sentinel_acc",
                displayName = "Sentinel User",
                earthlinkUsername = "sentinel_user",
                operationProvider = SasProviders.EARTHLINK,
                debtIqd = 5000.0,
                advanceIqd = 0.0
            )
            db.localAccountDao().insert(sentinel)

            // 1. Wrong password must fail closed and preserve live sentinel row
            val wrongResult = BackupManager.restoreBackupZip(
                context = context,
                backupFile = backupZip,
                force = true,
                password = "WrongPassword!"
            )
            assertFalse("Wrong password restore must return false", wrongResult)
            val afterWrongAccounts = app.database.localAccountDao().getAllPersistedOneShot(limit = 50)
            assertEquals("Sentinel row must survive failed decryption", 1, afterWrongAccounts.size)
            assertEquals("sentinel_acc", afterWrongAccounts.first().id)

            // Confirm no partial decrypted temp_restore_*.db files were left behind
            val dbDir = context.getDatabasePath("earthlink_reseller_db").parentFile
            val leakedTempDbs = dbDir?.listFiles { f ->
                f.name.startsWith("temp_restore_") && f.name.endsWith(".db")
            }.orEmpty()
            assertTrue("No partial plaintext temp DB files may remain after decryption failure", leakedTempDbs.isEmpty())

            // 2. Valid password must restore exact account and ledger entry
            val validResult = BackupManager.restoreBackupZip(
                context = context,
                backupFile = backupZip,
                force = true,
                password = backupPassword
            )
            assertTrue("Valid password restore must return true", validResult)

            val restoredAccount = app.database.localAccountDao().getByIdOneShot("opt_acc_1")
            assertNotNull("Seeded account must be restored", restoredAccount)
            assertEquals("Stream Backup User", restoredAccount!!.displayName)
            assertEquals("stream_user_1", restoredAccount.earthlinkUsername)
            // Expected position = (0.0 - 0.0 + 0.0) + 25000.0 = 25000.0
            assertEquals(25000.0, restoredAccount.debtIqd, 0.001)

            val restoredLedgers = app.database.localLedgerEntryDao().getAllOneShot(limit = 50)
            assertEquals("Exactly one seeded ledger entry must be restored", 1, restoredLedgers.size)
            assertEquals("opt_led_1", restoredLedgers.first().id)
            assertEquals(25000.0, restoredLedgers.first().amountIqd, 0.001)
            assertEquals("Streaming AES-GCM test entry", restoredLedgers.first().note)
        } finally {
            if (backupZip.exists()) backupZip.delete()
        }
    }

    @Test
    fun syncRepository_backgroundPauseAndForegroundResume_areSafeWhenSignedOut() {
        val syncRepo = app.syncRepository as SyncRepositoryImpl
        syncRepo.setFirebaseInstancesForTest(null, null)

        syncRepo.pauseRealtimeSyncForBackground()
        // Wait briefly for the async mutex coroutine launched by stopRealtimeSync()
        val deadline = System.currentTimeMillis() + 2000L
        while (syncRepo.isRealtimeSyncActive() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L)
        }
        assertFalse("Realtime sync must be inactive after pausing for background", syncRepo.isRealtimeSyncActive())

        // Resuming while signed out/offline must not throw or activate listeners
        syncRepo.resumeRealtimeSyncForForeground()
        assertFalse("Realtime sync must stay inactive when no Firebase session exists", syncRepo.isRealtimeSyncActive())
    }

    @Test
    fun threadLocalDateFormatCaches_produceExactResultsConcurrently() {
        // 2026-06-15T12:00:00Z = 1781524800000L; in Asia/Baghdad (UTC+3) = 2026-06-15 3:00 PM
        val expectedUtcMillis = 1781524800000L
        val expectedBaghdadDisplay = "2026-06-15 3:00 PM"
        // 2026-06-15 00:00:00 Asia/Baghdad (UTC+3) = 2026-06-14T21:00:00Z = 1781470800000L
        val expectedDateOnlyMillis = 1781470800000L

        val threadCount = 8
        val iterationsPerThread = 50
        val pool = Executors.newFixedThreadPool(threadCount)
        try {
            val tasks = (0 until threadCount).map {
                Callable<Boolean> {
                    repeat(iterationsPerThread) {
                        // ISO UTC (Z)
                        assertEquals(expectedUtcMillis, SubscriberDisplayRules.parseInstantMillis("2026-06-15T12:00:00Z"))
                        // ISO offset (+03:00) representing the same instant
                        assertEquals(expectedUtcMillis, SubscriberDisplayRules.parseInstantMillis("2026-06-15T15:00:00+03:00"))
                        // Plain ISO (treated as UTC)
                        assertEquals(expectedUtcMillis, SubscriberDisplayRules.parseInstantMillis("2026-06-15T12:00:00"))
                        // Baghdad local stamp (treated as Asia/Baghdad, UTC+3)
                        assertEquals(expectedUtcMillis, SubscriberDisplayRules.parseInstantMillis("2026-06-15 15:00:00"))
                        // Formatted display string in Baghdad time
                        assertEquals(expectedBaghdadDisplay, SubscriberDisplayRules.formatSubscriberExpiration("2026-06-15T12:00:00.455598Z"))
                        // dd/MM/yyyy parsed by DashboardScreen fallback/component parser
                        assertEquals(expectedDateOnlyMillis, parseExpirationTimestamp("15/06/2026"))
                    }
                    true
                }
            }
            val futures = pool.invokeAll(tasks)
            for (f in futures) {
                assertTrue("Worker thread failed", f.get(10, TimeUnit.SECONDS))
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
