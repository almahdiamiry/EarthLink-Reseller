package com.example.core.network.samm

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass

/**
 * SAMM Wire DTOs (Data Transfer Objects)
 *
 * Mapped to SAMM OpenAPI 3.1.0 specification (docs/samm/openapi.json), refreshed from the live
 * server's /api/v1/openapi.json. Live server_version at the time of refresh: 5.2.4.
 * Strict adherence to SAMM identity contract:
 * - Customer IDs are Integers on wire endpoints (`id: Int`).
 * - Dates are ISO-8601 strings.
 * - Passwords are write-only (never returned in responses).
 */

@JsonClass(generateAdapter = true)
data class MeResponse(
    @Json(name = "id") val id: String? = null,
    @Json(name = "name") val name: String? = null,
    @Json(name = "scopes") val scopes: List<String>? = null,
    @Json(name = "rate_limit_per_min") val rateLimitPerMin: Int? = null,
    @Json(name = "server_version") val serverVersion: String? = null,
    @Json(name = "token_id") val tokenId: Int? = null
)

/**
 * Agent identity attached to a token, read back from GET /me.
 *
 * There is no SAMM login/logout DTO: authentication is a static bearer token from System > API,
 * not a username/password session.
 */
@JsonClass(generateAdapter = true)
data class SammAgentInfo(
    @Json(name = "id") val id: Int,
    @Json(name = "username") val username: String,
    @Json(name = "role") val role: String,
    @Json(name = "reseller_id") val resellerId: Int? = null
)

@JsonClass(generateAdapter = true)
data class SupportSettingEntry(
    @Json(name = "key") val key: String? = null,
    @Json(name = "value") val value: String? = null,
    @Json(name = "type") val type: String? = null
)

/**
 * GET /support/settings is undocumented in the OpenAPI schema (its 200 response is an empty
 * object), so this mirrors the observed wire shape. Every field is optional so a future shape
 * change degrades to "no currency reported" instead of a parse failure.
 */
@JsonClass(generateAdapter = true)
data class SupportSettingsResponse(
    @Json(name = "version") val version: String? = null,
    @Json(name = "schema_version") val schemaVersion: String? = null,
    @Json(name = "settings") val settings: List<SupportSettingEntry> = emptyList()
)

@JsonClass(generateAdapter = true)
data class SessionItemDto(
    @Json(name = "username") val username: String? = null,
    @Json(name = "framed_ip") val framedIp: String? = null,
    @Json(name = "last_session_time") val lastSessionTime: Long? = null,
    @Json(name = "started_at") val startedAt: String? = null,
    @Json(name = "calling_station_id") val callingStationId: String? = null,
    @Json(name = "last_input_octets") val lastInputOctets: Long? = null,
    @Json(name = "last_output_octets") val lastOutputOctets: Long? = null,
    @Json(name = "current_speed_down") val currentSpeedDown: Double? = null,
    @Json(name = "current_speed_up") val currentSpeedUp: Double? = null
)

@JsonClass(generateAdapter = true)
data class CustomerCreate(
    @Json(name = "username") val username: String,
    @Json(name = "password") val password: String,
    @Json(name = "firstname") val firstname: String,
    @Json(name = "lastname") val lastname: String,
    @Json(name = "plan_id") val planId: Int,
    @Json(name = "generate_invoice") val generateInvoice: Boolean = false,
    @Json(name = "mobile") val mobile: String? = null,
    @Json(name = "email") val email: String? = null,
    @Json(name = "notes") val notes: String? = null
)

@JsonClass(generateAdapter = true)
data class CustomerListItem(
    @Json(name = "id") val id: Int,
    @Json(name = "username") val username: String,
    @Json(name = "firstname") val firstname: String? = null,
    @Json(name = "lastname") val lastname: String? = null,
    @Json(name = "mobile") val mobile: String? = null,
    @Json(name = "email") val email: String? = null,
    @Json(name = "status") val status: String? = null,
    @Json(name = "plan_id") val planId: Int? = null,
    @Json(name = "plan_name") val planName: String? = null,
    @Json(name = "auto_renew") val autoRenew: Boolean? = null,
    @Json(name = "expiration_date") val expirationDate: String? = null,
    @Json(name = "created_at") val createdAt: String? = null
)

@JsonClass(generateAdapter = true)
data class CustomerResponse(
    @Json(name = "id") val id: Int,
    @Json(name = "username") val username: String,
    @Json(name = "firstname") val firstname: String? = null,
    @Json(name = "lastname") val lastname: String? = null,
    @Json(name = "mobile") val mobile: String? = null,
    @Json(name = "email") val email: String? = null,
    @Json(name = "status") val status: String? = null,
    @Json(name = "plan_id") val planId: Int? = null,
    @Json(name = "plan_name") val planName: String? = null,
    @Json(name = "auto_renew") val autoRenew: Boolean? = null,
    @Json(name = "expiration_date") val expirationDate: String? = null,
    @Json(name = "created_at") val createdAt: String? = null,
    @Json(name = "original_plan_id") val originalPlanId: Int? = null
) {
    val effectivePlanId: Int? get() = planId ?: originalPlanId
}

