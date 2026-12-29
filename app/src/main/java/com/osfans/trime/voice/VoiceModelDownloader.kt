/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.voice

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.osfans.trime.util.AppHttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import timber.log.Timber
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * Downloads (Plan A) or imports from a local archive Uri (Plan B) Sherpa-ONNX voice models
 * directly into `getExternalFilesDir(null)/<dirName>/` with no extra storage permission needed.
 *
 * Requires dependency in app/build.gradle.kts:
 *   implementation("org.apache.commons:commons-compress:1.27.1")
 */
object VoiceModelDownloader {
    private const val BUFFER_SIZE = 64 * 1024
    private const val MAX_DOWNLOAD_RETRIES = 2
    private const val BASE_RETRY_DELAY_MS = 1000L
    private const val MAX_RETRY_AFTER_MS = 10_000L
    private val RETRYABLE_STATUS_CODES = setOf(408, 429, 500, 502, 503, 504)

    private class DownloadHttpException(
        val statusCode: Int,
        val retryAfterSeconds: Long?,
    ) : IOException("下载失败：HTTP $statusCode")

    private data class ContentRange(
        val start: Long,
        val total: Long?,
    )

    private val httpClient by lazy {
        AppHttpClient.shared
            .newBuilder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    data class ModelSpec(
        val model: SherpaVoice.PrimaryModel,
        val dirName: String,
        val downloadUrl: String,
        val archiveName: String,
        val approxSize: String,
        val directFiles: List<Pair<String, String>> = emptyList(),
        val requiredCheck: (File) -> Boolean,
    )

    val SPECS: Map<SherpaVoice.PrimaryModel, ModelSpec> =
        mapOf(
            SherpaVoice.PrimaryModel.XASR to
                ModelSpec(
                    model = SherpaVoice.PrimaryModel.XASR,
                    dirName = "sherpa-x-asr-zh-en",
                    downloadUrl = "https://cnb.cool/amzxyz/rime-wanxiang/-/releases/download/model/sherpa-onnx-x-asr-480ms-streaming-zipformer-transducer-zh-en-punct-int8-2026-06-05.tar.bz2",
                    archiveName = "sherpa-onnx-x-asr-480ms-int8.tar.bz2",
                    approxSize = "~169 MB",
                    requiredCheck = { dir ->
                        val files = dir.listFiles().orEmpty().filter { it.isFile && it.length() > 0 }
                        files.any { it.name.startsWith("encoder") && it.name.endsWith(".onnx") } &&
                            files.any { it.name.startsWith("decoder") && it.name.endsWith(".onnx") } &&
                            files.any { it.name.startsWith("joiner") && it.name.endsWith(".onnx") } &&
                            files.any { it.name == "tokens.txt" }
                    },
                ),
            SherpaVoice.PrimaryModel.PARAFORMER to
                ModelSpec(
                    model = SherpaVoice.PrimaryModel.PARAFORMER,
                    dirName = "sherpa-paraformer-zh-en",
                    downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-streaming-paraformer-bilingual-zh-en.tar.bz2",
                    archiveName = "sherpa-onnx-paraformer-zh-en.tar.bz2",
                    approxSize = "~226 MB (仅 int8)",
                    directFiles =
                    listOf(
                        "encoder.int8.onnx" to "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-paraformer-bilingual-zh-en/resolve/main/encoder.int8.onnx",
                        "decoder.int8.onnx" to "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-paraformer-bilingual-zh-en/resolve/main/decoder.int8.onnx",
                        "tokens.txt" to "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-paraformer-bilingual-zh-en/resolve/main/tokens.txt",
                    ),
                    requiredCheck = { dir ->
                        File(dir, "encoder.int8.onnx").let { it.isFile && it.length() > 0 } &&
                            File(dir, "decoder.int8.onnx").let { it.isFile && it.length() > 0 } &&
                            File(dir, "tokens.txt").let { it.isFile && it.length() > 0 }
                    },
                ),
            SherpaVoice.PrimaryModel.SENSEVOICE to
                ModelSpec(
                    model = SherpaVoice.PrimaryModel.SENSEVOICE,
                    dirName = "sherpa-sense-voice-zh-en-ja-ko-yue",
                    downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09.tar.bz2",
                    archiveName = "sherpa-onnx-sense-voice-int8.tar.bz2",
                    approxSize = "~237 MB",
                    requiredCheck = { dir ->
                        val files = dir.listFiles().orEmpty().filter { it.isFile && it.length() > 0 }
                        files.any { it.name.startsWith("model") && it.name.endsWith(".onnx") } &&
                            files.any { it.name == "tokens.txt" }
                    },
                ),
        )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var activeCall: Call? = null

    fun cancelActiveDownload() {
        activeJob?.cancel()
        activeCall?.cancel()
    }

    fun targetDir(
        context: Context,
        model: SherpaVoice.PrimaryModel,
    ): File {
        val spec = SPECS.getValue(model)
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        return File(base, spec.dirName)
    }

    fun downloadAndInstall(
        context: Context,
        model: SherpaVoice.PrimaryModel,
        onProgress: (percent: Int, status: String) -> Unit,
        onComplete: (Result<Unit>) -> Unit,
    ) {
        val app = context.applicationContext
        val spec = SPECS.getValue(model)
        val previousJob = activeJob
        previousJob?.cancel()
        activeCall?.cancel()

        activeJob =
            scope.launch {
                previousJob?.cancelAndJoin()
                val cacheBase = app.externalCacheDir ?: app.cacheDir
                cacheBase.mkdirs()
                val destDir = targetDir(app, model)
                // Stable partial paths so a cancelled or interrupted download can resume later.
                val staging = File(destDir.parentFile, "${destDir.name}.dl-partial")
                val tmpArchive = File(cacheBase, "${spec.archiveName}.part")
                var archiveDownloaded = false

                val result =
                    runCatching {
                        postMain { onProgress(0, "正在连接下载源…") }
                        if (spec.directFiles.isNotEmpty()) {
                            staging.mkdirs()
                            val count = spec.directFiles.size
                            spec.directFiles.forEachIndexed { idx, (fileName, url) ->
                                currentCoroutineContext().ensureActive()
                                val target = File(staging, fileName)
                                if (target.isFile && target.length() > 0L) return@forEachIndexed
                                val partial = File(staging, "$fileName.part")
                                downloadWithResume(url, partial) { downloaded, total ->
                                    if (total > 0L) {
                                        val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 99)
                                        val mb = downloaded / (1024.0 * 1024.0)
                                        val totalMb = total / (1024.0 * 1024.0)
                                        postMain {
                                            onProgress(
                                                pct,
                                                "正在下载 (${idx + 1}/$count) $fileName $pct%%（%.1f / %.1f MB）".format(mb, totalMb),
                                            )
                                        }
                                    } else {
                                        val mb = downloaded / (1024.0 * 1024.0)
                                        postMain {
                                            onProgress(-1, "正在下载 (${idx + 1}/$count) $fileName %.1f MB…".format(mb))
                                        }
                                    }
                                }
                                if (target.exists()) target.delete()
                                if (!partial.renameTo(target)) {
                                    partial.copyTo(target, overwrite = true)
                                    partial.delete()
                                }
                            }
                            if (!spec.requiredCheck(staging)) {
                                error("下载完成但缺少必需的模型文件")
                            }
                            swapIntoPlace(staging, destDir)
                        } else {
                            downloadWithResume(spec.downloadUrl, tmpArchive) { downloaded, total ->
                                if (total > 0L) {
                                    val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 99)
                                    val mb = downloaded / (1024.0 * 1024.0)
                                    val totalMb = total / (1024.0 * 1024.0)
                                    postMain {
                                        onProgress(
                                            pct,
                                            "正在下载 $pct%%（%.1f / %.1f MB）".format(mb, totalMb),
                                        )
                                    }
                                } else {
                                    val mb = downloaded / (1024.0 * 1024.0)
                                    postMain { onProgress(-1, "正在下载 %.1f MB…".format(mb)) }
                                }
                            }
                            archiveDownloaded = true

                            currentCoroutineContext().ensureActive()
                            postMain { onProgress(99, "正在解压模型…") }
                            tmpArchive.inputStream().use { input ->
                                extractArchiveToDir(input, spec.archiveName, destDir, spec)
                            }
                        }
                    }

                if (result.isSuccess || archiveDownloaded) runCatching { tmpArchive.delete() }
                if (result.isSuccess) runCatching { if (staging.exists()) staging.deleteRecursively() }
                postMain { onComplete(result) }
            }
    }

    fun importFromUri(
        context: Context,
        model: SherpaVoice.PrimaryModel,
        uri: Uri,
        displayName: String,
        onStatus: (String) -> Unit,
        onComplete: (Result<Unit>) -> Unit,
    ) {
        val app = context.applicationContext
        val spec = SPECS.getValue(model)
        scope.launch {
            postMain { onStatus("正在解压导入 ${spec.model.displayName}…") }
            val result =
                runCatching {
                    val destDir = targetDir(app, model)
                    app.contentResolver.openInputStream(uri)?.use { input ->
                        extractArchiveToDir(input, displayName, destDir, spec)
                    } ?: error("无法读取所选文件")
                }
            postMain { onComplete(result) }
        }
    }

    private suspend fun downloadWithResume(
        urlStr: String,
        dest: File,
        onBytes: (downloaded: Long, total: Long) -> Unit,
    ) {
        var attempt = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            try {
                downloadOnce(urlStr, dest, onBytes)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isRetryableDownloadError(e) || attempt >= MAX_DOWNLOAD_RETRIES) throw e
                currentCoroutineContext().ensureActive()
                val waitMs = retryDelayMillis(e, attempt)
                attempt++
                Timber.w(
                    e,
                    "Voice model download failed, retrying in %d ms (attempt %d/%d)",
                    waitMs,
                    attempt,
                    MAX_DOWNLOAD_RETRIES,
                )
                delay(waitMs)
            }
        }
    }

    private fun isRetryableDownloadError(e: Exception): Boolean = when (e) {
        is DownloadHttpException -> e.statusCode in RETRYABLE_STATUS_CODES
        is IOException -> true
        else -> false
    }

    private fun retryDelayMillis(e: Exception, attempt: Int): Long {
        val retryAfter = (e as? DownloadHttpException)?.retryAfterSeconds
        if (retryAfter != null) return (retryAfter * 1000L).coerceIn(0L, MAX_RETRY_AFTER_MS)
        return BASE_RETRY_DELAY_MS shl attempt
    }

    private suspend fun downloadOnce(
        urlStr: String,
        dest: File,
        onBytes: (downloaded: Long, total: Long) -> Unit,
    ) {
        dest.parentFile?.mkdirs()
        var restartedOn416 = false
        while (true) {
            currentCoroutineContext().ensureActive()
            val existing = if (dest.isFile) dest.length() else 0L
            val requestBuilder =
                Request.Builder()
                    .url(urlStr)
                    .header("User-Agent", "Trime/Android")
            if (existing > 0L) requestBuilder.header("Range", "bytes=$existing-")
            var restartWithoutRange = false
            val call = httpClient.newCall(requestBuilder.build())
            activeCall = call
            try {
                call.execute().use { response ->
                    if (response.code == 416 && existing > 0L && !restartedOn416) {
                        // Stored partial file exceeds the remote size; restart from zero once.
                        dest.delete()
                        restartedOn416 = true
                        restartWithoutRange = true
                        return@use
                    }
                    if (response.code !in 200..299) {
                        throw DownloadHttpException(
                            response.code,
                            response.header("Retry-After")?.trim()?.toLongOrNull(),
                        )
                    }
                    val body = response.body ?: throw IOException("下载响应为空")
                    val contentLength = body.contentLength()
                    val contentRange =
                        if (response.code == 206) parseContentRange(response.header("Content-Range")) else null
                    if (contentRange != null && contentRange.start != existing) {
                        dest.delete()
                        throw IOException("断点续传区间不一致：请求 $existing，返回 ${contentRange.start}")
                    }
                    val append = response.code == 206 && existing > 0L
                    val startOffset = if (append) existing else 0L
                    val total =
                        contentRange?.total?.takeIf { it > 0L }
                            ?: contentLength.takeIf { it >= 0L }?.let { startOffset + it }
                            ?: -1L
                    val buf = ByteArray(BUFFER_SIZE)
                    var downloaded = startOffset
                    var lastReportMs = 0L
                    if (startOffset > 0L) onBytes(startOffset, total)
                    body.byteStream().use { input ->
                        FileOutputStream(dest, append).use { output ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val n = input.read(buf)
                                if (n <= 0) break
                                output.write(buf, 0, n)
                                downloaded += n
                                val now = System.currentTimeMillis()
                                if (now - lastReportMs >= 200L) {
                                    lastReportMs = now
                                    onBytes(downloaded, total)
                                }
                            }
                        }
                    }
                    val finalLength = dest.length()
                    if (total > 0L && finalLength != total) {
                        throw IOException("下载不完整：$finalLength/$total")
                    }
                    onBytes(finalLength, total)
                }
            } finally {
                if (activeCall === call) activeCall = null
            }
            if (restartWithoutRange) continue
            return
        }
    }

    private fun parseContentRange(header: String?): ContentRange? {
        val raw = header?.trim().orEmpty()
        if (!raw.startsWith("bytes ", ignoreCase = true)) return null
        val value = raw.substring(6).trim()
        val range = value.substringBefore('/')
        val totalPart = value.substringAfter('/', "")
        val start = range.substringBefore('-').toLongOrNull() ?: return null
        val total = totalPart.toLongOrNull()?.takeIf { it > 0L }
        return ContentRange(start, total)
    }

    private fun extractArchiveToDir(
        rawStream: InputStream,
        hintName: String,
        destDir: File,
        spec: ModelSpec,
    ) {
        val staging = File(destDir.parentFile, "${destDir.name}.importing-${System.nanoTime()}")
        if (staging.exists()) staging.deleteRecursively()
        staging.mkdirs()

        val buffered = BufferedInputStream(rawStream, 64 * 1024)
        val lower = hintName.lowercase()
        try {
            when {
                lower.endsWith(".zip") -> extractZip(buffered, staging, spec.model)

                lower.endsWith(".tar.bz2") || lower.endsWith(".tbz2") || looksLikeBzip2(buffered) ->
                    extractTar(BZip2CompressorInputStream(buffered, true), staging, spec.model)

                lower.endsWith(".tar") -> extractTar(buffered, staging, spec.model)

                else -> error("不支持的压缩格式，请选择 .tar.bz2 / .tar / .zip")
            }

            if (!spec.requiredCheck(staging)) {
                error("压缩包里缺少必需的模型文件（*.onnx / tokens.txt）")
            }

            swapIntoPlace(staging, destDir)
        } catch (t: Throwable) {
            staging.deleteRecursively()
            throw t
        }
    }

    private fun swapIntoPlace(
        staging: File,
        destDir: File,
    ) {
        if (destDir.exists()) destDir.deleteRecursively()
        if (!staging.renameTo(destDir)) {
            destDir.mkdirs()
            staging.listFiles().orEmpty().forEach { src ->
                src.copyTo(File(destDir, src.name), overwrite = true)
            }
            staging.deleteRecursively()
        }
    }

    private fun looksLikeBzip2(input: BufferedInputStream): Boolean {
        input.mark(4)
        val b0 = input.read()
        val b1 = input.read()
        input.reset()
        return b0 == 'B'.code && b1 == 'Z'.code
    }

    private fun shouldKeepModelFile(
        name: String,
        model: SherpaVoice.PrimaryModel,
    ): Boolean {
        val lower = name.lowercase()
        if (lower == "tokens.txt") return true
        if (!lower.endsWith(".onnx")) return false
        // Skip oversized FP32 weights bundled inside Paraformer's official archive (~825 MB unused).
        if (model == SherpaVoice.PrimaryModel.PARAFORMER) {
            return lower == "encoder.int8.onnx" || lower == "decoder.int8.onnx"
        }
        return true
    }

    private fun extractTar(
        stream: InputStream,
        destDir: File,
        model: SherpaVoice.PrimaryModel,
    ) {
        TarArchiveInputStream(stream).use { tar ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val entry = tar.nextEntry ?: break
                if (entry.isDirectory) continue
                val baseName = File(entry.name).name
                if (!shouldKeepModelFile(baseName, model)) continue
                File(destDir, baseName).outputStream().use { out ->
                    while (true) {
                        val n = tar.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
            }
        }
    }

    private fun extractZip(
        stream: InputStream,
        destDir: File,
        model: SherpaVoice.PrimaryModel,
    ) {
        ZipInputStream(stream).use { zip ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                val baseName = File(entry.name).name
                if (!shouldKeepModelFile(baseName, model)) continue
                File(destDir, baseName).outputStream().use { out ->
                    while (true) {
                        val n = zip.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
                zip.closeEntry()
            }
        }
    }

    private fun postMain(block: () -> Unit) {
        mainHandler.post(block)
    }
}
