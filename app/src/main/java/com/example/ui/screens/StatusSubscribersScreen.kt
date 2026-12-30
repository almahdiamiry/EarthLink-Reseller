package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.core.model.UserListItem
import com.example.ui.viewmodels.DashboardViewModel
import java.util.Locale

@Composable
fun StatusSubscribersScreen(
    viewModel: DashboardViewModel,
    filterKey: String,
    provider: String = com.example.core.model.SasProviders.EARTHLINK,
    lang: String = "ar",
    onBack: () -> Unit,
    onUserClick: (UserListItem) -> Unit
) {
    val filter = remember(filterKey) { DashboardStatusFilter.fromKey(filterKey) }
    val subscribers by viewModel.subscribersList.collectAsStateWithLifecycle()
    val localAccounts by viewModel.localAccounts.collectAsStateWithLifecycle(emptyList())
    val localAccountMatcher = remember(localAccounts) { LocalAccountMatcher(localAccounts) }
    val nowMs = remember { System.currentTimeMillis() }

    var isSearchActive by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    // Authoritative population: scoped strictly to the selected ISP passed from Dashboard
    val providerScoped = remember(subscribers, provider) {
        subscribers.filter { (it.originProvider ?: com.example.core.model.SasProviders.EARTHLINK) == provider }
    }
    val ispSubscribers = remember(providerScoped, localAccountMatcher) {
        providerScoped.filter { sub ->
            val match = localAccountMatcher.findMatching(sub)
            match?.isHistoryOnlySubscriber != true
        }
    }

    val categorySubscribers = remember(ispSubscribers, localAccountMatcher, filter, nowMs) {
        DashboardStatusClassifier.filterSubscribers(ispSubscribers, localAccountMatcher, filter, nowMs)
    }

    val displayList = remember(categorySubscribers, isSearchActive, searchQuery) {
        if (isSearchActive && searchQuery.isNotBlank()) {
            val q = searchQuery.trim().lowercase(Locale.getDefault())
            categorySubscribers.filter { user ->
                user.userIndex.toString().contains(q) ||
                user.userID.lowercase(Locale.getDefault()).contains(q) ||
                user.customerName?.lowercase(Locale.getDefault())?.contains(q) == true ||
                user.displayName?.lowercase(Locale.getDefault())?.contains(q) == true ||
                user.mobileNumber?.lowercase(Locale.getDefault())?.contains(q) == true
            }
        } else {
            categorySubscribers
        }
    }

    val titleText = if (lang == "ar") filter.titleAr else filter.titleEn

    BackHandler(enabled = isSearchActive) {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        isSearchActive = false
        searchQuery = ""
    }

    CompositionLocalProvider(LocalLayoutDirection provides (if (lang == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF090D12))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .systemBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                // Header Row: [Back Button] <---> [Category Title + Count Badge]
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = if (lang == "ar") "رجوع" else "Back",
                            tint = Color.White
                        )
                    }

                    Text(
                        text = titleText,
                        fontWeight = FontWeight.Bold,
                        fontSize = 18.sp,
                        color = Color.White
                    )

                    // Count Badge
                    Surface(
                        color = Color(0xFF141922),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.08f)),
                        modifier = Modifier.height(34.dp)
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier.padding(horizontal = 12.dp)
                        ) {
                            Text(
                                text = "${categorySubscribers.size}",
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp,
                                color = if (provider == com.example.core.model.SasProviders.ALAMIRY) Color(0xFF7C4DFF) else Color(0xFF0A84FF)
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                // Subscriber List
                if (displayList.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        EmptyStateView(
                            message = if (lang == "ar") "لا يوجد مشتركون في هذه القائمة." else "No subscribers in this category."
                        )
                    }
                } else {
                    val keyedDisplayList = remember(displayList) {
                        val seen = HashMap<String, Int>(displayList.size)
                        displayList.map { user ->
                            val base = "${user.originProvider ?: "E"}_${user.userIndex}_${user.userID}"
                            val count = (seen[base] ?: 0) + 1
                            seen[base] = count
                            val key = if (count == 1) base else "$base#$count"
                            key to user
                        }
                    }
                    LazyColumn(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(keyedDisplayList, key = { it.first }) { (_, user) ->
                            if (filter == DashboardStatusFilter.ONLINE) {
                                OnlineSubscriberCard(
                                    user = user,
                                    lang = lang,
                                    onClick = { onUserClick(user) }
                                )
                            } else {
                                ArabicSubscriberCard(
                                    user = user,
                                    localAccounts = localAccounts,
                                    localAccountMatcher = localAccountMatcher,
                                    lang = lang,
                                    onClick = { onUserClick(user) }
                                )
                            }
                        }

                        item {
                            Spacer(modifier = Modifier.height(90.dp))
                        }
                    }
                }
            }

            // Floating Capsule Search Pill / Active Search Bar
            AnimatedContent(
                targetState = isSearchActive,
                transitionSpec = {
                    (fadeIn(animationSpec = tween(180)) + scaleIn(initialScale = 0.94f, animationSpec = tween(180))) togetherWith
                    fadeOut(animationSpec = tween(140))
                },
                label = "SearchTransition",
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(bottom = 16.dp)
            ) { active ->
                if (active) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                            color = Color(0xFF141922),
                            shape = RoundedCornerShape(24.dp),
                            border = BorderStroke(1.5.dp, Color(0xFF0A84FF))
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Search,
                                    contentDescription = null,
                                    tint = Color(0xFF0A84FF),
                                    modifier = Modifier.size(18.dp)
                                )

                                Box(
                                    modifier = Modifier.weight(1f),
                                    contentAlignment = Alignment.CenterStart
                                ) {
                                    if (searchQuery.isEmpty()) {
                                        Text(
                                            text = if (lang == "ar") "بحث بالاسم، اليوزر، أو الهاتف..." else "Search name, user, phone...",
                                            fontSize = 13.sp,
                                            color = Color(0xFF8E8E93),
                                            maxLines = 1
                                        )
                                    }
                                    BasicTextField(
                                        value = searchQuery,
                                        onValueChange = { searchQuery = it },
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(
                                            imeAction = ImeAction.Search,
                                            keyboardType = KeyboardType.Text
                                        ),
                                        keyboardActions = KeyboardActions(
                                            onSearch = { keyboardController?.hide() }
                                        ),
                                        textStyle = TextStyle(
                                            fontSize = 13.5.sp,
                                            color = Color.White,
                                            fontWeight = FontWeight.Medium
                                        ),
                                        cursorBrush = SolidColor(Color(0xFF0A84FF)),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .focusRequester(focusRequester)
                                    )
                                }

                                if (searchQuery.isNotEmpty()) {
                                    Box(
                                        modifier = Modifier
                                            .size(24.dp)
                                            .clip(CircleShape)
                                            .clickable { searchQuery = "" },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Cancel,
                                            contentDescription = if (lang == "ar") "مسح" else "Clear",
                                            tint = Color(0xFF8E8E93),
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }
                            }
                        }

                        Surface(
                            onClick = {
                                focusManager.clearFocus(force = true)
                                keyboardController?.hide()
                                isSearchActive = false
                                searchQuery = ""
                            },
                            shape = CircleShape,
                            color = Color(0xFF141922),
                            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.12f)),
                            modifier = Modifier.size(44.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = if (lang == "ar") "إلغاء" else "Cancel",
                                    tint = Color.White,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }

                    LaunchedEffect(Unit) {
                        focusRequester.requestFocus()
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Surface(
                            onClick = { isSearchActive = true },
                            color = Color(0xFF141922),
                            shape = RoundedCornerShape(22.dp),
                            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.12f)),
                            modifier = Modifier
                                .fillMaxWidth(0.38f)
                                .height(44.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center,
                                modifier = Modifier.fillMaxSize()
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Search,
                                    contentDescription = null,
                                    tint = Color(0xFF0A84FF),
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = if (lang == "ar") "بــحــث" else "Search",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    color = Color.White
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun OnlineSubscriberCard(
    user: UserListItem,
    lang: String = "ar",
    onClick: () -> Unit
) {
    val isAr = lang == "ar"
    val displayName = when {
        !user.displayName.isNullOrBlank() -> user.displayName!!
        !user.customerName.isNullOrBlank() -> user.customerName!!
        else -> user.userID
    }

    val ip = user.userIP?.takeIf { it.isNotBlank() } ?: "—"
    val uptime = formatUptimeSeconds(user.onlineSessionSeconds, lang)
    val hasTraffic = (user.downloadBytes != null && user.downloadBytes > 0L) || (user.uploadBytes != null && user.uploadBytes > 0L)

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clickable { onClick() },
        shape = RoundedCornerShape(16.dp),
        color = Color(0xFF141922),
        border = BorderStroke(1.dp, Color(0xFF7C4DFF).copy(alpha = 0.25f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Header Row: Avatar + Name/Username + Online Badge
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Vibrant Online Avatar
                Box(
                    modifier = Modifier.size(42.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .background(
                                color = Color(0xFF7C4DFF).copy(alpha = 0.18f),
                                shape = RoundedCornerShape(12.dp)
                            )
                            .border(
                                1.dp,
                                Color(0xFF7C4DFF).copy(alpha = 0.45f),
                                RoundedCornerShape(12.dp)
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        val firstLetter = displayName.trim().firstOrNull()?.toString()?.uppercase(Locale.getDefault()) ?: "?"
                        Text(
                            text = firstLetter,
                            fontWeight = FontWeight.Bold,
                            fontSize = 16.sp,
                            color = Color.White
                        )
                    }

                    // Green live dot at bottom corner
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .offset(x = 2.dp, y = 2.dp)
                            .size(12.dp)
                            .background(Color(0xFF30D158), CircleShape)
                            .border(2.dp, Color(0xFF141922), CircleShape)
                    )
                }

                // Name & Username
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = displayName,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        maxLines = 1
                    )
                    Text(
                        text = user.userID,
                        fontSize = 12.sp,
                        color = Color(0xFF8E8E93),
                        maxLines = 1
                    )
                }

                // Live Online Badge
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Color(0xFF30D158).copy(alpha = 0.15f),
                    border = BorderStroke(1.dp, Color(0xFF30D158).copy(alpha = 0.4f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .background(Color(0xFF30D158), CircleShape)
                        )
                        Text(
                            text = if (isAr) "أونلاين" else "Online",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF30D158)
                        )
                    }
                }
            }

            // Divider line
            HorizontalDivider(color = Color.White.copy(alpha = 0.05f), thickness = 1.dp)

            // Telemetry Chips Grid
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // IP Address Chip
                Surface(
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(8.dp),
                    color = Color(0xFF0E131B),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.06f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Wifi,
                            contentDescription = null,
                            tint = Color(0xFF64D2FF),
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = ip,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF64D2FF),
                            maxLines = 1
                        )
                    }
                }

                // Uptime Chip
                Surface(
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(8.dp),
                    color = Color(0xFF0E131B),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.06f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Schedule,
                            contentDescription = null,
                            tint = Color(0xFFFFD60A),
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = uptime,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFFFFD60A),
                            maxLines = 1
                        )
                    }
                }
            }

            // Traffic / Data Usage Row (if available)
            if (hasTraffic || !user.callerMAC.isNullOrBlank()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (hasTraffic) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "↓ ${formatBytes(user.downloadBytes)}",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                color = Color(0xFF30D158)
                            )
                            Text(
                                text = "•",
                                fontSize = 10.sp,
                                color = Color(0xFF8E8E93)
                            )
                            Text(
                                text = "↑ ${formatBytes(user.uploadBytes)}",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                color = Color(0xFF0A84FF)
                            )
                        }
                    } else {
                        Spacer(modifier = Modifier.width(1.dp))
                    }

                    if (!user.callerMAC.isNullOrBlank()) {
                        Text(
                            text = user.callerMAC!!,
                            fontSize = 10.5.sp,
                            color = Color(0xFF8E8E93),
                            fontWeight = FontWeight.Normal
                        )
                    }
                }
            }
        }
    }
}

fun formatBytes(bytes: Long?): String {
    if (bytes == null || bytes <= 0L) return "0 MB"
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    val gb = mb / 1024.0
    return when {
        gb >= 1.0 -> String.format(Locale.US, "%.2f GB", gb)
        mb >= 1.0 -> String.format(Locale.US, "%.1f MB", mb)
        else -> String.format(Locale.US, "%.0f KB", kb)
    }
}

fun formatUptimeSeconds(seconds: Long?, lang: String = "ar"): String {
    if (seconds == null || seconds < 0L) return "—"
    if (seconds < 60L) return if (lang == "ar") "أقل من دقيقة" else "< 1 min"
    val days = seconds / 86400
    val hours = (seconds % 86400) / 3600
    val minutes = (seconds % 3600) / 60
    return if (lang == "ar") {
        when {
            days > 0 -> "$days يوم و $hours س"
            hours > 0 -> "$hours س و $minutes د"
            else -> "$minutes دقيقة"
        }
    } else {
        when {
            days > 0 -> "${days}d ${hours}h"
            hours > 0 -> "${hours}h ${minutes}m"
            else -> "${minutes}m"
        }
    }
}
