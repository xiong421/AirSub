package com.localasr.subtitle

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
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.localasr.subtitle.databinding.ActivityMainBinding
import com.localasr.subtitle.service.SubtitleOverlayService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: PrefsManager
    private var pendingStartAfterPerm = false

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .build()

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = PrefsManager(this)

        initUiFromPrefs()
        bindActions()
        observeServiceState()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionUi()
    }

    private fun initUiFromPrefs() {
        binding.etHost.setText(prefs.serverHost)
        binding.etPort.setText(prefs.serverPort.toString())

        when (prefs.subtitleMode) {
            SubtitleMode.BILINGUAL -> binding.rbBilingual.isChecked = true
            SubtitleMode.ZH_ONLY -> binding.rbZhOnly.isChecked = true
            SubtitleMode.JA_ONLY -> binding.rbJaOnly.isChecked = true
        }

        val zhProgress = (prefs.zhSizeSp.toInt() - 14).coerceIn(0, 20)
        binding.seekZhSize.progress = zhProgress
        binding.tvZhSizeLabel.text = "中文字号：${prefs.zhSizeSp.toInt()} sp"

        val strokeProgress = (prefs.strokeWidthDp * 2f).toInt().coerceIn(0, 16)
        binding.seekStroke.progress = strokeProgress
        binding.tvStrokeLabel.text = "黑边描边粗细：${prefs.strokeWidthDp} dp"

        binding.swPartial.isChecked = prefs.enablePartial
        binding.swMicFallback.isChecked = prefs.useMicFallback
    }

    private fun bindActions() {
        binding.btnGrantOverlay.setOnClickListener { openOverlayPermissionSettings() }
        binding.btnGrantAudio.setOnClickListener { requestAudioAndNotifPermissions() }
        binding.btnBatteryOpt.setOnClickListener { requestIgnoreBatteryOptimizations() }
        binding.btnPingServer.setOnClickListener { saveServerInputs(); pingServer() }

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

        binding.swPartial.setOnCheckedChangeListener { _, checked ->
            prefs.enablePartial = checked
            notifyStyleUpdateIfRunning()
        }

        binding.swMicFallback.setOnCheckedChangeListener { _, checked ->
            prefs.useMicFallback = checked
        }

        binding.btnStart.setOnClickListener {
            saveServerInputs()
            pendingStartAfterPerm = true
            continueStartFlow()
        }

        binding.btnStop.setOnClickListener {
            val intent = Intent(this, SubtitleOverlayService::class.java)
                .setAction(SubtitleOverlayService.ACTION_STOP)
            startService(intent)
        }
    }

    private fun saveServerInputs() {
        val host = binding.etHost.text.toString().trim()
        if (host.isNotEmpty()) prefs.serverHost = host
        val port = binding.etPort.text.toString().trim().toIntOrNull()
        if (port != null && port in 1..65535) prefs.serverPort = port
    }

    private fun refreshPermissionUi() {
        val overlayOk = Settings.canDrawOverlays(this)
        binding.tvOverlayPerm.text = if (overlayOk) "悬浮窗权限：已开启 ✓" else "悬浮窗权限：未开启（免 Root 必需）"
        binding.tvOverlayPerm.setTextColor(Color.parseColor(if (overlayOk) "#10B981" else "#F59E0B"))
        binding.btnGrantOverlay.text = if (overlayOk) "已开启" else "去开启悬浮窗"

        val audioOk = hasRecordAudioPermission()
        binding.tvAudioPerm.text = if (audioOk) "音频采集权限：已授权 ✓" else "音频采集权限：未授权（系统内录必需）"
        binding.tvAudioPerm.setTextColor(Color.parseColor(if (audioOk) "#10B981" else "#F59E0B"))
        binding.btnGrantAudio.text = if (audioOk) "已授权" else "去授权"

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val batteryOk = pm.isIgnoringBatteryOptimizations(packageName)
        binding.tvBatteryPerm.text = if (batteryOk) "后台防杀：已加入白名单 ✓" else "后台防杀：未加白（国产机型建议开启）"
        binding.tvBatteryPerm.setTextColor(Color.parseColor(if (batteryOk) "#10B981" else "#94A3B8"))
    }

    private fun hasRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun openOverlayPermissionSettings() {
        Toast.makeText(this, "请找到「日影实时字幕」并打开「显示在其他应用的上层」", Toast.LENGTH_LONG).show()
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        overlayPermLauncher.launch(intent)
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
            val intent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun continueStartFlow() {
        // 第 1 步：检查免 Root 悬浮窗权限
        if (!Settings.canDrawOverlays(this)) {
            openOverlayPermissionSettings()
            return
        }
        // 第 2 步：检查音频权限（及 Android 13+ 通知栏快捷控制权限）
        if (!hasRecordAudioPermission()) {
            requestAudioAndNotifPermissions()
            return
        }
        // 第 3 步：若使用免 Root 系统内录，拉起官方 MediaProjection 授权窗
        if (prefs.useMicFallback) {
            pendingStartAfterPerm = false
            launchOverlayService(useMic = true, resultCode = Activity.RESULT_CANCELED, resultData = null)
        } else {
            val mpMgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            Toast.makeText(this, "请在弹窗中点击「立即开始」以抓取电影声音（仅传给本地电脑）", Toast.LENGTH_SHORT).show()
            projectionLauncher.launch(mpMgr.createScreenCaptureIntent())
        }
    }

    private fun launchOverlayService(useMic: Boolean, resultCode: Int, resultData: Intent?) {
        val intent = Intent(this, SubtitleOverlayService::class.java).apply {
            action = SubtitleOverlayService.ACTION_START
            putExtra(SubtitleOverlayService.EXTRA_USE_MIC, useMic)
            putExtra(SubtitleOverlayService.EXTRA_RESULT_CODE, resultCode)
            if (resultData != null) {
                putExtra(SubtitleOverlayService.EXTRA_RESULT_DATA, resultData)
            }
        }
        ContextCompat.startForegroundService(this, intent)
        // 启动后自动退到后台，方便直接回到电影页面
        moveTaskToBack(true)
    }

    private fun notifyStyleUpdateIfRunning() {
        if (!SubtitleOverlayService.state.value.running) return
        val intent = Intent(this, SubtitleOverlayService::class.java)
            .setAction(SubtitleOverlayService.ACTION_UPDATE_STYLE)
        startService(intent)
    }

    private fun pingServer() {
        binding.tvServerStatus.text = "正在探测 ${prefs.healthUrl()} ..."
        binding.tvServerStatus.setTextColor(Color.parseColor("#60A5FA"))
        lifecycleScope.launch {
            val (ok, msg) = withContext(Dispatchers.IO) {
                try {
                    val req = Request.Builder().url(prefs.healthUrl()).get().build()
                    httpClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            return@withContext false to "HTTP ${resp.code}"
                        }
                        val body = resp.body?.string().orEmpty()
                        val json = JSONObject(body)
                        val asr = json.optJSONObject("asr")
                        val tr = json.optJSONObject("translator")
                        val asrInfo = "${asr?.optString("profile")} (${asr?.optString("device")}/${asr?.optString("compute_type")})"
                        val trInfo = if (tr?.optBoolean("online") == true) "翻译在线 ✓" else "翻译未启动(${tr?.optString("detail")})"
                        true to "连接成功 ✓ | ASR: $asrInfo | $trInfo"
                    }
                } catch (e: Exception) {
                    false to "无法连接：${e.message}（请确认同 Wi-Fi 且电脑放行 8765 端口）"
                }
            }
            binding.tvServerStatus.text = msg
            binding.tvServerStatus.setTextColor(Color.parseColor(if (ok) "#10B981" else "#F87171"))
        }
    }

    private fun observeServiceState() {
        lifecycleScope.launch {
            SubtitleOverlayService.state.collectLatest { st ->
                binding.tvRuntimeState.text = if (st.running) {
                    val sig = if (st.hasAudioSignal) "有声音" else "静音中"
                    val lat = if (st.lastLatencyMs > 0) "${st.lastLatencyMs}ms" else "-"
                    "运行中 | ${st.connState.label} | ${st.audioSource} ($sig) | 延迟 $lat"
                } else {
                    "当前状态：未运行"
                }
            }
        }
    }
}
