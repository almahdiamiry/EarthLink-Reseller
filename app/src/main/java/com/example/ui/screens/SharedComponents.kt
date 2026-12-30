package com.example.ui.screens

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.launch
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.EarthlinkApp
import com.alamiry.earthlinkreseller.R
import com.example.core.model.*
import com.example.domain.repository.SyncStatusState
import com.example.domain.repository.UtowerImportPreview
import com.example.ui.viewmodels.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException

// Pre-compiled static regex patterns to prevent repeated Pattern allocation on UI list rendering
private val DAY_REGEX = """(\d+(?:\.\d+)?)\s*(?:day|days|d|يوم|أيام|ايام)""".toRegex()
private val HOUR_REGEX = """(\d+(?:\.\d+)?)\s*(?:hour|hours|h|ساعة|ساعات)""".toRegex()
private val FIRST_NUM_REGEX = """(\d+(?:\.\d+)?)""".toRegex()
private val FRACTIONAL_SECONDS_REGEX = """(\.\d{3})\d+""".toRegex()
internal val MULTIPLE_SPACES_REGEX = """\s+""".toRegex()
internal val AM_PM_REGEX = """(?i)(AM|PM)""".toRegex()
internal val TIME_REGEX = """(\d{1,2}):(\d{2})(?::(\d{2}))?""".toRegex()
internal val DATE_REGEX = """(\d{1,4})[/-](\d{1,2})[/-](\d{1,4})""".toRegex()

/**
 * Normalizes Eastern Arabic ('٠'..'٩') and Persian ('۰'..'۹') numerals to standard ASCII digits ('0'..'9').
 */
internal fun normalizeArabicPersianDigits(input: String): String {
    var hasDigitsToNormalize = false
    val len = input.length
    for (i in 0 until len) {
        val c = input[i]
        if (c in '٠'..'٩' || c in '۰'..'۹') {
            hasDigitsToNormalize = true
            break
        }
    }
    if (!hasDigitsToNormalize) return input

    val sb = StringBuilder(len)
    for (i in 0 until len) {
        val c = input[i]
        when (c) {
            in '٠'..'٩' -> sb.append((c - '٠' + '0'.code).toChar())
            in '۰'..'۹' -> sb.append((c - '۰' + '0'.code).toChar())
            else -> sb.append(c)
        }
    }
    return sb.toString()
}

private fun needsDateSanitization(str: String): Boolean {
    val len = str.length
    var prevSpace = false
    var hasDot = false
    for (i in 0 until len) {
        val c = str[i]
        // Check ISO markers and NBSP
        if (c == 't' || c == 'z' || c == '\u00A0') return true
        // Check Bidi / RTL / LTR directional control characters
        if (c in '\u200E'..'\u200F' || c in '\u202A'..'\u202E' || c in '\u206E'..'\u206F') return true
        // Check Arabic/Persian digits
        if (c in '٠'..'٩' || c in '۰'..'۹') return true
        // Check any whitespace character other than standard single space (tabs, CR, LF, etc.)
        if (c.isWhitespace()) {
            if (c != ' ') return true
            if (prevSpace) return true
            prevSpace = true
        } else {
            prevSpace = false
        }
        if (c == '.') {
            hasDot = true
        }
    }
    if (hasDot && FRACTIONAL_SECONDS_REGEX.containsMatchIn(str)) return true
    return false
}

/**
 * Strips RTL and directional marks, collapses spaces, handles ISO fractional seconds,
 * and converts Arabic/Persian digits to standard ASCII digits. Returns null for null/blank/sentinel inputs.
 */
internal fun sanitizePresentationDateString(dateStr: String?): String? {
    if (dateStr.isNullOrBlank() || dateStr.equals("none", ignoreCase = true) || dateStr.equals("n/a", ignoreCase = true)) {
        return null
    }

    val cleanStr = dateStr.trim()
    if (!needsDateSanitization(cleanStr)) {
        return cleanStr
    }

    var processed = cleanStr.replace('t', 'T').replace('z', 'Z')
    processed = FRACTIONAL_SECONDS_REGEX.replace(processed, "$1")

    processed = processed
        .replace("\u200E", "") // LRM
        .replace("\u200F", "") // RLM
        .replace("\u206F", "")
        .replace("\u206E", "")
        .replace("\u202A", "")
        .replace("\u202B", "")
        .replace("\u202C", "")
        .replace("\u202D", "")
        .replace("\u202E", "")
        .replace("\u00A0", " ") // NBSP to normal space
        .replace(MULTIPLE_SPACES_REGEX, " ") // Normalize multiple spaces
        .trim()

    return normalizeArabicPersianDigits(processed)
}

// Formatting helper for Money

fun formatIqd(amount: Double): String {
    val formatted = com.example.core.ledger.MoneyParser.formatIqdForDisplay(amount.toDouble())
    return "\u200E$formatted د.ع"
}

@Composable
fun ErrorStateCard(
    message: String,
    modifier: Modifier = Modifier,
    title: String = "Error"
) {
    Card(
        modifier = modifier.fillMaxWidth().padding(vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
        }
    }
}

