/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.handwriting

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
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

    private val modelManager: RemoteModelManager by lazy { RemoteModelManager.getInstance() }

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

    fun ensureModelReady(
        onReady: () -> Unit,
        onDownloading: () -> Unit,
        onError: (String) -> Unit,
    ) {
        val targetModel =
            model ?: run {
                onError("当前设备不支持中文手写模型")
                return
            }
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
    }

    private fun getRecognizer(): DigitalInkRecognizer? {
        val targetModel = model ?: return null
        return recognizer ?: DigitalInkRecognition
            .getClient(DigitalInkRecognizerOptions.builder(targetModel).build())
            .also { recognizer = it }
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
                .setWritingArea(WritingArea(width, height))
                .build()
        client
            .recognize(ink, context)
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
    }

    fun release() {
        runCatching { recognizer?.close() }
        recognizer = null
    }
}