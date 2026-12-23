package com.airsub.offline

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.airsub.offline.databinding.ActivityMainBinding
import com.airsub.offline.engine.ModelStorageManager
import com.airsub.offline.engine.NativeAirSub
import com.airsub.offline.service.OfflineSubtitleService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: PrefsManager
    private lateinit var models: ModelStorageManager
    private var pendingStartAfterPerm = false
    private var downloadJob: Job? = null

    private val overlayPermLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshPermissionUi()
        if (pendingStartAfterPerm && Settings.canDrawOverlays(this)) {
            continueStartFlow()
        }
    }

    private val runtimePermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshPermissionUi()
        if (pendingStartAfterPerm && hasRecordAudioPermission()) {
            continueStartFlow()
        }
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK && res.data != null) {
            launchOverlayService(useMic = false, resultCode = res.resultCode, resultData = res.data)
        } else {
            Toast.makeText(this, "已取消系统内录授权（也可打开下方麦克风收音兜底）", Toast.LENGTH_LONG).show()
        }
        pendingStartAfterPerm = false
    }

    private val importGgufLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            importLocalGguf(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootScroll) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        prefs = PrefsManager(this)
        models = ModelStorageManager(this)

        renderHardwareBanner()
        initUiFromPrefs()
        bindActions()
        refreshModelUi()
        observeServiceState()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionUi()
        refreshModelUi()
    }

    private fun renderHardwareBanner() {
        if (!NativeAirSub.isNativeLoaded) {
            binding.tvHardwareInfo.text = "原生 Rust 引擎未加载：${NativeAirSub.loadError}"
            binding.tvHardwareInfo.setTextColor(Color.parseColor("#F87171"))
            return
        }
        try {
            val caps = JSONObject(NativeAirSub.nativeGetDeviceCapabilitiesJson())
            val arch = caps.optString("arch", "arm64")
            val cores = caps.optInt("cpu_cores", 8)
            val ramGb = (caps.optLong("total_ram_mb", 0L) / 1024.0)
            val pageKb = caps.optInt("page_size_bytes", 4096) / 1024
            val feats = buildList {
                if (caps.optBoolean("has_fp16")) add("FP16")
                if (caps.optBoolean("has_dotprod")) add("DotProd")
                if (caps.optBoolean("has_i8mm")) add("I8MM")
            }.joinToString("+").ifBlank { "NEON" }
            binding.tvHardwareInfo.text =
                "Rust 引擎就绪 ✓ | $arch ${cores}核 ($feats) | 内存 %.1fGB | 内核页 ${pageKb}KB".format(ramGb)
            binding.tvHardwareInfo.setTextColor(Color.parseColor("#34D399"))
        } catch (e: Exception) {
            binding.tvHardwareInfo.text = "Rust 原生核心已就绪 (${e.message})"
        }
    }

    private fun initUiFromPrefs() {
        when (prefs.subtitleMode) {
            SubtitleMode.BILINGUAL -> binding.rbBilingual.isChecked = true
            SubtitleMode.ZH_ONLY -> binding.rbZhOnly.isChecked = true
            SubtitleMode.JA_ONLY -> binding.rbJaOnly.isChecked = true
        }

        binding.seekZhSize.progress = (prefs.zhSizeSp.toInt() - 14).coerceIn(0, 20)
        binding.tvZhSizeLabel.text = "中文字号：${prefs.zhSizeSp.toInt()} sp"

        binding.seekStroke.progress = (prefs.strokeWidthDp * 2f).toInt().coerceIn(0, 16)
        binding.tvStrokeLabel.text = "黑边描边粗细：${prefs.strokeWidthDp} dp"

        binding.seekThreads.progress = (prefs.sakuraThreads - 2).coerceIn(0, 6)
        binding.tvThreadsLabel.text = "Sakura-7B 推理线程：${prefs.sakuraThreads} 核（一加13推荐6）"

        binding.swVulkanGpu.isChecked = prefs.enableVulkanGpu
        binding.swStreamTokens.isChecked = prefs.enableStreamTokens
        binding.swHfMirror.isChecked = prefs.useHfMirror
        binding.swMicFallback.isChecked = prefs.useMicFallback
    }

    private fun bindActions() {
        binding.btnGrantOverlay.setOnClickListener { openOverlayPermissionSettings() }
        binding.btnGrantAudio.setOnClickListener { requestAudioAndNotifPermissions() }
        binding.btnBatteryOpt.setOnClickListener { requestIgnoreBatteryOptimizations() }

        binding.btnDownloadAll.setOnClickListener { startModelDownload(includeSakura = true) }
        binding.btnDownloadAsrOnly.setOnClickListener { startModelDownload(includeSakura = false) }
        binding.btnImportSakura.setOnClickListener {
            importGgufLauncher.launch(arrayOf("*/*"))
        }

        binding.rgMode.setOnCheckedChangeListener { _, checkedId ->
            prefs.subtitleMode = when (checkedId) {
                R.id.rbZhOnly -> SubtitleMode.ZH_ONLY
                R.id.rbJaOnly -> SubtitleMode.JA_ONLY
                else -> SubtitleMode.BILINGUAL
            }
            notifyStyleUpdateIfRunning()
        }

        binding.seekZhSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val zhSp = 14f + progress
                prefs.zhSizeSp = zhSp
                prefs.jaSizeSp = (zhSp * 0.74f).coerceAtLeast(12f)
                binding.tvZhSizeLabel.text = "中文字号：${zhSp.toInt()} sp"
                notifyStyleUpdateIfRunning()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        binding.seekStroke.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val dp = progress / 2f
                prefs.strokeWidthDp = dp
                binding.tvStrokeLabel.text = "黑边描边粗细：$dp dp"
                notifyStyleUpdateIfRunning()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        binding.seekThreads.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val t = 2 + progress
                prefs.sakuraThreads = t
                binding.tvThreadsLabel.text = "Sakura-7B 推理线程：$t 核（一加13推荐6）"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        binding.swVulkanGpu.setOnCheckedChangeListener { _, checked ->
            prefs.enableVulkanGpu = checked
        }
        binding.swStreamTokens.setOnCheckedChangeListener { _, checked ->
            prefs.enableStreamTokens = checked
        }
        binding.swHfMirror.setOnCheckedChangeListener { _, checked ->
            prefs.useHfMirror = checked
        }
        binding.swMicFallback.setOnCheckedChangeListener { _, checked ->
            prefs.useMicFallback = checked
        }

        binding.btnStart.setOnClickListener {
            val readiness = models.inspectReadiness(prefs.sakuraModelPath)
            if (!readiness.allReady) {
                Toast.makeText(this, "请先下载或导入完整模型（SenseVoiceSmall + Sakura-7B）", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            pendingStartAfterPerm = true
            continueStartFlow()
        }

        binding.btnStop.setOnClickListener {
            val intent = Intent(this, OfflineSubtitleService::class.java)
                .setAction(OfflineSubtitleService.ACTION_STOP)
            startService(intent)
        }
    }

    private fun refreshModelUi() {
        val r = models.inspectReadiness(prefs.sakuraModelPath)
        val vadMark = if (r.sileroVadOk) "✓" else "缺失"
        val asrMark = if (r.senseVoiceOk) "✓" else "缺失"
        binding.tvAsrModelState.text = "语音前端：Silero VAD ($vadMark) · SenseVoiceSmall ($asrMark)"
        binding.tvAsrModelState.setTextColor(
            Color.parseColor(if (r.sileroVadOk && r.senseVoiceOk) "#10B981" else "#F59E0B")
        )

        binding.tvSakuraModelState.text = if (r.sakuraOk) {
            "翻译模型：${r.sakuraFileName}\n${r.sakuraDetail}"
        } else {
            "翻译模型（仅 Sakura-7B）：未就绪\n${r.sakuraDetail}"
        }
        binding.tvSakuraModelState.setTextColor(
            Color.parseColor(if (r.sakuraOk) "#10B981" else "#F59E0B")
        )
    }

    private fun startModelDownload(includeSakura: Boolean) {
        if (downloadJob?.isActive == true) {
            downloadJob?.cancel()
            binding.btnDownloadAll.text = "一键下载全套模型 (~4.3GB)"
            binding.progressDownload.visibility = View.GONE
            binding.tvDownloadProgress.text = "已暂停下载（再次点击将自动断点续传）"
            return
        }

        binding.progressDownload.visibility = View.VISIBLE
        binding.progressDownload.isIndeterminate = true
        binding.progressDownload.progress = 0
        binding.btnDownloadAll.text = "暂停下载"
        binding.tvDownloadProgress.setTextColor(Color.parseColor("#60A5FA"))
        binding.tvDownloadProgress.text = "正在连接模型源..."

        downloadJob = lifecycleScope.launch {
            try {
                models.downloadMissingModels(
                    useMirror = prefs.useHfMirror,
                    includeSakura = includeSakura
                ) { stage, done, total ->
                    runOnUiThread {
                        val doneMb = done / (1024.0 * 1024.0)
                        if (total > 0) {
                            val totalMb = total / (1024.0 * 1024.0)
                            val pct = ((done * 100L) / total).toInt().coerceIn(0, 100)
                            binding.progressDownload.isIndeterminate = false
                            binding.progressDownload.progress = pct
                            binding.tvDownloadProgress.setTextColor(Color.parseColor("#60A5FA"))
                            binding.tvDownloadProgress.text =
                                "$stage: %.1f / %.1f MB ($pct%%)".format(doneMb, totalMb)
                        } else {
                            binding.progressDownload.isIndeterminate = true
                            binding.tvDownloadProgress.setTextColor(Color.parseColor("#60A5FA"))
                            binding.tvDownloadProgress.text = if (done > 0L) {
                                "$stage: %.1f MB".format(doneMb)
                            } else {
                                "$stage..."
                            }
                        }
                    }
                }
                binding.tvDownloadProgress.setTextColor(Color.parseColor("#10B981"))
                binding.tvDownloadProgress.text = "模型下载并校验完成 ✓"
                binding.progressDownload.visibility = View.GONE
                binding.btnDownloadAll.text = "一键下载全套模型 (~4.3GB)"
                refreshModelUi()
                Toast.makeText(this@MainActivity, "全部模型下载完成，可以启动离线字幕了！", Toast.LENGTH_LONG).show()
            } catch (_: CancellationException) {
                binding.tvDownloadProgress.setTextColor(Color.parseColor("#F59E0B"))
                binding.tvDownloadProgress.text = "已暂停下载（支持断点续传）"
            } catch (e: Exception) {
                binding.progressDownload.visibility = View.GONE
                binding.btnDownloadAll.text = "一键下载全套模型 (~4.3GB)"
                val msg = "下载失败：${e.javaClass.simpleName}: ${e.message}"
                binding.tvDownloadProgress.setTextColor(Color.parseColor("#F87171"))
                binding.tvDownloadProgress.text = msg
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun importLocalGguf(uri: Uri) {
        binding.progressDownload.visibility = View.VISIBLE
        binding.progressDownload.isIndeterminate = false
        binding.tvDownloadProgress.text = "正在导入本地 Sakura-7B 模型..."
        lifecycleScope.launch {
            try {
                val imported = models.importLocalSakuraGguf(uri) { copiedMb, totalMb ->
                    runOnUiThread {
                        if (totalMb > 0) {
                            val pct = ((copiedMb * 100L) / totalMb).toInt().coerceIn(0, 100)
                            binding.progressDownload.progress = pct
                            binding.tvDownloadProgress.text = "正在导入：$copiedMb / $totalMb MB ($pct%)"
                        } else {
                            binding.tvDownloadProgress.text = "正在导入：$copiedMb MB"
                        }
                    }
                }
                prefs.sakuraModelPath = imported.absolutePath
                binding.progressDownload.visibility = View.GONE
                binding.tvDownloadProgress.text = "导入完成：${imported.name}"
                refreshModelUi()
            } catch (e: Exception) {
                binding.progressDownload.visibility = View.GONE
                binding.tvDownloadProgress.text = "导入失败：${e.message}"
            }
        }
    }

    private fun refreshPermissionUi() {
        val overlayOk = Settings.canDrawOverlays(this)
        binding.tvOverlayPerm.text = if (overlayOk) "悬浮窗权限：已开启 ✓" else "悬浮窗权限：未开启（免 Root 必需）"
        binding.tvOverlayPerm.setTextColor(Color.parseColor(if (overlayOk) "#10B981" else "#F59E0B"))
        binding.btnGrantOverlay.text = if (overlayOk) "已开启" else "去开启"

        val audioOk = hasRecordAudioPermission()
        binding.tvAudioPerm.text = if (audioOk) "音频采集权限：已授权 ✓" else "音频采集权限：未授权（系统内录必需）"
        binding.tvAudioPerm.setTextColor(Color.parseColor(if (audioOk) "#10B981" else "#F59E0B"))
        binding.btnGrantAudio.text = if (audioOk) "已授权" else "去授权"

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val batteryOk = pm.isIgnoringBatteryOptimizations(packageName)
        binding.tvBatteryPerm.text = if (batteryOk) "后台防杀：已加白 ✓" else "后台防杀：建议开启（防 ColorOS 杀后台）"
        binding.tvBatteryPerm.setTextColor(Color.parseColor(if (batteryOk) "#10B981" else "#94A3B8"))
    }

    private fun hasRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun openOverlayPermissionSettings() {
        Toast.makeText(this, "请找到「浮影字幕·离线版」并打开「显示在其他应用的上层」", Toast.LENGTH_LONG).show()
        overlayPermLauncher.launch(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
        )
    }

    private fun requestAudioAndNotifPermissions() {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        runtimePermLauncher.launch(perms.toTypedArray())
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            )
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun continueStartFlow() {
        if (!Settings.canDrawOverlays(this)) {
            openOverlayPermissionSettings()
            return
        }
        if (!hasRecordAudioPermission()) {
            requestAudioAndNotifPermissions()
            return
        }
        if (prefs.useMicFallback) {
            pendingStartAfterPerm = false
            launchOverlayService(useMic = true, resultCode = Activity.RESULT_CANCELED, resultData = null)
        } else {
            val mpMgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            Toast.makeText(this, "请在弹窗中选择「整个屏幕」并点击立即开始（全本地离线推理）", Toast.LENGTH_LONG).show()
            projectionLauncher.launch(mpMgr.createScreenCaptureIntent())
        }
    }

    private fun launchOverlayService(useMic: Boolean, resultCode: Int, resultData: Intent?) {
        val intent = Intent(this, OfflineSubtitleService::class.java).apply {
            action = OfflineSubtitleService.ACTION_START
            putExtra(OfflineSubtitleService.EXTRA_USE_MIC, useMic)
            putExtra(OfflineSubtitleService.EXTRA_RESULT_CODE, resultCode)
            if (resultData != null) {
                putExtra(OfflineSubtitleService.EXTRA_RESULT_DATA, resultData)
            }
        }
        ContextCompat.startForegroundService(this, intent)
        moveTaskToBack(true)
    }

    private fun notifyStyleUpdateIfRunning() {
        if (!OfflineSubtitleService.state.value.running) return
        startService(
            Intent(this, OfflineSubtitleService::class.java)
                .setAction(OfflineSubtitleService.ACTION_UPDATE_STYLE)
        )
    }

    private fun observeServiceState() {
        lifecycleScope.launch {
            OfflineSubtitleService.state.collectLatest { st ->
                binding.tvRuntimeState.text = if (st.running) {
                    val sig = if (st.hasAudioSignal) "有声" else "静音"
                    val perf = if (st.lastTranslateMs > 0) {
                        val b = if (st.activeBackend.isNotBlank()) "${st.activeBackend} | " else ""
                        "${b}ASR ${st.lastAsrMs}ms · 译 ${st.lastTranslateMs}ms (%.1f tok/s)".format(st.lastTokensPerSec)
                    } else {
                        st.statusText
                    }
                    "运行中 | ${st.audioSource} ($sig) | ${st.activeThreads}核 | $perf"
                } else {
                    "当前状态：未运行（全本地离线，无需连接电脑）"
                }
            }
        }
    }
}