@Composable
fun EmptyStateView(
    message: String,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier.fillMaxSize().padding(16.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

private val sharedBaghdadDateFormatCache = ThreadLocal.withInitial { HashMap<String, SimpleDateFormat>() }
private val SHARED_BAGHDAD_TZ: java.util.TimeZone = java.util.TimeZone.getTimeZone("Asia/Baghdad")

private fun cachedSharedDateFormat(pattern: String): SimpleDateFormat {
    val map = sharedBaghdadDateFormatCache.get()!!
    return map.getOrPut(pattern) {
        SimpleDateFormat(pattern, Locale.US).apply {
            timeZone = SHARED_BAGHDAD_TZ
            isLenient = false
        }
    }
}

fun getRemainingTime(expirationDateStr: String?, activeDaysLeftStr: String? = null, lang: String? = "ar", accountStatus: String? = null): String {
    // Robust parser for activeDaysLeftStr
    fun parseActiveDaysLeft(rawStr: String): Pair<Long, Long>? {
        var cleaned = rawStr.trim().lowercase()
        if (cleaned.isEmpty() || cleaned == "n/a" || cleaned == "none") {
            return null
        }
        
        // Convert Arabic/Persian numerals to standard English digits
        cleaned = normalizeArabicPersianDigits(cleaned)
        
        // Check if it's a pure number (integer or double)
        val doubleVal = cleaned.toDoubleOrNull()
        if (doubleVal != null) {
            val days = doubleVal.toLong()
            val fractionalDay = doubleVal - days
            var hours = (fractionalDay * 24 + 0.5).toLong()
            var daysAdjusted = days
            if (hours >= 24) {
                hours = 0
                daysAdjusted += 1
            }
            return Pair(daysAdjusted, hours)
        }
        
        var days = 0L
        var hours = 0L
        var found = false
        var fractionalDayFromRegex = 0.0
        
        // Find days: e.g. "29.5 days", "29 days", "29 d", "29 يوم", "29.2 أيام"
        val dayMatch = DAY_REGEX.find(cleaned)
        if (dayMatch != null) {
            val dayNumStr = dayMatch.groupValues[1]
            val dayDouble = dayNumStr.toDoubleOrNull() ?: 0.0
            days = dayDouble.toLong()
            fractionalDayFromRegex = dayDouble - days
            found = true
        }
        
        // Find hours: e.g. "4.5 hours", "4 hours", "4 h", "4 ساعة", "4 ساعات"
        val hourMatch = HOUR_REGEX.find(cleaned)
        if (hourMatch != null) {
            val hourNumStr = hourMatch.groupValues[1]
            hours = (hourNumStr.toDoubleOrNull() ?: 0.0).toLong()
            found = true
        } else if (fractionalDayFromRegex > 0) {
            hours = (fractionalDayFromRegex * 24 + 0.5).toLong()
        }
        
        if (hours >= 24) {
            val extraDays = hours / 24
            days += extraDays
            hours %= 24
        }
        
        if (!found) {
            // Fallback: extract the first number as days
            val firstNumMatch = FIRST_NUM_REGEX.find(cleaned)
            if (firstNumMatch != null) {
                val num = firstNumMatch.groupValues[1].toDoubleOrNull()
                if (num != null) {
                    val d = num.toLong()
                    var h = ((num - d) * 24 + 0.5).toLong()
                    var dAdjusted = d
                    if (h >= 24) {
                        h = 0
                        dAdjusted += 1
                    }
                    return Pair(dAdjusted, h)
                }
            }
        }
        
        if (found) {
            return Pair(days, hours)
        }
        return null
    }

    // 1. Parse expiration date to get precise datetime if possible
    var expireDate: Date? = null
    var parsedYear = 0
    var parsedMonth = 0
    var parsedDay = 0
    var parsedHour = 0
    var parsedMinute = 0
    var parsedSecond = 0
    var parsedHasTime = false

    val sanitizedExpirationStr = sanitizePresentationDateString(expirationDateStr)
    val sanitizedActiveDaysLeft = sanitizePresentationDateString(activeDaysLeftStr)
    if (sanitizedExpirationStr != null) {
        val baghdadTz = java.util.TimeZone.getTimeZone("Asia/Baghdad")

        // Component-based parsing to handle any RTL layout or ordering issue (e.g. PM 02:06 01/07/2026 or 01/07/2026 02:06 PM)
        try {
            val cleanStr = sanitizedExpirationStr
            
            // 1. Find AM/PM (case insensitive)
            val amPmMatch = AM_PM_REGEX.find(cleanStr)
            val amPm = amPmMatch?.groupValues?.get(1)?.uppercase()

            // 2. Find Time: HH:MM:SS or HH:MM
            val timeMatch = TIME_REGEX.find(cleanStr)

            // 3. Find Date: YYYY-MM-DD or DD/MM/YYYY or MM/DD/YYYY or YYYY/MM/DD
            val dateMatch = DATE_REGEX.find(cleanStr)

            if (timeMatch != null && dateMatch != null) {
                var hour = timeMatch.groupValues[1].toInt()
                val minute = timeMatch.groupValues[2].toInt()
                val second = timeMatch.groupValues[3].let { if (it.isEmpty()) 0 else it.toInt() }

                val p1 = dateMatch.groupValues[1].toInt()
                val p2 = dateMatch.groupValues[2].toInt()
                val p3 = dateMatch.groupValues[3].toInt()

                var year = 0
                var month = 0
                var day = 0

                if (p1 > 100) {
                    year = p1
                    month = p2
                    day = p3
                } else if (p3 > 100) {
                    year = p3
                    day = p1
                    month = p2
                } else {
                    year = p3 + 2000
                    day = p1
                    month = p2
                }

                // Self-correct day/month if month > 12 and day <= 12
                if (month > 12 && day <= 12) {
                    val temp = day
                    day = month
                    month = temp
                }

                if (amPm != null) {
                    if (amPm == "PM" && hour < 12) {
                        hour += 12
                    } else if (amPm == "AM" && hour == 12) {
                        hour = 0
                    }
                }

                if (year > 0 && month in 1..12 && day in 1..31) {
                    val cal = java.util.Calendar.getInstance(baghdadTz)
                    cal.set(java.util.Calendar.YEAR, year)
                    cal.set(java.util.Calendar.MONTH, month - 1)
                    cal.set(java.util.Calendar.DAY_OF_MONTH, day)
                    cal.set(java.util.Calendar.HOUR_OF_DAY, hour)
                    cal.set(java.util.Calendar.MINUTE, minute)
                    cal.set(java.util.Calendar.SECOND, second)
                    cal.set(java.util.Calendar.MILLISECOND, 0)
                    expireDate = cal.time

                    parsedYear = year
                    parsedMonth = month
                    parsedDay = day
                    parsedHour = hour
                    parsedMinute = minute
                    parsedSecond = second
                    parsedHasTime = true
                }
            }
        } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e;
            // Fallback to SimpleDateFormat
        }

        if (expireDate == null) {
            val formats = listOf(
                "a hh:mm dd/MM/yyyy",
                "a hh:mm MM/dd/yyyy",
                "a hh:mm:ss dd/MM/yyyy",
                "a hh:mm:ss MM/dd/yyyy",
                "a hh:mm yyyy/MM/dd",
                "a hh:mm:ss yyyy/MM/dd",
                "a hh:mm yyyy-MM-dd",
                "a hh:mm:ss yyyy-MM-dd",
                "a h:mm d/M/yyyy",
                "a h:mm:ss d/M/yyyy",
                "a h:mm M/d/yyyy",
                "a h:mm:ss M/d/yyyy",
                "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
                "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
                "yyyy-MM-dd'T'HH:mm:ss.SSS",
                "yyyy-MM-dd'T'HH:mm:ss'Z'",
                "yyyy-MM-dd'T'HH:mm:ssXXX",
                "yyyy-MM-dd'T'HH:mm:ss",
                "yyyy-MM-dd'T'HH:mm:ss.SS",
                "yyyy-MM-dd'T'HH:mm:ss.S",
                "yyyy-MM-dd HH:mm:ss.SSS",
                "yyyy-MM-dd HH:mm:ss.S",
                "yyyy-MM-dd HH:mm:ss",
                "yyyy-MM-dd HH:mm:ss a",
                "yyyy-MM-dd HH:mm a",
                "yyyy-MM-dd h:mm a",
                "yyyy-MM-dd",
                "yyyy/MM/dd HH:mm:ss a",
                "yyyy/MM/dd HH:mm:ss",
                "yyyy/MM/dd HH:mm a",
                "yyyy/MM/dd",
                "dd-MM-yyyy HH:mm:ss a",
                "dd-MM-yyyy HH:mm:ss",
                "dd-MM-yyyy HH:mm a",
                "dd-MM-yyyy",
                "dd/MM/yyyy HH:mm:ss a",
                "dd/MM/yyyy HH:mm:ss",
                "dd/MM/yyyy HH:mm a",
                "dd/MM/yyyy",
                "M/d/yyyy H:mm:ss a",
                "M/d/yyyy H:mm a",
                "d/M/yyyy H:mm:ss a",
                "d/M/yyyy H:mm a"
            )
            for (fmt in formats) {
                try {
                    val parsed = cachedSharedDateFormat(fmt).parse(sanitizedExpirationStr)
                    if (parsed != null) {
                        expireDate = parsed
                        
                        val cal = java.util.Calendar.getInstance(baghdadTz)
                        cal.time = parsed
                        parsedYear = cal.get(java.util.Calendar.YEAR)
                        parsedMonth = cal.get(java.util.Calendar.MONTH) + 1
                        parsedDay = cal.get(java.util.Calendar.DAY_OF_MONTH)
                        parsedHour = cal.get(java.util.Calendar.HOUR_OF_DAY)
                        parsedMinute = cal.get(java.util.Calendar.MINUTE)
                        parsedSecond = cal.get(java.util.Calendar.SECOND)
                        parsedHasTime = true
                        break
                    }
                } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e;
                    // Try next
                }
            }
        }
    }

    val currentDate = Date()
    
    // Parse activeDaysLeft as prime representation of subscription time
    var parsedDaysLeft: Pair<Long, Long>? = null
    if (!activeDaysLeftStr.isNullOrEmpty() && activeDaysLeftStr != "N/A" && activeDaysLeftStr != "none") {
        parsedDaysLeft = parseActiveDaysLeft(activeDaysLeftStr)
    }

    // Evaluate device default wall-clock comparison if device timezone is misconfigured
    var wallClockDiffMs: Long? = null
    if (parsedHasTime) {
        try {
            val deviceCal = java.util.Calendar.getInstance()
            val expireCalDeviceTz = java.util.Calendar.getInstance()
            expireCalDeviceTz.set(java.util.Calendar.YEAR, parsedYear)
            expireCalDeviceTz.set(java.util.Calendar.MONTH, parsedMonth - 1)
            expireCalDeviceTz.set(java.util.Calendar.DAY_OF_MONTH, parsedDay)
            expireCalDeviceTz.set(java.util.Calendar.HOUR_OF_DAY, parsedHour)
            expireCalDeviceTz.set(java.util.Calendar.MINUTE, parsedMinute)
            expireCalDeviceTz.set(java.util.Calendar.SECOND, parsedSecond)
            expireCalDeviceTz.set(java.util.Calendar.MILLISECOND, 0)
            wallClockDiffMs = expireCalDeviceTz.timeInMillis - deviceCal.timeInMillis
        } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e;}
    }

    val cleanStatus = accountStatus?.trim()?.lowercase() ?: ""
    val isStatusActive = cleanStatus == "active" || cleanStatus == "expiringsoon" || cleanStatus == "expiring" || cleanStatus == "فعال" || cleanStatus == "نشط"

    // Determine final days and hours values
    var finalDays = 0L
    var finalHours = 0L
    var isExpired = false
    var isLessThanHour = false
    var remainingMinutes = 0L

    val (actDays, actHours) = parsedDaysLeft ?: Pair(0L, 0L)
    
    val absoluteDiffMs = if (expireDate != null) expireDate.time - currentDate.time else -1L

    if (expireDate != null && (absoluteDiffMs > 0 || (isStatusActive && (wallClockDiffMs ?: 0L) > 0) || isStatusActive)) {
        val effectiveDiffMs = if (absoluteDiffMs > 0) {
            absoluteDiffMs
        } else if (wallClockDiffMs != null && wallClockDiffMs > 0) {
            wallClockDiffMs
        } else {
            1800000L // 30 minutes grace fallback for active statuses
        }

        val totalHours = effectiveDiffMs / (1000 * 60 * 60)
        
        if (totalHours > 0) {
            finalDays = totalHours / 24
            finalHours = totalHours % 24
            
            // If API sent activeDaysLeft, it's often more trustworthy for the exact DAYS count (timezone independent)
            if (parsedDaysLeft != null && (actDays > 0 || actHours > 0)) {
                // We use actDays for days instead of our calculated finalDays if they are close (to fix timezone +1/-1 day issues)
                val absDiff = Math.abs(actDays - finalDays)
                if (absDiff <= 2L) {
                    finalDays = actDays
                    finalHours = actHours // Always override hours if we override days to prevent mixing Date math hours with API days
                }
            }
        } else {
            isLessThanHour = true
            remainingMinutes = effectiveDiffMs / (1000 * 60)
            if (remainingMinutes <= 0) {
                remainingMinutes = 30L // Grace fallback
            }
        }
    } else if (parsedDaysLeft != null && (actDays > 0 || actHours > 0)) {
        finalDays = actDays
        finalHours = actHours
    } else if (isStatusActive && sanitizedExpirationStr == null && sanitizedActiveDaysLeft == null) {
        // The provider reported no expiry at all: the subscription is unlimited (an owner plan,
        // for example). This is NOT a 30-minute grace. SAMM sends expiration_date = null for these.
        return if (lang == "ar") "بدون انتهاء" else "No expiry"
    } else if (isStatusActive) {
        // Fallback for active status with unparseable or slightly past expiration
        isLessThanHour = true
        remainingMinutes = 30L
    } else {
        isExpired = true
    }

    if (isExpired) {
        return if (lang == "ar") "منتهي" else "Expired"
    }

    val isAr = lang == "ar"
    
    if (isLessThanHour) {
        val minutesStr = when {
            remainingMinutes <= 0L -> if (isAr) "أقل من دقيقة" else "Less than a minute"
            remainingMinutes == 1L -> if (isAr) "دقيقة واحدة" else "1 minute"
            remainingMinutes == 2L -> if (isAr) "دقيقتين" else "2 minutes"
            remainingMinutes in 3L..10L -> if (isAr) "$remainingMinutes دقائق" else "$remainingMinutes minutes"
            else -> if (isAr) "$remainingMinutes دقيقة" else "$remainingMinutes minutes"
        }
        return if (isAr) "متبقي $minutesStr" else "Remaining: $minutesStr"
    }
    
    val daysStr = when {
        finalDays == 0L -> ""
        finalDays == 1L -> if (isAr) "يوم واحد" else "1 day"
        finalDays == 2L -> if (isAr) "يومين" else "2 days"
        finalDays in 3L..10L -> if (isAr) "$finalDays أيام" else "$finalDays days"
        else -> if (isAr) "$finalDays يوم" else "$finalDays days"
    }
    
    val hoursStr = when {
        finalHours == 0L -> ""
        finalHours == 1L -> if (isAr) "ساعة" else "1 hour"
        finalHours == 2L -> if (isAr) "ساعتين" else "2 hours"
        finalHours in 3L..10L -> if (isAr) "$finalHours ساعات" else "$finalHours hours"
        else -> if (isAr) "$finalHours ساعة" else "$finalHours hours"
    }
    
    val durationPart = when {
        daysStr.isNotEmpty() && hoursStr.isNotEmpty() -> if (isAr) "$daysStr و $hoursStr" else "$daysStr and $hoursStr"
        daysStr.isNotEmpty() -> daysStr
        hoursStr.isNotEmpty() -> hoursStr
        else -> if (isAr) "أقل من ساعة" else "Less than 1 hour"
    }
    
    val result = if (isAr) "متبقي $durationPart" else "Remaining: $durationPart"
    return result
}

