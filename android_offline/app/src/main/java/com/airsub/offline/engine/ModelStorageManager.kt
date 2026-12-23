package com.airsub.offline.engine

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.coroutineContext

data class ModelDownloadTask(
    val id: String,
    val label: String,
    val mirrorUrl: String,
    val officialUrl: String,
    val targetFile: File,
    val minExpectedBytes: Long
)

data class ModelReadiness(
    val sileroVadOk: Boolean,
    val senseVoiceOk: Boolean,
    val sakuraOk: Boolean,
    val sakuraFileName: String,
    val sakuraQuantLabel: String,
    val sakuraSizeMb: Long,
    val sakuraDetail: String
) {
    val allReady: Boolean get() = sileroVadOk && senseVoiceOk && sakuraOk
}

/**
 * 端侧离线模型存储管理器：
 * - 统一管理 Silero VAD + SenseVoiceSmall int8 + Sakura-7B-Qwen2.5-v1.0 (IQ4_XS 及更低量化)
 * - 支持国内 hf-mirror.com / 官方源 HTTP Range 断点续传下载
 * - 支持通过系统文件选择器 (SAF) 直接导入手机本地任意 Sakura-7B 量化 GGUF（免二次下载）
 */
class ModelStorageManager(private val context: Context) {

    val rootDir: File
        get() = File(context.getExternalFilesDir(null) ?: context.filesDir, "models").apply { mkdirs() }

    val asrDir: File
        get() = File(rootDir, "sensevoice-int8").apply { mkdirs() }

    val sakuraDir: File
        get() = File(rootDir, "sakura-7b").apply { mkdirs() }

    val sileroVadFile: File
        get() = File(rootDir, "silero_vad.onnx")

    val senseVoiceModelFile: File
        get() = File(asrDir, "model.int8.onnx")

    val senseVoiceTokensFile: File
        get() = File(asrDir, "tokens.txt")

    val defaultSakuraFile: File
        get() = File(sakuraDir, "sakura-7b-qwen2.5-v1.0-iq4xs.gguf")

    fun resolveActiveSakuraFile(configuredPath: String): File {
        if (configuredPath.isNotBlank()) {
            val f = File(configuredPath)
            if (f.isFile) return f
        }
        if (defaultSakuraFile.isFile) return defaultSakuraFile
        // 若用户导入了低量化版本（如 IQ3_M / IQ3_XS / Q3_K_M），自动选中目录内最大的合法 .gguf
        val existing = sakuraDir.listFiles { f -> f.isFile && f.name.endsWith(".gguf", ignoreCase = true) }
            ?.maxByOrNull { it.length() }
        return existing ?: defaultSakuraFile
    }

    /** 若 APK 打包时已内嵌 assets/silero_vad.onnx，首次启动零流量自动释放 */
    fun ensureBundledVadExtracted() {
        if (sileroVadFile.isFile && sileroVadFile.length() > 500_000L) return
        try {
            context.assets.open("silero_vad.onnx").use { input ->
                FileOutputStream(sileroVadFile).use { output ->
                    input.copyTo(output, 64 * 1024)
                }
            }
        } catch (_: Exception) {
            // 未内嵌时由在线镜像下载补齐
        }
    }

    fun inspectReadiness(configuredSakuraPath: String): ModelReadiness {
        ensureBundledVadExtracted()
        val vadOk = sileroVadFile.isFile && sileroVadFile.length() > 500_000L
        val svOk = senseVoiceModelFile.isFile && senseVoiceModelFile.length() > 150_000_000L &&
            senseVoiceTokensFile.isFile && senseVoiceTokensFile.length() > 10_000L

        val sakuraFile = resolveActiveSakuraFile(configuredSakuraPath)
        var sakuraOk = false
        var quantLabel = "未安装"
        var sizeMb = 0L
        var detail = "请下载官方 Sakura-7B-IQ4_XS 或导入本地低量化 GGUF"

        if (sakuraFile.isFile) {
            sizeMb = sakuraFile.length() / (1024L * 1024L)
            if (NativeAirSub.isNativeLoaded) {
                try {
                    val json = JSONObject(NativeAirSub.nativeValidateGguf(sakuraFile.absolutePath))
                    sakuraOk = json.optBoolean("valid", false)
                    quantLabel = json.optString("quant_label", "GGUF")
                    detail = json.optString("detail", detail)
                } catch (e: Exception) {
                    detail = "校验失败: ${e.message}"
                }
            } else {
                sakuraOk = sakuraFile.length() > 1_500_000_000L
                quantLabel = "GGUF"
                detail = if (sakuraOk) "文件就绪 (${sizeMb} MB)" else "文件不完整 (${sizeMb} MB)"
            }
        }

        return ModelReadiness(
            sileroVadOk = vadOk,
            senseVoiceOk = svOk,
            sakuraOk = sakuraOk,
            sakuraFileName = sakuraFile.name,
            sakuraQuantLabel = quantLabel,
            sakuraSizeMb = sizeMb,
            sakuraDetail = detail
        )
    }

