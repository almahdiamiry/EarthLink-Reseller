package com.example.ui.screens

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.alamiry.earthlinkreseller.R
import com.example.ui.viewmodels.DashboardViewModel

import androidx.compose.ui.draw.clip
import androidx.compose.runtime.saveable.rememberSaveable
import com.example.core.model.SasProviders
import com.example.ui.viewmodels.FinancialReportViewModel
import kotlin.math.abs

@Composable
fun DashboardStatusScreen(
    viewModel: DashboardViewModel,
    onBack: () -> Unit,
    onProviderChange: ((String) -> Unit)? = null,
    onCardClick: (DashboardStatusFilter, String) -> Unit,
    financialReportViewModel: FinancialReportViewModel? = null,
    onFinancialReportClick: ((String) -> Unit)? = null
) {
    val currentLang by viewModel.prefs.languageFlow.collectAsStateWithLifecycle(initialValue = viewModel.prefs.getLanguage())
    val balance by viewModel.balance.collectAsStateWithLifecycle()
    val subscribers by viewModel.subscribersList.collectAsStateWithLifecycle()
    val localAccounts by viewModel.localAccounts.collectAsStateWithLifecycle(emptyList())
    val localAccountMatcher = remember(localAccounts) { LocalAccountMatcher(localAccounts) }
    val nowMs = remember { System.currentTimeMillis() }

    val access by viewModel.prefs.providerAccessStateFlow.collectAsStateWithLifecycle(initialValue = viewModel.prefs.getProviderAccessState())
    val isDemo = viewModel.prefs.getDemoMode()
    val hasEarthlink = access.hasEarthlink || isDemo
    val hasSamm = access.hasSamm
    val bothProviders = hasEarthlink && hasSamm

    var selectedProvider by rememberSaveable {
        mutableStateOf(
            if (hasEarthlink && !hasSamm) SasProviders.EARTHLINK
            else if (hasSamm && !hasEarthlink) SasProviders.ALAMIRY
            else viewModel.prefs.getLastSelectedLoginProvider()
        )
    }

    LaunchedEffect(hasEarthlink, hasSamm) {
        if (!hasEarthlink && hasSamm && selectedProvider != SasProviders.ALAMIRY) {
            selectedProvider = SasProviders.ALAMIRY
        } else if (hasEarthlink && !hasSamm && selectedProvider != SasProviders.EARTHLINK) {
            selectedProvider = SasProviders.EARTHLINK
        }
    }

    // Authoritative population: current ISP subscribers only (excluding any history-only accounts)
    val ispSubscribers = remember(subscribers, localAccountMatcher) {
        subscribers.filter { sub ->
            val match = localAccountMatcher.findMatching(sub)
            match?.isHistoryOnlySubscriber != true
        }
    }

    val currentProviderSubscribers = remember(ispSubscribers, selectedProvider) {
        ispSubscribers.filter { it.originProvider == selectedProvider }
    }

    val activeCount = remember(currentProviderSubscribers, localAccountMatcher, nowMs) {
        DashboardStatusClassifier.countFiltered(currentProviderSubscribers, localAccountMatcher, DashboardStatusFilter.ACTIVE, nowMs)
    }
    val onlineCount = remember(currentProviderSubscribers, localAccountMatcher, nowMs) {
        DashboardStatusClassifier.countFiltered(currentProviderSubscribers, localAccountMatcher, DashboardStatusFilter.ONLINE, nowMs)
    }
    val offlineCount = remember(currentProviderSubscribers, localAccountMatcher, nowMs) {
        DashboardStatusClassifier.countFiltered(currentProviderSubscribers, localAccountMatcher, DashboardStatusFilter.OFFLINE, nowMs)
    }
    val expiringSoonCount = remember(currentProviderSubscribers, localAccountMatcher, nowMs) {
        DashboardStatusClassifier.countFiltered(currentProviderSubscribers, localAccountMatcher, DashboardStatusFilter.EXPIRING_SOON, nowMs)
    }
    val recentlyExpiredCount = remember(currentProviderSubscribers, localAccountMatcher, nowMs) {
        DashboardStatusClassifier.countFiltered(currentProviderSubscribers, localAccountMatcher, DashboardStatusFilter.RECENTLY_EXPIRED, nowMs)
    }
    val expiredCount = remember(currentProviderSubscribers, localAccountMatcher, nowMs) {
        DashboardStatusClassifier.countFiltered(currentProviderSubscribers, localAccountMatcher, DashboardStatusFilter.EXPIRED, nowMs)
    }

    val isAr = currentLang == "ar"
    val formattedBalance = formatIqd(balance)

    val statusFinState = financialReportViewModel?.statusSummaryState?.collectAsStateWithLifecycle()?.value
    LaunchedEffect(selectedProvider, financialReportViewModel) {
        financialReportViewModel?.loadStatusCardSummary(selectedProvider)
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
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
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
                        text = if (isAr) "الحالة واللوحات" else "Status & Dashboards",
                        fontWeight = FontWeight.Bold,
                        fontSize = 18.sp,
                        color = Color.White
                    )

                    Spacer(modifier = Modifier.width(48.dp))
                }

                // Provider Switcher Tab (Only rendered when both providers are present)
                if (bothProviders) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFF141922), RoundedCornerShape(12.dp))
                            .border(1.dp, Color.White.copy(alpha = 0.06f), RoundedCornerShape(12.dp))
                            .padding(4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        listOf(
                            Pair(SasProviders.EARTHLINK, "EarthLink"),
                            Pair(SasProviders.ALAMIRY, "SAMM")
                        ).forEach { (providerKey, label) ->
                            val isSelected = selectedProvider == providerKey
                            val activeColor = if (providerKey == SasProviders.EARTHLINK) Color(0xFF0A84FF) else Color(0xFF7C4DFF)
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(if (isSelected) activeColor.copy(alpha = 0.22f) else Color.Transparent)
                                    .border(
                                        width = 1.dp,
                                        color = if (isSelected) activeColor.copy(alpha = 0.6f) else Color.Transparent,
                                        shape = RoundedCornerShape(9.dp)
                                    )
                                    .clickable {
                                        selectedProvider = providerKey
                                        viewModel.prefs.setLastSelectedLoginProvider(providerKey)
                                        onProviderChange?.invoke(providerKey)
                                    }
                                    .padding(vertical = 10.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = label,
                                    color = if (isSelected) Color.White else Color(0xFF8E8E93),
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                    fontSize = 14.sp
                                )
                            }
                        }
                    }
                }

                // Top Account Card (Apple Inset Card) - EarthLink only (SAMM does not have fund balance)
                if (selectedProvider == SasProviders.EARTHLINK) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = Color(0xFF141922),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.06f))
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = if (isAr) "رصيد الصندوق المتاح" else "Available Fund Balance",
                                        fontSize = 12.sp,
                                        color = Color(0xFF8E8E93),
                                        fontWeight = FontWeight.Medium
                                    )
                                    Text(
                                        text = formattedBalance,
                                        fontSize = 24.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color(0xFF0A84FF)
                                    )
                                }

                                // App Logo Squircle
                                Box(
                                    modifier = Modifier
                                        .size(44.dp)
                                        .background(Color(0xFF0E131B), shape = RoundedCornerShape(12.dp))
                                        .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(12.dp)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Image(
                                        painter = painterResource(id = R.drawable.app_logo),
                                        contentDescription = if (isAr) "شعار التطبيق" else "App logo",
                                        contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                                        modifier = Modifier.size(32.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                // Stat Grid Cards: 6 Cards for Both Providers (Active, Online, Offline, Expiring Soon, Recently Expired, Expired)
                val isSamm = selectedProvider == SasProviders.ALAMIRY
                val onlineColor = if (isSamm) Color(0xFF7C4DFF) else Color(0xFF0A84FF)
                Column(
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    // Row 1: Active Users & Online Users
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            StatGridCard(
                                title = if (isAr) DashboardStatusFilter.ACTIVE.titleAr else DashboardStatusFilter.ACTIVE.titleEn,
                                value = activeCount.toString(),
                                icon = Icons.Default.CheckCircle,
                                iconBg = Color(0xFF30D158),
                                iconColor = Color(0xFF30D158),
                                onClick = { onCardClick(DashboardStatusFilter.ACTIVE, selectedProvider) }
                            )
                        }

                        Box(modifier = Modifier.weight(1f)) {
                            StatGridCard(
                                title = if (isAr) DashboardStatusFilter.ONLINE.titleAr else DashboardStatusFilter.ONLINE.titleEn,
                                value = onlineCount.toString(),
                                icon = Icons.Default.Wifi,
                                iconBg = onlineColor,
                                iconColor = onlineColor,
                                onClick = { onCardClick(DashboardStatusFilter.ONLINE, selectedProvider) }
                            )
                        }
                    }

                    // Row 2: Offline Users & Users Expiring Soon
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            StatGridCard(
                                title = if (isAr) DashboardStatusFilter.OFFLINE.titleAr else DashboardStatusFilter.OFFLINE.titleEn,
                                value = offlineCount.toString(),
                                icon = Icons.Default.WifiOff,
                                iconBg = Color(0xFFFF9F0A),
                                iconColor = Color(0xFFFF9F0A),
                                onClick = { onCardClick(DashboardStatusFilter.OFFLINE, selectedProvider) }
                            )
                        }

                        Box(modifier = Modifier.weight(1f)) {
                            StatGridCard(
                                title = if (isAr) DashboardStatusFilter.EXPIRING_SOON.titleAr else DashboardStatusFilter.EXPIRING_SOON.titleEn,
                                value = expiringSoonCount.toString(),
                                icon = Icons.Default.HourglassBottom,
                                iconBg = Color(0xFFFFD60A),
                                iconColor = Color(0xFFFFD60A),
                                onClick = { onCardClick(DashboardStatusFilter.EXPIRING_SOON, selectedProvider) }
                            )
                        }
                    }

                    // Row 3: Recently Expired Users & Expired Users
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            StatGridCard(
                                title = if (isAr) DashboardStatusFilter.RECENTLY_EXPIRED.titleAr else DashboardStatusFilter.RECENTLY_EXPIRED.titleEn,
                                value = recentlyExpiredCount.toString(),
                                icon = Icons.Default.History,
                                iconBg = Color(0xFFFF9F0A),
                                iconColor = Color(0xFFFF9F0A),
                                onClick = { onCardClick(DashboardStatusFilter.RECENTLY_EXPIRED, selectedProvider) }
                            )
                        }

                        Box(modifier = Modifier.weight(1f)) {
                            StatGridCard(
                                title = if (isAr) DashboardStatusFilter.EXPIRED.titleAr else DashboardStatusFilter.EXPIRED.titleEn,
                                value = expiredCount.toString(),
                                icon = Icons.Default.Cancel,
                                iconBg = Color(0xFFFF453A),
                                iconColor = Color(0xFFFF453A),
                                onClick = { onCardClick(DashboardStatusFilter.EXPIRED, selectedProvider) }
                            )
                        }
                    }
                }

                // Smart Financial Summary Card (in the space below the 6 status cards)
                if (onFinancialReportClick != null && statusFinState != null) {
                    val finReport = statusFinState.report
                    val period = statusFinState.resolvedPeriod
                    val accentColor = if (isSamm) Color(0xFF7C4DFF) else Color(0xFF0A84FF)
                    val cashProfit = finReport?.cashNetProfitIqd ?: 0.0
                    val accrualProfit = finReport?.accrualNetProfitIqd ?: 0.0
                    val cashColor = if (cashProfit >= 0.0) Color(0xFF30D158) else Color(0xFFFF453A)
                    val accrualColor = if (accrualProfit >= 0.0) accentColor else Color(0xFFFF453A)

                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .clickable { onFinancialReportClick(selectedProvider) },
                        shape = RoundedCornerShape(16.dp),
                        color = Color(0xFF141922),
                        border = BorderStroke(1.dp, accentColor.copy(alpha = 0.28f))
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            // Header row
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(36.dp)
                                            .background(accentColor.copy(alpha = 0.16f), RoundedCornerShape(10.dp))
                                            .border(1.dp, accentColor.copy(alpha = 0.32f), RoundedCornerShape(10.dp)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Insights,
                                            contentDescription = null,
                                            tint = accentColor,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                        Text(
                                            text = if (isAr) "الملخص المالي والأرباح" else "Financial Summary & Profits",
                                            color = Color.White,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 15.sp
                                        )
                                        Text(
                                            text = if (isAr) "${period.titleAr} • ${period.displayRangeAr}" else "${period.titleEn} • ${period.displayRangeEn}",
                                            color = Color(0xFF8E8E93),
                                            fontSize = 11.sp
                                        )
                                    }
                                }

                                Surface(
                                    color = accentColor.copy(alpha = 0.14f),
                                    shape = RoundedCornerShape(999.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Text(
                                            text = if (isAr) "التقرير" else "Report",
                                            color = accentColor,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        Icon(
                                            imageVector = if (isAr) Icons.Default.ChevronLeft else Icons.Default.ChevronRight,
                                            contentDescription = null,
                                            tint = accentColor,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }
                            }

                            // Month progress bar + exact coverage caption
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = if (isAr) period.coverageSubtitleAr else period.coverageSubtitleEn,
                                        color = Color.White.copy(alpha = 0.78f),
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                    if (statusFinState.isLoadingRemote) {
                                        Text(
                                            text = if (isAr) "جاري تحديث التكاليف..." else "Refreshing costs...",
                                            color = accentColor,
                                            fontSize = 10.sp
                                        )
                                    }
                                }
                                period.monthProgressFraction?.let { progress ->
                                    LinearProgressIndicator(
                                        progress = { progress },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(4.dp)
                                            .clip(RoundedCornerShape(4.dp)),
                                        color = accentColor,
                                        trackColor = Color.White.copy(alpha = 0.08f)
                                    )
                                }
                            }

                            // Dual profit highlight row
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Surface(
                                    modifier = Modifier.weight(1f),
                                    color = Color(0xFF0E131B),
                                    shape = RoundedCornerShape(12.dp),
                                    border = BorderStroke(1.dp, cashColor.copy(alpha = 0.25f))
                                ) {
                                    Column(
                                        modifier = Modifier.padding(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(3.dp)
                                    ) {
                                        Text(
                                            text = if (isAr) "الربح النقدي (كاش)" else "Cash Net Profit",
                                            color = Color(0xFF8E8E93),
                                            fontSize = 11.sp
                                        )
                                        Text(
                                            text = (if (cashProfit < 0.0) "−" else "") + formatIqd(abs(cashProfit)),
                                            color = cashColor,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 14.sp,
                                            maxLines = 1
                                        )
                                    }
                                }

                                Surface(
                                    modifier = Modifier.weight(1f),
                                    color = Color(0xFF0E131B),
                                    shape = RoundedCornerShape(12.dp),
                                    border = BorderStroke(1.dp, accrualColor.copy(alpha = 0.25f))
                                ) {
                                    Column(
                                        modifier = Modifier.padding(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(3.dp)
                                    ) {
                                        Text(
                                            text = if (isAr) "الربح المحاسبي" else "Accrual Profit",
                                            color = Color(0xFF8E8E93),
                                            fontSize = 11.sp
                                        )
                                        Text(
                                            text = (if (accrualProfit < 0.0) "−" else "") + formatIqd(abs(accrualProfit)),
                                            color = accrualColor,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 14.sp,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }

                            // 3-column metrics strip: Payments / Costs / Debts
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(Color(0xFF0E131B), RoundedCornerShape(12.dp))
                                    .padding(vertical = 10.dp, horizontal = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                StatusFinMiniMetric(
                                    modifier = Modifier.weight(1f),
                                    label = if (isAr) "المدفوعات" else "Payments",
                                    value = formatIqd(finReport?.totalPaymentsIqd ?: 0.0),
                                    valueColor = Color(0xFF30D158)
                                )
                                Box(
                                    modifier = Modifier
                                        .width(1.dp)
                                        .height(28.dp)
                                        .background(Color.White.copy(alpha = 0.08f))
                                )
                                StatusFinMiniMetric(
                                    modifier = Modifier.weight(1f),
                                    label = if (isAr) "الكلف" else "Costs",
                                    value = formatIqd(finReport?.totalSubscriptionCostIqd ?: 0.0),
                                    valueColor = Color(0xFFFF9F0A)
                                )
                                Box(
                                    modifier = Modifier
                                        .width(1.dp)
                                        .height(28.dp)
                                        .background(Color.White.copy(alpha = 0.08f))
                                )
                                StatusFinMiniMetric(
                                    modifier = Modifier.weight(1f),
                                    label = if (isAr) "الديون" else "Debts",
                                    value = formatIqd(finReport?.currentTotalDebtIqd ?: 0.0),
                                    valueColor = Color(0xFFFF453A)
                                )
                            }

                            Text(
                                text = if (isAr) "اضغط لعرض التقرير الكامل، اختيار شهر سابق، آخر شهرين/3 أشهر، أو مدة مخصصة" else "Tap for full report, previous months, last 2/3 months, or custom date range",
                                color = Color(0xFF8E8E93),
                                fontSize = 11.sp
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(30.dp))
            }
        }
    }
}

@Composable
private fun StatusFinMiniMetric(
    modifier: Modifier = Modifier,
    label: String,
    value: String,
    valueColor: Color
) {
    Column(
        modifier = modifier.padding(horizontal = 4.dp),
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
            color = valueColor,
            fontWeight = FontWeight.Bold,
            fontSize = 12.sp,
            maxLines = 1
        )
    }
}
