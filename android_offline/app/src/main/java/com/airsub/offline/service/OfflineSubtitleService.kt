package com.airsub.offline.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.airsub.offline.MainActivity
import com.airsub.offline.PrefsManager
import com.airsub.offline.SubtitleMode
import com.airsub.offline.audio.AudioCaptureManager
import com.airsub.offline.engine.ModelStorageManager
import com.airsub.offline.engine.NativeAirSub
import com.airsub.offline.overlay.SubtitleOverlayView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject

data class OfflineServiceState(
    val running: Boolean = false,
    val engineReady: Boolean = false,
    val statusText: String = "未运行",
    val mode: SubtitleMode = SubtitleMode.BILINGUAL,
    val unlocked: Boolean = false,
    val audioSource: String = "",
    val hasAudioSignal: Boolean = false,
    val lastAsrMs: Int = 0,
    val lastTranslateMs: Int = 0,
    val lastTokensPerSec: Float = 0f,
    val activeThreads: Int = 6,
    val thermalLevel: Int = 0,
    val activeBackend: String = ""
)

/**
 * 「浮影字幕·离线版」前台服务：
 * - 严格遵循 Android 14/15/16 MediaProjection 启动顺序与 onStop() 回收契约
 * - 桥接机身 ThermalStatus 温控动态调核与 onTrimMemory KV 缓存防 OOM
 * - 适配一加 13 横竖屏切换自动重算悬浮窗底部安全位置
 */