    fun buildDownloadTasks(): List<ModelDownloadTask> = listOf(
        ModelDownloadTask(
            id = "silero_vad",
            label = "Silero VAD 语音断句模型 (~2.1 MB)",
            mirrorUrl = "https://hf-mirror.com/onnx-community/silero-vad/resolve/main/onnx/model.onnx",
            officialUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx",
            targetFile = sileroVadFile,
            minExpectedBytes = 500_000L
        ),
        ModelDownloadTask(
            id = "sv_tokens",
            label = "SenseVoiceSmall 词表 (tokens.txt)",
            mirrorUrl = "https://www.modelscope.cn/models/mariolux/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/master/tokens.txt",
            officialUrl = "https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/tokens.txt",
            targetFile = senseVoiceTokensFile,
            minExpectedBytes = 10_000L
        ),
        ModelDownloadTask(
            id = "sv_model",
            label = "SenseVoiceSmall int8 日语识别模型 (~229 MB)",
            mirrorUrl = "https://www.modelscope.cn/models/mariolux/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/master/model.int8.onnx",
            officialUrl = "https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/model.int8.onnx",
            targetFile = senseVoiceModelFile,
            minExpectedBytes = 150_000_000L
        ),
        ModelDownloadTask(
            id = "sakura_7b",
            label = "Sakura-7B-Qwen2.5-v1.0 (IQ4_XS, ~4.05 GB)",
            mirrorUrl = "https://hf-mirror.com/SakuraLLM/Sakura-7B-Qwen2.5-v1.0-GGUF/resolve/main/sakura-7b-qwen2.5-v1.0-iq4xs.gguf",
            officialUrl = "https://huggingface.co/SakuraLLM/Sakura-7B-Qwen2.5-v1.0-GGUF/resolve/main/sakura-7b-qwen2.5-v1.0-iq4xs.gguf",
            targetFile = defaultSakuraFile,
            minExpectedBytes = 3_500_000_000L
        )
    )

