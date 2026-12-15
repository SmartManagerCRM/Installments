package com.smartmanager.installments.core.update

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.URI

/** What the release feed (latest.json) says about the newest approved version. */
data class UpdateInfo(val versionCode: Long, val versionName: String, val apkUrl: String, val sha256: String, val sizeBytes: Long, val notes: String)

object UpdateParser {
    /** Only these hosts may serve an update (HTTPS only). The installer additionally enforces that the APK is signed with the SAME key as the installed app. */
    val allowedHosts = setOf("github.com", "raw.githubusercontent.com", "objects.githubusercontent.com")

    fun parse(text: String): UpdateInfo? = try {
        val o = Json.parseToJsonElement(text).jsonObject
        val url = o.getValue("apkUrl").jsonPrimitive.content
        val uri = URI(url)
        require(uri.scheme == "https" && uri.host in allowedHosts)
        val sha = o.getValue("sha256").jsonPrimitive.content.lowercase()
        require(Regex("[0-9a-f]{64}").matches(sha))
        val code = o.getValue("versionCode").jsonPrimitive.longOrNull ?: error("code")
        require(code > 0)
        UpdateInfo(code, o["versionName"]?.jsonPrimitive?.contentOrNull.orEmpty().take(30), url, sha, o["sizeBytes"]?.jsonPrimitive?.longOrNull ?: 0L, o["notes"]?.jsonPrimitive?.contentOrNull.orEmpty().take(600))
    } catch (e: Exception) { null }
}

object UpdatePolicy {
    const val REMIND_AFTER_MS = 3 * 86_400_000L
    /** Offer only a strictly newer version; after "Later" ask again for the same version only after 3 days. */
    fun shouldOffer(installedCode: Long, info: UpdateInfo, dismissedCode: Long?, dismissedAtMs: Long?, nowMs: Long): Boolean {
        if (info.versionCode <= installedCode) return false
        if (dismissedCode == info.versionCode && dismissedAtMs != null && nowMs - dismissedAtMs < REMIND_AFTER_MS) return false
        return true
    }
}
