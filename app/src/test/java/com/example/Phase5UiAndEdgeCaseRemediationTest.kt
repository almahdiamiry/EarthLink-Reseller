package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.core.model.ActiveSessionItem
import com.example.core.model.ActiveSessionResponse
import com.example.core.model.LocalAccount
import com.example.core.model.SasProviders
import com.example.core.model.UserListItem
import com.example.core.network.EarthlinkSasGatewayAdapter
import com.example.core.network.SasBusinessException
import com.example.core.network.SasGatewayRouter
import com.example.core.security.PreferenceManager
import com.example.domain.repository.EarthlinkGateway
import com.example.ui.screens.DashboardStatusClassifier
import com.example.ui.screens.DashboardStatusFilter
import com.example.ui.screens.LocalAccountMatcher
import com.example.ui.screens.formatUptimeSeconds
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Phase5UiAndEdgeCaseRemediationTest
 *
 * Regression suite for Phase 5 fixes:
 * - #24/#29: LocalAccountMatcher provider-scoped and archived username lookup resolves exact account
 * - #27: formatUptimeSeconds returns "—" for null or negative durations instead of "< 1 min"
 * - #29a: DashboardStatusClassifier treats "SuspendedByAdmin" as inactive across ACTIVE and EXPIRING_SOON filters
 * - #29b: EarthlinkSasGatewayAdapter.getSubscriberSession prevents cross-realm @-prefix collision while preserving
 *         unqualified username prefix fallback
 * - #29d: SasGatewayRouter fails closed with SasBusinessException when SAMM credentials are missing/cleared
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class Phase5UiAndEdgeCaseRemediationTest {

    private lateinit var context: Context
    private lateinit var prefs: PreferenceManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        (context as? EarthlinkApp)?.isSafeDebugFallbackAllowedOverride = true
        prefs = PreferenceManager(context)
        prefs.clearCredentials()
        prefs.setDemoMode(false)
    }

    /**
     * Claim: formatUptimeSeconds returns "—" when seconds is null or negative, and "< 1 min" / "أقل من دقيقة"
     *        when seconds is in 0..59.
     * Seam: JVM unit call (StatusSubscribersScreen.formatUptimeSeconds).
     * Independent Oracle: null and -5L -> "—"; 30L -> "< 1 min" (en) and "أقل من دقيقة" (ar).
     */
    @Test
    fun formatUptimeSeconds_nullAndNegativeReturnDash_underMinuteReturnsLessThanOneMin() {
        assertEquals("—", formatUptimeSeconds(null, "en"))
        assertEquals("—", formatUptimeSeconds(null, "ar"))
        assertEquals("—", formatUptimeSeconds(-5L, "en"))
        assertEquals("< 1 min", formatUptimeSeconds(30L, "en"))
        assertEquals("أقل من دقيقة", formatUptimeSeconds(30L, "ar"))
    }

    /**
     * Claim: DashboardStatusClassifier treats "SuspendedByAdmin" as inactive for both ACTIVE and EXPIRING_SOON filters.
     * Seam: JVM unit call (DashboardStatusClassifier.isUserActive & DashboardStatusClassifier.matches).
     * Independent Oracle: User with accountStatus="SuspendedByAdmin" and future expiry evaluates to false for both.
     */
    @Test
    fun dashboardStatusClassifier_suspendedByAdmin_isNeverActiveOrExpiringSoon() {
        val nowMs = 1_700_000_000_000L
        val suspendedByAdminUser = UserListItem(
            userIndexLower = 10,
            userIDLower = "admin_susp_user",
            accountStatusLower = "SuspendedByAdmin",
            activeDaysLeftLower = 1.0,
            originProvider = SasProviders.EARTHLINK
        )

        assertFalse(DashboardStatusClassifier.isUserActive(suspendedByAdminUser, null, nowMs))
        assertFalse(DashboardStatusClassifier.matches(suspendedByAdminUser, null, DashboardStatusFilter.ACTIVE, nowMs))
        assertFalse(DashboardStatusClassifier.matches(suspendedByAdminUser, null, DashboardStatusFilter.EXPIRING_SOON, nowMs))
    }

    /**
     * Claim: EarthlinkSasGatewayAdapter.getSubscriberSession never cross-matches distinct @-realms
     *        (e.g., "ali@ispB" must not match active session "ali@ispA"), while bare "ali" matches "ali@ispA".
     * Seam: JVM unit test (EarthlinkSasGatewayAdapter -> fake EarthlinkGateway).
     * Independent Oracle: getSubscriberSession("ali@ispB") == null, while getSubscriberSession("ali") returns the session.
     */
    @Test
    fun getSubscriberSession_doesNotCrossMatchDistinctRealms() = runBlocking {
        val elGw = mock(EarthlinkGateway::class.java)
        `when`(elGw.getActiveSessions(0, 200)).thenReturn(
            ActiveSessionResponse(
                itemsList = listOf(
                    ActiveSessionItem(
                        userIDLower = "ali@ispA",
                        userIPLower = "10.1.1.5",
                        onlineTimeLower = "00:05:00"
                    )
                ),
                totalCount = 1
            )
        )
        val adapter = EarthlinkSasGatewayAdapter(elGw)

        val crossRealmSession = adapter.getSubscriberSession("ali@ispB")
        assertNull("Distinct realm ali@ispB must not match ali@ispA", crossRealmSession)

        val bareFallbackSession = adapter.getSubscriberSession("ali")
        assertNotNull("Unqualified bare username should still match ali@ispA", bareFallbackSession)
        assertEquals("10.1.1.5", bareFallbackSession?.ip)
    }

    /**
     * Claim: LocalAccountMatcher.findMatchingByUsername(username, provider) isolates active rows across
     *        providers sharing a username, and findArchivedByUsername(username, provider) resolves archived
     *        debtor containers so Dashboard debt sorting never loses archived balances.
     * Seam: JVM unit test (SharedComponents.LocalAccountMatcher).
     * Independent Oracle: Active lookup with EARTHLINK returns only the EarthLink account (10000.0 debt),
     *                     ALAMIRY returns only the SAMM account (25000.0 debt), and archived lookup
     *                     returns the archived debtor row while active lookup excludes it.
     */
    @Test
    fun localAccountMatcher_providerScopedAndArchivedLookup_resolvesExactAccount() {
        val elActive = LocalAccount(
            id = "acc_el",
            earthlinkUsername = "shared_user",
            displayName = "Shared EL",
            debtIqd = 10000.0,
            operationProvider = SasProviders.EARTHLINK
        )
        val sammActive = LocalAccount(
            id = "acc_samm",
            earthlinkUsername = "shared_user",
            displayName = "Shared SAMM",
            debtIqd = 25000.0,
            operationProvider = SasProviders.ALAMIRY
        )
        val archivedEl = LocalAccount(
            id = "acc_arch",
            earthlinkUsername = "departed_user",
            displayName = "Departed Debtor",
            debtIqd = 40000.0,
            isHistoryOnlySubscriber = true,
            operationProvider = SasProviders.EARTHLINK
        )
        val matcher = LocalAccountMatcher(listOf(elActive, sammActive, archivedEl))

        assertEquals("acc_el", matcher.findMatchingByUsername("shared_user", SasProviders.EARTHLINK)?.id)
        assertEquals("acc_samm", matcher.findMatchingByUsername("shared_user", SasProviders.ALAMIRY)?.id)
        assertNull(matcher.findMatchingByUsername("departed_user", SasProviders.EARTHLINK))
        assertEquals(40000.0, matcher.findArchivedByUsername("departed_user", SasProviders.EARTHLINK)?.debtIqd ?: 0.0, 0.01)
    }

    /**
     * Claim: SasGatewayRouter.getGateway(ALAMIRY) fails closed with SasBusinessException (never NullPointerException)
     *        when SAMM host or token is missing/blank.
     * Seam: ROBOLECTRIC tier (SasGatewayRouter + PreferenceManager).
     * Independent Oracle: Calling getGateway(SasProviders.ALAMIRY) throws SasBusinessException cleanly.
     */
    @Test
    fun sasGatewayRouter_missingSammConfig_failsClosedWithBusinessException() {
        val router = SasGatewayRouter(EarthlinkSasGatewayAdapter(mock(EarthlinkGateway::class.java)), prefs)
        prefs.clearSammCredentials()

        var thrown: Throwable? = null
        try {
            router.getGateway(SasProviders.ALAMIRY)
        } catch (t: Throwable) {
            thrown = t
        }
        assertTrue("Expected SasBusinessException, got $thrown", thrown is SasBusinessException)
    }
}
