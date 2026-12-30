package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.core.ledger.DebtorSummary
import com.example.core.ledger.PlanActivationSummary
import com.example.core.ledger.ReportPeriodResolver
import com.example.core.ledger.ReportPeriodSelection
import com.example.core.ledger.ReportProviderScope
import com.example.core.model.SasProviders
import com.example.ui.viewmodels.FinancialReportViewModel
import java.util.Locale
import kotlin.math.abs

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FinancialReportScreen(
    viewModel: FinancialReportViewModel,
    initialProvider: String? = null,
    lang: String = "ar",
    onBack: () -> Unit
) {
    val isAr = lang == "ar"
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val access by viewModel.prefs.providerAccessStateFlow.collectAsStateWithLifecycle(initialValue = viewModel.prefs.getProviderAccessState())
    val isDemo = viewModel.prefs.getDemoMode()
    val hasEarthlink = access.hasEarthlink || isDemo
    val hasSamm = access.hasSamm
    val bothProviders = hasEarthlink && hasSamm

    LaunchedEffect(initialProvider) {
        viewModel.initializeForRoute(initialProvider)
    }

    var showMonthPicker by remember { mutableStateOf(false) }
    var showDateRangePicker by remember { mutableStateOf(false) }
    var showCostDialog by remember { mutableStateOf(false) }

    val period = state.resolvedPeriod
    val report = state.report
    val accentColor = when (state.providerScope) {
        ReportProviderScope.ALAMIRY -> Color(0xFF7C4DFF)
        ReportProviderScope.EARTHLINK -> Color(0xFF0A84FF)
        ReportProviderScope.ALL -> Color(0xFF30D158)
    }

    CompositionLocalProvider(
        LocalLayoutDirection provides (if (isAr) LayoutDirection.Rtl else LayoutDirection.Ltr)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF090D12))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .systemBarsPadding()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = if (isAr) "رجوع" else "Back",
                            tint = Color.White
                        )
                    }

                    Text(
                        text = if (isAr) "التقرير المالي والأرباح" else "Financial Report & Profits",
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 18.sp
                    )

                    IconButton(
                        onClick = { viewModel.refresh() },
                        enabled = !state.isLoadingLocal && !state.isLoadingRemote
                    ) {
                        if (state.isLoadingLocal || state.isLoadingRemote) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                                color = accentColor
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = if (isAr) "تحديث" else "Refresh",
                                tint = Color.White
                            )
                        }
                    }
                }

                // Provider Scope Selector
                if (bothProviders) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFF141922), RoundedCornerShape(12.dp))
                            .border(1.dp, Color.White.copy(alpha = 0.06f), RoundedCornerShape(12.dp))
                            .padding(4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        val options = listOf(
                            ReportProviderScope.ALL to (if (isAr) "الكل" else "All"),
                            ReportProviderScope.EARTHLINK to "EarthLink",
                            ReportProviderScope.ALAMIRY to "SAMM"
                        )
                        options.forEach { (scope, label) ->
                            val selected = state.providerScope == scope
                            val scopeColor = when (scope) {
                                ReportProviderScope.ALAMIRY -> Color(0xFF7C4DFF)
                                ReportProviderScope.EARTHLINK -> Color(0xFF0A84FF)
                                ReportProviderScope.ALL -> Color(0xFF30D158)
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(if (selected) scopeColor.copy(alpha = 0.22f) else Color.Transparent)
                                    .border(
                                        width = 1.dp,
                                        color = if (selected) scopeColor.copy(alpha = 0.6f) else Color.Transparent,
                                        shape = RoundedCornerShape(9.dp)
                                    )
                                    .clickable { viewModel.selectProviderScope(scope) }
                                    .padding(vertical = 9.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = label,
                                    color = if (selected) Color.White else Color(0xFF8E8E93),
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    fontSize = 13.sp
                                )
                            }
                        }
                    }
                }

                // Period Selector Chips
                val chips = listOf(
                    Triple("cur", if (isAr) "الشهر الحالي" else "This Month", state.selectedPeriod is ReportPeriodSelection.CurrentMonth),
                    Triple("prev", if (isAr) "الشهر السابق" else "Prev Month", state.selectedPeriod is ReportPeriodSelection.PreviousMonth),
                    Triple("l2", if (isAr) "آخر شهرين" else "Last 2M", (state.selectedPeriod as? ReportPeriodSelection.LastMonths)?.count == 2),
                    Triple("l3", if (isAr) "آخر 3 أشهر" else "Last 3M", (state.selectedPeriod as? ReportPeriodSelection.LastMonths)?.count == 3),
                    Triple("month", if (isAr) "اختيار شهر" else "Pick Month", state.selectedPeriod is ReportPeriodSelection.SpecificMonth),
                    Triple("custom", if (isAr) "مدة مخصصة" else "Custom", state.selectedPeriod is ReportPeriodSelection.CustomRange)
                )

                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    items(chips, key = { it.first }) { (key, label, isSelected) ->
                        FilterChip(
                            selected = isSelected,
                            onClick = {
                                when (key) {
                                    "cur" -> viewModel.selectPeriod(ReportPeriodSelection.CurrentMonth)
                                    "prev" -> viewModel.selectPeriod(ReportPeriodSelection.PreviousMonth)
                                    "l2" -> viewModel.selectPeriod(ReportPeriodSelection.LastMonths(2))
                                    "l3" -> viewModel.selectPeriod(ReportPeriodSelection.LastMonths(3))
                                    "month" -> showMonthPicker = true
                                    "custom" -> showDateRangePicker = true
                                }
                            },
                            label = {
                                Text(
                                    text = label,
                                    fontSize = 12.sp,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = Color(0xFF141922),
                                labelColor = Color(0xFFAEAEB2),
                                selectedContainerColor = accentColor.copy(alpha = 0.24f),
                                selectedLabelColor = Color.White
                            ),
                            border = FilterChipDefaults.filterChipBorder(
                                enabled = true,
                                selected = isSelected,
                                borderColor = Color.White.copy(alpha = 0.08f),
                                selectedBorderColor = accentColor.copy(alpha = 0.6f)
                            )
                        )
                    }
                }

                // Period Coverage Banner Card
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = Color(0xFF141922),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.07f))
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.DateRange,
                                    contentDescription = null,
                                    tint = accentColor,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = if (isAr) period.titleAr else period.titleEn,
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp
                                )
                            }
                            Surface(
                                color = accentColor.copy(alpha = 0.16f),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text(
                                    text = if (isAr) "${period.elapsedDays} يوم" else "${period.elapsedDays}d",
                                    color = accentColor,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                        }

                        Text(
                            text = if (isAr) "نطاق الاحتساب: ${period.displayRangeAr}" else "Range: ${period.displayRangeEn}",
                            color = Color.White.copy(alpha = 0.88f),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )

                        Text(
                            text = if (isAr) period.coverageSubtitleAr else period.coverageSubtitleEn,
                            color = Color(0xFF8E8E93),
                            fontSize = 12.sp
                        )

                        period.monthProgressFraction?.let { progress ->
                            LinearProgressIndicator(
                                progress = { progress },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(5.dp)
                                    .clip(RoundedCornerShape(4.dp)),
                                color = accentColor,
                                trackColor = Color.White.copy(alpha = 0.08f)
                            )
                        }

                        val statusText = if (isAr) state.remoteStatusAr else state.remoteStatusEn
                        if (!statusText.isNullOrBlank() || state.isLoadingRemote) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .background(
                                            if (state.isLoadingRemote) accentColor else Color(0xFF30D158),
                                            CircleShape
                                        )
                                )
                                Text(
                                    text = if (state.isLoadingRemote) {
                                        if (isAr) "جاري تحديث تقارير المزوّد الحية..." else "Refreshing live provider reports..."
                                    } else statusText.orEmpty(),
                                    color = Color(0xFF8E8E93),
                                    fontSize = 11.sp
                                )
                            }
                        }
                    }
                }

                // Hero Dual-Profit Cards
                val cashProfit = report?.cashNetProfitIqd ?: 0.0
                val accrualProfit = report?.accrualNetProfitIqd ?: 0.0
                val collectionRate = report?.collectionRatePct

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    HeroProfitCard(
                        modifier = Modifier.weight(1f),
                        title = if (isAr) "صافي الربح النقدي" else "Cash Net Profit",
                        subtitle = if (isAr) "المدفوع فعلياً − الكلف" else "Payments − Costs",
                        amount = cashProfit,
                        accent = if (cashProfit >= 0.0) Color(0xFF30D158) else Color(0xFFFF453A),
                        icon = Icons.Default.AccountBalanceWallet
                    )
                    HeroProfitCard(
                        modifier = Modifier.weight(1f),
                        title = if (isAr) "الربح المحاسبي" else "Accrual Profit",
                        subtitle = if (collectionRate != null) {
                            val pct = String.format(Locale.US, "%.0f%%", collectionRate)
                            if (isAr) "التحصيل: $pct" else "Collected: $pct"
                        } else {
                            if (isAr) "الاشتراكات − الكلف" else "Billed − Costs"
                        },
                        amount = accrualProfit,
                        accent = if (accrualProfit >= 0.0) accentColor else Color(0xFFFF453A),
                        icon = Icons.Default.TrendingUp
                    )
                }

                // Core 2x2 Financial Breakdown Grid
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    FinancialMetricCard(
                        modifier = Modifier.weight(1f),
                        title = if (isAr) "مجموع المدفوعات" else "Total Payments",
                        amount = formatIqd(report?.totalPaymentsIqd ?: 0.0),
                        detail = if (isAr) {
                            "${report?.paymentCount ?: 0} دفعة • ${report?.payingSubscribersCount ?: 0} مشترك"
                        } else {
                            "${report?.paymentCount ?: 0} payments • ${report?.payingSubscribersCount ?: 0} users"
                        },
                        icon = Icons.Default.Payments,
                        color = Color(0xFF30D158)
                    )
                    FinancialMetricCard(
                        modifier = Modifier.weight(1f),
                        title = if (isAr) "الاشتراكات والفواتير" else "Billed & Renewals",
                        amount = formatIqd(report?.totalBilledIqd ?: 0.0),
                        detail = if (isAr) {
                            val uncol = report?.periodUncollectedIqd ?: 0.0
                            "${report?.chargeCount ?: 0} عملية • غير محصّل: ${formatSignedIqd(uncol)}"
                        } else {
                            val uncol = report?.periodUncollectedIqd ?: 0.0
                            "${report?.chargeCount ?: 0} charges • Uncollected: ${formatSignedIqd(uncol)}"
                        },
                        icon = Icons.Default.ReceiptLong,
                        color = Color(0xFF0A84FF)
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    FinancialMetricCard(
                        modifier = Modifier.weight(1f),
                        title = if (isAr) "كلف الاشتراكات والمصاريف" else "Costs & Expenses",
                        amount = formatIqd(report?.totalSubscriptionCostIqd ?: 0.0),
                        detail = if (isAr) {
                            "مزوّد: ${formatIqd(report?.providerApiCostIqd ?: 0.0)} + إضافي: ${formatIqd(report?.manualExtraCostIqd ?: 0.0)}"
                        } else {
                            "ISP: ${formatIqd(report?.providerApiCostIqd ?: 0.0)} + Extra: ${formatIqd(report?.manualExtraCostIqd ?: 0.0)}"
                        },
                        icon = Icons.Default.PriceCheck,
                        color = Color(0xFFFF9F0A),
                        actionLabel = if (isAr) "تعديل الكلفة" else "Edit Cost",
                        onActionClick = { showCostDialog = true }
                    )
                    FinancialMetricCard(
                        modifier = Modifier.weight(1f),
                        title = if (isAr) "الديون القائمة حالياً" else "Current Open Debt",
                        amount = formatIqd(report?.currentTotalDebtIqd ?: 0.0),
                        detail = if (isAr) {
                            "${report?.debtorCount ?: 0} مدين • رصيد مقدّم: ${formatIqd(report?.currentTotalAdvanceIqd ?: 0.0)}"
                        } else {
                            "${report?.debtorCount ?: 0} debtors • Advance: ${formatIqd(report?.currentTotalAdvanceIqd ?: 0.0)}"
                        },
                        icon = Icons.Default.MoneyOff,
                        color = Color(0xFFFF453A)
                    )
                }

                // Live Provider Reports Section
                val remote = report?.remoteData
                if (remote != null && (remote.sammLoaded || remote.earthlinkLoaded)) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = Color(0xFF141922),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.06f))
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.CloudDone,
                                    contentDescription = null,
                                    tint = accentColor,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = if (isAr) "تفاصيل المزوّد المباشرة" else "Live Provider Breakdown",
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp
                                )
                            }

                            if (remote.sammLoaded) {
                                Text(
                                    text = if (isAr) "تقرير سيرفر SAMM لنفس الفترة" else "SAMM Server Report",
                                    color = Color(0xFF7C4DFF),
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 12.sp
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    SmallStatPill(
                                        modifier = Modifier.weight(1f),
                                        label = if (isAr) "إيرادات السيرفر" else "Revenue",
                                        value = formatIqd(remote.sammIncomeIqd ?: 0.0),
                                        color = Color(0xFF30D158)
                                    )
                                    SmallStatPill(
                                        modifier = Modifier.weight(1f),
                                        label = if (isAr) "كلفة الكارتات" else "Card Cost",
                                        value = formatIqd(remote.sammCardCostIqd),
                                        color = Color(0xFFFF9F0A)
                                    )
                                    SmallStatPill(
                                        modifier = Modifier.weight(1f),
                                        label = if (isAr) "التفعيلات" else "Activations",
                                        value = "${remote.sammActivationsTotal ?: 0}",
                                        color = Color(0xFF7C4DFF)
                                    )
                                }

                                if ((remote.sammExpensesIqd ?: 0.0) > 0.0) {
                                    Text(
                                        text = if (isAr) {
                                            "مصروفات إضافية بالسيرفر: ${formatIqd(remote.sammExpensesIqd ?: 0.0)}"
                                        } else {
                                            "Additional server expenses: ${formatIqd(remote.sammExpensesIqd ?: 0.0)}"
                                        },
                                        color = Color(0xFFFF9F0A),
                                        fontSize = 11.sp
                                    )
                                }

                                if (remote.sammActivationsTotal != null) {
                                    val changeSuffix = remote.sammActivationsChangePct?.let { pct ->
                                        val sign = if (pct > 0) "+" else ""
                                        " ($sign${String.format(Locale.US, "%.1f%%", pct)})"
                                    }.orEmpty()
                                    Text(
                                        text = if (isAr) {
                                            "تجديد: ${remote.sammActivationsRenewals ?: 0} • جديد: ${remote.sammActivationsNew ?: 0} • تغيير باقة: ${remote.sammActivationsChanges ?: 0}$changeSuffix"
                                        } else {
                                            "Renew: ${remote.sammActivationsRenewals ?: 0} • New: ${remote.sammActivationsNew ?: 0} • Plan change: ${remote.sammActivationsChanges ?: 0}$changeSuffix"
                                        },
                                        color = Color(0xFF8E8E93),
                                        fontSize = 11.sp
                                    )
                                }

                                if (remote.sammActivationsByPlan.isNotEmpty()) {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        remote.sammActivationsByPlan.forEach { plan ->
                                            PlanActivationBarRow(plan = plan, isAr = isAr)
                                        }
                                    }
                                }
                            }

                            if (remote.sammLoaded && remote.earthlinkLoaded) {
                                HorizontalDivider(color = Color.White.copy(alpha = 0.06f))
                            }

                            if (remote.earthlinkLoaded) {
                                Text(
                                    text = if (isAr) "كشف حساب إيرثلنك لنفس الفترة" else "EarthLink Statement",
                                    color = Color(0xFF0A84FF),
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 12.sp
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    SmallStatPill(
                                        modifier = Modifier.weight(1f),
                                        label = if (isAr) "سحوبات (${remote.earthlinkWithdrawalCount})" else "Withdrawals (${remote.earthlinkWithdrawalCount})",
                                        value = formatIqd(remote.earthlinkWithdrawalsIqd),
                                        color = Color(0xFFFF9F0A)
                                    )
                                    SmallStatPill(
                                        modifier = Modifier.weight(1f),
                                        label = if (isAr) "إيداعات الصندوق" else "Deposits",
                                        value = formatIqd(remote.earthlinkDepositsIqd),
                                        color = Color(0xFF30D158)
                                    )
                                }
                            }
                        }
                    }
                }

                // Top Debtors Card
                if (report != null && report.topDebtors.isNotEmpty()) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = Color(0xFF141922),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.06f))
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.WarningAmber,
                                    contentDescription = null,
                                    tint = Color(0xFFFF453A),
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = if (isAr) "أعلى الديون القائمة" else "Top Open Debts",
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp
                                )
                            }

                            report.topDebtors.forEachIndexed { index, debtor ->
                                DebtorRowItem(rank = index + 1, debtor = debtor)
                                if (index < report.topDebtors.lastIndex) {
                                    HorizontalDivider(color = Color.White.copy(alpha = 0.05f))
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(28.dp))
            }
        }
    }

    // Specific Month Picker Dialog
    if (showMonthPicker) {
        val months = remember { ReportPeriodResolver.recentMonths(count = 12) }
        AlertDialog(
            onDismissRequest = { showMonthPicker = false },
            containerColor = Color(0xFF141922),
            titleContentColor = Color.White,
            title = {
                Text(
                    text = if (isAr) "اختر شهراً" else "Select a Month",
                    fontWeight = FontWeight.Bold,
                    fontSize = 17.sp
                )
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    months.forEach { (year, month) ->
                        val isCurrent = (state.selectedPeriod as? ReportPeriodSelection.SpecificMonth)
                            ?.let { it.year == year && it.month1Based == month } == true
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable {
                                    viewModel.selectPeriod(ReportPeriodSelection.SpecificMonth(year, month))
                                    showMonthPicker = false
                                },
                            color = if (isCurrent) accentColor.copy(alpha = 0.2f) else Color(0xFF0E131B),
                            border = BorderStroke(
                                1.dp,
                                if (isCurrent) accentColor.copy(alpha = 0.6f) else Color.White.copy(alpha = 0.06f)
                            ),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = ReportPeriodResolver.formatMonthName(year, month, isAr),
                                    color = Color.White,
                                    fontSize = 14.sp,
                                    fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium
                                )
                                if (isCurrent) {
                                    Icon(
                                        imageVector = Icons.Default.CheckCircle,
                                        contentDescription = null,
                                        tint = accentColor,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showMonthPicker = false }) {
                    Text(if (isAr) "إغلاق" else "Close", color = Color(0xFF8E8E93))
                }
            }
        )
    }

    // Custom Date Range Picker Dialog
    if (showDateRangePicker) {
        val dateRangePickerState = rememberDateRangePickerState()
        DatePickerDialog(
            onDismissRequest = { showDateRangePicker = false },
            confirmButton = {
                TextButton(
                    enabled = dateRangePickerState.selectedStartDateMillis != null &&
                        dateRangePickerState.selectedEndDateMillis != null,
                    onClick = {
                        val s = dateRangePickerState.selectedStartDateMillis
                        val e = dateRangePickerState.selectedEndDateMillis
                        if (s != null && e != null) {
                            viewModel.selectPeriod(ReportPeriodResolver.customRangeFromUtcMillis(s, e))
                        }
                        showDateRangePicker = false
                    }
                ) {
                    Text(if (isAr) "تطبيق" else "Apply", color = accentColor, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDateRangePicker = false }) {
                    Text(if (isAr) "إلغاء" else "Cancel", color = Color(0xFF8E8E93))
                }
            }
        ) {
            DateRangePicker(
                state = dateRangePickerState,
                modifier = Modifier.height(480.dp),
                title = {
                    Text(
                        text = if (isAr) "اختر بداية ونهاية المدة" else "Select Date Range",
                        modifier = Modifier.padding(16.dp),
                        fontWeight = FontWeight.Bold
                    )
                }
            )
        }
    }

    // Manual Extra Cost Dialog
    if (showCostDialog) {
        var costText by remember(state.manualExtraCostIqd) {
            mutableStateOf(
                if (state.manualExtraCostIqd > 0.0) state.manualExtraCostIqd.toLong().toString() else ""
            )
        }
        AlertDialog(
            onDismissRequest = { showCostDialog = false },
            containerColor = Color(0xFF141922),
            titleContentColor = Color.White,
            title = {
                Text(
                    text = if (isAr) "كلفة إضافية للفترة" else "Manual Extra Cost",
                    fontWeight = FontWeight.Bold,
                    fontSize = 17.sp
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = if (isAr) {
                            "أضف كلفة الجملة أو مصاريف أخرى (مثل اشتراكات SAMM أو أبراج أو كهرباء) لفترة ${period.displayRangeAr}."
                        } else {
                            "Add wholesale or operating expenses (e.g., SAMM cost, tower rent, power) for ${period.displayRangeEn}."
                        },
                        color = Color(0xFF8E8E93),
                        fontSize = 12.sp
                    )
                    OutlinedTextField(
                        value = costText,
                        onValueChange = { input -> costText = input.filter { it.isDigit() } },
                        singleLine = true,
                        label = { Text(if (isAr) "المبلغ (د.ع)" else "Amount (IQD)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val value = costText.toDoubleOrNull() ?: 0.0
                        viewModel.saveManualExtraCost(value)
                        showCostDialog = false
                    }
                ) {
                    Text(if (isAr) "حفظ" else "Save", color = accentColor, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                Row {
                    if (state.manualExtraCostIqd > 0.0) {
                        TextButton(
                            onClick = {
                                viewModel.saveManualExtraCost(0.0)
                                showCostDialog = false
                            }
                        ) {
                            Text(if (isAr) "مسح" else "Clear", color = Color(0xFFFF453A))
                        }
                    }
                    TextButton(onClick = { showCostDialog = false }) {
                        Text(if (isAr) "إلغاء" else "Cancel", color = Color(0xFF8E8E93))
                    }
                }
            }
        )
    }
}

private fun formatSignedIqd(amount: Double): String =
    (if (amount < 0.0) "−" else "") + formatIqd(abs(amount))

@Composable
private fun HeroProfitCard(
    modifier: Modifier = Modifier,
    title: String,
    subtitle: String,
    amount: Double,
    accent: Color,
    icon: ImageVector
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        color = Color(0xFF141922),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.32f))
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .background(accent.copy(alpha = 0.16f), RoundedCornerShape(8.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.size(16.dp)
                    )
                }
                Text(
                    text = title,
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }

            Text(
                text = formatSignedIqd(amount),
                color = accent,
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp,
                maxLines = 1
            )

            Text(
                text = subtitle,
                color = Color(0xFF8E8E93),
                fontSize = 11.sp,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun FinancialMetricCard(
    modifier: Modifier = Modifier,
    title: String,
    amount: String,
    detail: String,
    icon: ImageVector,
    color: Color,
    actionLabel: String? = null,
    onActionClick: (() -> Unit)? = null
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = Color(0xFF141922),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.06f))
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title,
                    color = Color(0xFF8E8E93),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f)
                )
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .background(color.copy(alpha = 0.14f), RoundedCornerShape(7.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = color,
                        modifier = Modifier.size(15.dp)
                    )
                }
            }

            Text(
                text = amount,
                color = Color.White,
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
                maxLines = 1
            )

            Text(
                text = detail,
                color = Color(0xFF8E8E93),
                fontSize = 10.sp,
                lineHeight = 13.sp
            )

            if (actionLabel != null && onActionClick != null) {
                Surface(
                    color = color.copy(alpha = 0.16f),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onActionClick() }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Edit,
                            contentDescription = null,
                            tint = color,
                            modifier = Modifier.size(12.dp)
                        )
                        Text(
                            text = actionLabel,
                            color = color,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SmallStatPill(
    modifier: Modifier = Modifier,
    label: String,
    value: String,
    color: Color
) {
    Surface(
        modifier = modifier,
        color = Color(0xFF0E131B),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, color.copy(alpha = 0.22f))
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = label,
                color = Color(0xFF8E8E93),
                fontSize = 10.sp,
                maxLines = 1
            )
            Text(
                text = value,
                color = color,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun PlanActivationBarRow(
    plan: PlanActivationSummary,
    isAr: Boolean
) {
    val pct = (plan.sharePct / 100.0).toFloat().coerceIn(0f, 1f)
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = plan.planName,
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = if (plan.unitCardPriceIqd != null && plan.totalCardCostIqd != null) {
                    "${plan.count} × ${formatIqd(plan.unitCardPriceIqd)} = ${formatIqd(plan.totalCardCostIqd)}"
                } else {
                    "${plan.count} (${String.format(Locale.US, "%.0f%%", plan.sharePct)})"
                },
                color = Color(0xFFAEAEB2),
                fontSize = 11.sp
            )
        }
        LinearProgressIndicator(
            progress = { pct },
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(RoundedCornerShape(4.dp)),
            color = Color(0xFF7C4DFF),
            trackColor = Color.White.copy(alpha = 0.08f)
        )
    }
}

@Composable
private fun DebtorRowItem(
    rank: Int,
    debtor: DebtorSummary
) {
    val badgeColor = if (debtor.provider == SasProviders.ALAMIRY) Color(0xFF7C4DFF) else Color(0xFF0A84FF)
    val badgeText = if (debtor.provider == SasProviders.ALAMIRY) "S" else "E"
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.weight(1f)
        ) {
            Text(
                text = "$rank.",
                color = Color(0xFF8E8E93),
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold
            )
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .background(badgeColor.copy(alpha = 0.18f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = badgeText,
                    color = badgeColor,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Column {
                Text(
                    text = debtor.displayName,
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
                if (!debtor.username.isNullOrBlank()) {
                    Text(
                        text = debtor.username,
                        color = Color(0xFF8E8E93),
                        fontSize = 11.sp,
                        maxLines = 1
                    )
                }
            }
        }
        Text(
            text = formatIqd(debtor.debtIqd),
            color = Color(0xFFFF453A),
            fontWeight = FontWeight.Bold,
            fontSize = 13.sp
        )
    }
}
