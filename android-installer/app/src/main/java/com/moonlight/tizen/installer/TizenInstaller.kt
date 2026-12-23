package com.moonlight.tizen.installer

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class TvStatus(
    val duid: String,
    val tizenVersion: String,
    val installedVersion: String?
)

class TizenInstaller(private val context: Context) {
    companion object {
        val KNOWN_IDS = listOf("MoonLightS.MoonlightWasm", "MoonLightS")
        private val DUID_REGEX = Regex("""^[A-Za-z0-9]{10,64}$""")
        private val INSTALL_COMPLETE =
            Regex("""spend time|install failed|download failed|check certificate error|invalid certificate chain""", RegexOption.IGNORE_CASE)
        private val UNINSTALL_COMPLETE =
            Regex("""spend time|uninstall completed|uninstall failed|can not uninstall""", RegexOption.IGNORE_CASE)
    }

    private val certManager = SamsungCertManager(context)

    suspend fun checkStatus(tvIp: String, onLog: (String) -> Unit): TvStatus = withContext(Dispatchers.IO) {
        onLog("Connecting to Samsung TV at $tvIp:${SdbClient.SDB_PORT}...")
        val sdb = SdbClient.connect(tvIp)
        try {
            val duid = readDuid(sdb)
            val caps = readCapabilities(sdb)
            val tizenVer = caps["platform_version"].orEmpty()
            val installed = findInstalledMoonlight(sdb)?.get("app_version")
            onLog("DUID: $duid | Tizen: ${tizenVer.ifEmpty { "unknown" }} | Installed Moonlight: ${installed ?: "not installed"}")
            TvStatus(duid, tizenVer, installed)
        } finally {
            sdb.close()
        }
    }

    suspend fun installWgt(
        tvIp: String,
        wgtFile: File,
        onLog: (String) -> Unit,
        requestAuth: suspend () -> SamsungAuthInfo
    ) = withContext(Dispatchers.IO) {
        val meta = WgtSigner.parseMetadata(wgtFile)
        onLog("Package: ${meta.appId.ifEmpty { meta.packageId }} (v${meta.version}, requires Tizen ${meta.requiredVersion.ifEmpty { "any" }})")

        onLog("Connecting to Samsung TV at $tvIp:${SdbClient.SDB_PORT}...")
        val sdb = SdbClient.connect(tvIp)
        try {
            val duid = readDuid(sdb)
            onLog("Detected TV DUID: $duid")

            val caps = readCapabilities(sdb)
            val tizenVer = caps["platform_version"].orEmpty()
            if (tizenVer.isNotEmpty()) {
                onLog("TV Tizen version: $tizenVer")
                if (meta.requiredVersion.isNotEmpty() && compareVersions(tizenVer, meta.requiredVersion) < 0) {
                    throw InstallerException(
                        "TV runs Tizen $tizenVer, but this package requires Tizen ${meta.requiredVersion} or later."
                    )
                }
            }

            val certs = certManager.getOrCreateCert(duid, onLog, requestAuth)

            onLog("Signing ${wgtFile.name}...")
            val signedFile = File(context.cacheDir, "signed-${System.currentTimeMillis()}.wgt")
            try {
                WgtSigner.signWgt(wgtFile, signedFile, certs)
                val sdkToolPath = caps["sdk_toolpath"]?.trimEnd('/').takeUnless { it.isNullOrEmpty() }
                    ?: "/home/owner/share/tmp/sdk_tools"
                val remotePath = "$sdkToolPath/moonlight.wgt"

                try {
                    sdb.shell("0 mkdir -p $sdkToolPath", timeoutMs = 3_000)
                } catch (_: Exception) {
                }

                val data = signedFile.readBytes()
                onLog("Uploading signed WGT (${data.size / 1024} KB) to $remotePath...")
                var lastPct = -1
                sdb.pushFile(remotePath, data) { sent, total ->
                    val pct = if (total > 0) ((sent * 100) / total).toInt() else 100
                    if (pct >= lastPct + 25 || pct == 100) {
                        lastPct = pct
                        onLog("Upload progress: $pct%")
                    }
                }

                val installIds = listOf(meta.packageId, meta.appId).filter { it.isNotEmpty() }.distinct()
                var installedOk = false
                var lastErrorMsg = ""
                for (id in installIds) {
                    onLog("Installing on TV (vd_appinstall $id)...")
                    val out = sdb.shell(
                        command = "0 vd_appinstall $id $remotePath",
                        timeoutMs = 120_000L,
                        completeRegex = INSTALL_COMPLETE
                    )
                    if (out.isNotBlank()) onLog(out.trim())

                    if (out.contains("install failed", ignoreCase = true) ||
                        out.contains("check certificate error", ignoreCase = true) ||
                        out.contains("invalid certificate chain", ignoreCase = true)
                    ) {
                        lastErrorMsg = out.trim()
                        continue
                    }
                    installedOk = true
                    break
                }

                if (!installedOk) {
                    throw InstallerException("Samsung TV rejected installation:\n$lastErrorMsg")
                }

                val app = findInstalledMoonlight(sdb, installIds)
                    ?: throw InstallerException("Install command finished, but Moonlight was not found in vd_applist.")
                val ver = app["app_version"].orEmpty()
                onLog("Successfully installed Moonlight ${if (ver.isNotEmpty()) "v$ver" else ""} on the TV!")
            } finally {
                signedFile.delete()
            }
        } finally {
            sdb.close()
        }
    }