class LocalAccountMatcher(localAccounts: List<LocalAccount>) {
    private val usernameMap: Map<String, LocalAccount>
    private val providerUsernameMap: Map<Pair<String, String>, LocalAccount>
    private val archivedUsernameMap: Map<String, LocalAccount>
    private val archivedProviderUsernameMap: Map<Pair<String, String>, LocalAccount>
    private val uniqueNameMap: Map<String, LocalAccount>
    private val uniqueNameByProviderMap: Map<Pair<String, String>, LocalAccount>

    init {
        val byUsername = HashMap<String, LocalAccount>(localAccounts.size)
        val byProviderAndUsername = HashMap<Pair<String, String>, LocalAccount>(localAccounts.size)
        val archivedByUsername = HashMap<String, LocalAccount>(localAccounts.size)
        val archivedByProviderAndUsername = HashMap<Pair<String, String>, LocalAccount>(localAccounts.size)
        val nameCounts = HashMap<String, Int>(localAccounts.size)
        val nameFirst = HashMap<String, LocalAccount>(localAccounts.size)
        val providerNameCounts = HashMap<Pair<String, String>, Int>(localAccounts.size)
        val providerNameFirst = HashMap<Pair<String, String>, LocalAccount>(localAccounts.size)

        for (acc in localAccounts) {
            val username = acc.earthlinkUsername?.trim()?.lowercase()
            val prov = acc.operationProvider
            if (!username.isNullOrBlank()) {
                if (acc.isHistoryOnlySubscriber) {
                    // History-only rows keep out of the general matching map (they must never
                    // suppress or hijack a live ISP subscriber; Fix3 invariant). They are exposed
                    // only via findArchivedByUsername so their always-visible cards (decision 2a)
                    // can still render their real debt/advance.
                    archivedByUsername.putIfAbsent(username, acc)
                    archivedByProviderAndUsername.putIfAbsent(Pair(prov, username), acc)
                } else {
                    byUsername.putIfAbsent(username, acc)
                    byProviderAndUsername.putIfAbsent(Pair(prov, username), acc)
                }
            }
            val displayName = acc.displayName.trim().lowercase()
            if (displayName.isNotEmpty()) {
                nameCounts[displayName] = (nameCounts[displayName] ?: 0) + 1
                nameFirst.putIfAbsent(displayName, acc)
                val provNameKey = Pair(prov, displayName)
                providerNameCounts[provNameKey] = (providerNameCounts[provNameKey] ?: 0) + 1
                providerNameFirst.putIfAbsent(provNameKey, acc)
            }
        }
        usernameMap = byUsername
        providerUsernameMap = byProviderAndUsername
        archivedUsernameMap = archivedByUsername
        archivedProviderUsernameMap = archivedByProviderAndUsername
        uniqueNameMap = nameFirst.filter { (name, _) -> nameCounts[name] == 1 }
        uniqueNameByProviderMap = providerNameFirst.filter { (key, _) -> providerNameCounts[key] == 1 }
    }

