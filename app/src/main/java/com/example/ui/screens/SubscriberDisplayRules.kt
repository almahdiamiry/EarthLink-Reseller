package com.example.ui.screens

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Provider-neutral display rules for the subscriber detail screen.
 *
 * These are pure functions so they can be verified headlessly (JVM tier) instead of through a
 * Compose instrumentation run.
 */
object SubscriberDisplayRules {

    private val BAGHDAD: TimeZone = TimeZone.getTimeZone("Asia/Baghdad")
    private val UTC: TimeZone = TimeZone.getTimeZone("UTC")
    private val dateFormatCache = ThreadLocal.withInitial { HashMap<String, SimpleDateFormat>() }

    private fun cachedFormat(pattern: String, zone: TimeZone, lenient: Boolean = false): SimpleDateFormat {
        val key = "$pattern|${zone.id}|$lenient"
        val map = dateFormatCache.get()!!
        return map.getOrPut(key) {
            SimpleDateFormat(pattern, Locale.US).apply {
                isLenient = lenient
                timeZone = zone
            }
        }
    }

    /**
     * Renders a provider expiry as a short Baghdad-local stamp: `yyyy-MM-dd h:mm a`.
     *
     * Providers send different ISO-8601 variants (`...Z`, fractional seconds, `+03:00` offsets, or
     * no zone at all), and a value that fails to parse must never leak a raw wire string to the
     * screen. A value that is already a formatted stamp is treated as Baghdad-local so it is not
     * shifted a second time.
     */
    fun formatSubscriberExpiration(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || text.equals("N/A", ignoreCase = true)) return null

        parseInstantMillis(text)?.let { millis ->
            return cachedFormat("yyyy-MM-dd h:mm a", BAGHDAD).format(Date(millis))
        }