class OfflineSubtitleService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var prefs: PrefsManager
    private lateinit var models: ModelStorageManager
    private lateinit var windowManager: WindowManager
    private lateinit var powerManager: PowerManager

    private var overlayView: SubtitleOverlayView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var mediaProjection: MediaProjection? = null
    private var audioCapture: AudioCaptureManager? = null
    private var nativeHandle: Long = 0L
    private var isUnlocked: Boolean = false
    private var currentUseMic: Boolean = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped by system")
            stopSelfCleanly()
        }
    }

    private val thermalListener = PowerManager.OnThermalStatusChangedListener { status ->
        val h = nativeHandle
        if (h != 0L) {
            NativeAirSub.nativeSetThermalLevel(h, status)
        }
        mainHandler.post {
            _state.value = _state.value.copy(thermalLevel = status)
        }
    }

    private val nativeCallback = object : NativeAirSub.Callback {
        override fun onEngineEventJson(json: String) {
            mainHandler.post { handleRustEvent(json) }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = PrefsManager(this)
        models = ModelStorageManager(this)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_STOP -> stopSelfCleanly()
            ACTION_CYCLE_MODE -> handleCycleMode()
            ACTION_TOGGLE_LOCK -> setOverlayUnlocked(!isUnlocked)
            ACTION_SWITCH_MIC -> handleSwitchToMic()
            ACTION_UPDATE_STYLE -> applyStyleFromPrefs()
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val p = overlayParams ?: return
        val v = overlayView ?: return
        val maxSafeY = (resources.displayMetrics.heightPixels - 140).coerceAtLeast(24)
        p.y = prefs.bottomOffsetPx.coerceIn(20, maxSafeY)
        try {
            windowManager.updateViewLayout(v, p)
        } catch (_: Exception) {
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val h = nativeHandle
        if (h != 0L && NativeAirSub.isNativeLoaded) {
            NativeAirSub.nativeOnTrimMemory(h, level)
        }
    }

    private fun handleStart(intent: Intent) {
        if (!Settings.canDrawOverlays(this)) {
            Log.e(TAG, "缺少悬浮窗权限，拒绝启动")
            stopSelf()
            return
        }
        if (!NativeAirSub.isNativeLoaded) {
            Log.e(TAG, "原生 Rust 库加载失败: ${NativeAirSub.loadError}")
            stopSelf()
            return
        }

        val useMic = intent.getBooleanExtra(EXTRA_USE_MIC, prefs.useMicFallback)
        currentUseMic = useMic
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        @Suppress("DEPRECATION")
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        // Android 14/15/16 严格合规顺序：必须先以匹配类型 startForeground()，再获取 MediaProjection
        val fgType = if (!useMic && resultData != null) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            0
        }

        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, fgType)
        } else {
            startForeground(NOTIF_ID, notification)
        }

        attachOverlayIfNeeded()
        applyStyleFromPrefs()
        overlayView?.showStatusHint("正在加载端侧模型...", "SenseVoiceSmall + Sakura-7B", 12000L)

        if (!useMic && resultCode == Activity.RESULT_OK && resultData != null) {
            val mpMgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = mpMgr.getMediaProjection(resultCode, resultData)
            if (mp != null) {
                mp.registerCallback(projectionCallback, mainHandler)
                mediaProjection = mp
            }
        }

        try {
            powerManager.addThermalStatusListener(thermalListener)
        } catch (_: Exception) {
        }

        _state.value = _state.value.copy(
            running = true,
            engineReady = false,
            statusText = "正在加载 Sakura-7B 离线模型...",
            mode = prefs.subtitleMode,
            unlocked = isUnlocked,
            activeThreads = prefs.sakuraThreads
        )
        updateNotification()

        // 异步初始化 Rust 原生推理引擎，避免阻塞主线程 ANR
        val configJson = buildEngineConfigJson()
        serviceScope.launch(Dispatchers.IO) {
            destroyNativeEngine()
            val h = NativeAirSub.nativeCreate(nativeCallback)
            nativeHandle = h
            val ok = if (h != 0L) NativeAirSub.nativeStart(h, configJson) else false
            mainHandler.post {
                if (!ok) {
                    overlayView?.showStatusHint("离线引擎启动失败", "请返回首页检查模型完整性", 6000L)
                    _state.value = _state.value.copy(engineReady = false, statusText = "模型加载失败")
                    updateNotification()
                } else {
                    startAudioCapture(useMic)
                }
            }
        }
    }

    private fun buildEngineConfigJson(): String {
        models.ensureBundledVadExtracted()
        val sakuraFile = models.resolveActiveSakuraFile(prefs.sakuraModelPath)
        val audio = JSONObject().apply {
            put("sample_rate", 16000)
            put("enable_highpass", true)
            put("highpass_cutoff_hz", 80.0)
            put("enable_agc", true)
            put("target_rms", 0.08)
            put("vad_threshold", 0.58)
            put("speech_pad_ms", 180)
            put("min_speech_duration_ms", 450)
            put("min_silence_duration_ms", 260)
            put("max_speech_duration_s", 4.5)
            put("scene_reset_silence_s", 30.0)
        }
        val sakura = JSONObject().apply {
            put("model_path", sakuraFile.absolutePath)
            put("n_ctx", 1024)
            put("n_threads", prefs.sakuraThreads)
            put("max_tokens", 128)
            put("temperature", 0.1)
            put("context_turns", prefs.contextTurns)
            put("enable_kv_q8", true)
            put("enable_flash_attn", true)
            put("n_gpu_layers", if (prefs.enableVulkanGpu) 99 else 0)
            put("enable_stream_tokens", prefs.enableStreamTokens)
        }
        return JSONObject().apply {
            put("sensevoice_model_path", models.senseVoiceModelFile.absolutePath)
            put("sensevoice_tokens_path", models.senseVoiceTokensFile.absolutePath)
            put("silero_vad_model_path", models.sileroVadFile.absolutePath)
            put("asr_language", "ja")
            put("asr_threads", 4)
            put("mode", prefs.subtitleMode.wireValue)
            put("audio", audio)
            put("sakura", sakura)
        }.toString()
    }

    private fun startAudioCapture(useMic: Boolean) {
        audioCapture?.stop()
        audioCapture = AudioCaptureManager(
            context = this,
            scope = serviceScope,
            onPcmFrame = { bytes, len, mediaActive ->
                val h = nativeHandle
                if (h != 0L) {
                    NativeAirSub.nativeFeedPcm(h, bytes, len, mediaActive)
                }
            },
            onAudioStatus = { hasSignal, sourceLabel ->
                mainHandler.post {
                    _state.value = _state.value.copy(
                        audioSource = sourceLabel,
                        hasAudioSignal = hasSignal
                    )
                }
            }
        )
        try {
            audioCapture?.start(mediaProjection, useMic)
        } catch (e: Exception) {
            Log.e(TAG, "音频采集启动失败", e)
            overlayView?.showStatusHint("音频采集启动失败", e.message ?: "", 6000L)
        }
    }

    private fun handleSwitchToMic() {
        currentUseMic = true
        prefs.useMicFallback = true
        startAudioCapture(useMic = true)
        overlayView?.showStatusHint("已切换：麦克风外放收音", "适用于禁止内录的受保护 App")
        updateNotification()
    }

    private fun handleRustEvent(rawJson: String) {
        try {
            val obj = JSONObject(rawJson)
            when (obj.optString("type")) {
                "engine_status" -> {
                    val ready = obj.optBoolean("ready", false)
                    val detail = obj.optString("detail", "")
                    _state.value = _state.value.copy(engineReady = ready, statusText = detail)
                    if (ready) {
                        overlayView?.showStatusHint("离线引擎就绪（点穿透中）", detail, 4500L)
                    } else if (detail.isNotBlank()) {
                        overlayView?.showStatusHint(detail, "", 10000L)
                    }
                    updateNotification()
                }
                "final_ja" -> {
                    overlayView?.onFinalJa(obj.optLong("seq_id", 0L), obj.optString("ja", ""))
                }
                "stream_zh" -> {
                    overlayView?.onStreamZh(
                        obj.optLong("seq_id", 0L),
                        obj.optString("ja", ""),
                        obj.optString("zh", "")
                    )
                }
                "final_zh" -> {
                    overlayView?.onFinalZh(
                        obj.optLong("seq_id", 0L),
                        obj.optString("ja", ""),
                        obj.optString("zh", "")
                    )
                }
                "drm_silent_warning" -> {
                    overlayView?.showStatusHint(
                        "当前应用可能禁止系统内录",
                        "可下拉通知栏点「切麦克风」外放收音",
                        6500L
                    )
                }
                "metrics" -> {
                    _state.value = _state.value.copy(
                        lastAsrMs = obj.optInt("asr_ms", 0),
                        lastTranslateMs = obj.optInt("translate_ms", 0),
                        lastTokensPerSec = obj.optDouble("tokens_per_sec", 0.0).toFloat(),
                        activeThreads = obj.optInt("active_threads", _state.value.activeThreads),
                        thermalLevel = obj.optInt("thermal_level", _state.value.thermalLevel),
                        activeBackend = obj.optString("backend", _state.value.activeBackend)
                    )
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "解析 Rust 事件失败: ${e.message}")
        }
    }

    private fun attachOverlayIfNeeded() {
        if (overlayView != null) return
        val view = SubtitleOverlayView(
            context = this,
            onDragDeltaY = { dy ->
                val p = overlayParams ?: return@SubtitleOverlayView
                val maxSafeY = (resources.displayMetrics.heightPixels - 140).coerceAtLeast(24)
                p.y = (p.y - dy).coerceIn(20, maxSafeY)
                prefs.bottomOffsetPx = p.y
                try {
                    windowManager.updateViewLayout(overlayView, p)
                } catch (_: Exception) {
                }
            },
            onRequestLock = { setOverlayUnlocked(false) }
        )

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            buildOverlayFlags(unlocked = false),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = prefs.bottomOffsetPx
        }

        overlayView = view
        overlayParams = params
        windowManager.addView(view, params)
    }

    private fun buildOverlayFlags(unlocked: Boolean): Int {
        val base = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        return if (unlocked) base else (base or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
    }

    private fun setOverlayUnlocked(unlocked: Boolean) {
        isUnlocked = unlocked
        overlayView?.setUnlocked(unlocked)
        val p = overlayParams
        val v = overlayView
        if (p != null && v != null) {
            p.flags = buildOverlayFlags(unlocked)
            try {
                windowManager.updateViewLayout(v, p)
            } catch (_: Exception) {
            }
        }
        _state.value = _state.value.copy(unlocked = unlocked)
        updateNotification()
    }

    private fun handleCycleMode() {
        val next = prefs.subtitleMode.next()
        prefs.subtitleMode = next
        applyStyleFromPrefs()
        overlayView?.showStatusHint("已切换：${next.label}")
        updateNotification()
    }

    private fun applyStyleFromPrefs() {
        overlayView?.applyStyle(
            newMode = prefs.subtitleMode,
            zhSizeSp = prefs.zhSizeSp,
            jaSizeSp = prefs.jaSizeSp,
            strokeWidthDp = prefs.strokeWidthDp
        )
        val h = nativeHandle
        if (h != 0L) {
            NativeAirSub.nativeSetMode(h, prefs.subtitleMode.wireValue)
        }
        _state.value = _state.value.copy(mode = prefs.subtitleMode)
    }

    private fun destroyNativeEngine() {
        val h = nativeHandle
        nativeHandle = 0L
        if (h != 0L && NativeAirSub.isNativeLoaded) {
            NativeAirSub.nativeFlush(h)
            NativeAirSub.nativeDestroy(h)
        }
    }

    private fun stopSelfCleanly() {
        audioCapture?.stop()
        audioCapture = null

        try {
            powerManager.removeThermalStatusListener(thermalListener)
        } catch (_: Exception) {
        }

        mediaProjection?.let {
            try {
                it.unregisterCallback(projectionCallback)
                it.stop()
            } catch (_: Exception) {
            }
        }
        mediaProjection = null

        overlayView?.let { v ->
            try {
                windowManager.removeView(v)
            } catch (_: Exception) {
            }
        }
        overlayView = null
        overlayParams = null
        isUnlocked = false

        val h = nativeHandle
        nativeHandle = 0L
        if (h != 0L && NativeAirSub.isNativeLoaded) {
            Thread {
                NativeAirSub.nativeFlush(h)
                NativeAirSub.nativeDestroy(h)
            }.start()
        }

        _state.value = OfflineServiceState(running = false, mode = prefs.subtitleMode)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            "浮影字幕·离线版服务",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "保持端侧离线 Sakura-7B 推理与透明镂空字幕运行"
            setShowBadge(false)
        }
        mgr.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val st = _state.value
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cycleModePi = serviceActionPendingIntent(ACTION_CYCLE_MODE, 1)
        val toggleLockPi = serviceActionPendingIntent(ACTION_TOGGLE_LOCK, 2)
        val stopPi = serviceActionPendingIntent(ACTION_STOP, 3)

        val lockLabel = if (isUnlocked) "锁定穿透" else "调节位置"
        val engineTag = if (st.engineReady) "Sakura-7B 就绪" else "加载中"
        val text = "模式: ${prefs.subtitleMode.label} | $engineTag | ${if (isUnlocked) "可拖动" else "点穿透中"}"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("浮影字幕·离线版运行中")
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(0, "切模式", cycleModePi)
            .addAction(0, lockLabel, toggleLockPi)
            .addAction(0, "停止", stopPi)
            .build()
    }

    private fun serviceActionPendingIntent(action: String, reqCode: Int): PendingIntent {
        val intent = Intent(this, OfflineSubtitleService::class.java).setAction(action)
        return PendingIntent.getService(
            this,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun updateNotification() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        mgr.notify(NOTIF_ID, buildNotification())
    }

    companion object {
        private const val TAG = "OfflineSubtitleService"
        private const val CHANNEL_ID = "airsub_offline_channel"
        private const val NOTIF_ID = 2001

        const val ACTION_START = "com.airsub.offline.START"
        const val ACTION_STOP = "com.airsub.offline.STOP"
        const val ACTION_CYCLE_MODE = "com.airsub.offline.CYCLE_MODE"
        const val ACTION_TOGGLE_LOCK = "com.airsub.offline.TOGGLE_LOCK"
        const val ACTION_SWITCH_MIC = "com.airsub.offline.SWITCH_MIC"
        const val ACTION_UPDATE_STYLE = "com.airsub.offline.UPDATE_STYLE"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_USE_MIC = "extra_use_mic"

        private val _state = MutableStateFlow(OfflineServiceState())
        val state: StateFlow<OfflineServiceState> = _state.asStateFlow()
    }
}