    /**
     * Exact-username lookup across archived (history-only) accounts. Identity-stable by
     * construction: only callers that ALREADY know the target row is archived (e.g. rendering
     * an always-visible archived card's debt) may use it. Never feeds suppression logic.
     */
    fun findArchivedByUsername(username: String, provider: String? = null): LocalAccount? {
        val uId = username.trim().lowercase()
        if (uId.isEmpty()) return null
        if (!provider.isNullOrBlank()) {
            return archivedProviderUsernameMap[Pair(provider, uId)]
        }
        return archivedUsernameMap[uId]
    }

    fun findMatching(user: UserListItem): LocalAccount? {
        val uId = user.userID.trim().lowercase()
        val userProv = user.originProvider?.takeIf { it.isNotBlank() }
        if (uId.isNotEmpty()) {
            if (userProv != null) {
                val matchedByProv = providerUsernameMap[Pair(userProv, uId)]
                if (matchedByProv != null) return matchedByProv
                // Provider-scoped matching: if an account exists under the same username
                // but belongs to a different provider, do NOT match it across providers.
                val otherProvCandidate = usernameMap[uId]
                if (otherProvCandidate != null && otherProvCandidate.operationProvider != userProv) {
                    return null
                }
            } else {
                val matchedByUsername = usernameMap[uId]
                if (matchedByUsername != null) return matchedByUsername
            }
        }

        val candidate = if (userProv != null) {
            findUniqueCandidateByName(user.displayName, userProv)
                ?: findUniqueCandidateByName(user.customerName, userProv)
        } else {
            findUniqueCandidateByName(user.displayName)
                ?: findUniqueCandidateByName(user.customerName)
        } ?: return null

        val candidateUsername = candidate.earthlinkUsername?.trim()?.lowercase()
        val hasConflictingUsername = !candidateUsername.isNullOrBlank() && uId.isNotEmpty() && candidateUsername != uId
        val isHistoryOnly = candidate.isHistoryOnlySubscriber
        val hasConflictingProvider = userProv != null && candidate.operationProvider != userProv

        if (hasConflictingUsername || isHistoryOnly || hasConflictingProvider) {
            return null
        }

        return candidate
    }

