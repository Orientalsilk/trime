/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.handwriting

import android.content.Context
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.common.sdkinternal.MlKitContext
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognition
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognitionModel
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognitionModelIdentifier
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognizer
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognizerOptions
import com.google.mlkit.vision.digitalink.recognition.Ink
import com.google.mlkit.vision.digitalink.recognition.RecognitionContext
import com.google.mlkit.vision.digitalink.recognition.WritingArea
import timber.log.Timber

/**
 * Offline handwriting recognition engine backed by Google ML Kit Digital Ink Recognition.
 * Downloads the `zh-Hani-CN` model (~20 MB) once on demand, then runs completely offline.
 */
object HandwritingEngine {
    private const val DEFAULT_LANG_TAG = "zh-Hani-CN"

    private val model: DigitalInkRecognitionModel? by lazy {
        runCatching {
            val id = DigitalInkRecognitionModelIdentifier.fromLanguageTag(DEFAULT_LANG_TAG)
            id?.let { DigitalInkRecognitionModel.builder(it).build() }
        }.onFailure {
            Timber.e(it, "Failed to build ML Kit handwriting model identifier")
        }.getOrNull()
    }

    @Volatile
    private var recognizer: DigitalInkRecognizer? = null

    private fun getModelManager(context: Context): RemoteModelManager? = runCatching {
        val ctx = MlKitContext.initializeIfNeeded(context.applicationContext)
        ctx.get(RemoteModelManager::class.java) ?: RemoteModelManager.getInstance()
    }.onFailure {
        Timber.e(it, "Failed to initialize ML Kit RemoteModelManager")
    }.getOrNull()

    fun ensureModelReady(
        context: Context,
        onReady: () -> Unit,
        onDownloading: () -> Unit,
        onError: (String) -> Unit,
    ) {
        val modelManager =
            getModelManager(context) ?: run {
                onError("ML Kit 初始化失败，请检查 Release 混淆规则")
                return
            }
        val targetModel =
            model ?: run {
                onError("当前设备不支持中文手写模型")
                return
            }
        runCatching {
            modelManager
                .isModelDownloaded(targetModel)
                .addOnSuccessListener { downloaded ->
                    if (downloaded) {
                        onReady()
                    } else {
                        onDownloading()
                        val conditions = DownloadConditions.Builder().build()
                        modelManager
                            .download(targetModel, conditions)
                            .addOnSuccessListener { onReady() }
                            .addOnFailureListener { e ->
                                Timber.e(e, "ML Kit handwriting model download failed")
                                onError("手写模型下载失败：${e.localizedMessage ?: "请检查网络"}")
                            }
                    }
                }.addOnFailureListener { e ->
                    Timber.e(e, "Failed to check ML Kit handwriting model status")
                    onError("检查手写模型状态失败")
                }
        }.onFailure { e ->
            Timber.e(e, "ML Kit modelManager call failed")
            onError("手写模型组件不可用：${e.javaClass.simpleName}: ${e.message ?: "RemoteModelManager 为空"}")
        }
    }

    private fun getRecognizer(): DigitalInkRecognizer? {
        val targetModel = model ?: return null
        return recognizer ?: runCatching {
            DigitalInkRecognition
                .getClient(DigitalInkRecognizerOptions.builder(targetModel).build())
                .also { recognizer = it }
        }.onFailure {
            Timber.e(it, "Failed to create ML Kit DigitalInkRecognizer")
        }.getOrNull()
    }

    fun recognize(
        ink: Ink,
        width: Float,
        height: Float,
        maxCandidates: Int = 8,
        onResult: (List<String>) -> Unit,
        onError: (String) -> Unit,
    ) {
        if (ink.strokes.isEmpty()) {
            onResult(emptyList())
            return
        }
        val client =
            getRecognizer() ?: run {
                onError("手写识别器未初始化")
                return
            }
        val context =
            RecognitionContext
                .builder()
                .setPreContext("")
                .setWritingArea(WritingArea(width, height))
                .build()
        runCatching {
            client.recognize(ink, context)
                .addOnSuccessListener { result ->
                    val candidates =
                        result.candidates
                            .map { it.text.trim() }
                            .filter { it.isNotEmpty() }
                            .distinct()
                            .take(maxCandidates)
                    onResult(candidates)
                }.addOnFailureListener { e ->
                    Timber.e(e, "ML Kit handwriting recognition failed")
                    onError("识别失败：${e.localizedMessage ?: "请重试"}")
                }
        }.onFailure { e ->
            Timber.e(e, "ML Kit recognize invocation failed")
            onError("识别失败：${e.javaClass.simpleName}: ${e.message ?: "请重试"}")
        }
    }

    fun release() {
        runCatching { recognizer?.close() }
        recognizer = null
    }
}