    /** 支持 HTTP Range 断点续传与主备源自动切换的纯离线流式下载器 */
    suspend fun downloadMissingModels(
        useMirror: Boolean,
        includeSakura: Boolean,
        onProgress: (stage: String, downloadedBytes: Long, totalBytes: Long) -> Unit
    ) = withContext(Dispatchers.IO) {
        ensureBundledVadExtracted()
        val tasks = buildDownloadTasks().filter { includeSakura || it.id != "sakura_7b" }
        for (task in tasks) {
            if (task.targetFile.isFile && task.targetFile.length() >= task.minExpectedBytes) {
                continue
            }
            val primaryUrl = if (useMirror) task.mirrorUrl else task.officialUrl
            val fallbackUrl = if (useMirror) task.officialUrl else task.mirrorUrl
            onProgress("正在连接 ${task.label}", 0L, -1L)
            try {
                downloadFileResumable(primaryUrl, task.targetFile, task.label, onProgress)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (primaryErr: Exception) {
                if (fallbackUrl == primaryUrl) throw primaryErr
                onProgress("主源失败，切换备用源下载 ${task.label}", 0L, -1L)
                try {
                    downloadFileResumable(fallbackUrl, task.targetFile, task.label, onProgress)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    throw primaryErr
                }
            }
        }
    }

    private suspend fun downloadFileResumable(
        urlStr: String,
        target: File,
        label: String,
        onProgress: (stage: String, downloadedBytes: Long, totalBytes: Long) -> Unit
    ) {
        val partFile = File(target.parentFile, "${target.name}.part")
        var existingBytes = if (partFile.isFile) partFile.length() else 0L

        var currentUrl = urlStr
        var conn: HttpURLConnection? = null
        var redirects = 0
        while (redirects < 6) {
            val c = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", "AirSubOffline/1.0")
                setRequestProperty("Accept-Encoding", "identity")
                if (existingBytes > 0L) {
                    setRequestProperty("Range", "bytes=$existingBytes-")
                }
            }
            val code = c.responseCode
            if (code in 301..308) {
                val loc = c.getHeaderField("Location") ?: throw IllegalStateException("重定向缺少 Location")
                c.disconnect()
                currentUrl = URL(URL(currentUrl), loc).toString()
                redirects++
                continue
            }
            conn = c
            break
        }

        val activeConn = conn ?: throw IllegalStateException("下载重定向次数过多: $label")
        try {
            val code = activeConn.responseCode
            val resumeAccepted = (code == HttpURLConnection.HTTP_PARTIAL)
            if (code != HttpURLConnection.HTTP_OK && !resumeAccepted) {
                if (code == 416 && partFile.isFile) {
                    partFile.delete()
                }
                throw IllegalStateException("HTTP $code 下载失败: $label")
            }

            if (!resumeAccepted) {
                existingBytes = 0L
            }
            val contentLen = activeConn.contentLengthLong
            val totalBytes = if (contentLen > 0L) existingBytes + contentLen else -1L

            RandomAccessFile(partFile, "rw").use { raf ->
                if (resumeAccepted) {
                    raf.seek(existingBytes)
                } else {
                    raf.setLength(0L)
                }
                activeConn.inputStream.use { input ->
                    val buf = ByteArray(128 * 1024)
                    var done = existingBytes
                    var lastReportMs = 0L
                    while (coroutineContext.isActive) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        raf.write(buf, 0, n)
                        done += n
                        val now = System.currentTimeMillis()
                        if (now - lastReportMs >= 250L) {
                            lastReportMs = now
                            onProgress(label, done, totalBytes)
                        }
                    }
                    if (!coroutineContext.isActive) {
                        throw kotlinx.coroutines.CancellationException("用户取消下载")
                    }
                    onProgress(label, done, totalBytes)
                }
            }

            if (target.exists()) target.delete()
            if (!partFile.renameTo(target)) {
                throw IllegalStateException("重命名模型文件失败: ${target.name}")
            }
        } finally {
            activeConn.disconnect()
        }
    }

    /** 通过系统文件选择器导入手机本地 Sakura-7B 量化 GGUF（支持 IQ4_XS / IQ3_M / IQ3_XS / Q3_K_M / Q4_0 等） */
    suspend fun importLocalSakuraGguf(
        uri: Uri,
        onProgress: (copiedMb: Long, totalMb: Long) -> Unit
    ): File = withContext(Dispatchers.IO) {
        var displayName = "sakura-7b-custom.gguf"
        var totalBytes = -1L
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0) {
                    val raw = cursor.getString(nameIdx)
                    if (!raw.isNullOrBlank()) displayName = raw
                }
                if (sizeIdx >= 0) {
                    totalBytes = cursor.getLong(sizeIdx)
                }
            }
        }
        if (!displayName.endsWith(".gguf", ignoreCase = true)) {
            displayName = "$displayName.gguf"
        }

        val dest = File(sakuraDir, displayName)
        val tmp = File(sakuraDir, "$displayName.importing")
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(tmp).use { output ->
                val buf = ByteArray(256 * 1024)
                var copied = 0L
                var lastReport = 0L
                while (coroutineContext.isActive) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    output.write(buf, 0, n)
                    copied += n
                    val now = System.currentTimeMillis()
                    if (now - lastReport >= 250L) {
                        lastReport = now
                        onProgress(copied / (1024 * 1024), if (totalBytes > 0) totalBytes / (1024 * 1024) else -1L)
                    }
                }
                onProgress(copied / (1024 * 1024), if (totalBytes > 0) totalBytes / (1024 * 1024) else -1L)
            }
        } ?: throw IllegalStateException("无法打开所选 GGUF 文件")

        if (dest.exists()) dest.delete()
        if (!tmp.renameTo(dest)) {
            tmp.delete()
            throw IllegalStateException("保存导入模型失败")
        }
        dest
    }
}
