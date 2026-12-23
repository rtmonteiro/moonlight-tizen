package com.moonlight.tizen.installer

import org.json.JSONArray

data class WgtAsset(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long
)

data class MoonlightRelease(
    val tagName: String,
    val name: String,
    val prerelease: Boolean,
    val assets: List<WgtAsset>
)

object MoonlightReleaseClient {
    const val GITHUB_REPO = "rtmonteiro/moonlight-tizen"
    private const val RELEASES_URL = "https://api.github.com/repos/$GITHUB_REPO/releases?per_page=15"

    suspend fun fetchReleases(): List<MoonlightRelease> {
        val resp = HttpClient.get(
            url = RELEASES_URL,
            headers = mapOf("Accept" to "application/vnd.github+json"),
            timeoutMs = 15_000
        )
        if (!resp.isOk) {
            throw InstallerException("Failed to load releases from $GITHUB_REPO (HTTP ${resp.status}).")
        }
        val arr = JSONArray(resp.body)
        val releases = mutableListOf<MoonlightRelease>()
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val assetsArr = obj.optJSONArray("assets") ?: continue
            val wgtAssets = mutableListOf<WgtAsset>()
            for (j in 0 until assetsArr.length()) {
                val a = assetsArr.getJSONObject(j)
                val name = a.optString("name")
                if (name.endsWith(".wgt", ignoreCase = true)) {
                    wgtAssets.add(
                        WgtAsset(
                            name = name,
                            downloadUrl = a.optString("browser_download_url"),
                            sizeBytes = a.optLong("size")
                        )
                    )
                }
            }
            if (wgtAssets.isNotEmpty()) {
                releases.add(
                    MoonlightRelease(
                        tagName = obj.optString("tag_name"),
                        name = obj.optString("name").ifBlank { obj.optString("tag_name") },
                        prerelease = obj.optBoolean("prerelease"),
                        assets = wgtAssets.sortedBy { it.name }
                    )
                )
            }
        }
        return releases
    }
}
