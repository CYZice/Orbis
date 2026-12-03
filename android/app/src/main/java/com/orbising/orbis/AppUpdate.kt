package com.orbising.orbis

import android.content.Context
import androidx.core.content.pm.PackageInfoCompat
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

internal data class AppUpdateInfo(
    val version: String,
    val versionCode: Int,
    val apkUrl: String,
    val sha256: String,
)

internal data class AppUpdateCheckResult(
    val currentVersion: String,
    val currentCode: Long,
    val available: AppUpdateInfo?,
)

private const val RELEASES_URL = "https://api.github.com/repos/CYZice/Orbis/releases/latest"
private const val APK_NAME = "orbis.apk"
private const val META_NAME = "orbis.apk.version.json"

private val updateHttp = OkHttpClient.Builder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(120, TimeUnit.SECONDS)
    .build()

internal fun parseReleaseMetadata(releaseJson: String, metadataJson: String): AppUpdateInfo? = runCatching {
    val root = Json.parseToJsonElement(releaseJson).jsonObject
    if (root["draft"]?.jsonPrimitive?.booleanOrNull == true || root["prerelease"]?.jsonPrimitive?.booleanOrNull == true) return null
    val assets = root["assets"]?.jsonArray ?: return null
    val assetByName = assets.mapNotNull { value ->
        val asset = value.jsonObject
        val name = asset["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        name to asset
    }.toMap()
    val metaAsset = assetByName[META_NAME] ?: return null
    val apk = assetByName[APK_NAME] ?: return null
    val apkUrl = apk["browser_download_url"]?.jsonPrimitive?.contentOrNull ?: return null
    val meta = Json.parseToJsonElement(metadataJson).jsonObject
    val version = meta["version"]?.jsonPrimitive?.contentOrNull ?: root["tag_name"]?.jsonPrimitive?.contentOrNull?.removePrefix("v") ?: return null
    val versionCode = meta["versionCode"]?.jsonPrimitive?.intOrNull ?: return null
    val sha256 = meta["sha256"]?.jsonPrimitive?.contentOrNull?.lowercase() ?: return null
    if (metaAsset["browser_download_url"]?.jsonPrimitive?.contentOrNull.isNullOrBlank() || !Regex("^[a-f0-9]{64}$").matches(sha256) || versionCode <= 0) return null
    AppUpdateInfo(version, versionCode, apkUrl, sha256)
}.getOrNull()

internal fun parseLatestRelease(json: String): AppUpdateInfo? = runCatching {
    val root = Json.parseToJsonElement(json).jsonObject
    if (root["draft"]?.jsonPrimitive?.booleanOrNull == true || root["prerelease"]?.jsonPrimitive?.booleanOrNull == true) return null
    val assets = root["assets"]?.jsonArray ?: return null
    val assetByName = assets.mapNotNull { value ->
        val asset = value.jsonObject
        val name = asset["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        name to asset
    }.toMap()
    val metaAsset = assetByName[META_NAME] ?: return null
    val metaUrl = metaAsset["browser_download_url"]?.jsonPrimitive?.contentOrNull ?: return null
    val metaRequest = Request.Builder().url(metaUrl).header("Accept", "application/json").build()
    val metadataJson = updateHttp.newCall(metaRequest).execute().use { response ->
        if (!response.isSuccessful) return null
        response.body?.string() ?: return null
    }
    parseReleaseMetadata(json, metadataJson)
}.getOrNull()

internal suspend fun checkLatestAppUpdate(context: Context): AppUpdateCheckResult = withContext(Dispatchers.IO) {
    val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
    val currentCode = PackageInfoCompat.getLongVersionCode(packageInfo)
    val currentVersion = packageInfo.versionName ?: "unknown"
    val request = Request.Builder().url(RELEASES_URL).header("Accept", "application/vnd.github+json")
        .header("User-Agent", "Orbis-Android/$currentVersion").build()
    val info = updateHttp.newCall(request).execute().use { response ->
        if (!response.isSuccessful) error("检查更新失败：HTTP ${response.code}")
        parseLatestRelease(response.body?.string() ?: error("检查更新失败：响应为空"))
            ?: error("检查更新失败：Release 元数据无效")
    }
    AppUpdateCheckResult(currentVersion, currentCode, info.takeIf { it.versionCode > currentCode })
}

internal suspend fun personalReleaseCandidate(context: Context): AndroidReleaseCandidate? =
    checkLatestAppUpdate(context).available?.let { info ->
        AndroidReleaseCandidate(info.version, "v${info.version}", info.apkUrl, info.sha256)
    }
