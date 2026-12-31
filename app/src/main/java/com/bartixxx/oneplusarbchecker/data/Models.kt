package com.bartixxx.oneplusarbchecker.data

import com.google.gson.JsonElement
import com.google.gson.annotations.SerializedName

data class DeviceData(
    @SerializedName("device_name") val deviceName: String,
    @SerializedName("expect_esim") val expectEsim: Boolean = false,
    @SerializedName("expect_barometer") val expectBarometer: Boolean = false,
    @SerializedName("versions") val versions: Map<String, VersionData>
)

data class VersionData(
    @SerializedName("arb") val arb: Int,
    @SerializedName("regions") val regions: List<String>,
    @SerializedName("status") val status: String,
    @SerializedName("md5") val md5: JsonElement?,
    @SerializedName("first_seen") val firstSeen: String? = null,
    @SerializedName("major") val major: Int? = null,
    @SerializedName("minor") val minor: Int? = null,
    @SerializedName("is_hardcoded") val isHardcoded: Boolean = false
)

data class GitHubRelease(
    @SerializedName("tag_name") val tagName: String,
    @SerializedName("html_url") val htmlUrl: String,
    @SerializedName("name") val name: String? = null,
    @SerializedName("body") val body: String? = null,
    @SerializedName("assets") val assets: List<ReleaseAsset>? = null
)

data class ReleaseAsset(
    @SerializedName("name") val name: String,
    @SerializedName("browser_download_url") val browserDownloadUrl: String,
    @SerializedName("size") val size: Long = 0,
    @SerializedName("content_type") val contentType: String? = null
)

data class AppInfo(val alerts: List<Alert>)

data class Alert(
    val id: String,
    val type: String,
    val title: String,
    val message: String,
    val device: String,
    val display: String? = null,
    // Optional since 1.7.8. Older app versions ignore this unknown JSON
    // field (Gson) and keep showing the warning triangle as before.
    // Missing/unknown value also means the warning triangle, so alerts
    // written before this field existed render exactly as they used to.
    val icon: String? = null
) {
    val iconEmoji: String
        get() = when (icon?.trim()?.lowercase()) {
            "info" -> "ℹ️"
            "success", "check", "ok" -> "✅"
            "error", "critical", "stop" -> "🛑"
            "party", "celebration" -> "🎉"
            "christmas", "tree" -> "🎄"
            "fireworks", "new_year", "newyear" -> "🎆"
            "gift" -> "🎁"
            "none" -> ""
            else -> "⚠️"
        }

    val bannerTitle: String
        get() = if (iconEmoji.isEmpty()) title else "$iconEmoji $title"

    // Notifications only get an icon prefix when one was explicitly chosen,
    // so pre-icon alerts notify exactly like before.
    val notificationTitle: String
        get() = if (icon.isNullOrBlank()) title else bannerTitle
}
