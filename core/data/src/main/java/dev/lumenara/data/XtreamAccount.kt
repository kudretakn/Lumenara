package dev.lumenara.data

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Provider evidence for UI only. Never include this object or its fields in diagnostics. */
class XtreamAccount private constructor(
    val status: Status,
    val expiresAt: Long?,
    val isTrial: Boolean?,
    val activeConnections: Int?,
    val maxConnections: Int?,
    val createdAt: Long?,
) {
    enum class Status { ACTIVE, EXPIRED, BANNED, DISABLED, UNKNOWN }
    private fun date(seconds: Long?, zone: ZoneId): String? = seconds?.let {
        DateTimeFormatter.ofPattern("dd.MM.yyyy", Locale.forLanguageTag("tr"))
            .format(Instant.ofEpochSecond(it).atZone(zone))
    }
    fun expiryDate(zone: ZoneId = ZoneId.systemDefault()): String? = date(expiresAt, zone)
    fun details(zone: ZoneId = ZoneId.systemDefault()): String? = buildList {
        isTrial?.let { add("Deneme: " + if (it) "Evet" else "Hayır") }
        date(createdAt, zone)?.let { add("Oluşturulma: $it") }
    }.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    fun summary(zone: ZoneId = ZoneId.systemDefault()): String = buildList {
        add("Hesap: " + when (status) {
            Status.ACTIVE -> "Aktif"
            Status.EXPIRED -> "Süresi dolmuş"
            Status.BANNED, Status.DISABLED -> "Devre dışı"
            Status.UNKNOWN -> "Bilinmiyor"
        })
        expiryDate(zone)?.let { add("Bitiş: $it") }
        if (activeConnections != null && maxConnections != null)
            add("Bağlantı: $activeConnections/$maxConnections")
    }.joinToString(" · ")

    internal fun failure(httpStatus: Int? = null, authFailed: Boolean = false,
        nowSeconds: Long = System.currentTimeMillis() / 1000): SourceFailure? = when {
        status == Status.BANNED || status == Status.DISABLED -> sourceFailure(SourceError.DISABLED, httpStatus)
        status == Status.EXPIRED || expiresAt?.let { it <= nowSeconds } == true ->
            sourceFailure(SourceError.EXPIRED, httpStatus, expiryDate()?.let {
                "Hesabın süresi dolmuş ($it)."
            } ?: "Hesabın süresi dolmuş.")
        (httpStatus == 403 || httpStatus == 401 || authFailed) && activeConnections != null &&
            maxConnections != null && maxConnections > 0 && activeConnections >= maxConnections ->
            sourceFailure(SourceError.CONNECTION_LIMIT, httpStatus,
                "Hesabınız başka bir cihazda açık ($activeConnections/$maxConnections bağlantı). O cihazdaki oynatmayı kapatıp tekrar deneyin.")
        else -> null
    }

    // Store only these normalized fields, never credentials or the original user_info payload.
    internal fun encode(): String = JSONObject().put("status", status.name)
        .put("exp_date", expiresAt).put("is_trial", isTrial?.let { if (it) 1 else 0 })
        .put("active_cons", activeConnections).put("max_connections", maxConnections)
        .put("created_at", createdAt).toString()

    companion object {
        fun parse(root: JSONObject): XtreamAccount? = root.optJSONObject("user_info")?.let { info ->
            fun number(key: String): Long? = runCatching {
                info.opt(key)?.toString()?.trim()?.toBigDecimalOrNull()?.longValueExact()
            }.getOrNull()
            // Xtream timestamps are Unix seconds. Zero/null/invalid dates mean unknown/unlimited.
            fun timestamp(key: String) = number(key)?.takeIf { it in 1..253402300799L }
            fun count(key: String) = number(key)?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
            XtreamAccount(
                when (info.optString("status").trim().lowercase(Locale.ROOT)) {
                    "active" -> Status.ACTIVE
                    "expired" -> Status.EXPIRED
                    "banned" -> Status.BANNED
                    "disabled" -> Status.DISABLED
                    else -> Status.UNKNOWN
                }, timestamp("exp_date"), when (info.opt("is_trial")?.toString()?.trim()?.lowercase(Locale.ROOT)) {
                    "1", "true" -> true
                    "0", "false" -> false
                    else -> null
                }, count("active_cons"), count("max_connections"), timestamp("created_at"))
        }
        fun decode(value: String): XtreamAccount? = runCatching {
            parse(JSONObject().put("user_info", JSONObject(value)))
        }.getOrNull()
    }
}