@JsonClass(generateAdapter = true)
data class CustomerUpdate(
    @Json(name = "firstname") val firstname: String? = null,
    @Json(name = "lastname") val lastname: String? = null,
    @Json(name = "email") val email: String? = null,
    @Json(name = "mobile") val mobile: String? = null,
    @Json(name = "password") val password: String? = null,
    @Json(name = "expiration_date") val expirationDate: String? = null,
    @Json(name = "notes") val notes: String? = null
)

@JsonClass(generateAdapter = true)
data class CustomerRenewResponse(
    @Json(name = "id") val id: Int,
    @Json(name = "username") val username: String? = null,
    @Json(name = "status") val status: String? = null,
    @Json(name = "new_expiration") val newExpiration: String? = null,
    @Json(name = "invoice_id") val invoiceId: Int? = null
)

@JsonClass(generateAdapter = true)
data class AssignPlanRequest(
    @Json(name = "plan_id") val planId: Int,
    @Json(name = "when") val whenMode: String? = null,
    @Json(name = "invoice_mode") val invoiceMode: String? = null,
    @Json(name = "extend_expiration") val extendExpiration: Boolean? = null,
    @Json(name = "keep_expiration") val keepExpiration: Boolean? = null,
    @Json(name = "generate_invoice") val generateInvoice: Boolean = false,
    @Json(name = "reset_state") val resetState: Boolean = false,
    @Json(name = "reactivate") val reactivate: Boolean = false,
    @Json(name = "apply_speed_live") val applySpeedLive: Boolean = true,
    @Json(name = "notify_customer") val notifyCustomer: Boolean = false
)

@JsonClass(generateAdapter = true)
data class AssignPlanResponse(
    @Json(name = "id") val id: Int? = null,
    @Json(name = "username") val username: String? = null,
    @Json(name = "plan_id") val planId: Int? = null,
    @Json(name = "plan_name") val planName: String? = null,
    @Json(name = "expiration_date") val expirationDate: String? = null,
    @Json(name = "invoice_id") val invoiceId: Int? = null
)

@JsonClass(generateAdapter = true)
data class PlanResponse(
    @Json(name = "id") val id: Int,
    @Json(name = "name") val name: String,
    @Json(name = "price") val price: Double? = null,
    @Json(name = "speed_download") val speedDownload: Long? = null,
    @Json(name = "speed_upload") val speedUpload: Long? = null,
    @Json(name = "description") val description: String? = null,
    @Json(name = "download_speed") val downloadSpeed: String? = null,
    @Json(name = "upload_speed") val uploadSpeed: String? = null
)

@JsonClass(generateAdapter = true)
data class ListResponse<T>(
    @Json(name = "total") val total: Int,
    @Json(name = "items") val items: List<T>
)

@JsonClass(generateAdapter = true)
data class HTTPValidationError(
    @Json(name = "detail") val detail: List<ValidationError>? = null
)

@JsonClass(generateAdapter = true)
data class ValidationError(
    @Json(name = "loc") val loc: List<String>? = null,
    @Json(name = "msg") val msg: String? = null,
    @Json(name = "type") val type: String? = null
)

@JsonClass(generateAdapter = true)
data class CommandItem(
    @Json(name = "id") val id: Int,
    @Json(name = "action") val action: String,
    @Json(name = "target") val target: String? = null,
    @Json(name = "applied") val applied: Boolean,
    @Json(name = "created_at") val createdAt: String,
    @Json(name = "applied_at") val appliedAt: String? = null
)

@JsonClass(generateAdapter = true)
data class SammFinancialAccountAmount(
    @Json(name = "account") val account: String? = null,
    @Json(name = "amount") val amount: String? = null
)

@JsonClass(generateAdapter = true)
data class SammCashFlowDto(
    @Json(name = "opening") val opening: String? = null,
    @Json(name = "in") val cashIn: String? = null,
    @Json(name = "out") val cashOut: String? = null,
    @Json(name = "closing") val closing: String? = null,
    @Json(name = "net") val net: String? = null
)

@JsonClass(generateAdapter = true)
data class SammFinancialReportResponse(
    @Json(name = "from") val from: String? = null,
    @Json(name = "to") val to: String? = null,
    @Json(name = "income") val income: String? = null,
    @Json(name = "expenses") val expenses: String? = null,
    @Json(name = "net_profit") val netProfit: String? = null,
    @Json(name = "income_by_account") val incomeByAccount: List<SammFinancialAccountAmount>? = null,
    @Json(name = "expenses_by_account") val expensesByAccount: List<SammFinancialAccountAmount>? = null,
    @Json(name = "cash_flow") val cashFlow: SammCashFlowDto? = null,
    @Json(name = "owed_to_us") val owedToUs: String? = null,
    @Json(name = "owed_by_us") val owedByUs: String? = null
)