    suspend fun launch(tvIp: String, onLog: (String) -> Unit) = withContext(Dispatchers.IO) {
        onLog("Connecting to Samsung TV at $tvIp:${SdbClient.SDB_PORT}...")
        val sdb = SdbClient.connect(tvIp)
        try {
            val app = findInstalledMoonlight(sdb)
            val appId = app?.get("app_id") ?: app?.get("app_tizen_id") ?: KNOWN_IDS.first()
            onLog("Launching $appId...")
            val out = sdb.shell("0 was_execute $appId", timeoutMs = 10_000L)
            if (out.contains("failed", ignoreCase = true) || out.contains("error", ignoreCase = true)) {
                throw InstallerException("Launch failed: ${out.trim()}")
            }
            onLog("Launch command sent: ${out.trim().ifEmpty { "OK" }}")
        } finally {
            sdb.close()
        }
    }

    suspend fun uninstall(tvIp: String, onLog: (String) -> Unit) = withContext(Dispatchers.IO) {
        onLog("Connecting to Samsung TV at $tvIp:${SdbClient.SDB_PORT}...")
        val sdb = SdbClient.connect(tvIp)
        try {
            val app = findInstalledMoonlight(sdb)
                ?: throw InstallerException("Moonlight is not installed on this TV.")
            val ids = listOfNotNull(
                app["app_package_id"],
                app["package_id"],
                app["app_id"],
                app["app_tizen_id"]
            ).plus(KNOWN_IDS).map { it.trim() }.filter { it.isNotEmpty() }.distinct()

            for (id in ids) {
                onLog("Uninstalling $id...")
                val out = sdb.shell(
                    command = "0 vd_appuninstall $id",
                    timeoutMs = 60_000L,
                    completeRegex = UNINSTALL_COMPLETE
                )
                if (out.isNotBlank()) onLog(out.trim())
                if (findInstalledMoonlight(sdb) == null) {
                    onLog("Moonlight uninstalled successfully.")
                    return@withContext
                }
            }
            throw InstallerException("TV did not remove Moonlight. You can also remove it from the TV Apps menu.")
        } finally {
            sdb.close()
        }
    }

    private suspend fun readDuid(sdb: SdbClient): String {
        val out = sdb.shell("0 getduid", timeoutMs = 10_000L)
        return out.lines()
            .map { it.trim() }
            .firstOrNull { DUID_REGEX.matches(it) }
            ?: throw InstallerException("Unable to read Samsung TV DUID. Output: ${out.trim()}")
    }

    private suspend fun readCapabilities(sdb: SdbClient): Map<String, String> {
        val out = try {
            sdb.shell("0 capability", timeoutMs = 10_000L)
        } catch (_: Exception) {
            return emptyMap()
        }
        val map = LinkedHashMap<String, String>()
        for (line in out.lines()) {
            val idx = line.indexOf(':')
            if (idx > 0) {
                map[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
            }
        }
        return map
    }

    private suspend fun findInstalledMoonlight(
        sdb: SdbClient,
        extraIds: List<String> = emptyList()
    ): Map<String, String>? {
        val targets = (KNOWN_IDS + extraIds).map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val out = sdb.shell("0 vd_applist", timeoutMs = 20_000L)
        val blocks = out.split("---------------------------------------------------------------------------------------------")
        for (block in blocks) {
            val entry = LinkedHashMap<String, String>()
            for (line in block.replace("\r", "").lines()) {
                val idx = line.indexOf('=')
                if (idx > 0) {
                    entry[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
                }
            }
            if (entry.isEmpty()) continue
            val candidates = listOf(
                entry["app_id"],
                entry["app_tizen_id"],
                entry["app_package_id"],
                entry["package_id"]
            ).mapNotNull { it?.trim() }
            if (candidates.any { it in targets }) return entry
        }
        return null
    }

    private fun compareVersions(a: String, b: String): Int {
        val pa = a.split('.').map { it.toIntOrNull() ?: 0 }
        val pb = b.split('.').map { it.toIntOrNull() ?: 0 }
        val max = maxOf(pa.size, pb.size)
        for (i in 0 until max) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }
}