    private fun findUniqueCandidateByName(name: String?, provider: String? = null): LocalAccount? {
        val clean = name?.trim()?.lowercase() ?: return null
        if (clean.isEmpty()) return null
        if (!provider.isNullOrBlank()) {
            return uniqueNameByProviderMap[Pair(provider, clean)]
        }
        return uniqueNameMap[clean]
    }

    fun findMatchingByUsername(username: String, provider: String? = null): LocalAccount? {
        val uId = username.trim().lowercase()
        if (uId.isEmpty()) return null
        if (!provider.isNullOrBlank()) {
            return providerUsernameMap[Pair(provider, uId)]
        }
        return usernameMap[uId]
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun ArabicSubscriberCard(
    user: UserListItem,
    localAccounts: List<LocalAccount> = emptyList(),
    localAccountMatcher: LocalAccountMatcher? = null,
    lang: String = "ar",
    isSelected: Boolean = false,
    showCheckbox: Boolean = false,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit
) {
    val matcher = localAccountMatcher ?: remember(localAccounts) { LocalAccountMatcher(localAccounts) }
    val matchingAccount = remember(user.userID, user.displayName, user.customerName, user.originProvider, matcher) {
        matcher.findMatching(user)
    }
    // Archived cards are excluded from matcher.findMatching by the Fix3 fail-closed rule
    // (history-only must never hijack a live subscriber). Their real balances still belong on
    // their own card, so fall back to an identity-stable exact-username archived lookup.
    val archivedBalanceAccount = if (user.isHistoryOnly) {
        remember(user.userID, user.originProvider, matcher) { matcher.findArchivedByUsername(user.userID, user.originProvider) ?: matchingAccount }
    } else null
    val balanceSourceAccount = archivedBalanceAccount ?: matchingAccount
    
    val expirationStr = remember(user.expirationDate, user.manualExpirationDate, user.accountExpirationDate, matchingAccount?.expiresAt) {
        listOfNotNull(
            user.manualExpirationDate,
            user.accountExpirationDate,
            user.expirationDate,
            matchingAccount?.expiresAt
        ).firstOrNull { it.isNotBlank() && it != "N/A" }
    }
    
    val remainingTime = remember(expirationStr, user.activeDaysLeft, lang, user.accountStatus) { 
        getRemainingTime(expirationStr, user.activeDaysLeft?.toString(), lang, user.accountStatus) 
    }
    
    val statusClean = user.accountStatus?.trim()?.lowercase(Locale.US) ?: ""
    // Suspension is not expiry: a stopped subscriber still holds paid time, so its countdown keeps
    // running. Folding it into isExpired made the card read منتهي and replaced the remaining time
    // with a raw date.
    val isSuspended = SubscriberDisplayRules.isSuspended(statusClean)
    val isExpired = remainingTime.contains("منتهي") || remainingTime.contains("Expired") || statusClean == "expired" || statusClean == "منتهي"
    val isActive = !isExpired && !isSuspended
    // Archive rows are shown, never hidden (user decision 2a): badge them instead of hiding.
    val isArchived = user.isHistoryOnly

    val containerBg = MaterialTheme.colorScheme.surface
    val rowBg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
    val onlineStatusClean = user.onlineStatus?.trim()?.lowercase(Locale.US) ?: ""
    val isOnline = onlineStatusClean.contains("online") || onlineStatusClean == "online" || onlineStatusClean == "onlineno9net" || onlineStatusClean == "onlineno_net"
    val debtIqd = balanceSourceAccount?.debtIqd ?: 0.0
    val advanceIqd = balanceSourceAccount?.advanceIqd ?: 0.0

    val displayName = when {
        !user.displayName.isNullOrBlank() -> user.displayName!!
        !user.customerName.isNullOrBlank() -> user.customerName!!
        else -> user.userID
    }

    CompositionLocalProvider(LocalLayoutDirection provides (if (lang == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr)) {
        val clickModifier = if (onLongClick != null) {
            Modifier
                .fillMaxWidth()
                .padding(vertical = 3.dp)
                .combinedClickable(onClick = onClick, onLongClick = onLongClick)
        } else {
            Modifier
                .fillMaxWidth()
                .padding(vertical = 3.dp)
                .clickable { onClick() }
        }
        Surface(
            modifier = clickModifier,
            shape = RoundedCornerShape(14.dp),
            color = if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f) else Color(0xFF141922),
            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.05f))
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (showCheckbox) {
                    Checkbox(checked = isSelected, onCheckedChange = null)
                }
                // Avatar Squircle with Online/Offline indicator
                Box(
                    modifier = Modifier.size(40.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .background(
                                color = if (isActive) Color(0xFF0A84FF).copy(alpha = 0.15f) else Color(0xFF1C2430),
                                shape = RoundedCornerShape(10.dp)
                            )
                            .border(
                                1.dp,
                                if (isActive) Color(0xFF0A84FF).copy(alpha = 0.3f) else Color.White.copy(alpha = 0.06f),
                                RoundedCornerShape(10.dp)
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        val firstLetter = displayName.trim().firstOrNull()?.toString()?.uppercase(Locale.getDefault()) ?: "?"
                        Text(
                            text = firstLetter,
                            color = if (isActive) Color(0xFF0A84FF) else Color(0xFF8E8E93),
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    // Status Indicator Dot
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .background(
                                color = when {
                                    isActive && isOnline -> Color(0xFF30D158)
                                    isActive -> Color(0xFF8E8E93)
                                    isOnline -> Color(0xFFFF9F0A)
                                    else -> Color(0xFFFF453A)
                                },
                                shape = CircleShape
                            )
                            .border(2.dp, Color(0xFF141922), CircleShape)
                            .align(Alignment.BottomEnd)
                    )
                }

                // Two text rows
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    // ROW 1: Name + Status Badge
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            modifier = Modifier.weight(1f, fill = false),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            if (matchingAccount != null) {
                                Icon(
                                    imageVector = Icons.Default.CheckCircle,
                                    contentDescription = if (lang == "ar") "مشترك موثق" else "Verified subscriber",
                                    tint = Color(0xFF0A84FF),
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                            Text(
                                text = displayName,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                            )
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            // Provider Badge: Local account operationProvider is authoritative
                            val effectiveProvider = matchingAccount?.operationProvider ?: user.originProvider
                            if (effectiveProvider != null) {
                                val isAlamiry = effectiveProvider == SasProviders.ALAMIRY
                                val badgeColor = if (isAlamiry) Color(0xFF5E5CE6) else Color(0xFF0A84FF)
                                val badgeText = if (isAlamiry) {
                                    if (lang == "ar") "سام" else "SAMM"
                                } else {
                                    if (lang == "ar") "ايرثلنك" else "EarthLink"
                                }
                                Surface(
                                    color = badgeColor.copy(alpha = 0.12f),
                                    shape = RoundedCornerShape(8.dp),
                                    border = BorderStroke(
                                        1.dp,
                                        badgeColor.copy(alpha = 0.3f)
                                    )
                                ) {
                                    Text(
                                        text = badgeText,
                                        color = badgeColor,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                    )
                                }
                            }

                            // Status Badge (archive rows show an archive badge instead)
                            if (isArchived) {
                                Surface(
                                    color = Color(0xFFFF9F0A).copy(alpha = 0.12f),
                                    shape = RoundedCornerShape(8.dp),
                                    border = BorderStroke(1.dp, Color(0xFFFF9F0A).copy(alpha = 0.3f))
                                ) {
                                    Text(
                                        text = if (lang == "ar") "أرشيف" else "Archived",
                                        color = Color(0xFFFF9F0A),
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                    )
                                }
                            } else {
                            val badgeInk = when {
                                isActive -> Color(0xFF30D158)
                                isSuspended -> Color(0xFFFF453A)
                                else -> Color(0xFFFF453A)
                            }
                            Surface(
                                color = badgeInk.copy(alpha = 0.12f),
                                shape = RoundedCornerShape(8.dp),
                                border = BorderStroke(1.dp, badgeInk.copy(alpha = 0.3f))
                            ) {
                                Text(
                                    text = when {
                                        isActive -> if (lang == "ar") "نشط" else "Active"
                                        isSuspended -> if (lang == "ar") "موقوف" else "Suspended"
                                        else -> if (lang == "ar") "منتهي" else "Expired"
                                    },
                                    color = badgeInk,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                )
                            }
                            }
                        }
                    }

                    // ROW 2: Debt + Remaining / Expired Date
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        // Debt
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = if (lang == "ar") "الدين:" else "Debt:",
                                fontSize = 12.sp,
                                color = Color(0xFF8E8E93)
                            )
                            val debtText = if (debtIqd > 0) {
                                com.example.core.ledger.MoneyParser.formatIqdForDisplay(debtIqd) + (if (lang == "ar") " د.ع" else " IQD")
                            } else if (advanceIqd > 0) {
                                com.example.core.ledger.MoneyParser.formatIqdForDisplay(advanceIqd) + (if (lang == "ar") " د.ع (مودع)" else " IQD (Advance)")
                            } else {
                                if (lang == "ar") "0 د.ع" else "0 IQD"
                            }
                            Text(
                                text = debtText,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (debtIqd > 0) Color(0xFFFF453A) else if (advanceIqd > 0) Color(0xFF30D158) else Color(0xFF8E8E93)
                            )
                        }

                        // Remaining / Expiration Date
                        // Follows isExpired, not isActive: a suspended subscriber still has paid
                        // time left, so they keep the countdown instead of a raw date.
                        val subDateText = if (!isExpired) {
                            remainingTime
                        } else {
                            if (!expirationStr.isNullOrBlank() && expirationStr != "N/A") {
                                expirationStr
                            } else {
                                if (lang == "ar") "منتهي" else "Expired"
                            }
                        }

                        Text(
                            text = subDateText,
                            color = Color(0xFF8E8E93),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Normal,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

// Global visual style for status badges

@Composable
fun StatusBadge(status: String) {
    val isActive = status.contains("active", ignoreCase = true) || status.contains("online", ignoreCase = true)
    val color = if (isActive) Color(0xFF2E7D32) else Color(0xFFC62828)
    val bg = if (isActive) Color(0xFFE8F5E9) else Color(0xFFFFEBEE)

    Surface(
        color = bg,
        shape = RoundedCornerShape(4.dp),
        modifier = Modifier.padding(2.dp)
    ) {
        Text(
            text = status.uppercase(),
            color = color,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

// --- CONFIRMATION DIALOGUE CARD ---

@Composable
fun ConfirmationDialog(
    title: String,
    message: String,
    needsPasswordField: Boolean = false,
    passwordLabel: String? = null,
    onCancel: () -> Unit,
    onConfirm: (password: String) -> Unit
) {
    val context = LocalContext.current
    val prefs = remember { (context.applicationContext as EarthlinkApp).preferenceManager }
    val currentLang by prefs.languageFlow.collectAsStateWithLifecycle(initialValue = prefs.getLanguage())
    val isAr = currentLang == "ar"

    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    var password by rememberSaveable { mutableStateOf("") }
    var passwordVisible by rememberSaveable { mutableStateOf(false) }
    var isSubmitting by rememberSaveable { mutableStateOf(false) }

    // Material3 AlertDialog, the same component the Edit Package and Rename dialogs use. A
    // hand-built Dialog+Card drifted from them in surface, shape and button treatment.
    AlertDialog(
        onDismissRequest = {
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
            isSubmitting = false
            onCancel()
        },
        confirmButton = {
            Button(
                enabled = !isSubmitting,
                onClick = {
                    if (!isSubmitting) {
                        focusManager.clearFocus(force = true)
                        keyboardController?.hide()
                        isSubmitting = true
                        onConfirm(password)
                    }
                }
            ) {
                Text(if (isAr) "تأكيد" else "Confirm", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = {
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
                isSubmitting = false
                onCancel()
            }) {
                Text(if (isAr) "إلغاء" else "Cancel")
            }
        },
        title = { Text(title, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(message)
                if (needsPasswordField) {
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text(passwordLabel ?: if (isAr) "أدخل كلمة مرور الصندوق" else "Enter Deposit Password") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            val image = if (passwordVisible) Icons.Filled.Visibility else Icons.Filled.VisibilityOff
                            IconButton(onClick = { passwordVisible = !passwordVisible }) {
                                Icon(
                                    imageVector = image,
                                    contentDescription = if (passwordVisible) {
                                        if (isAr) "إخفاء كلمة المرور" else "Hide password"
                                    } else {
                                        if (isAr) "إظهار كلمة المرور" else "Show password"
                                    }
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    )
}

// --- LOGIN SCREEN ---

@Composable
fun IndicatorCard(
    title: String,
    value: String,
    subText: String? = null,
    icon: ImageVector,
    colorAccent: Color = MaterialTheme.colorScheme.primary
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Row(
            modifier = Modifier
                .padding(16.dp)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(text = title, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(text = value, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                if (subText != null) {
                    Text(text = subText, fontSize = 11.sp, color = MaterialTheme.colorScheme.secondary)
                }
            }
            Icon(imageVector = icon, contentDescription = null, tint = colorAccent, modifier = Modifier.size(36.dp))
        }
    }
}

// --- DASHBOARD SCREEN ---

@Composable
fun PanelSwitchRow(
    label: String,
    checked: Boolean,
    icon: ImageVector,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFF1C242E), shape = RoundedCornerShape(8.dp))
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Toggle Switch on left (representing RTL standard)
        ResellerSwitch(
            checked = checked,
            onCheckedChange = onCheckedChange
        )

        // Label and helper icon (right side aligned)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.End
        ) {
            Text(
                text = label,
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )
            Spacer(modifier = Modifier.width(8.dp))
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (checked) Color(0xFF039BE5) else Color.White.copy(alpha = 0.3f),
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

// Custom simple toggle switch

@Composable
fun ResellerSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    val thumbOffset by androidx.compose.animation.core.animateDpAsState(
        targetValue = if (checked) 18.dp else 2.dp,
        label = "switch"
    )
    val bg = if (checked) Color(0xFF0288D1) else Color(0xFF37474F)
    
    Box(
        modifier = Modifier
            .width(42.dp)
            .height(24.dp)
            .background(color = bg, shape = RoundedCornerShape(12.dp))
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 2.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            modifier = Modifier
                .offset(x = thumbOffset)
                .size(20.dp)
                .background(color = Color.White, shape = androidx.compose.foundation.shape.CircleShape)
        )
    }
}


// --- DASHBOARD STATUS PANELS SCREEN (Image 3) ---

@Composable
fun StatGridCard(
    title: String,
    value: String,
    icon: ImageVector,
    iconBg: Color,
    iconColor: Color,
    onClick: (() -> Unit)? = null
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .height(96.dp)
            .then(
                if (onClick != null) Modifier.clickable { onClick() } else Modifier
            ),
        color = Color(0xFF141922),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.05f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(12.dp),
            verticalArrangement = Arrangement.SpaceBetween,
            horizontalAlignment = Alignment.End
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .background(iconColor.copy(alpha = 0.15f), shape = RoundedCornerShape(8.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = iconColor,
                        modifier = Modifier.size(16.dp)
                    )
                }
                
                Text(
                    text = title,
                    fontSize = 12.sp,
                    color = Color(0xFF8E8E93),
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Right
                )
            }

            Text(
                text = value,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White,
                modifier = Modifier.align(Alignment.Start)
            )
        }
    }
}

// --- EARTHLINK USER SEARCH SCREEN ---

@Composable
fun DetailRow(
    icon: ImageVector,
    iconColor: Color,
    label: String,
    value: String,
    valueColor: Color = Color.White
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .background(iconColor.copy(alpha = 0.12f), shape = androidx.compose.foundation.shape.CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconColor,
                    modifier = Modifier.size(14.dp)
                )
            }
            Text(
                text = label,
                fontSize = 13.sp,
                color = Color(0xFF8E8E93),
                fontWeight = FontWeight.Normal
            )
        }
        Text(
            text = value,
            fontSize = 13.sp,
            color = valueColor,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
        )
    }
}

// --- PASSWORD TOOLS OVERLAY ---

@Composable
fun ConfirmationDialog(
    title: String,
    message: String,
    confirmLabel: String? = null,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val prefs = remember { (context.applicationContext as EarthlinkApp).preferenceManager }
    val currentLang by prefs.languageFlow.collectAsStateWithLifecycle(initialValue = prefs.getLanguage())
    val isAr = currentLang == "ar"
    var isSubmitting by rememberSaveable { mutableStateOf(false) }
    Dialog(onDismissRequest = onCancel) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            shape = RoundedCornerShape(12.dp)
        ) {
            Column(
                modifier = Modifier
                    .padding(20.dp)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(text = title, fontWeight = FontWeight.Bold, fontSize = 18.sp, color = MaterialTheme.colorScheme.primary)
                Text(text = message, fontSize = 13.sp)

                content()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(if (isAr) "إلغاء" else "Cancel")
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        onClick = onConfirm,
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Text(confirmLabel ?: (if (isAr) "تأكيد" else "Confirm"))
                    }
                }
            }
        }
    }
}