@JsonClass(generateAdapter = true)
data class SammActivationsByTypeDto(
    @Json(name = "renewal") val renewal: Int? = null,
    @Json(name = "new") val newUsers: Int? = null,
    @Json(name = "change") val change: Int? = null
)

@JsonClass(generateAdapter = true)
data class SammPlanActivationDto(
    @Json(name = "plan") val plan: String? = null,
    @Json(name = "count") val count: Int? = null,
    @Json(name = "renewals") val renewals: Int? = null,
    @Json(name = "new") val newUsers: Int? = null,
    @Json(name = "changes") val changes: Int? = null,
    @Json(name = "previous") val previous: Int? = null,
    @Json(name = "share_pct") val sharePct: Double? = null
)

@JsonClass(generateAdapter = true)
data class SammActivationsReportResponse(
    @Json(name = "period") val period: String? = null,
    @Json(name = "from") val from: String? = null,
    @Json(name = "to") val to: String? = null,
    @Json(name = "total") val total: Int? = null,
    @Json(name = "previous_total") val previousTotal: Int? = null,
    @Json(name = "change_pct") val changePct: Double? = null,
    @Json(name = "by_type") val byType: SammActivationsByTypeDto? = null,
    @Json(name = "by_plan") val byPlan: List<SammPlanActivationDto>? = null
)

@JsonClass(generateAdapter = true)
data class SammBranchItemDto(
    @Json(name = "id") val id: Int,
    @Json(name = "username") val username: String? = null,
    @Json(name = "is_active") val isActive: Boolean? = null,
    @Json(name = "customer_count") val customerCount: Int? = null
)

@JsonClass(generateAdapter = true)
data class SammPriceListPlanDto(
    @Json(name = "id") val id: Int,
    @Json(name = "name") val name: String? = null,
    @Json(name = "card_price") val cardPrice: Double? = null,
    @Json(name = "price") val price: Double? = null
)

@JsonClass(generateAdapter = true)
data class SammPriceListResponse(
    @Json(name = "branch_id") val branchId: Int? = null,
    @Json(name = "plans") val plans: List<SammPriceListPlanDto>? = null
)

@JsonClass(generateAdapter = true)
data class CoaQueuedResponse(
    @Json(name = "queued") val queued: Boolean = false,
    @Json(name = "message") val message: String? = null
)

@JsonClass(generateAdapter = true)
data class CustomerExtendRequest(
    @Json(name = "days") val days: Int,
    @Json(name = "invoice") val invoice: String = "none",
    @Json(name = "payment") val payment: String = "unpaid"
)

@JsonClass(generateAdapter = true)
data class CustomerExtendResponse(
    @Json(name = "id") val id: Int,
    @Json(name = "username") val username: String? = null,
    @Json(name = "plan_id") val planId: Int? = null,
    @Json(name = "expiration_date") val expirationDate: String? = null,
    @Json(name = "invoice_ids") val invoiceIds: List<Int>? = null
)

@JsonClass(generateAdapter = true)
data class UsageTotalsDto(
    @Json(name = "up") val up: Long? = null,
    @Json(name = "down") val down: Long? = null,
    @Json(name = "secs") val secs: Long? = null
)

@JsonClass(generateAdapter = true)
data class CustomerUsageResponse(
    @Json(name = "customer_id") val customerId: Int? = null,
    @Json(name = "username") val username: String? = null,
    @Json(name = "today") val today: UsageTotalsDto? = null,
    @Json(name = "totals") val totals: UsageTotalsDto? = null
)

@JsonClass(generateAdapter = true)
data class WirelessStationDto(
    @Json(name = "signal") val signal: Int? = null,
    @Json(name = "signal_strength") val signalStrength: String? = null,
    @Json(name = "tx_rate") val txRate: String? = null,
    @Json(name = "rx_rate") val rxRate: String? = null,
    @Json(name = "tx_ccq") val txCcq: Int? = null,
    @Json(name = "rx_ccq") val rxCcq: Int? = null,
    @Json(name = "ccq") val ccq: Int? = null,
    @Json(name = "router_name") val routerName: String? = null,
    @Json(name = "ap_name") val apName: String? = null,
    @Json(name = "ssid") val ssid: String? = null,
    @Json(name = "interface") val iface: String? = null,
    @Json(name = "mac") val mac: String? = null,
    @Json(name = "ip") val ip: String? = null,
    @Json(name = "uptime") val uptime: String? = null
)

@JsonClass(generateAdapter = true)
data class WirelessByUserResponse(
    @Json(name = "stations") val stations: List<WirelessStationDto>? = null,
    @Json(name = "routers_checked") val routersChecked: Int? = null
)
