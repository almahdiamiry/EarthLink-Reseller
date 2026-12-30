package com.example

import com.example.core.ledger.FinancialReportCalculator
import com.example.core.ledger.PlanActivationSummary
import com.example.core.ledger.RemoteProviderFinancialData
import com.example.core.ledger.ReportPeriodResolver
import com.example.core.ledger.ReportPeriodSelection
import com.example.core.ledger.ReportProviderScope
import com.example.core.model.AccountStatementItem
import com.example.core.model.LocalAccount
import com.example.core.model.LocalLedgerEntry
import com.example.core.model.SasProviders
import com.example.core.network.samm.SammActivationsReportResponse
import com.example.core.network.samm.SammBranchItemDto
import com.example.core.network.samm.SammFinancialReportResponse
import com.example.core.network.samm.SammGatewayImpl
import com.example.core.network.samm.SammNetworkClient
import com.example.core.network.samm.SammPriceListResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

/**
 * FinancialReportCalculatorTest
 *
 * Core Triad Specification:
 * 1. Claim:
 *    - [ReportPeriodResolver] resolves current month, previous month, rolling N-month windows,
 *      specific months, and custom date ranges strictly in `Asia/Baghdad` timezone (UTC+3),
 *      including exact elapsed/total/remaining day coverage and progress fraction.
 *    - [FinancialReportCalculator.compute] accurately computes payments, subscription/manual
 *      charges, contra-entry adjustments (`correctsEntryId`), dual net profit (cash vs accrual),
 *      collection rate, provider scoping, retained history-only payments, and top debtors.
 *    - [FinancialReportCalculator.aggregateEarthlinkStatement] filters statement withdrawals
 *      and deposits strictly to the resolved Baghdad date window.
 *    - SAMM 6.11.1 financial and activations report DTOs deserialize cleanly via Moshi.
 *
 * 2. Seam / Environment:
 *    - JVM tier (pure domain math, Calendar/Timezone resolution, Moshi DTO parsing).
 *
 * 3. Independent Oracle:
 *    - All financial expectations use explicit 3-vector opening balances and literal arithmetic
 *      constants derived independently of production code.
 *    - Sample JSON fixtures are anonymized copies matching the documented SAMM 6.11.1 schema.
 */
class FinancialReportCalculatorTest {

