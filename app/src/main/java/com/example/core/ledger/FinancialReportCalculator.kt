package com.example.core.ledger

import com.example.core.model.AccountStatementItem
import com.example.core.model.LocalAccount
import com.example.core.model.LocalLedgerEntry
import com.example.core.model.SasProviders
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.math.abs

enum class ReportProviderScope(val key: String) {
    ALL("ALL"),
    EARTHLINK(SasProviders.EARTHLINK),
    ALAMIRY(SasProviders.ALAMIRY);

    fun matches(provider: String?): Boolean {
        return when (this) {
            ALL -> true
            EARTHLINK -> provider.isNullOrBlank() || provider == SasProviders.EARTHLINK
            ALAMIRY -> provider == SasProviders.ALAMIRY
        }
    }

    companion object {
        fun fromProvider(provider: String?): ReportProviderScope {
            return when (provider) {
                SasProviders.ALAMIRY -> ALAMIRY
                SasProviders.EARTHLINK -> EARTHLINK
                else -> ALL
            }
        }
    }
}

sealed class ReportPeriodSelection {
    object CurrentMonth : ReportPeriodSelection()
    object PreviousMonth : ReportPeriodSelection()
    data class LastMonths(val count: Int) : ReportPeriodSelection()
    data class SpecificMonth(val year: Int, val month1Based: Int) : ReportPeriodSelection()
    data class CustomRange(
        val startYear: Int,
        val startMonth1Based: Int,
        val startDay: Int,
        val endYear: Int,
        val endMonth1Based: Int,
        val endDay: Int
    ) : ReportPeriodSelection()
}

data class ResolvedReportPeriod(
    val selection: ReportPeriodSelection,
    val startMs: Long,
    val endMs: Long,
    val fromYmd: String,
    val toYmd: String,
    val displayRangeAr: String,
    val displayRangeEn: String,
    val titleAr: String,
    val titleEn: String,
    val coverageSubtitleAr: String,
    val coverageSubtitleEn: String,
    val elapsedDays: Int,
    val totalDaysInPeriod: Int,
    val remainingDays: Int,
    val monthProgressFraction: Float?,
    val periodStorageKey: String
)

data class PlanActivationSummary(
    val planName: String,
    val count: Int,
    val renewals: Int,
    val newUsers: Int,
    val changes: Int,
    val sharePct: Double,
    val unitCardPriceIqd: Double? = null,
    val unitSellingPriceIqd: Double? = null,
    val totalCardCostIqd: Double? = null
)

data class DebtorSummary(
    val accountId: String,
    val displayName: String,
    val username: String?,
    val provider: String,
    val debtIqd: Double
)

data class RemoteProviderFinancialData(
    val earthlinkWithdrawalsIqd: Double = 0.0,
    val earthlinkDepositsIqd: Double = 0.0,
    val earthlinkWithdrawalCount: Int = 0,
    val earthlinkLoaded: Boolean = false,
    val sammIncomeIqd: Double? = null,
    val sammExpensesIqd: Double? = null,
    val sammNetProfitIqd: Double? = null,
    val sammOwedToUsIqd: Double? = null,
    val sammActivationsTotal: Int? = null,
    val sammActivationsPrevTotal: Int? = null,
    val sammActivationsChangePct: Double? = null,
    val sammActivationsRenewals: Int? = null,
    val sammActivationsNew: Int? = null,
    val sammActivationsChanges: Int? = null,
    val sammActivationsByPlan: List<PlanActivationSummary> = emptyList(),
    val sammCardCostIqd: Double = 0.0,
    val sammPriceListLoaded: Boolean = false,
    val sammLoaded: Boolean = false
)

data class FinancialReportResult(
    val period: ResolvedReportPeriod,
    val providerScope: ReportProviderScope,
    val totalPaymentsIqd: Double,
    val paymentCount: Int,
    val payingSubscribersCount: Int,
    val totalBilledIqd: Double,
    val chargeCount: Int,
    val subscriptionChargesIqd: Double,
    val manualDebtChargesIqd: Double,
    val providerApiCostIqd: Double,
    val manualExtraCostIqd: Double,
    val totalSubscriptionCostIqd: Double,
    val cashNetProfitIqd: Double,
    val accrualNetProfitIqd: Double,
    val periodUncollectedIqd: Double,
    val collectionRatePct: Double?,
    val currentTotalDebtIqd: Double,
    val debtorCount: Int,
    val currentTotalAdvanceIqd: Double,
    val topDebtors: List<DebtorSummary>,
    val remoteData: RemoteProviderFinancialData
)