// --- LOCAL ACCOUNT EDIT FORM OVERLAY ---

@Composable
fun EditLocalAccountDialog(
    account: LocalAccount,
    onDismiss: () -> Unit,
    onSave: (LocalAccount) -> Unit,
    onDelete: () -> Unit
) {
    val context = LocalContext.current
    val prefs = remember { (context.applicationContext as EarthlinkApp).preferenceManager }
    val currentLang by prefs.languageFlow.collectAsStateWithLifecycle(initialValue = prefs.getLanguage())
    val isAr = currentLang == "ar"
    var dispName by rememberSaveable { mutableStateOf(account.displayName) }
    var userlink by rememberSaveable { mutableStateOf(account.earthlinkUsername ?: "") }
    var p1 by rememberSaveable { mutableStateOf(account.phone1 ?: "") }
    var p2 by rememberSaveable { mutableStateOf(account.phone2 ?: "") }
    var pkg by rememberSaveable { mutableStateOf(account.packageName ?: "") }

    var price by rememberSaveable { mutableStateOf(com.example.core.ledger.MoneyParser.formatIqdToUiString(account.currentPriceIqd)) }
    var debtLimit by rememberSaveable { mutableStateOf(com.example.core.ledger.MoneyParser.formatIqdToUiString(account.debtIqd)) }
    var advanceBalance by rememberSaveable { mutableStateOf(com.example.core.ledger.MoneyParser.formatIqdToUiString(account.advanceIqd)) }

    var tower by rememberSaveable { mutableStateOf(account.towerName ?: "") }
    var addr by rememberSaveable { mutableStateOf(account.address ?: "") }
    var memo by rememberSaveable { mutableStateOf(account.note ?: "") }

    var showDeleteConfirm by rememberSaveable { mutableStateOf(false) }

    if (showDeleteConfirm) {
        ConfirmationDialog(
            title = if (isAr) "تأكيد أرشفة المشترك" else "Confirm Archive Subscriber",
            message = if (isAr)
                "هل أنت متأكد من رغبتك في إلغاء تفعيل وأرشفة المشترك ${account.displayName}؟ سيتم إخفاء هذا الحساب من القوائم النشطة مع الحفاظ الكامل على جميع سجلاته وقيوده المالية التاريخية."
            else
                "Are you sure you want to deactivate and archive subscriber ${account.displayName}? This account will be hidden from active lists while permanently preserving all historical financial records.",
            needsPasswordField = false,
            onCancel = { showDeleteConfirm = false },
            onConfirm = {
                showDeleteConfirm = false
                onDelete()
            }
        )
    }

    Dialog(onDismissRequest = onDismiss) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp)
                .verticalScroll(rememberScrollState()),
            shape = RoundedCornerShape(12.dp)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(text = if (isAr) "تعديل الحساب المحلي" else "Edit Local Account", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                HorizontalDivider()

                OutlinedTextField(value = dispName, onValueChange = { dispName = it }, label = { Text(if (isAr) "اسم المشترك" else "Customer Display Name") }, singleLine = true)
                OutlinedTextField(value = userlink, onValueChange = {}, readOnly = true, enabled = false, label = { Text(if (isAr) "اسم مستخدم EarthLink (حساب المزوّد)" else "EarthLink username (ISP account)") }, singleLine = true)
                OutlinedTextField(value = p1, onValueChange = { p1 = it }, label = { Text(if (isAr) "رقم الهاتف الأساسي" else "Primary Phone Number") }, singleLine = true)
                OutlinedTextField(value = p2, onValueChange = { p2 = it }, label = { Text(if (isAr) "رقم الهاتف البديل" else "Backup Phone Number") }, singleLine = true)
                OutlinedTextField(value = pkg, onValueChange = { pkg = it }, label = { Text(if (isAr) "اسم الباقة" else "Package Name") }, singleLine = true)

                OutlinedTextField(value = price, onValueChange = { price = it }, label = { Text(if (isAr) "سعر الاشتراك الحالي (د.ع)" else "Current Subscription Price (IQD)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
                OutlinedTextField(value = debtLimit, onValueChange = { debtLimit = it }, label = { Text(if (isAr) "الدين المستحق الحالي (د.ع)" else "Current Outstanding Debt (IQD)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
                OutlinedTextField(value = advanceBalance, onValueChange = { advanceBalance = it }, label = { Text(if (isAr) "الرصيد المدفوع مسبقاً (د.ع)" else "Prepaid Balance (IQD)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)

                OutlinedTextField(value = tower, onValueChange = { tower = it }, label = { Text(if (isAr) "اسم البرج" else "Tower Name") }, singleLine = true)
                OutlinedTextField(value = addr, onValueChange = { addr = it }, label = { Text(if (isAr) "العنوان" else "Address") }, singleLine = true)
                OutlinedTextField(value = memo, onValueChange = { memo = it }, label = { Text(if (isAr) "ملاحظات" else "Notes") })

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = { showDeleteConfirm = true }) {
                        Icon(imageVector = Icons.Default.Delete, contentDescription = if (isAr) "حذف" else "Delete", tint = Color.Red)
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(if (isAr) "إلغاء" else "Cancel")
                        }
                        Button(
                            onClick = {
                                val editedObj = account.copy(
                                    displayName = dispName,
                                    earthlinkUsername = account.earthlinkUsername,
                                    phone1 = if (p1.isEmpty()) null else p1,
                                    phone2 = if (p2.isEmpty()) null else p2,
                                    packageName = if (pkg.isEmpty()) null else pkg,
                                    currentPriceIqd = if (price.isBlank()) account.currentPriceIqd else (com.example.core.ledger.MoneyParser.parseSubscriptionPriceIqd(price)?.toDouble() ?: account.currentPriceIqd),
                                    debtIqd = if (debtLimit.isBlank()) account.debtIqd else (com.example.core.ledger.MoneyParser.parseUiThousandsAmount(debtLimit)?.toDouble() ?: account.debtIqd),
                                    loanIqd = account.loanIqd,
                                    advanceIqd = if (advanceBalance.isBlank()) account.advanceIqd else (com.example.core.ledger.MoneyParser.parseUiThousandsAmount(advanceBalance)?.toDouble() ?: account.advanceIqd),
                                    towerName = if (tower.isEmpty()) null else tower,
                                    address = if (addr.isEmpty()) null else addr,
                                    note = if (memo.isEmpty()) null else memo
                                )
                                onSave(editedObj)
                            },
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) {
                            Text(if (isAr) "حفظ" else "Save")
                        }
                    }
                }
            }
        }
    }
}

// --- IMPORT UTOWER JSON SCREEN ---
