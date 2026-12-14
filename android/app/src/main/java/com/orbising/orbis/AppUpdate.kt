package com.orbising.orbis

import android.content.Context
import androidx.core.content.pm.PackageInfoCompat
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request

private const val VERSION_ASSET_URL = "$ORBIS_DOWNLOAD_PAGE_URL/download/orbis.apk.version.json"
private val personalReleaseVersion = Regex("[0-9]+\\.[0-9]+\\.[0-9]+")
private val updateHttp = OkHttpClient.Builder()
    .callTimeout(20, TimeUnit.SECONDS)
    .followSslRedirects(false)
    .build()

private data class PersonalReleaseMetadata(val version: String, val versionCode: Int, val sha256: String)

private fun parsePersonalReleaseMetadata(json: String): PersonalReleaseMetadata? = runCatching {
    val meta = Json.parseToJsonElement(json).jsonObject
    val version = meta["version"]?.jsonPrimitive?.contentOrNull ?: return null
    val versionCode = meta["versionCode"]?.jsonPrimitive?.intOrNull ?: return null
    val sha256 = meta["sha256"]?.jsonPrimitive?.contentOrNull?.lowercase(Locale.ROOT) ?: return null
    if (!personalReleaseVersion.matches(version) || versionCode <= 0 || !SHA256_HEX_REGEX.matches(sha256)) return null
    PersonalReleaseMetadata(version, versionCode, sha256)
}.getOrNull()

internal fun fetchPersonalReleaseCandidate(currentCode: Long, http: OkHttpClient = updateHttp): AndroidReleaseCandidate? {
    val request = Request.Builder().url(VERSION_ASSET_URL)
        .cacheControl(CacheControl.FORCE_NETWORK)
        .header("Accept", "application/json")
        .header("User-Agent", "Orbis-Android")
        .build()
    return http.newCall(request).execute().use { response ->
        if (!response.isSuccessful) throw IOException("Version metadata request returned HTTP ${response.code}")
        val metadata = response.body?.string()?.let(::parsePersonalReleaseMetadata)
            ?: throw IOException("Invalid Android version metadata")
        if (metadata.versionCode <= currentCode) return null
        val tag = "v${metadata.version}"
        AndroidReleaseCandidate(
            version = metadata.version,
            versionTag = tag,
            downloadUrl = "$ORBIS_RELEASES_URL/download/$tag/orbis.apk",
            expectedSha256 = metadata.sha256,
        )
    }
}

internal suspend fun personalReleaseCandidate(context: Context): AndroidReleaseCandidate? = withContext(Dispatchers.IO) {
    val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
    fetchPersonalReleaseCandidate(PackageInfoCompat.getLongVersionCode(packageInfo))
}
