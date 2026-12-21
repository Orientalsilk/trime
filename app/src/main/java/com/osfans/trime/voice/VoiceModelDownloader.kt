/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.voice

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * Downloads (Plan A) or imports from a local archive Uri (Plan B) Sherpa-ONNX voice models
 * directly into `getExternalFilesDir(null)/<dirName>/` with no extra storage permission needed.
 *
 * Requires dependency in app/build.gradle.kts:
 *   implementation("org.apache.commons:commons-compress:1.27.1")
 */
object VoiceModelDownloader {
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

    fun cancelActiveDownload() {
        activeJob?.cancel()
        activeJob = null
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
        cancelActiveDownload()

        activeJob =
            scope.launch {
                val cacheBase = app.externalCacheDir ?: app.cacheDir
                cacheBase.mkdirs()
                val uniqueId = System.nanoTime()
                val destDir = targetDir(app, model)
                val staging = File(destDir.parentFile, "${destDir.name}.dl-$uniqueId")
                val tmpArchive = File(cacheBase, "${spec.archiveName}.$uniqueId.part")

                val result =
                    runCatching {
                        postMain { onProgress(0, "正在连接下载源…") }
                        if (spec.directFiles.isNotEmpty()) {
                            staging.mkdirs()
                            val count = spec.directFiles.size
                            spec.directFiles.forEachIndexed { idx, (fileName, url) ->
                                currentCoroutineContext().ensureActive()
                                val target = File(staging, fileName)
                                downloadWithRedirects(url, target) { downloaded, total ->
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
                            }
                            if (!spec.requiredCheck(staging)) {
                                error("下载完成但缺少必需的模型文件")
                            }
                            swapIntoPlace(staging, destDir)
                        } else {
                            downloadWithRedirects(spec.downloadUrl, tmpArchive) { downloaded, total ->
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

                            currentCoroutineContext().ensureActive()
                            postMain { onProgress(99, "正在解压模型…") }
                            tmpArchive.inputStream().use { input ->
                                extractArchiveToDir(input, spec.archiveName, destDir, spec)
                            }
                        }
                    }

                runCatching { tmpArchive.delete() }
                runCatching { if (staging.exists()) staging.deleteRecursively() }
                activeJob = null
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

    private suspend fun downloadWithRedirects(
        urlStr: String,
        dest: File,
        onBytes: (downloaded: Long, total: Long) -> Unit,
    ) {
        var currentUrl = urlStr
        var redirects = 0
        var conn: HttpURLConnection? = null
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                conn =
                    (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = true
                        connectTimeout = 20_000
                        readTimeout = 30_000
                        setRequestProperty("User-Agent", "Trime/Android")
                    }
                val code = conn.responseCode
                if (code in 300..399) {
                    val next = conn.getHeaderField("Location") ?: error("重定向地址为空 ($code)")
                    conn.disconnect()
                    if (++redirects > 6) error("重定向次数过多")
                    currentUrl = next
                    continue
                }
                if (code !in 200..299) {
                    error("下载失败：HTTP $code")
                }
                break
            }

            val total = conn.contentLengthLong
            dest.parentFile?.mkdirs()
            val buf = ByteArray(64 * 1024)
            var downloaded = 0L
            var lastReportMs = 0L
            conn.inputStream.use { input ->
                dest.outputStream().use { output ->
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
            onBytes(downloaded, total)
        } finally {
            conn?.disconnect()
        }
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