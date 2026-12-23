package com.moonlight.tizen.installer

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

class MainActivity : AppCompatActivity() {

    private lateinit var tvPhoneIpHint: TextView
    private lateinit var etTvIp: TextInputEditText
    private lateinit var tvConnectionInfo: TextView
    private lateinit var spinnerRelease: Spinner
    private lateinit var spinnerAsset: Spinner
    private lateinit var tvLocalWgt: TextView
    private lateinit var tvLogs: TextView
    private lateinit var scrollLogs: ScrollView

    private lateinit var btnScanTvs: MaterialButton
    private lateinit var btnCheckStatus: MaterialButton
    private lateinit var btnRefreshReleases: MaterialButton
    private lateinit var btnPickLocalWgt: MaterialButton
    private lateinit var btnInstall: MaterialButton
    private lateinit var btnLaunch: MaterialButton
    private lateinit var btnUninstall: MaterialButton

    private lateinit var installer: TizenInstaller
    private val releases = mutableListOf<MoonlightRelease>()
    private var localWgtFile: File? = null
    private var busy = false

    private val prefs by lazy { getSharedPreferences("moonlight_installer", MODE_PRIVATE) }

    private val pickWgtLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            try {
                val copied = copyUriToCache(uri)
                localWgtFile = copied
                tvLocalWgt.text = "Local: ${copied.name}"
                appendLog("Selected local WGT: ${copied.name} (${copied.length() / 1024} KB)")
            } catch (e: Exception) {
                appendLog("ERROR: Could not read selected file: ${e.message}")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        installer = TizenInstaller(applicationContext)

        tvPhoneIpHint = findViewById(R.id.tvPhoneIpHint)
        etTvIp = findViewById(R.id.etTvIp)
        tvConnectionInfo = findViewById(R.id.tvConnectionInfo)
        spinnerRelease = findViewById(R.id.spinnerRelease)
        spinnerAsset = findViewById(R.id.spinnerAsset)
        tvLocalWgt = findViewById(R.id.tvLocalWgt)
        tvLogs = findViewById(R.id.tvLogs)
        scrollLogs = findViewById(R.id.scrollLogs)

        btnScanTvs = findViewById(R.id.btnScanTvs)
        btnCheckStatus = findViewById(R.id.btnCheckStatus)
        btnRefreshReleases = findViewById(R.id.btnRefreshReleases)
        btnPickLocalWgt = findViewById(R.id.btnPickLocalWgt)
        btnInstall = findViewById(R.id.btnInstall)
        btnLaunch = findViewById(R.id.btnLaunch)
        btnUninstall = findViewById(R.id.btnUninstall)

        val savedIp = prefs.getString("last_tv_ip", "").orEmpty()
        if (savedIp.isNotEmpty()) etTvIp.setText(savedIp)

        updatePhoneIpBanner()
        setupListeners()
        loadReleases()
    }

    private fun updatePhoneIpBanner() {
        val ips = TvDiscovery.localIpv4Addresses()
        tvPhoneIpHint.text = if (ips.isEmpty()) {
            "Phone IP: not on Wi-Fi"
        } else {
            "Phone IP (use as Host PC IP on TV): ${ips.joinToString(", ")}"
        }
    }