    private fun baghdadMs(year: Int, month1Based: Int, day: Int, hour: Int = 0, min: Int = 0, sec: Int = 0): Long {
        return Calendar.getInstance(TimeZone.getTimeZone("Asia/Baghdad")).apply {
            clear()
            set(Calendar.YEAR, year)
            set(Calendar.MONTH, month1Based - 1)
            set(Calendar.DAY_OF_MONTH, day)
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, min)
            set(Calendar.SECOND, sec)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    @Test
    fun periodResolver_handlesCurrentPreviousRollingSpecificAndCustomRangesInBaghdad() {
        val nowNov15 = baghdadMs(2026, 11, 15, 14, 30, 0)

        val current = ReportPeriodResolver.resolve(ReportPeriodSelection.CurrentMonth, nowMs = nowNov15)
        assertEquals("2026-11-01", current.fromYmd)
        assertEquals("2026-11-15", current.toYmd)
        assertEquals(15, current.elapsedDays)
        assertEquals(30, current.totalDaysInPeriod)
        assertEquals(15, current.remainingDays)
        assertNotNull(current.monthProgressFraction)
        assertEquals(0.5f, current.monthProgressFraction!!, 0.0001f)
        assertEquals("2026-11", current.periodStorageKey)

        val previous = ReportPeriodResolver.resolve(ReportPeriodSelection.PreviousMonth, nowMs = nowNov15)
        assertEquals("2026-10-01", previous.fromYmd)
        assertEquals("2026-10-31", previous.toYmd)
        assertEquals(31, previous.elapsedDays)
        assertEquals(31, previous.totalDaysInPeriod)
        assertEquals(0, previous.remainingDays)
        assertNull(previous.monthProgressFraction)

        val last2 = ReportPeriodResolver.resolve(ReportPeriodSelection.LastMonths(2), nowMs = nowNov15)
        assertEquals("2026-10-01", last2.fromYmd)
        assertEquals("2026-11-15", last2.toYmd)
        // October (31) + Nov 1..15 (15) = 46 days
        assertEquals(46, last2.elapsedDays)

        val last3 = ReportPeriodResolver.resolve(ReportPeriodSelection.LastMonths(3), nowMs = nowNov15)
        assertEquals("2026-09-01", last3.fromYmd)
        assertEquals("2026-11-15", last3.toYmd)
        // Sep (30) + Oct (31) + Nov 1..15 (15) = 76 days
        assertEquals(76, last3.elapsedDays)

        val specificSep = ReportPeriodResolver.resolve(ReportPeriodSelection.SpecificMonth(2026, 9), nowMs = nowNov15)
        assertEquals("2026-09-01", specificSep.fromYmd)
        assertEquals("2026-09-30", specificSep.toYmd)
        assertEquals(30, specificSep.totalDaysInPeriod)
        assertNull(specificSep.monthProgressFraction)

        // Reversed custom dates are normalized chronologically
        val custom = ReportPeriodResolver.resolve(
            ReportPeriodSelection.CustomRange(2026, 10, 20, 2026, 10, 10),
            nowMs = nowNov15
        )
        assertEquals("2026-10-10", custom.fromYmd)
        assertEquals("2026-10-20", custom.toYmd)
        assertEquals(11, custom.elapsedDays)
    }

    @Test
    fun calculator_computesPaymentsBilledContraCorrectionsDualProfitsAndTopDebtors() {
        val nowNov15 = baghdadMs(2026, 11, 15, 12, 0, 0)
        val period = ReportPeriodResolver.resolve(ReportPeriodSelection.CurrentMonth, nowMs = nowNov15)

        val elAcc = LocalAccount(
            id = "acc_el_1",
            displayName = "Ali EL",
            earthlinkUsername = "ali@el",
            operationProvider = SasProviders.EARTHLINK,
            openingDebtIqd = 0.0,
            openingAdvanceIqd = 0.0,
            openingLoanIqd = 0.0,
            debtIqd = 15000.0,
            advanceIqd = 0.0
        )
        val elArchived = LocalAccount(
            id = "acc_el_arch",
            displayName = "Old Subscriber",
            earthlinkUsername = "old@el",
            operationProvider = SasProviders.EARTHLINK,
            isHistoryOnlySubscriber = true,
            openingDebtIqd = 0.0,
            openingAdvanceIqd = 0.0,
            openingLoanIqd = 0.0,
            debtIqd = 10000.0,
            advanceIqd = 0.0
        )
        val sammAcc = LocalAccount(
            id = "acc_samm_1",
            displayName = "Omar SAMM",
            earthlinkUsername = "omar@sacx",
            operationProvider = SasProviders.ALAMIRY,
            openingDebtIqd = 0.0,
            openingAdvanceIqd = 0.0,
            openingLoanIqd = 0.0,
            debtIqd = 5000.0,
            advanceIqd = 2500.0
        )

        val inPeriodMs = baghdadMs(2026, 11, 5, 10, 0, 0)
        val prevMonthMs = baghdadMs(2026, 10, 20, 10, 0, 0)

        // Root payment from previous month corrected (reduced by 5000) in current month
        val rootOctPayment = LocalLedgerEntry(
            id = "pay_oct_root",
            accountId = "acc_el_1",
            typeRaw = "gave",
            amountIqd = 30000.0,
            debtAfterIqd = 0.0,
            occurredAt = prevMonthMs
        )

        val entriesInPeriod = listOf(
            // EarthLink subscription charge: 35,000
            LocalLedgerEntry(
                id = "charge_el_1",
                accountId = "acc_el_1",
                typeRaw = "took",
                amountIqd = 35000.0,
                debtAfterIqd = 35000.0,
                occurredAt = inPeriodMs
            ),
            // EarthLink payment: 25,000
            LocalLedgerEntry(
                id = "pay_el_1",
                accountId = "acc_el_1",
                typeRaw = "gave",
                amountIqd = 25000.0,
                debtAfterIqd = 10000.0,
                occurredAt = inPeriodMs + 1000L
            ),
            // Contra-entry reducing October payment by 5,000 (type="took", correctsEntryId="pay_oct_root")
            // Must subtract 5,000 from totalPaymentsIqd and NOT add to totalBilledIqd
            LocalLedgerEntry(
                id = "corr_pay_oct",
                accountId = "acc_el_1",
                typeRaw = "took",
                amountIqd = 5000.0,
                debtAfterIqd = 15000.0,
                occurredAt = inPeriodMs + 2000L,
                correctsEntryId = "pay_oct_root"
            ),
            // Contra-entry reducing EarthLink charge by 5,000 (type="gave", correctsEntryId="charge_el_1")
            // Must subtract 5,000 from totalBilledIqd and NOT add to totalPaymentsIqd
            LocalLedgerEntry(
                id = "corr_charge_el",
                accountId = "acc_el_1",
                typeRaw = "gave",
                amountIqd = 5000.0,
                debtAfterIqd = 10000.0,
                occurredAt = inPeriodMs + 3000L,
                correctsEntryId = "charge_el_1"
            ),
            // History-only EarthLink subscriber payment: 10,000 (must stay included!)
            LocalLedgerEntry(
                id = "pay_arch_1",
                accountId = "acc_el_arch",
                typeRaw = "gave",
                amountIqd = 10000.0,
                debtAfterIqd = 0.0,
                occurredAt = inPeriodMs + 4000L
            ),
            // Note entry must be ignored
            LocalLedgerEntry(
                id = "note_1",
                accountId = "acc_el_1",
                typeRaw = "note",
                amountIqd = 99999.0,
                debtAfterIqd = 10000.0,
                occurredAt = inPeriodMs + 5000L
            ),
            // SAMM renewal charge: 20,000 and payment: 20,000
            LocalLedgerEntry(
                id = "charge_samm_1",
                accountId = "acc_samm_1",
                typeRaw = "renewal",
                amountIqd = 20000.0,
                debtAfterIqd = 20000.0,
                occurredAt = inPeriodMs + 6000L
            ),
            LocalLedgerEntry(
                id = "pay_samm_1",
                accountId = "acc_samm_1",
                typeRaw = "gave",
                amountIqd = 20000.0,
                debtAfterIqd = 0.0,
                occurredAt = inPeriodMs + 7000L
            )
        )

        val remote = RemoteProviderFinancialData(
            earthlinkWithdrawalsIqd = 18000.0,
            earthlinkDepositsIqd = 50000.0,
            earthlinkWithdrawalCount = 1,
            earthlinkLoaded = true,
            sammIncomeIqd = 20000.0,
            sammExpensesIqd = 12000.0,
            sammNetProfitIqd = 8000.0,
            sammLoaded = true
        )

        // Scope: EARTHLINK
        // Payments = 25,000 - 5,000 (corr_pay_oct) + 10,000 (archived) = 30,000
        // Billed   = 35,000 - 5,000 (corr_charge_el) = 30,000
        // Cost     = 18,000 (EarthLink API) + 2,000 (manual extra) = 20,000
        // Cash Profit    = 30,000 - 20,000 = 10,000
        // Accrual Profit = 30,000 - 20,000 = 10,000
        // Debt     = 15,000 + 10,000 = 25,000 (2 debtors)
        val elReport = FinancialReportCalculator.compute(
            period = period,
            providerScope = ReportProviderScope.EARTHLINK,
            accounts = listOf(elAcc, elArchived, sammAcc),
            entriesInPeriod = entriesInPeriod,
            referencedRootEntries = listOf(rootOctPayment),
            remoteData = remote,
            manualExtraCostIqd = 2000.0
        )
        assertEquals(30000.0, elReport.totalPaymentsIqd, 0.001)
        assertEquals(2, elReport.paymentCount)
        assertEquals(2, elReport.payingSubscribersCount)
        assertEquals(30000.0, elReport.totalBilledIqd, 0.001)
        assertEquals(1, elReport.chargeCount)
        assertEquals(20000.0, elReport.totalSubscriptionCostIqd, 0.001)
        assertEquals(10000.0, elReport.cashNetProfitIqd, 0.001)
        assertEquals(10000.0, elReport.accrualNetProfitIqd, 0.001)
        assertEquals(0.0, elReport.periodUncollectedIqd, 0.001)
        assertEquals(100.0, elReport.collectionRatePct!!, 0.001)
        assertEquals(25000.0, elReport.currentTotalDebtIqd, 0.001)
        assertEquals(2, elReport.debtorCount)
        assertEquals(listOf("acc_el_1", "acc_el_arch"), elReport.topDebtors.map { it.accountId })

        // Scope: ALL
        // Payments = 30,000 (EL) + 20,000 (SAMM) = 50,000
        // Billed   = 30,000 (EL) + 20,000 (SAMM) = 50,000
        // Cost     = 18,000 (EL) + 12,000 (SAMM) + 5,000 (manual) = 35,000
        // Cash Profit    = 50,000 - 35,000 = 15,000
        // Debt     = 15,000 + 10,000 + 5,000 = 30,000; Advance = 2,500
        val allReport = FinancialReportCalculator.compute(
            period = period,
            providerScope = ReportProviderScope.ALL,
            accounts = listOf(elAcc, elArchived, sammAcc),
            entriesInPeriod = entriesInPeriod,
            referencedRootEntries = listOf(rootOctPayment),
            remoteData = remote,
            manualExtraCostIqd = 5000.0
        )
        assertEquals(50000.0, allReport.totalPaymentsIqd, 0.001)
        assertEquals(50000.0, allReport.totalBilledIqd, 0.001)
        assertEquals(35000.0, allReport.totalSubscriptionCostIqd, 0.001)
        assertEquals(15000.0, allReport.cashNetProfitIqd, 0.001)
        assertEquals(30000.0, allReport.currentTotalDebtIqd, 0.001)
        assertEquals(2500.0, allReport.currentTotalAdvanceIqd, 0.001)
        assertEquals(3, allReport.debtorCount)
        assertEquals("acc_el_1", allReport.topDebtors.first().accountId)
    }

    @Test
    fun aggregateEarthlinkStatement_filtersStrictlyToResolvedPeriod() {
        val period = ReportPeriodResolver.resolve(
            ReportPeriodSelection.SpecificMonth(2026, 11),
            nowMs = baghdadMs(2026, 12, 10, 12, 0, 0)
        )
        val items = listOf(
            AccountStatementItem(occurredAt = "2026-10-31 23:59:59", operation = "Withdraw", withdrawalAmount = 99000.0),
            AccountStatementItem(occurredAt = "2026-11-01 00:00:00", operation = "Withdraw", withdrawalAmount = 22000.0),
            AccountStatementItem(occurredAt = "2026-11-15T12:00:00Z", operation = "Withdraw", withdrawalAmount = 18000.0),
            AccountStatementItem(occurredAt = "2026-11-20 09:00:00", operation = "Deposit", depositAmount = 100000.0),
            AccountStatementItem(occurredAt = "2026-12-01 00:00:00", operation = "Withdraw", withdrawalAmount = 44000.0)
        )
        val (withdrawals, deposits, count) = FinancialReportCalculator.aggregateEarthlinkStatement(
            items = items,
            startMs = period.startMs,
            endMs = period.endMs
        )
        assertEquals(40000.0, withdrawals, 0.001)
        assertEquals(100000.0, deposits, 0.001)
        assertEquals(2, count)
    }

    @Test
    fun sammReportDtos_deserializeVerifiedSchemaCleanly() {
        val moshi = SammNetworkClient.createMoshi()
        val finJson = """
            {"from":"2026-12-01","to":"2026-12-30","income":"820806.00","expenses":"150000.00","net_profit":"670806.00","income_by_account":[{"account":"Subscription Revenue","amount":"820806.00"}],"expenses_by_account":[],"cash_flow":{"opening":"1000000.00","in":"200000.00","out":"50000.00","closing":"1150000.00","net":"150000.00"},"owed_to_us":"25000.00","owed_by_us":"0.00"}
        """.trimIndent()
        val actJson = """
            {"period":"custom","from":"2026-12-01","to":"2026-12-30","total":40,"previous_total":42,"change_pct":-4.76,"by_type":{"renewal":39,"new":0,"change":1},"by_plan":[{"plan":"Economy","count":35,"renewals":35,"new":0,"changes":0,"previous":38,"share_pct":87.5},{"plan":"Plus","count":3,"renewals":2,"new":0,"changes":1,"previous":2,"share_pct":7.5}]}
        """.trimIndent()

        val fin = moshi.adapter(SammFinancialReportResponse::class.java).fromJson(finJson)
        assertNotNull(fin)
        assertEquals("820806.00", fin!!.income)
        assertEquals("150000.00", fin.expenses)
        assertEquals("670806.00", fin.netProfit)
        assertEquals("25000.00", fin.owedToUs)

        val act = moshi.adapter(SammActivationsReportResponse::class.java).fromJson(actJson)
        assertNotNull(act)
        assertEquals(40, act!!.total)
        assertEquals(42, act.previousTotal)
        assertEquals(39, act.byType?.renewal)
        assertEquals(1, act.byType?.change)
        assertTrue(act.byPlan?.size == 2)
        assertEquals("Economy", act.byPlan?.first()?.plan)
    }

    @Test
    fun sammPriceListAndBranchDtos_deserializeCleanly() {
        val moshi = SammNetworkClient.createMoshi()
        val priceListJson = """
            {"branch_id":3,"plans":[{"id":5,"name":"Economy","card_price":20000.0,"price":35000.0},{"id":4,"name":"Light","card_price":15000.0,"price":25000.0}],"addons":[]}
        """.trimIndent()
        val parsed = moshi.adapter(SammPriceListResponse::class.java).fromJson(priceListJson)
        assertNotNull(parsed)
        assertEquals(3, parsed!!.branchId)
        assertEquals(2, parsed.plans?.size)
        assertEquals(20000.0, parsed.plans?.first()?.cardPrice ?: -1.0, 0.001)
        assertEquals(35000.0, parsed.plans?.first()?.price ?: -1.0, 0.001)
    }

    @Test
    fun sammSelectBestBranchId_prefersActiveExactMatchAndCustomerCount() {
        val branches = listOf(
            SammBranchItemDto(id = 1, username = "admin", isActive = true, customerCount = 0),
            SammBranchItemDto(id = 3, username = "agent_branch", isActive = true, customerCount = 64),
            SammBranchItemDto(id = 4, username = "inactive_branch", isActive = false, customerCount = 200)
        )
        // Token name doesn't match exactly -> picks active branch with highest customerCount (id = 3), ignoring inactive (id = 4)
        assertEquals(3, SammGatewayImpl.selectBestBranchId(branches, "agent_branch_tok1"))
        // Exact active match wins even if customerCount is 0
        assertEquals(1, SammGatewayImpl.selectBestBranchId(branches, "ADMIN"))
        // When all counts are 0 and no exact match, prefix match wins
        val zeroCount = listOf(
            SammBranchItemDto(id = 1, username = "admin", isActive = true, customerCount = 0),
            SammBranchItemDto(id = 3, username = "agent_x", isActive = true, customerCount = 0)
        )
        assertEquals(3, SammGatewayImpl.selectBestBranchId(zeroCount, "agent_x_token"))
    }

    @Test
    fun computeSammCardCosts_flowsWholesaleCardPricesIntoTotalCostAndDualProfits() {
        val rawPlans = listOf(
            PlanActivationSummary("Economy", count = 35, renewals = 35, newUsers = 0, changes = 0, sharePct = 87.5),
            PlanActivationSummary("Plus", count = 3, renewals = 2, newUsers = 0, changes = 1, sharePct = 7.5),
            PlanActivationSummary("Light", count = 1, renewals = 1, newUsers = 0, changes = 0, sharePct = 2.5),
            PlanActivationSummary("Standard", count = 1, renewals = 1, newUsers = 0, changes = 0, sharePct = 2.5)
        )
        val priceMap = mapOf(
            "economy" to (20000.0 to 35000.0),
            "plus" to (25000.0 to 40000.0),
            "light" to (15000.0 to 25000.0),
            "standard" to (30000.0 to 45000.0)
        )
        val (cardCost, enriched) = FinancialReportCalculator.computeSammCardCosts(rawPlans, priceMap)
        // Expected: (35 * 20,000) + (3 * 25,000) + (1 * 15,000) + (1 * 30,000)
        //         = 700,000 + 75,000 + 15,000 + 30,000 = 820,000
        assertEquals(820000.0, cardCost, 0.001)
        assertEquals(700000.0, enriched.first().totalCardCostIqd!!, 0.001)
        assertEquals(20000.0, enriched.first().unitCardPriceIqd!!, 0.001)

        val now = baghdadMs(2026, 12, 30, 12, 0, 0)
        val period = ReportPeriodResolver.resolve(ReportPeriodSelection.CurrentMonth, nowMs = now)
        val sammAcc = LocalAccount(
            id = "samm_1",
            displayName = "Subscriber A",
            earthlinkUsername = "sub_a",
            operationProvider = SasProviders.ALAMIRY,
            openingDebtIqd = 0.0,
            openingAdvanceIqd = 0.0,
            openingLoanIqd = 0.0,
            debtIqd = 0.0,
            advanceIqd = 0.0
        )
        val entries = listOf(
            LocalLedgerEntry(id = "charge_1", accountId = "samm_1", typeRaw = "renewal", amountIqd = 1000000.0, debtAfterIqd = 1000000.0, occurredAt = baghdadMs(2026, 12, 10)),
            LocalLedgerEntry(id = "pay_1", accountId = "samm_1", typeRaw = "gave", amountIqd = 900000.0, debtAfterIqd = 100000.0, occurredAt = baghdadMs(2026, 12, 11))
        )
        val remote = RemoteProviderFinancialData(
            sammCardCostIqd = cardCost,
            sammExpensesIqd = 30000.0,
            sammPriceListLoaded = true,
            sammActivationsByPlan = enriched,
            sammLoaded = true
        )
        val result = FinancialReportCalculator.compute(
            period = period,
            providerScope = ReportProviderScope.ALAMIRY,
            accounts = listOf(sammAcc),
            entriesInPeriod = entries,
            remoteData = remote,
            manualExtraCostIqd = 50000.0
        )
        // Provider cost = 820,000 (card_price) + 30,000 (server expenses) = 850,000
        // Total cost = 850,000 + 50,000 (manual extra) = 900,000
        // Cash Profit = 900,000 - 900,000 = 0
        // Accrual Profit = 1,000,000 - 900,000 = 100,000
        assertEquals(850000.0, result.providerApiCostIqd, 0.001)
        assertEquals(900000.0, result.totalSubscriptionCostIqd, 0.001)
        assertEquals(0.0, result.cashNetProfitIqd, 0.001)
        assertEquals(100000.0, result.accrualNetProfitIqd, 0.001)
    }
}
