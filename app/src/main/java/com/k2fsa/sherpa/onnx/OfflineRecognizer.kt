/*
 * SPDX-FileCopyrightText: 2024 - 2026 k2-fsa / Rime community
 * SPDX-License-Identifier: Apache-2.0
 */

package com.k2fsa.sherpa.onnx

import android.content.res.AssetManager

data class OfflineTransducerModelConfig(
    var encoder: String = "",
    var decoder: String = "",
    var joiner: String = "",
)

data class OfflineParaformerModelConfig(
    var model: String = "",
)

data class OfflineNemoEncDecCtcModelConfig(
    var model: String = "",
)

data class OfflineWhisperModelConfig(
    var encoder: String = "",
    var decoder: String = "",
    var language: String = "en",
    var task: String = "transcribe",
    var tailPaddings: Int = 1000,
)

data class OfflineFireRedAsrModelConfig(
    var encoder: String = "",
    var decoder: String = "",
)

data class OfflineMoonshineModelConfig(
    var preprocessor: String = "",
    var encoder: String = "",
    var uncachedDecoder: String = "",
    var cachedDecoder: String = "",
)

data class OfflineTdnnModelConfig(
    var model: String = "",
)

data class OfflineSenseVoiceModelConfig(
    var model: String = "",
    var language: String = "",
    var useInverseTextNormalization: Boolean = true,
    var qnnConfig: QnnConfig = QnnConfig(),
)

data class OfflineDolphinModelConfig(
    var model: String = "",
)

data class OfflineZipformerCtcModelConfig(
    var model: String = "",
)

data class OfflineWenetCtcModelConfig(
    var model: String = "",
)

data class OfflineOmnilingualAsrCtcModelConfig(
    var model: String = "",
)

data class OfflineMedAsrCtcModelConfig(
    var model: String = "",
)

data class OfflineModelConfig(
    var transducer: OfflineTransducerModelConfig = OfflineTransducerModelConfig(),
    var paraformer: OfflineParaformerModelConfig = OfflineParaformerModelConfig(),
    var whisper: OfflineWhisperModelConfig = OfflineWhisperModelConfig(),
    var fireRedAsr: OfflineFireRedAsrModelConfig = OfflineFireRedAsrModelConfig(),
    var moonshine: OfflineMoonshineModelConfig = OfflineMoonshineModelConfig(),
    var nemo: OfflineNemoEncDecCtcModelConfig = OfflineNemoEncDecCtcModelConfig(),
    var tdnn: OfflineTdnnModelConfig = OfflineTdnnModelConfig(),
    var senseVoice: OfflineSenseVoiceModelConfig = OfflineSenseVoiceModelConfig(),
    var dolphin: OfflineDolphinModelConfig = OfflineDolphinModelConfig(),
    var zipformerCtc: OfflineZipformerCtcModelConfig = OfflineZipformerCtcModelConfig(),
    var wenetCtc: OfflineWenetCtcModelConfig = OfflineWenetCtcModelConfig(),
    var omnilingual: OfflineOmnilingualAsrCtcModelConfig = OfflineOmnilingualAsrCtcModelConfig(),
    var medasr: OfflineMedAsrCtcModelConfig = OfflineMedAsrCtcModelConfig(),
    var teleSpeech: String = "",
    var numThreads: Int = 1,
    var debug: Boolean = false,
    var provider: String = "cpu",
    var modelType: String = "",
    var tokens: String = "",
    var modelingUnit: String = "",
    var bpeVocab: String = "",
)

data class OfflineLMConfig(
    var model: String = "",
    var scale: Float = 0.5f,
)

data class OfflineRecognizerConfig(
    var featConfig: FeatureConfig = FeatureConfig(),
    var modelConfig: OfflineModelConfig = OfflineModelConfig(),
    var lmConfig: OfflineLMConfig = OfflineLMConfig(),
    var hr: HomophoneReplacerConfig = HomophoneReplacerConfig(),
    var decodingMethod: String = "greedy_search",
    var maxActivePaths: Int = 4,
    var hotwordsFile: String = "",
    var hotwordsScore: Float = 1.5f,
    var ruleFsts: String = "",
    var ruleFars: String = "",
    var blankPenalty: Float = 0.0f,
)

data class OfflineRecognizerResult(
    val text: String,
    val tokens: Array<String>,
    val timestamps: FloatArray,
    val lang: String,
    val emotion: String,
    val event: String,
)

class OfflineRecognizer(
    assetManager: AssetManager? = null,
    val config: OfflineRecognizerConfig,
) {
    private val lock = Any()

    @Volatile
    private var ptr: Long

    init {
        ptr =
            if (assetManager != null) {
                newFromAsset(assetManager, config)
            } else {
                newFromFile(config)
            }
        require(ptr != 0L) { "Failed to create OfflineRecognizer" }
    }

    protected fun finalize() {
        release()
    }

    fun release() = synchronized(lock) {
        if (ptr != 0L) {
            val handle = ptr
            ptr = 0L
            delete(handle)
        }
    }

    fun createStream(): OfflineStream = synchronized(lock) {
        check(ptr != 0L) { "OfflineRecognizer has already been released" }
        val p = createStream(ptr)
        check(p != 0L) { "Failed to create OfflineStream" }
        OfflineStream(p)
    }

    fun getResult(stream: OfflineStream): OfflineRecognizerResult = synchronized(lock) {
        check(ptr != 0L && stream.ptr != 0L) { "OfflineRecognizer or OfflineStream has already been released" }
        getResult(ptr, stream.ptr)
    }

    fun decode(stream: OfflineStream) = synchronized(lock) {
        check(ptr != 0L && stream.ptr != 0L) { "OfflineRecognizer or OfflineStream has already been released" }
        decode(ptr, stream.ptr)
    }

    fun setConfig(config: OfflineRecognizerConfig) = synchronized(lock) {
        check(ptr != 0L) { "OfflineRecognizer has already been released" }
        setConfig(ptr, config)
    }

    private external fun delete(ptr: Long)

    private external fun createStream(ptr: Long): Long

    private external fun setConfig(
        ptr: Long,
        config: OfflineRecognizerConfig,
    )

    private external fun newFromAsset(
        assetManager: AssetManager,
        config: OfflineRecognizerConfig,
    ): Long

    private external fun newFromFile(config: OfflineRecognizerConfig): Long

    private external fun decode(
        ptr: Long,
        streamPtr: Long,
    )

    private external fun getResult(
        ptr: Long,
        streamPtr: Long,
    ): OfflineRecognizerResult

    companion object {
        init {
            System.loadLibrary("sherpa-onnx-jni")
        }
    }
}
