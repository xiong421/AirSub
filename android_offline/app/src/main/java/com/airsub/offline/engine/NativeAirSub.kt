package com.airsub.offline.engine

import android.util.Log

/**
 * 纯端侧 Rust 推理核心 (libairsub_core.so) JNI 桥接。
 * 按依赖拓扑依次加载 16KB 对齐原生库，彻底规避 JNA 第三方 .so 兼容性风险。
 */
object NativeAirSub {
    private const val TAG = "NativeAirSub"

    @Volatile
    var isNativeLoaded: Boolean = false
        private set

    @Volatile
    var loadError: String? = null
        private set

    init {
        val libs = listOf(
            "c++_shared",
            "onnxruntime",
            "sherpa-onnx-c-api",
            "ggml-base",
            "ggml-cpu",
            "ggml",
            "llama",
            "airsub_core"
        )
        try {
            for (lib in libs) {
                System.loadLibrary(lib)
            }
            isNativeLoaded = true
        } catch (t: Throwable) {
            loadError = "${t.javaClass.simpleName}: ${t.message}"
            Log.e(TAG, "加载原生 Rust 引擎库失败: $loadError", t)
        }
    }

    interface Callback {
        fun onEngineEventJson(json: String)
    }

    external fun nativeCreate(callback: Callback): Long
    external fun nativeStart(handle: Long, configJson: String): Boolean
    external fun nativeFeedPcm(handle: Long, pcmBytes: ByteArray, length: Int, mediaActive: Boolean)
    external fun nativeFlush(handle: Long)
    external fun nativeReset(handle: Long)
    external fun nativeSetMode(handle: Long, mode: String)
    external fun nativeSetThermalLevel(handle: Long, thermalStatus: Int)
    external fun nativeOnTrimMemory(handle: Long, level: Int)
    external fun nativeDestroy(handle: Long)
    external fun nativeValidateGguf(path: String): String
    external fun nativeGetModelSpecsJson(): String
    external fun nativeGetDeviceCapabilitiesJson(): String
}