    private fun setupListeners() {
        findViewById<TextView>(R.id.btnClearLogs).setOnClickListener { tvLogs.text = "" }

        btnScanTvs.setOnClickListener { scanForTvs() }
        btnCheckStatus.setOnClickListener { runTvAction { ip -> installer.checkStatus(ip, ::appendLog) } }
        btnRefreshReleases.setOnClickListener { loadReleases() }
        btnPickLocalWgt.setOnClickListener {
            if (localWgtFile != null) {
                localWgtFile = null
                tvLocalWgt.text = "Using GitHub release"
                btnPickLocalWgt.text = "Pick Local .wgt"
            } else {
                pickWgtLauncher.launch(arrayOf("*/*"))
            }
        }
        btnInstall.setOnClickListener { startInstall() }
        btnLaunch.setOnClickListener { runTvAction { ip -> installer.launch(ip, ::appendLog) } }
        btnUninstall.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Uninstall Moonlight")
                .setMessage("Remove Moonlight from the Samsung TV?")
                .setPositiveButton("Uninstall") { _, _ ->
                    runTvAction { ip -> installer.uninstall(ip, ::appendLog) }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        spinnerRelease.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                updateAssetSpinner(pos)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun loadReleases() {
        lifecycleScope.launch {
            appendLog("Fetching releases from ${MoonlightReleaseClient.GITHUB_REPO}...")
            try {
                val list = MoonlightReleaseClient.fetchReleases()
                releases.clear()
                releases.addAll(list)
                val labels = list.map { r ->
                    if (r.prerelease) "${r.tagName} (pre-release)" else r.tagName
                }
                spinnerRelease.adapter = ArrayAdapter(
                    this@MainActivity,
                    android.R.layout.simple_spinner_dropdown_item,
                    labels
                )
                updateAssetSpinner(0)
                appendLog("Loaded ${list.size} release(s).")
            } catch (e: Exception) {
                appendLog("ERROR: ${e.message}")
            }
        }
    }

    private fun updateAssetSpinner(releaseIndex: Int) {
        val assets = releases.getOrNull(releaseIndex)?.assets.orEmpty()
        val labels = assets.map { "${it.name} (${it.sizeBytes / 1024} KB)" }
        spinnerAsset.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            labels
        )
    }

    private fun scanForTvs() {
        if (busy) return
        setBusy(true)
        updatePhoneIpBanner()
        lifecycleScope.launch {
            appendLog("Scanning local network for Samsung TVs...")
            try {
                val tvs = TvDiscovery.discoverSamsungTvs(this@MainActivity)
                if (tvs.isEmpty()) {
                    appendLog("No Samsung TVs responded to SSDP. You can still enter the TV IP manually.")
                } else if (tvs.size == 1) {
                    val tv = tvs.first()
                    selectTv(tv)
                } else {
                    val items = tvs.map { tv ->
                        val devState = if (tv.developerMode) "DevMode ON (Host: ${tv.developerIp})" else "DevMode OFF"
                        "${tv.name} (${tv.model})\n${tv.ip} · $devState"
                    }.toTypedArray()
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Select Samsung TV")
                        .setItems(items) { _, which -> selectTv(tvs[which]) }
                        .show()
                }
            } catch (e: Exception) {
                appendLog("Scan error: ${e.message}")
            } finally {
                setBusy(false)
            }
        }
    }

    private fun selectTv(tv: DiscoveredTv) {
        etTvIp.setText(tv.ip)
        prefs.edit().putString("last_tv_ip", tv.ip).apply()
        val devMsg = if (tv.developerMode) "DevMode ON (Host PC IP: ${tv.developerIp})" else "DevMode OFF"
        tvConnectionInfo.text = "${tv.name} (${tv.model}) · $devMsg"
        appendLog("Selected TV: ${tv.name} (${tv.ip}) · $devMsg")
    }

    private fun startInstall() {
        val ip = requireTvIp() ?: return
        if (busy) return
        setBusy(true)
        lifecycleScope.launch {
            var downloadedTmp: File? = null
            try {
                val wgtToInstall = localWgtFile ?: run {
                    val relIdx = spinnerRelease.selectedItemPosition
                    val assetIdx = spinnerAsset.selectedItemPosition
                    val release = releases.getOrNull(relIdx)
                        ?: throw InstallerException("No GitHub release selected. Wait for releases to load or pick a local .wgt.")
                    val asset = release.assets.getOrNull(assetIdx)
                        ?: throw InstallerException("No .wgt asset selected.")
                    appendLog("Downloading ${asset.name} (${release.tagName})...")
                    val tmp = File(cacheDir, asset.name)
                    downloadedTmp = tmp
                    var lastPct = -1
                    HttpClient.downloadFile(asset.downloadUrl, tmp, onProgress = { dl, total ->
                        val pct = if (total > 0) ((dl * 100) / total).toInt() else -1
                        if (pct >= 0 && (pct >= lastPct + 25 || pct == 100)) {
                            lastPct = pct
                            appendLog("Download progress: $pct%")
                        }
                    })
                }

                installer.installWgt(
                    tvIp = ip,
                    wgtFile = wgtToInstall,
                    onLog = ::appendLog,
                    requestAuth = ::authenticateSamsung
                )
            } catch (e: Exception) {
                appendLog("ERROR: ${e.message}")
            } finally {
                downloadedTmp?.delete()
                setBusy(false)
            }
        }
    }

    private suspend fun authenticateSamsung(): SamsungAuthInfo {
        val server = SamsungAuthServer()
        return server.waitForCallback {
            runOnUiThread {
                val intent = CustomTabsIntent.Builder().build()
                intent.launchUrl(this@MainActivity, Uri.parse(SamsungAuthServer.AUTH_URL))
            }
        }
    }

    private fun runTvAction(block: suspend (String) -> Unit) {
        val ip = requireTvIp() ?: return
        if (busy) return
        setBusy(true)
        lifecycleScope.launch {
            try {
                block(ip)
            } catch (e: Exception) {
                appendLog("ERROR: ${e.message}")
            } finally {
                setBusy(false)
            }
        }
    }

    private fun requireTvIp(): String? {
        val ip = etTvIp.text?.toString()?.trim().orEmpty()
        if (ip.isEmpty()) {
            appendLog("ERROR: Please enter or scan for your Samsung TV IP address.")
            return null
        }
        prefs.edit().putString("last_tv_ip", ip).apply()
        return ip
    }

    private suspend fun copyUriToCache(uri: Uri): File = withContext(Dispatchers.IO) {
        var name = "local-moonlight.wgt"
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) {
                name = cursor.getString(idx) ?: name
            }
        }
        val dest = File(cacheDir, name)
        contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(dest).use { output -> input.copyTo(output) }
        } ?: throw InstallerException("Unable to open selected file.")
        dest
    }

    private fun setBusy(value: Boolean) {
        busy = value
        btnScanTvs.isEnabled = !value
        btnCheckStatus.isEnabled = !value
        btnInstall.isEnabled = !value
        btnLaunch.isEnabled = !value
        btnUninstall.isEnabled = !value
        btnPickLocalWgt.isEnabled = !value
    }

    private fun appendLog(msg: String) {
        runOnUiThread {
            if (tvLogs.text.isNotEmpty()) tvLogs.append("\n")
            tvLogs.append(msg)
            scrollLogs.post { scrollLogs.fullScroll(View.FOCUS_DOWN) }
        }
    }
}