        // Unparseable: hand back a trimmed raw value rather than nothing, so the operator still
        // sees what the provider said instead of a blank row.
        return text
    }

    /**
     * Parses the wire formats both providers actually emit into epoch millis.
     *
     * Zoned forms are anchored to UTC (an offset-less form is read as UTC, matching how the
     * providers stamp their timestamps); the already-formatted local form is read as Baghdad.
     */
    fun parseInstantMillis(raw: String): Long? {
        // Drop sub-second precision before parsing: the display is minute-resolution, and
        // SimpleDateFormat cannot consume the six fractional digits the live server emits
        // (.455598) regardless of how many S pattern letters are used.
        val text = stripFraction(raw.trim()).trim()
        if (text.isEmpty()) return null

        // Already rendered as a Baghdad-local stamp: read it back without re-shifting.
        if (LOCAL_STAMP.matches(text)) {
            return parseWith(text, "yyyy-MM-dd HH:mm:ss", BAGHDAD)
        }

        // Each family is matched in full before parsing: SimpleDateFormat.parse happily accepts a
        // prefix, which would silently mis-read one wire shape as another.
        if (ISO_OFFSET.matches(text)) return parseWith(text, "yyyy-MM-dd'T'HH:mm:ssXXX", UTC)
        if (ISO_PLAIN.matches(text)) return parseWith(text, "yyyy-MM-dd'T'HH:mm:ss", UTC)
        return null
    }

    /**
     * Reconciles the provider's own status with the expiry the same provider reported.
     *
     * Alamiry answers `active` for subscribers whose expiry has already passed, so an active
     * answer whose expiry is in the past is demoted to `expired`. Any other provider status is
     * returned verbatim (lower-cased), because the provider remains the authority for its own
     * lifecycle decisions.
     */
    fun effectiveAccountStatus(
        providerStatus: String?,
        expirationMillis: Long?,
        nowMs: Long = System.currentTimeMillis()
    ): String? {
        val status = providerStatus?.trim()?.lowercase(Locale.US).orEmpty()
        if (status.isEmpty()) return null
        val expired = expirationMillis != null && expirationMillis <= nowMs
        return if (status == "active" && expired) "expired" else status
    }

    /**
     * Whether a provider status means the reseller suspended the subscriber.
     *
     * The two providers spell it differently: SAMM reports `suspended`, EarthLink reports
     * `SuspendedByAgent`. Matching only one left the suspend/enable toggle stuck on "suspend"
     * for the other provider, so a suspended subscriber could never be re-enabled from the UI.
     */
    fun isSuspended(providerStatus: String?): Boolean {
        val status = providerStatus?.trim()?.lowercase(Locale.US).orEmpty()
        return status == "suspended" || status == "suspendedbyagent" || status == "suspendedbyadmin"
    }

    /**
     * Renders a plan price for display.
     *
     * 0.0 is a real price - a free plan - and must read as "Free", not as an unknown amount that
     * gets replaced by a fabricated figure. Live reference: SAMM plan 10 "Owner" has price 0.0.
     * Only null (the provider does not price this plan) reads as unknown.
     *
     * [currency] is whatever the provider reports (SAMM: `currency_symbol`, else `currency_code`).
     * Nothing here assumes a currency; when the provider reports none, no label is shown.
     */
    fun formatPlanPrice(price: Double?, currency: String? = null, lang: String? = null): String {
        if (price == null) return if (lang == "ar") "غير معروف" else "Unknown"
        if (price <= 0.0) return if (lang == "ar") "مجاني" else "Free"
        val amount = com.example.core.ledger.MoneyParser.formatIqdForDisplay(price)
        val label = currency?.trim()?.takeIf { it.isNotEmpty() }
        return if (label != null) "$amount $label" else amount
    }

    /** True when the provider explicitly priced this plan at zero, i.e. it is free. */
    fun isFreePlan(price: Double?): Boolean = price != null && price <= 0.0

    /**
     * Renders a live-session length as compact `Nh Mm`.
     *
     * [seconds] is RADIUS `Acct-Session-Time`, which RFC 2865 defines in seconds, and SAMM's
     * sibling usage payloads agree (`today.secs`, `uptime_used_seconds`). No magnitude-based
     * millisecond fallback is applied: the two units cannot be told apart reliably (2h15m in
     * milliseconds, 8_100_000, is smaller than a 94-day session expressed in seconds), so a
     * heuristic would silently corrupt long sessions.
     */
    fun formatOnlineDuration(seconds: Long?): String? {
        if (seconds == null || seconds < 0) return null
        val hours = seconds / 3600
        val minutes = (seconds % 3600) / 60
        return if (hours > 0) "${hours}h ${minutes}m" else "${minutes}m"
    }

    private val LOCAL_STAMP = Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}""")
    private val ISO_OFFSET = Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:[+-]\d{2}:\d{2}|Z)""")
    private val ISO_PLAIN = Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}""")

    /** Removes the sub-second part of an ISO timestamp, whatever its digit count. */
    private fun stripFraction(text: String): String {
        val dot = text.indexOf('.')
        if (dot < 0) return text
        var end = dot + 1
        while (end < text.length && text[end].isDigit()) end++
        return text.substring(0, dot) + text.substring(end)
    }

    private fun parseWith(text: String, pattern: String, zone: TimeZone): Long? = try {
        cachedFormat(pattern, zone, lenient = false).parse(text)?.time
    } catch (_: Exception) {
        null
    }

    /**
     * Marks list rows Online for usernames present in a provider's live session set.
     *
     * SAMM's customer payload carries no session field, so every builder of [com.example.core.model.UserListItem]
     * must apply this or the subscriber dot silently renders offline. Shared so the search and
     * dashboard paths cannot drift apart again.
     */
    fun markOnline(
        users: List<com.example.core.model.UserListItem>,
        onlineUsernames: Set<String>
    ): List<com.example.core.model.UserListItem> {
        if (onlineUsernames.isEmpty()) return users
        val wanted = onlineUsernames.map { it.trim().lowercase() }.toSet()
        return users.map { user ->
            if (wanted.contains(user.userID?.trim()?.lowercase())) {
                user.copy(onlineStatusLower = "Online")
            } else {
                user
            }
        }
    }

    /**
     * Enriches user items with live session telemetry (IP, session duration, octets).
     */
    fun markOnlineWithSessions(
        users: List<com.example.core.model.UserListItem>,
        sessions: Map<String, com.example.core.network.SasSubscriberSession>
    ): List<com.example.core.model.UserListItem> {
        if (sessions.isEmpty()) return users
        return users.map { user ->
            if (user.originProvider != null && user.originProvider != com.example.core.model.SasProviders.ALAMIRY) {
                return@map user
            }
            val session = sessions[user.userID.trim().lowercase()]
            if (session != null && session.isOnline) {
                user.copy(
                    onlineStatusLower = "Online",
                    userIPLower = session.ip ?: user.userIPLower,
                    callerMACLower = session.mac ?: user.callerMACLower,
                    onlineSinceLower = session.startedAt ?: user.onlineSinceLower,
                    onlineSessionSeconds = session.onlineSeconds,
                    downloadBytes = session.inputOctets,
                    uploadBytes = session.outputOctets
                )
            } else {
                user
            }
        }
    }

    /** Formats a byte counter cleanly using binary units (`B`, `KB`, `MB`, `GB`, `TB`). */
    fun formatDataBytes(bytes: Long?): String? {
        if (bytes == null || bytes < 0L) return null
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unitIdx = 0
        while (value >= 1024.0 && unitIdx < units.lastIndex) {
            value /= 1024.0
            unitIdx++
        }
        return if (unitIdx == 0) {
            "${bytes} B"
        } else {
            String.format(Locale.US, if (value >= 100.0) "%.0f %s" else "%.2f %s", value, units[unitIdx])
        }
    }

    private val SIGNAL_DBM_REGEX = Regex("""(-?\d{2,3})""")

    /** Extracts a signed dBm integer from either a numeric `signal` field or a string like `"-62 dBm"`. */
    fun parseSignalDbm(signal: Int?, signalStrength: String?): Int? {
        if (signal != null) return signal
        val match = signalStrength?.trim()?.let { SIGNAL_DBM_REGEX.find(it) } ?: return null
        return match.groupValues[1].toIntOrNull()
    }

    /** Categorizes wireless signal strength in dBm into `"excellent"`, `"good"`, `"fair"`, or `"poor"`. */
    fun wirelessSignalTier(dbm: Int?): String? {
        if (dbm == null) return null
        return when {
            dbm >= -60 -> "excellent"
            dbm >= -70 -> "good"
            dbm >= -78 -> "fair"
            else -> "poor"
        }
    }
}