object ReportPeriodResolver {
    val BAGHDAD_TZ: TimeZone = TimeZone.getTimeZone("Asia/Baghdad")
    private val UTC_TZ: TimeZone = TimeZone.getTimeZone("UTC")

    private val ARABIC_MONTH_NAMES = arrayOf(
        "كانون الثاني", "شباط", "آذار", "نيسان", "أيار", "حزيران",
        "تموز", "آب", "أيلول", "تشرين الأول", "تشرين الثاني", "كانون الأول"
    )
    private val ENGLISH_MONTH_NAMES = arrayOf(
        "Jan", "Feb", "Mar", "Apr", "May", "Jun",
        "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"
    )

    private val LOCAL_STAMP = Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}""")
    private val DATE_ONLY_ISO = Regex("""\d{4}-\d{2}-\d{2}""")
    private val DATE_ONLY_DMY = Regex("""\d{2}/\d{2}/\d{4}""")
    private val ISO_OFFSET = Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:[+-]\d{2}:\d{2}|Z)""")
    private val ISO_PLAIN = Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}""")

    private val fmtCache = ThreadLocal.withInitial { HashMap<String, SimpleDateFormat>() }

    private fun cachedFormat(pattern: String, zone: TimeZone, lenient: Boolean = false): SimpleDateFormat {
        val key = "$pattern|${zone.id}|$lenient"
        val map = fmtCache.get()!!
        return map.getOrPut(key) {
            SimpleDateFormat(pattern, Locale.US).apply {
                isLenient = lenient
                timeZone = zone
            }
        }
    }

    private fun baghdadCal(millis: Long): Calendar =
        Calendar.getInstance(BAGHDAD_TZ).apply { timeInMillis = millis }

    private fun startOfDayMs(year: Int, month1Based: Int, day: Int): Long {
        return Calendar.getInstance(BAGHDAD_TZ).apply {
            clear()
            set(Calendar.YEAR, year)
            set(Calendar.MONTH, month1Based - 1)
            set(Calendar.DAY_OF_MONTH, day)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    private fun endOfDayMs(year: Int, month1Based: Int, day: Int): Long {
        return Calendar.getInstance(BAGHDAD_TZ).apply {
            clear()
            set(Calendar.YEAR, year)
            set(Calendar.MONTH, month1Based - 1)
            set(Calendar.DAY_OF_MONTH, day)
            set(Calendar.HOUR_OF_DAY, 23)
            set(Calendar.MINUTE, 59)
            set(Calendar.SECOND, 59)
            set(Calendar.MILLISECOND, 999)
        }.timeInMillis
    }

    private fun daysInMonth(year: Int, month1Based: Int): Int {
        return Calendar.getInstance(BAGHDAD_TZ).apply {
            clear()
            set(Calendar.YEAR, year)
            set(Calendar.MONTH, month1Based - 1)
            set(Calendar.DAY_OF_MONTH, 1)
        }.getActualMaximum(Calendar.DAY_OF_MONTH)
    }

    private fun formatYmd(year: Int, month1Based: Int, day: Int): String =
        String.format(Locale.US, "%04d-%02d-%02d", year, month1Based, day)

    private fun formatSlashYmd(year: Int, month1Based: Int, day: Int): String =
        String.format(Locale.US, "%04d/%02d/%02d", year, month1Based, day)

    private fun daysInclusive(startMs: Long, endMs: Long): Int {
        if (endMs < startMs) return 0
        val diff = endMs - startMs
        return (TimeUnit.MILLISECONDS.toDays(diff) + 1L).toInt()
    }

    fun formatMonthName(year: Int, month1Based: Int, isAr: Boolean): String {
        val m = month1Based.coerceIn(1, 12)
        return if (isAr) {
            "شهر $m • ${ARABIC_MONTH_NAMES[m - 1]} $year"
        } else {
            "${ENGLISH_MONTH_NAMES[m - 1]} $year (M$m)"
        }
    }

    fun recentMonths(count: Int = 12, nowMs: Long = System.currentTimeMillis()): List<Pair<Int, Int>> {
        val nowCal = baghdadCal(nowMs)
        var y = nowCal.get(Calendar.YEAR)
        var m = nowCal.get(Calendar.MONTH) + 1
        val out = ArrayList<Pair<Int, Int>>(count.coerceAtLeast(1))
        repeat(count.coerceAtLeast(1)) {
            out.add(y to m)
            m -= 1
            if (m < 1) {
                m = 12
                y -= 1
            }
        }
        return out
    }

    fun resolve(selection: ReportPeriodSelection, nowMs: Long = System.currentTimeMillis()): ResolvedReportPeriod {
        val nowCal = baghdadCal(nowMs)
        val curYear = nowCal.get(Calendar.YEAR)
        val curMonth = nowCal.get(Calendar.MONTH) + 1
        val curDay = nowCal.get(Calendar.DAY_OF_MONTH)

        return when (selection) {
            is ReportPeriodSelection.CurrentMonth -> {
                resolveSingleMonth(selection, curYear, curMonth, curYear, curMonth, curDay, isCurrentOverride = true)
            }
            is ReportPeriodSelection.PreviousMonth -> {
                var py = curYear
                var pm = curMonth - 1
                if (pm < 1) {
                    pm = 12
                    py -= 1
                }
                resolveSingleMonth(selection, py, pm, curYear, curMonth, curDay, isCurrentOverride = false)
            }
            is ReportPeriodSelection.SpecificMonth -> {
                val safeMonth = selection.month1Based.coerceIn(1, 12)
                resolveSingleMonth(selection, selection.year, safeMonth, curYear, curMonth, curDay, isCurrentOverride = false)
            }
            is ReportPeriodSelection.LastMonths -> {
                val monthsCount = selection.count.coerceAtLeast(1)
                var sy = curYear
                var sm = curMonth - (monthsCount - 1)
                while (sm < 1) {
                    sm += 12
                    sy -= 1
                }
                val startMs = startOfDayMs(sy, sm, 1)
                val endMs = endOfDayMs(curYear, curMonth, curDay)
                val covered = daysInclusive(startMs, endMs)
                val titleAr = when (monthsCount) {
                    2 -> "آخر شهرين"
                    3 -> "آخر 3 أشهر"
                    else -> "آخر $monthsCount أشهر"
                }
                val titleEn = "Last $monthsCount months"
                ResolvedReportPeriod(
                    selection = selection,
                    startMs = startMs,
                    endMs = endMs,
                    fromYmd = formatYmd(sy, sm, 1),
                    toYmd = formatYmd(curYear, curMonth, curDay),
                    displayRangeAr = "${formatSlashYmd(sy, sm, 1)} ← ${formatSlashYmd(curYear, curMonth, curDay)}",
                    displayRangeEn = "${formatYmd(sy, sm, 1)} → ${formatYmd(curYear, curMonth, curDay)}",
                    titleAr = titleAr,
                    titleEn = titleEn,
                    coverageSubtitleAr = "يغطي $covered يوم",
                    coverageSubtitleEn = "Covers $covered days",
                    elapsedDays = covered,
                    totalDaysInPeriod = covered,
                    remainingDays = 0,
                    monthProgressFraction = null,
                    periodStorageKey = String.format(Locale.US, "last_%d_%04d-%02d", monthsCount, curYear, curMonth)
                )
            }
            is ReportPeriodSelection.CustomRange -> {
                val sMs = startOfDayMs(selection.startYear, selection.startMonth1Based.coerceIn(1, 12), selection.startDay.coerceIn(1, 31))
                val eMs = endOfDayMs(selection.endYear, selection.endMonth1Based.coerceIn(1, 12), selection.endDay.coerceIn(1, 31))
                val (startMs, endMs, sy, sm, sd, ey, em, ed) = if (sMs <= eMs) {
                    Octuple(sMs, eMs, selection.startYear, selection.startMonth1Based, selection.startDay, selection.endYear, selection.endMonth1Based, selection.endDay)
                } else {
                    val fixedStart = startOfDayMs(selection.endYear, selection.endMonth1Based.coerceIn(1, 12), selection.endDay.coerceIn(1, 31))
                    val fixedEnd = endOfDayMs(selection.startYear, selection.startMonth1Based.coerceIn(1, 12), selection.startDay.coerceIn(1, 31))
                    Octuple(fixedStart, fixedEnd, selection.endYear, selection.endMonth1Based, selection.endDay, selection.startYear, selection.startMonth1Based, selection.startDay)
                }
                val fromYmd = formatYmd(sy, sm, sd)
                val toYmd = formatYmd(ey, em, ed)
                val covered = daysInclusive(startMs, endMs)
                ResolvedReportPeriod(
                    selection = selection,
                    startMs = startMs,
                    endMs = endMs,
                    fromYmd = fromYmd,
                    toYmd = toYmd,
                    displayRangeAr = "${formatSlashYmd(sy, sm, sd)} ← ${formatSlashYmd(ey, em, ed)}",
                    displayRangeEn = "$fromYmd → $toYmd",
                    titleAr = "مدة مخصصة",
                    titleEn = "Custom Range",
                    coverageSubtitleAr = "يغطي $covered يوم",
                    coverageSubtitleEn = "Covers $covered days",
                    elapsedDays = covered,
                    totalDaysInPeriod = covered,
                    remainingDays = 0,
                    monthProgressFraction = null,
                    periodStorageKey = "custom_${fromYmd}_${toYmd}"
                )
            }
        }
    }

    private data class Octuple(
        val startMs: Long,
        val endMs: Long,
        val sy: Int,
        val sm: Int,
        val sd: Int,
        val ey: Int,
        val em: Int,
        val ed: Int
    )

    private fun resolveSingleMonth(
        selection: ReportPeriodSelection,
        year: Int,
        month1Based: Int,
        curYear: Int,
        curMonth: Int,
        curDay: Int,
        isCurrentOverride: Boolean
    ): ResolvedReportPeriod {
        val totalDays = daysInMonth(year, month1Based)
        val isCurrentMonth = isCurrentOverride || (year == curYear && month1Based == curMonth)
        val endDay = if (isCurrentMonth) curDay.coerceIn(1, totalDays) else totalDays
        val remaining = if (isCurrentMonth) (totalDays - endDay).coerceAtLeast(0) else 0
        val startMs = startOfDayMs(year, month1Based, 1)
        val endMs = endOfDayMs(year, month1Based, endDay)
        val fromYmd = formatYmd(year, month1Based, 1)
        val toYmd = formatYmd(year, month1Based, endDay)
        val titleAr = if (selection is ReportPeriodSelection.CurrentMonth) {
            "الشهر الحالي (${ARABIC_MONTH_NAMES[month1Based - 1]})"
        } else if (selection is ReportPeriodSelection.PreviousMonth) {
            "الشهر السابق (${ARABIC_MONTH_NAMES[month1Based - 1]})"
        } else {
            formatMonthName(year, month1Based, isAr = true)
        }
        val titleEn = if (selection is ReportPeriodSelection.CurrentMonth) {
            "Current Month (${ENGLISH_MONTH_NAMES[month1Based - 1]})"
        } else if (selection is ReportPeriodSelection.PreviousMonth) {
            "Previous Month (${ENGLISH_MONTH_NAMES[month1Based - 1]})"
        } else {
            formatMonthName(year, month1Based, isAr = false)
        }
        val subtitleAr = if (isCurrentMonth) {
            "يغطي $endDay يوم من أصل $totalDays • متبقي $remaining يوم"
        } else {
            "شهر كامل • $totalDays يوم"
        }
        val subtitleEn = if (isCurrentMonth) {
            "Covers $endDay of $totalDays days • $remaining days left"
        } else {
            "Full month • $totalDays days"
        }
        val progress = if (isCurrentMonth && totalDays > 0) {
            (endDay.toFloat() / totalDays.toFloat()).coerceIn(0f, 1f)
        } else {
            null
        }
        return ResolvedReportPeriod(
            selection = selection,
            startMs = startMs,
            endMs = endMs,
            fromYmd = fromYmd,
            toYmd = toYmd,
            displayRangeAr = "${formatSlashYmd(year, month1Based, 1)} ← ${formatSlashYmd(year, month1Based, endDay)}",
            displayRangeEn = "$fromYmd → $toYmd",
            titleAr = titleAr,
            titleEn = titleEn,
            coverageSubtitleAr = subtitleAr,
            coverageSubtitleEn = subtitleEn,
            elapsedDays = endDay,
            totalDaysInPeriod = totalDays,
            remainingDays = remaining,
            monthProgressFraction = progress,
            periodStorageKey = String.format(Locale.US, "%04d-%02d", year, month1Based)
        )
    }

    fun customRangeFromUtcMillis(startUtcMs: Long, endUtcMs: Long): ReportPeriodSelection.CustomRange {
        val sCal = Calendar.getInstance(UTC_TZ).apply { timeInMillis = startUtcMs }
        val eCal = Calendar.getInstance(UTC_TZ).apply { timeInMillis = endUtcMs }
        return ReportPeriodSelection.CustomRange(
            startYear = sCal.get(Calendar.YEAR),
            startMonth1Based = sCal.get(Calendar.MONTH) + 1,
            startDay = sCal.get(Calendar.DAY_OF_MONTH),
            endYear = eCal.get(Calendar.YEAR),
            endMonth1Based = eCal.get(Calendar.MONTH) + 1,
            endDay = eCal.get(Calendar.DAY_OF_MONTH)
        )
    }

    fun parseStatementDateToBaghdadMs(raw: String?): Long? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val text = stripFraction(trimmed)
        return try {
            when {
                ISO_OFFSET.matches(text) -> cachedFormat("yyyy-MM-dd'T'HH:mm:ssXXX", UTC_TZ).parse(text)?.time
                ISO_PLAIN.matches(text) -> cachedFormat("yyyy-MM-dd'T'HH:mm:ss", BAGHDAD_TZ).parse(text)?.time
                LOCAL_STAMP.matches(text) -> cachedFormat("yyyy-MM-dd HH:mm:ss", BAGHDAD_TZ).parse(text)?.time
                DATE_ONLY_ISO.matches(text) -> cachedFormat("yyyy-MM-dd", BAGHDAD_TZ).parse(text)?.time
                DATE_ONLY_DMY.matches(text) -> cachedFormat("dd/MM/yyyy", BAGHDAD_TZ).parse(text)?.time
                else -> {
                    val patterns = listOf(
                        "yyyy-MM-dd HH:mm",
                        "yyyy/MM/dd HH:mm:ss",
                        "yyyy/MM/dd",
                        "dd/MM/yyyy HH:mm:ss",
                        "dd-MM-yyyy HH:mm:ss",
                        "dd-MM-yyyy"
                    )
                    patterns.firstNotNullOfOrNull { pattern ->
                        try {
                            cachedFormat(pattern, BAGHDAD_TZ).parse(text)?.time
                        } catch (_: Exception) {
                            null
                        }
                    }
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun stripFraction(text: String): String {
        val dot = text.indexOf('.')
        if (dot < 0) return text
        var end = dot + 1
        while (end < text.length && text[end].isDigit()) end++
        return text.substring(0, dot) + text.substring(end)
    }

    fun formatBaghdadDateTime(millis: Long): String =
        cachedFormat("yyyy-MM-dd HH:mm", BAGHDAD_TZ).format(Date(millis))
}

object FinancialReportCalculator {

    /**
     * Enriches SAMM activation rows with per-plan wholesale `card_price` and retail `price`
     * from `/api/v1/price-lists`, returning Pair(totalCardCostIqd, enrichedPlans).
     */
    fun computeSammCardCosts(
        byPlan: List<PlanActivationSummary>,
        cardPriceByPlanName: Map<String, Pair<Double, Double>>
    ): Pair<Double, List<PlanActivationSummary>> {
        if (byPlan.isEmpty() || cardPriceByPlanName.isEmpty()) {
            return 0.0 to byPlan
        }
        var totalCardCost = 0.0
        val enriched = byPlan.map { plan ->
            val key = plan.planName.trim().lowercase(Locale.US)
            val prices = cardPriceByPlanName[key]
            if (prices != null) {
                val (cardPrice, sellPrice) = prices
                val lineCost = plan.count * cardPrice
                totalCardCost += lineCost
                plan.copy(
                    unitCardPriceIqd = cardPrice,
                    unitSellingPriceIqd = sellPrice,
                    totalCardCostIqd = lineCost
                )
            } else {
                plan
            }
        }
        return totalCardCost to enriched
    }

    /**
     * Aggregates EarthLink account statement withdrawals and deposits strictly within [startMs]..[endMs].
     * Returns Triple(withdrawalsIqd, depositsIqd, withdrawalCount).
     */
    fun aggregateEarthlinkStatement(
        items: List<AccountStatementItem>,
        startMs: Long,
        endMs: Long
    ): Triple<Double, Double, Int> {
        var withdrawals = 0.0
        var deposits = 0.0
        var withdrawalCount = 0
        for (item in items) {
            val ts = ReportPeriodResolver.parseStatementDateToBaghdadMs(item.occurredAt) ?: continue
            if (ts !in startMs..endMs) continue
            val w = abs(item.withdrawalAmount ?: 0.0)
            val d = abs(item.depositAmount ?: 0.0)
            if (w > 0.0) {
                withdrawals += w
                withdrawalCount += 1
            }
            if (d > 0.0) {
                deposits += d
            }
        }
        return Triple(withdrawals, deposits, withdrawalCount)
    }

    fun compute(
        period: ResolvedReportPeriod,
        providerScope: ReportProviderScope,
        accounts: List<LocalAccount>,
        entriesInPeriod: List<LocalLedgerEntry>,
        referencedRootEntries: List<LocalLedgerEntry> = emptyList(),
        remoteData: RemoteProviderFinancialData = RemoteProviderFinancialData(),
        manualExtraCostIqd: Double = 0.0
    ): FinancialReportResult {
        val scopedAccounts = accounts.filter { providerScope.matches(it.operationProvider) }
        val scopedAccountIds = scopedAccounts.mapTo(HashSet(scopedAccounts.size)) { it.id }

        val entryById = HashMap<String, LocalLedgerEntry>(referencedRootEntries.size + entriesInPeriod.size)
        for (root in referencedRootEntries) {
            entryById[root.id] = root
        }
        for (entry in entriesInPeriod) {
            entryById.putIfAbsent(entry.id, entry)
        }

        var totalPayments = 0.0
        var paymentCount = 0
        val payingAccountIds = HashSet<String>()

        var subscriptionCharges = 0.0
        var manualDebtCharges = 0.0
        var chargeCount = 0

        for (entry in entriesInPeriod) {
            if (entry.accountId !in scopedAccountIds) continue
            if (entry.occurredAt !in period.startMs..period.endMs) continue

            val type = TransactionTypeNormalizer.normalizeTransactionType(entry.typeRaw)
            if (type == "note" || !TransactionTypeNormalizer.isRecognizedCanonicalType(type)) continue

            val amount = entry.amountIqd
            if (amount <= 0.0 || !amount.isFinite()) continue

            val rootEntry = entry.correctsEntryId?.let { entryById[it] }
            if (rootEntry != null) {
                val rootType = TransactionTypeNormalizer.normalizeTransactionType(rootEntry.typeRaw)
                when (rootType) {
                    "gave" -> {
                        if (type == "gave") {
                            totalPayments += amount
                        } else {
                            totalPayments -= amount
                        }
                    }
                    "took", "renewal" -> {
                        val isSubBucket = rootType == "renewal" || rootEntry.id.startsWith("charge_")
                        val delta = if (type == "gave") -amount else amount
                        if (isSubBucket) subscriptionCharges += delta else manualDebtCharges += delta
                    }
                    else -> {
                        // Fall through cleanly to normal classification
                        applyNormalEntry(
                            entry = entry,
                            type = type,
                            amount = amount,
                            onPayment = {
                                totalPayments += it
                                paymentCount += 1
                                payingAccountIds.add(entry.accountId)
                            },
                            onCharge = { amt, isSub ->
                                if (isSub) subscriptionCharges += amt else manualDebtCharges += amt
                                chargeCount += 1
                            }
                        )
                    }
                }
            } else {
                applyNormalEntry(
                    entry = entry,
                    type = type,
                    amount = amount,
                    onPayment = {
                        totalPayments += it
                        paymentCount += 1
                        payingAccountIds.add(entry.accountId)
                    },
                    onCharge = { amt, isSub ->
                        if (isSub) subscriptionCharges += amt else manualDebtCharges += amt
                        chargeCount += 1
                    }
                )
            }
        }

        val totalBilled = subscriptionCharges + manualDebtCharges

        val sammProviderCost = remoteData.sammCardCostIqd + (remoteData.sammExpensesIqd ?: 0.0)
        val providerApiCost = when (providerScope) {
            ReportProviderScope.EARTHLINK -> remoteData.earthlinkWithdrawalsIqd
            ReportProviderScope.ALAMIRY -> sammProviderCost
            ReportProviderScope.ALL -> remoteData.earthlinkWithdrawalsIqd + sammProviderCost
        }
        val safeManualExtra = if (manualExtraCostIqd.isFinite() && manualExtraCostIqd > 0.0) manualExtraCostIqd else 0.0
        val totalCost = providerApiCost + safeManualExtra

        val cashNetProfit = totalPayments - totalCost
        val accrualNetProfit = totalBilled - totalCost
        val periodUncollected = totalBilled - totalPayments
        val collectionRate = if (totalBilled > 0.0) (totalPayments / totalBilled) * 100.0 else null

        var currentTotalDebt = 0.0
        var debtorCount = 0
        var currentTotalAdvance = 0.0
        val debtors = ArrayList<DebtorSummary>()

        for (acc in scopedAccounts) {
            if (acc.debtIqd > 0.0) {
                currentTotalDebt += acc.debtIqd
                debtorCount += 1
                debtors.add(
                    DebtorSummary(
                        accountId = acc.id,
                        displayName = acc.displayName.ifBlank { acc.earthlinkUsername ?: acc.id },
                        username = acc.earthlinkUsername,
                        provider = acc.operationProvider,
                        debtIqd = acc.debtIqd
                    )
                )
            }
            if (acc.advanceIqd > 0.0) {
                currentTotalAdvance += acc.advanceIqd
            }
        }

        val topDebtors = debtors
            .sortedWith(compareByDescending<DebtorSummary> { it.debtIqd }.thenBy { it.displayName })
            .take(5)

        return FinancialReportResult(
            period = period,
            providerScope = providerScope,
            totalPaymentsIqd = totalPayments,
            paymentCount = paymentCount,
            payingSubscribersCount = payingAccountIds.size,
            totalBilledIqd = totalBilled,
            chargeCount = chargeCount,
            subscriptionChargesIqd = subscriptionCharges,
            manualDebtChargesIqd = manualDebtCharges,
            providerApiCostIqd = providerApiCost,
            manualExtraCostIqd = safeManualExtra,
            totalSubscriptionCostIqd = totalCost,
            cashNetProfitIqd = cashNetProfit,
            accrualNetProfitIqd = accrualNetProfit,
            periodUncollectedIqd = periodUncollected,
            collectionRatePct = collectionRate,
            currentTotalDebtIqd = currentTotalDebt,
            debtorCount = debtorCount,
            currentTotalAdvanceIqd = currentTotalAdvance,
            topDebtors = topDebtors,
            remoteData = remoteData
        )
    }

    private inline fun applyNormalEntry(
        entry: LocalLedgerEntry,
        type: String,
        amount: Double,
        onPayment: (Double) -> Unit,
        onCharge: (Double, Boolean) -> Unit
    ) {
        when (type) {
            "gave" -> onPayment(amount)
            "took", "renewal" -> {
                val isSub = type == "renewal" || entry.id.startsWith("charge_")
                onCharge(amount, isSub)
            }
        }
    }
}
