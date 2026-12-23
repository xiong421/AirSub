package com.localasr.subtitle.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.localasr.subtitle.MainActivity
import com.localasr.subtitle.PrefsManager
import com.localasr.subtitle.SubtitleMode
import com.localasr.subtitle.audio.AudioCaptureManager
import com.localasr.subtitle.model.SubtitleMessage
import com.localasr.subtitle.net.SubtitleWsClient
import com.localasr.subtitle.net.WsConnState
import com.localasr.subtitle.overlay.SubtitleOverlayView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class OverlayServiceState(
    val running: Boolean = false,
    val connState: WsConnState = WsConnState.DISCONNECTED,
    val connDetail: String = "",
    val mode: SubtitleMode = SubtitleMode.BILINGUAL,
    val unlocked: Boolean = false,
    val audioSource: String = "",
    val hasAudioSignal: Boolean = false,
    val lastLatencyMs: Int = 0
)

class SubtitleOverlayService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var prefs: PrefsManager
    private lateinit var windowManager: WindowManager

    private var overlayView: SubtitleOverlayView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var mediaProjection: MediaProjection? = null
    private var audioCapture: AudioCaptureManager? = null
    private var wsClient: SubtitleWsClient? = null
    private var isUnlocked: Boolean = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped by system")
            stopSelfCleanly()
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = PrefsManager(this)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_STOP -> stopSelfCleanly()
            ACTION_CYCLE_MODE -> handleCycleMode()
            ACTION_TOGGLE_LOCK -> handleToggleLock()
            ACTION_UPDATE_STYLE -> applyStyleFromPrefs()
        }
        return START_NOT_STICKY
    }

    private fun handleStart(intent: Intent) {
        if (!Settings.canDrawOverlays(this)) {
            Log.e(TAG, "缺少悬浮窗权限，拒绝启动")
            stopSelf()
            return
        }

        val useMic = intent.getBooleanExtra(EXTRA_USE_MIC, prefs.useMicFallback)
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        @Suppress("DEPRECATION")
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        // Android 14/15 严格要求：必须先以对应 foregroundServiceType 启动前台服务，再获取 MediaProjection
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

        if (!useMic && resultCode == Activity.RESULT_OK && resultData != null) {
            val mpMgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = mpMgr.getMediaProjection(resultCode, resultData)
            if (mp != null) {
                mp.registerCallback(projectionCallback, mainHandler)
                mediaProjection = mp
            }
        }

        wsClient?.disconnect()
        wsClient = SubtitleWsClient(
            scope = serviceScope,
            onStateChanged = { st, detail ->
                mainHandler.post {
                    _state.value = _state.value.copy(
                        running = true,
                        connState = st,
                        connDetail = detail ?: ""
                    )
                    updateNotification()
                    if (st == WsConnState.CONNECTED) {
                        overlayView?.showStatusHint("字幕服务已连接（点击穿透中）", "PC 局域网实时转写就绪")
                    } else if (st == WsConnState.DISCONNECTED && !detail.isNullOrBlank()) {
                        overlayView?.showStatusHint("正在重连 PC 服务端...", detail)
                    }
                }
            },
            onMessage = { msg -> mainHandler.post { handleServerMessage(msg) } }
        ).also {
            it.connect(prefs.wsUrl(), prefs.subtitleMode, prefs.enablePartial)
        }

        audioCapture?.stop()
        audioCapture = AudioCaptureManager(
            scope = serviceScope,
            onPcmFrame = { bytes, len -> wsClient?.sendPcm(bytes, len) },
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
            overlayView?.showStatusHint("音频采集启动失败", e.message ?: "")
        }

        _state.value = _state.value.copy(
            running = true,
            mode = prefs.subtitleMode,
            unlocked = isUnlocked
        )
        updateNotification()
    }

    private fun attachOverlayIfNeeded() {
        if (overlayView != null) return

        val view = SubtitleOverlayView(
            context = this,
            onDragDeltaY = { dy ->
                val p = overlayParams ?: return@SubtitleOverlayView
                // Gravity.BOTTOM 下，向上拖(dy < 0) 增加底部边距 y
                p.y = (p.y - dy).coerceIn(20, resources.displayMetrics.heightPixels - 160)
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
        wsClient?.sendConfig(next, prefs.enablePartial)
        overlayView?.showStatusHint("已切换：${next.label}")
        _state.value = _state.value.copy(mode = next)
        updateNotification()
    }

    private fun handleToggleLock() {
        setOverlayUnlocked(!isUnlocked)
    }

    private fun applyStyleFromPrefs() {
        overlayView?.applyStyle(
            newMode = prefs.subtitleMode,
            zhSizeSp = prefs.zhSizeSp,
            jaSizeSp = prefs.jaSizeSp,
            strokeWidthDp = prefs.strokeWidthDp
        )
        wsClient?.sendConfig(prefs.subtitleMode, prefs.enablePartial)
        _state.value = _state.value.copy(mode = prefs.subtitleMode)
    }

    private fun handleServerMessage(msg: SubtitleMessage) {
        if (msg.latencyMs > 0) {
            _state.value = _state.value.copy(lastLatencyMs = msg.latencyMs)
        }
        when (msg.type) {
            "partial" -> overlayView?.onPartial(msg.seqId, msg.ja)
            "partial_zh" -> overlayView?.onPartialZh(msg.seqId, msg.ja, msg.zh)
            "final_ja" -> overlayView?.onFinalJa(msg.seqId, msg.ja)
            "stream_zh", "final_zh" -> overlayView?.onFinalZh(msg.seqId, msg.ja, msg.zh)
        }
    }

    private fun stopSelfCleanly() {
        audioCapture?.stop()
        audioCapture = null
        wsClient?.sendFlush()
        wsClient?.disconnect()
        wsClient = null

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

        _state.value = OverlayServiceState(running = false, mode = prefs.subtitleMode)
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
            "实时透明字幕服务",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "保持免 Root 系统内录与透明悬浮字幕持续运行"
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
        val text = "模式: ${prefs.subtitleMode.label} | ${st.connState.label} | ${if (isUnlocked) "可拖动" else "点穿透中"}"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("日影实时透明字幕运行中")
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(0, "切模式", cycleModePi)
            .addAction(0, lockLabel, toggleLockPi)
            .addAction(0, "停止", stopPi)
            .build()
    }

    private fun serviceActionPendingIntent(action: String, reqCode: Int): PendingIntent {
        val intent = Intent(this, SubtitleOverlayService::class.java).setAction(action)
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
        private const val TAG = "SubtitleOverlayService"
        private const val CHANNEL_ID = "local_ja_subtitle_channel"
        private const val NOTIF_ID = 1001

        const val ACTION_START = "com.localasr.subtitle.START"
        const val ACTION_STOP = "com.localasr.subtitle.STOP"
        const val ACTION_CYCLE_MODE = "com.localasr.subtitle.CYCLE_MODE"
        const val ACTION_TOGGLE_LOCK = "com.localasr.subtitle.TOGGLE_LOCK"
        const val ACTION_UPDATE_STYLE = "com.localasr.subtitle.UPDATE_STYLE"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_USE_MIC = "extra_use_mic"

        private val _state = MutableStateFlow(OverlayServiceState())
        val state: StateFlow<OverlayServiceState> = _state.asStateFlow()
    }
}
