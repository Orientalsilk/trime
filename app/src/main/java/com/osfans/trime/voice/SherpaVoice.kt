/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflinePunctuation
import com.k2fsa.sherpa.onnx.OfflinePunctuationConfig
import com.k2fsa.sherpa.onnx.OfflinePunctuationModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineStream
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.osfans.trime.ime.core.TrimeInputMethodService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Offline voice input powered by sherpa-onnx (prebuilt libraries).
 *
 * Supports user-selectable primary models via [VoiceModelDialog]:
 * - [PrimaryModel.PARAFORMER]: bundled streaming `sherpa-paraformer-zh-en` + optional `punct.int8.onnx`
 * - [PrimaryModel.XASR]: optional external streaming transducer in `sherpa-x-asr-zh-en`
 * - [PrimaryModel.SENSEVOICE]: optional external offline `sherpa-sense-voice-zh-en-ja-ko-yue`
 *
 * When a streaming model is active and [isSecondPassEnabled] is true (with SenseVoice installed),
 * SenseVoice re-recognizes each utterance on endpoint/finish for higher accuracy.
 */
object SherpaVoice {
    private const val SAMPLE_RATE = 16000
    private const val STATUS_LOADING = "正在准备语音识别…"
    private const val NO_SPEECH_REMINDER_MS = 6_000L
    private const val AUTO_STOP_AFTER_SPEECH_SILENCE_MS = 2_500L
    private const val AUTO_STOP_NO_SPEECH_MS = 12_000L
    private const val MAX_SECONDS = 300
    private const val MAX_SECOND_PASS_SAMPLES = SAMPLE_RATE * 60
    private const val IDLE_RELEASE_MS = 30 * 60_000L

    private const val PREFS_NAME = "trime_voice_prefs"
    private const val KEY_PRIMARY_MODEL = "primary_model"
    private const val KEY_SECOND_PASS = "second_pass_enabled"

    private const val PUNCT = "punct.int8.onnx"
    private const val MODEL_DIR_NAME = "sherpa-paraformer-zh-en"
    private const val XASR_DIR_NAME = "sherpa-x-asr-zh-en"
    private const val SENSEVOICE_DIR_NAME = "sherpa-sense-voice-zh-en-ja-ko-yue"
    private const val ENCODER = "encoder.int8.onnx"
    private const val DECODER = "decoder.int8.onnx"
    private const val TOKENS = "tokens.txt"
    private val MODEL_FILES = listOf(ENCODER, DECODER, TOKENS)

    enum class PrimaryModel(
        val id: String,
        val displayName: String,
    ) {
        PARAFORMER("paraformer", "Paraformer int8"),
        XASR("xasr", "X-ASR"),
        SENSEVOICE("sensevoice", "SenseVoice int8"),
        ;

        companion object {
            fun fromId(id: String?): PrimaryModel = entries.firstOrNull { it.id == id } ?: PARAFORMER
        }
    }

    private data class VoiceModel(
        val kind: PrimaryModel,
        val name: String,
        val dir: File,
        val isTransducer: Boolean,
        val encoder: File,
        val decoder: File,
        val joiner: File?,
        val tokens: File,
    ) {
        val key: String
            get() = "$name:${encoder.name}:${decoder.name}:${joiner?.name.orEmpty()}"
    }

    private data class OfflineVoiceModel(
        val name: String,
        val dir: File,
        val model: File,
        val tokens: File,
    ) {
        val key: String
            get() = "$name:${model.name}:${tokens.name}"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessionStarting = AtomicBoolean(false)
    private val stateListeners = CopyOnWriteArraySet<() -> Unit>()

    /** What the voice session is doing, for the on-key indicator. */
    enum class Phase { IDLE, PREPARING, LISTENING, FINISHING }

    @Volatile
    var phase: Phase = Phase.IDLE
        private set

    /** True while SenseVoice offline recognition/second-pass correction is running. */
    @Volatile
    var isCorrecting: Boolean = false
        private set

    /** Smoothed microphone level in 0..1, drives the waveform. */
    @Volatile
    var level: Float = 0f
        private set

    private fun setPhase(
        value: Phase,
        correcting: Boolean = false,
    ) {
        phase = value
        isCorrecting = correcting
        if (value != Phase.LISTENING) level = 0f
        notifyStateChanged()
    }

    fun addStateListener(listener: () -> Unit) {
        stateListeners.add(listener)
        listener()
    }

    fun removeStateListener(listener: () -> Unit) {
        stateListeners.remove(listener)
    }

    private fun notifyStateChanged() {
        stateListeners.forEach { listener -> runCatching { listener() } }
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getSelectedPrimaryModel(context: Context): PrimaryModel = PrimaryModel.fromId(prefs(context).getString(KEY_PRIMARY_MODEL, null))

    fun setSelectedPrimaryModel(
        context: Context,
        model: PrimaryModel,
    ) {
        val prev = getSelectedPrimaryModel(context)
        prefs(context).edit().putString(KEY_PRIMARY_MODEL, model.id).apply()
        if (prev != model) {
            val dropOffline = model != PrimaryModel.SENSEVOICE && !isSecondPassEnabled(context)
            scope.launch(Dispatchers.IO) {
                val oldRec: OnlineRecognizer?
                val oldOff: OfflineRecognizer?
                synchronized(modelLock) {
                    oldRec = recognizer
                    recognizer = null
                    activeModelKey = null
                    if (dropOffline) {
                        oldOff = offlineRecognizer
                        offlineRecognizer = null
                        activeOfflineModelKey = null
                    } else {
                        oldOff = null
                    }
                }
                runCatching { oldRec?.release() }
                runCatching { oldOff?.release() }
                warmUp(context)
            }
        }
    }

    fun isSecondPassEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_SECOND_PASS, false)

    fun setSecondPassEnabled(
        context: Context,
        enabled: Boolean,
    ) {
        prefs(context).edit().putBoolean(KEY_SECOND_PASS, enabled).apply()
        if (!enabled && getSelectedPrimaryModel(context) != PrimaryModel.SENSEVOICE) {
            scope.launch(Dispatchers.IO) {
                val oldOff: OfflineRecognizer?
                synchronized(modelLock) {
                    oldOff = offlineRecognizer
                    offlineRecognizer = null
                    activeOfflineModelKey = null
                }
                runCatching { oldOff?.release() }
            }
        } else if (enabled) {
            warmUp(context)
        }
    }

    fun isParaformerInstalled(context: Context): Boolean = modelReady(modelDir(context)) || hasBundledModel(context)

    fun isXAsrInstalled(context: Context): Boolean = findXAsrModel(context) != null

    fun isSenseVoiceInstalled(context: Context): Boolean = findSenseVoiceModel(context) != null

    @Volatile
    private var activeToast: Toast? = null

    @Volatile
    private var recognizer: OnlineRecognizer? = null

    @Volatile
    private var activeModelKey: String? = null

    @Volatile
    private var offlineRecognizer: OfflineRecognizer? = null

    @Volatile
    private var activeOfflineModelKey: String? = null

    private var punctuation: OfflinePunctuation? = null

    // How many voice keys are currently on screen. Themes that have none (voice started from the
    // toolbar, say) get a short status line in the text field instead of the on-key waveform.
    private val indicatorCount = java.util.concurrent.atomic.AtomicInteger(0)

    fun indicatorAttached(attached: Boolean) {
        if (attached) {
            indicatorCount.incrementAndGet()
        } else if (indicatorCount.decrementAndGet() < 0) {
            indicatorCount.set(0)
        }
    }

    private fun preview(held: String): String = if (held.isEmpty() && indicatorCount.get() == 0) "🎙 请说话…" else held

    private fun getPunctuation(dir: File): OfflinePunctuation? = synchronized(modelLock) {
        punctuation ?: File(dir, PUNCT)
            .takeIf { it.exists() && it.length() > 0 }
            ?.let {
                OfflinePunctuation(
                    config =
                    OfflinePunctuationConfig(
                        model =
                        OfflinePunctuationModelConfig(
                            ctTransformer = it.absolutePath,
                            numThreads = 2,
                        ),
                    ),
                )
            }?.also { punctuation = it }
    }

    /** Add punctuation to a finished utterance; falls back to the raw text if the model is missing. */
    private fun hasPunctuation(text: String): Boolean = text.any { it in "，。！？；：、,.!?;:" }

    private fun punctuate(
        dir: File,
        text: String,
        enabled: Boolean,
    ): String {
        if (!enabled || text.isBlank()) return text
        return runCatching {
            val p = getPunctuation(dir)
            p?.addPunctuation(text)?.trim()?.ifBlank { null } ?: text
        }.getOrElse {
            Timber.e(it, "punctuation failed")
            text
        }
    }

    /** Adds punctuation via bundled punct.int8.onnx when the text has none yet. */
    private fun ensurePunctuation(
        context: Context,
        dir: File,
        text: String,
    ): String {
        if (text.isBlank() || hasPunctuation(text)) return text
        ensurePunctuationInstalled(context, dir)
        return punctuate(dir, text, enabled = true)
    }

    private fun ensurePunctuationInstalled(
        context: Context,
        dir: File,
    ) {
        val target = File(dir, PUNCT)
        if (target.exists() && target.length() > 0) return
        runCatching {
            dir.mkdirs()
            val tmp = File(dir, "$PUNCT.part")
            context.assets.open("$MODEL_DIR_NAME/$PUNCT").use { input ->
                tmp.outputStream().use { output -> input.copyTo(output, 1 shl 20) }
            }
            target.delete()
            tmp.renameTo(target)
        }
    }

    @Volatile
    private var listenJob: Job? = null

    @Volatile
    private var stopRequested = false

    private val nativeOk: Boolean by lazy {
        runCatching { System.loadLibrary("sherpa-onnx-jni") }
            .onFailure { Timber.w(it, "sherpa-onnx native library not available") }
            .isSuccess
    }

    private val releaseIdle =
        Runnable {
            if (listenJob?.isActive == true || sessionStarting.get()) return@Runnable
            scope.launch(Dispatchers.IO) {
                if (listenJob?.isActive == true || sessionStarting.get()) return@launch
                val oldRec: OnlineRecognizer?
                val oldOff: OfflineRecognizer?
                val oldPunct: OfflinePunctuation?
                synchronized(modelLock) {
                    oldRec = recognizer
                    recognizer = null
                    activeModelKey = null
                    oldOff = offlineRecognizer
                    offlineRecognizer = null
                    activeOfflineModelKey = null
                    oldPunct = punctuation
                    punctuation = null
                }
                runCatching { oldRec?.release() }
                runCatching { oldOff?.release() }
                runCatching { oldPunct?.release() }
            }
        }

    val isListening: Boolean
        get() = listenJob?.isActive == true

    private val installLock = Any()
    private val modelLock = Any()
    private val warming = AtomicBoolean(false)

    /** Unpacks the bundled model on first use; safe to call from several threads at once. */
    private fun ensureInstalled(
        context: Context,
        dir: File,
    ): Boolean = synchronized(installLock) {
        if (!modelReady(dir) && hasBundledModel(context)) installBundledModel(context, dir)
        ensurePunctuationInstalled(context, dir)
        modelReady(dir)
    }

    /**
     * Gets the selected model ready in the background so pressing the voice key can start at once.
     */
    fun warmUp(context: Context) {
        if (!nativeOk || isListening || sessionStarting.get()) return
        val app = context.applicationContext
        val selected = getSelectedPrimaryModel(app)
        val xAsrModel = if (selected == PrimaryModel.XASR) findXAsrModel(app) else null
        val senseVoiceModel =
            if (selected == PrimaryModel.SENSEVOICE || isSecondPassEnabled(app)) {
                findSenseVoiceModel(app)
            } else {
                null
            }

        if (!warming.compareAndSet(false, true)) return
        mainHandler.removeCallbacks(releaseIdle)
        scope.launch(Dispatchers.IO) {
            try {
                when {
                    selected == PrimaryModel.SENSEVOICE && senseVoiceModel != null -> {
                        getOfflineRecognizer(senseVoiceModel)
                        val dir = modelDir(app)
                        ensurePunctuationInstalled(app, dir)
                        getPunctuation(dir)
                    }

                    selected == PrimaryModel.XASR && xAsrModel != null -> {
                        getRecognizer(xAsrModel)
                        if (isSecondPassEnabled(app) && senseVoiceModel != null) {
                            getOfflineRecognizer(senseVoiceModel)
                        }
                    }

                    else -> {
                        val dir = modelDir(app)
                        if (ensureInstalled(app, dir)) {
                            getRecognizer(paraformerModel(dir))
                            getPunctuation(dir)
                        }
                        if (isSecondPassEnabled(app) && senseVoiceModel != null) {
                            getOfflineRecognizer(senseVoiceModel)
                        }
                    }
                }
            } catch (e: Throwable) {
                Timber.w(e, "voice warm-up failed")
            } finally {
                warming.set(false)
                if (!isListening && !sessionStarting.get()) {
                    mainHandler.postDelayed(releaseIdle, IDLE_RELEASE_MS)
                }
            }
        }
    }

    /** Called when the system is short of memory: the model is large, so give it back. */
    fun onTrimMemory() {
        mainHandler.post(releaseIdle)
    }

    @Volatile
    private var holdNext = false

    @Volatile
    private var holdMode = false

    fun requestHold() {
        holdNext = true
    }

    /** True while (and just after) a hold-to-talk session, so the UI can show it where the finger is not. */
    val isHoldSession: Boolean
        get() = holdMode

    /**
     * @return false if sherpa-onnx is unavailable, so the caller can fall back to another voice input.
     */
    fun toggle(service: TrimeInputMethodService): Boolean {
        val hold = holdNext
        holdNext = false
        if (!nativeOk) return false
        if (isListening) {
            stop()
            toast(service.applicationContext, "正在结束…")
        } else {
            holdMode = hold
            start(service)
        }
        return true
    }

    fun stop() {
        stopRequested = true
        if (phase == Phase.LISTENING) setPhase(Phase.FINISHING)
    }

    private fun toast(
        context: Context,
        text: String,
        duration: Int = Toast.LENGTH_SHORT,
    ) {
        mainHandler.post {
            activeToast?.cancel()
            activeToast = Toast.makeText(context.applicationContext, text, duration).also { it.show() }
        }
    }

    private fun modelDir(context: Context): File = File(context.getExternalFilesDir(null) ?: context.filesDir, MODEL_DIR_NAME)

    private fun modelReady(dir: File): Boolean = MODEL_FILES.all { File(dir, it).let { file -> file.exists() && file.length() > 0 } }

    private fun paraformerModel(dir: File): VoiceModel = VoiceModel(
        kind = PrimaryModel.PARAFORMER,
        name = MODEL_DIR_NAME,
        dir = dir,
        isTransducer = false,
        encoder = File(dir, ENCODER),
        decoder = File(dir, DECODER),
        joiner = null,
        tokens = File(dir, TOKENS),
    )

    private fun findXAsrModel(context: Context): VoiceModel? {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(base, XASR_DIR_NAME)
        if (!dir.isDirectory) return null
        val files = dir.listFiles()?.filter { it.isFile && it.length() > 0 }.orEmpty()
        fun pick(prefix: String): File? = files
            .filter { it.name.startsWith(prefix) && it.name.endsWith(".onnx") }
            .sortedBy { if (it.name.contains("int8")) 0 else 1 }
            .firstOrNull()
        val encoder = pick("encoder") ?: return null
        val decoder = pick("decoder") ?: return null
        val joiner = pick("joiner") ?: return null
        val tokens = files.firstOrNull { it.name == TOKENS } ?: return null
        return VoiceModel(
            kind = PrimaryModel.XASR,
            name = XASR_DIR_NAME,
            dir = dir,
            isTransducer = true,
            encoder = encoder,
            decoder = decoder,
            joiner = joiner,
            tokens = tokens,
        )
    }

    private fun findSenseVoiceModel(context: Context): OfflineVoiceModel? {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(base, SENSEVOICE_DIR_NAME)
        if (!dir.isDirectory) return null
        val files = dir.listFiles()?.filter { it.isFile && it.length() > 0 }.orEmpty()
        val model =
            files
                .filter { it.name.startsWith("model") && it.name.endsWith(".onnx") }
                .sortedBy { if (it.name.contains("int8")) 0 else 1 }
                .firstOrNull() ?: return null
        val tokens = files.firstOrNull { it.name == TOKENS } ?: return null
        return OfflineVoiceModel(
            name = SENSEVOICE_DIR_NAME,
            dir = dir,
            model = model,
            tokens = tokens,
        )
    }

    private fun start(service: TrimeInputMethodService) {
        val context = service.applicationContext
        if (
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            toast(context, "需要麦克风权限。授权后回到键盘，再试一次语音", Toast.LENGTH_LONG)
            context.startActivity(
                Intent(context, MicPermissionActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            return
        }

        val selected = getSelectedPrimaryModel(context)
        val xAsrModel = if (selected == PrimaryModel.XASR) findXAsrModel(context) else null
        val senseVoiceModel = findSenseVoiceModel(context)
        val dir = modelDir(context)
        val bundled = hasBundledModel(context)

        val useStandaloneSenseVoice = selected == PrimaryModel.SENSEVOICE && senseVoiceModel != null
        val useXAsr = selected == PrimaryModel.XASR && xAsrModel != null
        if (!useStandaloneSenseVoice && !useXAsr && !modelReady(dir) && !bundled) {
            toast(context, "语音模型缺失，请重新安装完整版 APK", Toast.LENGTH_LONG)
            return
        }

        if (!sessionStarting.compareAndSet(false, true)) return
        if (isListening) {
            sessionStarting.set(false)
            return
        }

        mainHandler.removeCallbacks(releaseIdle)
        stopRequested = false
        setPhase(Phase.PREPARING)
        listenJob =
            scope.launch(Dispatchers.IO) {
                try {
                    runCatching {
                        when {
                            useStandaloneSenseVoice && senseVoiceModel != null -> {
                                Timber.i("Using standalone SenseVoice offline model: %s", senseVoiceModel.model.name)
                                runOfflineSession(service, senseVoiceModel)
                            }

                            useXAsr && xAsrModel != null -> {
                                Timber.i("Using selected X-ASR model: %s", xAsrModel.encoder.name)
                                val secondPass = if (isSecondPassEnabled(context)) senseVoiceModel else null
                                runStreamingSession(service, xAsrModel, secondPass)
                            }

                            else -> {
                                if (selected != PrimaryModel.PARAFORMER) {
                                    toast(context, "所选模型未就绪，已自动回退到 Paraformer")
                                }
                                if (!modelReady(dir)) toast(context, "首次使用，正在解压语音模型…")
                                ensureInstalled(context, dir)
                                Timber.i("Using bundled Paraformer model: %s", MODEL_DIR_NAME)
                                val secondPass = if (isSecondPassEnabled(context)) senseVoiceModel else null
                                runStreamingSession(service, paraformerModel(dir), secondPass)
                            }
                        }
                    }.onFailure {
                        Timber.e(it, "voice session failed")
                        showComposing(service, "")
                        val message =
                            when (it) {
                                is SecurityException -> "无法访问麦克风，请在系统设置中允许同文使用麦克风"
                                is IllegalStateException -> "麦克风被占用，请关闭其他正在录音的应用后重试"
                                else -> "语音识别出了点问题，请再试一次"
                            }
                        toast(context, message, Toast.LENGTH_LONG)
                    }
                } finally {
                    sessionStarting.set(false)
                    setPhase(Phase.IDLE)
                    mainHandler.postDelayed(releaseIdle, IDLE_RELEASE_MS)
                }
            }
    }

    private fun getRecognizer(model: VoiceModel): OnlineRecognizer = synchronized(modelLock) {
        if (recognizer != null && activeModelKey != model.key) {
            recognizer?.release()
            recognizer = null
            activeModelKey = null
        }
        recognizer ?: run {
            val modelConfig =
                if (model.isTransducer && model.joiner != null) {
                    OnlineModelConfig(
                        transducer =
                        OnlineTransducerModelConfig(
                            encoder = model.encoder.absolutePath,
                            decoder = model.decoder.absolutePath,
                            joiner = model.joiner.absolutePath,
                        ),
                        tokens = model.tokens.absolutePath,
                        numThreads = 2,
                        provider = "cpu",
                    )
                } else {
                    OnlineModelConfig(
                        paraformer =
                        OnlineParaformerModelConfig(
                            encoder = model.encoder.absolutePath,
                            decoder = model.decoder.absolutePath,
                        ),
                        tokens = model.tokens.absolutePath,
                        numThreads = 2,
                        provider = "cpu",
                        modelType = "paraformer",
                    )
                }
            val config =
                OnlineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                    modelConfig = modelConfig,
                    endpointConfig =
                    EndpointConfig(
                        rule1 = EndpointRule(false, 1.8f, 0.0f),
                        rule2 = EndpointRule(true, 0.7f, 0.0f),
                        rule3 = EndpointRule(false, 0.0f, 20.0f),
                    ),
                    enableEndpoint = true,
                    decodingMethod = "greedy_search",
                )
            OnlineRecognizer(config = config).also {
                recognizer = it
                activeModelKey = model.key
            }
        }
    }

    private fun getOfflineRecognizer(model: OfflineVoiceModel): OfflineRecognizer = synchronized(modelLock) {
        if (offlineRecognizer != null && activeOfflineModelKey != model.key) {
            offlineRecognizer?.release()
            offlineRecognizer = null
            activeOfflineModelKey = null
        }
        offlineRecognizer ?: run {
            val config =
                OfflineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                    modelConfig =
                    OfflineModelConfig(
                        senseVoice =
                        OfflineSenseVoiceModelConfig(
                            model = model.model.absolutePath,
                            language = "auto",
                            useInverseTextNormalization = true,
                        ),
                        tokens = model.tokens.absolutePath,
                        numThreads = 4,
                        provider = "cpu",
                    ),
                    decodingMethod = "greedy_search",
                )
            OfflineRecognizer(config = config).also {
                offlineRecognizer = it
                activeOfflineModelKey = model.key
            }
        }
    }

    private fun decodeOfflineSamples(
        model: OfflineVoiceModel,
        samples: FloatArray,
    ): String {
        if (samples.size < SAMPLE_RATE / 5) return ""
        var stream: OfflineStream? = null
        return try {
            val rec = getOfflineRecognizer(model)
            stream = rec.createStream()
            stream.acceptWaveform(samples, SAMPLE_RATE)
            rec.decode(stream)
            rec.getResult(stream).text.trim()
        } catch (e: Throwable) {
            Timber.e(e, "offline SenseVoice decode failed")
            ""
        } finally {
            runCatching { stream?.release() }
        }
    }

    private fun flattenChunks(chunks: List<FloatArray>): FloatArray {
        val total = chunks.sumOf { it.size }
        val out = FloatArray(total)
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(out, offset)
            offset += chunk.size
        }
        return out
    }

    private fun commit(
        service: TrimeInputMethodService,
        text: String,
    ) {
        if (text.isBlank()) return
        mainHandler.post {
            val ic = service.currentInputConnection ?: return@post
            ic.commitText(text, 1)
        }
    }

    private fun showComposing(
        service: TrimeInputMethodService,
        text: String,
    ) {
        mainHandler.post {
            val ic = service.currentInputConnection ?: return@post
            if (text.isEmpty()) {
                runCatching {
                    ic.setComposingText("", 1)
                    ic.finishComposingText()
                }
            } else {
                ic.setComposingText(text, 1)
            }
        }
    }

    private fun withOptionalSpace(
        previous: String,
        next: String,
    ): String {
        if (previous.isEmpty() || next.isEmpty()) return next
        val last = previous.last()
        val first = next.first()
        val needSpace =
            last.isLetterOrDigit() &&
                first.isLetterOrDigit() &&
                (last.code < 0x2E80) &&
                (first.code < 0x2E80)
        return if (needSpace) " $next" else next
    }

    @android.annotation.SuppressLint("MissingPermission")
    private suspend fun runOfflineSession(
        service: TrimeInputMethodService,
        model: OfflineVoiceModel,
    ) {
        val context = service.applicationContext
        val loading = scope.async { getOfflineRecognizer(model) }
        var record: AudioRecord? = null
        var recordingStarted = false
        try {
            val minBuf =
                AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
            if (minBuf <= 0) {
                toast(context, "当前设备不支持语音录音")
                return
            }
            val audioRecord =
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, SAMPLE_RATE),
                )
            record = audioRecord
            if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                toast(context, "无法打开麦克风")
                return
            }

            val buffer = ShortArray(SAMPLE_RATE / 10)
            val recorded = ArrayList<FloatArray>()
            var totalSamples = 0
            val startMs = SystemClock.elapsedRealtime()
            var lastSpeechAt = startMs
            var heardSpeech = false

            audioRecord.startRecording()
            recordingStarted = true
            setPhase(Phase.LISTENING)
            showComposing(service, preview(""))

            while (
                currentCoroutineContext()[Job]?.isActive != false &&
                !stopRequested &&
                SystemClock.elapsedRealtime() - startMs < MAX_SECONDS * 1000L
            ) {
                val now = SystemClock.elapsedRealtime()
                if (!holdMode) {
                    if (heardSpeech && now - lastSpeechAt >= AUTO_STOP_AFTER_SPEECH_SILENCE_MS) break
                    if (!heardSpeech && now - lastSpeechAt >= AUTO_STOP_NO_SPEECH_MS) break
                }

                val n = audioRecord.read(buffer, 0, buffer.size)
                if (n < 0) error("microphone read failed: $n")
                if (n == 0) continue

                val samples = FloatArray(n) { buffer[it] / 32768f }
                var sum = 0f
                for (x in samples) sum += x * x
                val rms = kotlin.math.sqrt(sum / n)
                val target = (rms * 7f).coerceIn(0f, 1f)
                level = if (target > level) target else level * 0.75f + target * 0.25f
                if (rms > 0.015f) {
                    heardSpeech = true
                    lastSpeechAt = now
                }
                if (totalSamples < MAX_SECOND_PASS_SAMPLES) {
                    recorded.add(samples)
                    totalSamples += n
                }
            }

            setPhase(Phase.FINISHING, correcting = true)
            loading.await()
            val rawText = decodeOfflineSamples(model, flattenChunks(recorded))
            val text = ensurePunctuation(context, modelDir(context), rawText)
            showComposing(service, "")
            if (text.isNotBlank()) {
                commit(service, text)
                toast(context, "已完成")
            } else {
                toast(context, if (holdMode) "没有识别到内容，请按住空格再说一次" else "没有识别到内容，点语音键再说一次")
            }
        } finally {
            record?.let {
                if (recordingStarted) runCatching { it.stop() }
                runCatching { it.release() }
            }
        }
    }

    // RECORD_AUDIO is checked in start() before the session begins.
    @android.annotation.SuppressLint("MissingPermission")
    private suspend fun runStreamingSession(
        service: TrimeInputMethodService,
        model: VoiceModel,
        secondPassModel: OfflineVoiceModel?,
    ) {
        val context = service.applicationContext
        val loading = scope.async { getRecognizer(model) }
        val offlineLoading = secondPassModel?.let { scope.async { runCatching { getOfflineRecognizer(it) } } }
        var createdStream: OnlineStream? = null
        var record: AudioRecord? = null
        var recordingStarted = false
        try {
            val minBuf =
                AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
            if (minBuf <= 0) {
                toast(context, "当前设备不支持语音录音")
                return
            }
            val audioRecord =
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, SAMPLE_RATE),
                )
            record = audioRecord
            if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                toast(context, "无法打开麦克风")
                return
            }

            val buffer = ShortArray(SAMPLE_RATE / 10)
            val updateLevel = { samples: FloatArray, n: Int ->
                var sum = 0f
                for (x in samples) sum += x * x
                val rms = kotlin.math.sqrt(sum / n)
                val target = (rms * 7f).coerceIn(0f, 1f)
                level = if (target > level) target else level * 0.75f + target * 0.25f
            }
            var lastShown = ""
            var lastCommitted = ""
            var held = ""
            val punctDir = modelDir(context)
            val usePunctuation = true
            val punct = { raw: String -> if (usePunctuation) ensurePunctuation(context, punctDir, raw) else raw }
            val utteranceChunks = ArrayList<FloatArray>()
            var utteranceSamples = 0
            fun resetUtteranceBuffer() {
                utteranceChunks.clear()
                utteranceSamples = 0
            }
            fun bufferUtterance(samples: FloatArray) {
                if (secondPassModel != null && utteranceSamples < MAX_SECOND_PASS_SAMPLES) {
                    utteranceChunks.add(samples)
                    utteranceSamples += samples.size
                }
            }
            fun refineWithSecondPass(fallbackRaw: String): String {
                val off = secondPassModel ?: return fallbackRaw
                if (utteranceSamples < SAMPLE_RATE / 5) return fallbackRaw
                val prevPhase = phase
                setPhase(prevPhase, correcting = true)
                return try {
                    val refined = decodeOfflineSamples(off, flattenChunks(utteranceChunks))
                    refined.ifBlank { fallbackRaw }
                } finally {
                    setPhase(prevPhase, correcting = false)
                }
            }

            var committedAny = false
            var heardSpeech = false
            var lastActivityAt = SystemClock.elapsedRealtime()
            var silenceReminderShown = false
            val startMs = SystemClock.elapsedRealtime()

            audioRecord.startRecording()
            recordingStarted = true
            setPhase(Phase.LISTENING)
            showComposing(service, preview(held))

            val pending = ArrayList<FloatArray>()
            var pendingSamples = 0
            val maxPendingSamples = SAMPLE_RATE * 15
            if (!loading.isCompleted) toast(context, STATUS_LOADING)
            while (!loading.isCompleted && !stopRequested && currentCoroutineContext()[Job]?.isActive != false) {
                val n = audioRecord.read(buffer, 0, buffer.size)
                if (n < 0) error("microphone read failed: $n")
                if (n == 0) continue
                val samples = FloatArray(n) { buffer[it] / 32768f }
                updateLevel(samples, n)
                if (pendingSamples < maxPendingSamples) {
                    pending.add(samples)
                    pendingSamples += samples.size
                }
                bufferUtterance(samples)
            }
            if (stopRequested) return
            val rec = loading.await()
            val stream = rec.createStream().also { createdStream = it }
            for (chunk in pending) stream.acceptWaveform(chunk, SAMPLE_RATE)
            pending.clear()
            while (rec.isReady(stream)) {
                rec.decode(stream)
            }
            lastActivityAt = SystemClock.elapsedRealtime()

            while (
                currentCoroutineContext()[Job]?.isActive != false &&
                !stopRequested &&
                SystemClock.elapsedRealtime() - startMs < MAX_SECONDS * 1000L
            ) {
                val now = SystemClock.elapsedRealtime()
                if (!holdMode) {
                    if (heardSpeech && now - lastActivityAt >= AUTO_STOP_AFTER_SPEECH_SILENCE_MS) break
                    if (!heardSpeech && now - lastActivityAt >= AUTO_STOP_NO_SPEECH_MS) break
                }

                val n = audioRecord.read(buffer, 0, buffer.size)
                if (n < 0) error("microphone read failed: $n")
                if (n == 0) continue

                val samples = FloatArray(n) { buffer[it] / 32768f }
                updateLevel(samples, n)
                bufferUtterance(samples)
                stream.acceptWaveform(samples, SAMPLE_RATE)
                while (rec.isReady(stream)) {
                    rec.decode(stream)
                }

                val text = rec.getResult(stream).text.trim()
                if (rec.isEndpoint(stream)) {
                    if (text.isNotBlank()) {
                        if (secondPassModel != null) {
                            offlineLoading?.await()
                            val refined = refineWithSecondPass(text)
                            val toCommit = ensurePunctuation(context, punctDir, refined)
                            commit(service, withOptionalSpace(lastCommitted, toCommit))
                            lastCommitted = toCommit
                            committedAny = true
                            held = ""
                        } else if (text != held) {
                            val older = VoiceText.commitHeld(held, text, punct)
                            if (older.isNotBlank()) {
                                commit(service, withOptionalSpace(lastCommitted, older))
                                lastCommitted = older
                                committedAny = true
                            }
                            held = text
                        }
                        heardSpeech = true
                        lastActivityAt = SystemClock.elapsedRealtime()
                        silenceReminderShown = false
                    }
                    resetUtteranceBuffer()
                    lastShown = ""
                    rec.reset(stream)
                    showComposing(service, preview(held))
                } else if (text != lastShown) {
                    lastShown = text
                    if (text.isNotBlank()) {
                        heardSpeech = true
                        lastActivityAt = SystemClock.elapsedRealtime()
                        silenceReminderShown = false
                        showComposing(service, VoiceText.glue(held, text))
                    } else if (lastShown.isEmpty()) {
                        showComposing(service, preview(held))
                    }
                }

                if (
                    !heardSpeech &&
                    !silenceReminderShown &&
                    SystemClock.elapsedRealtime() - lastActivityAt >= NO_SPEECH_REMINDER_MS
                ) {
                    silenceReminderShown = true
                    toast(context, "还没听到内容，请靠近麦克风、说完后再稍停一下")
                }
            }

            if (
                !stopRequested &&
                SystemClock.elapsedRealtime() - startMs >= MAX_SECONDS * 1000L
            ) {
                toast(context, "已达 5 分钟上限，正在结束")
            }

            setPhase(Phase.FINISHING, correcting = secondPassModel != null)
            stream.acceptWaveform(FloatArray(SAMPLE_RATE / 2), SAMPLE_RATE)
            stream.inputFinished()
            while (rec.isReady(stream)) {
                rec.decode(stream)
            }
            val finalText = rec.getResult(stream).text.trim().ifBlank { lastShown.trim() }
            if (secondPassModel != null && (finalText.isNotBlank() || utteranceSamples >= SAMPLE_RATE / 5)) {
                offlineLoading?.await()
                val refined = refineWithSecondPass(finalText)
                val toCommit = ensurePunctuation(context, punctDir, refined)
                if (toCommit.isNotBlank()) {
                    commit(service, withOptionalSpace(lastCommitted, toCommit))
                    lastCommitted = toCommit
                    committedAny = true
                }
                held = ""
            } else {
                if (finalText.isNotBlank() && finalText != held) {
                    val older = VoiceText.commitHeld(held, finalText, punct)
                    if (older.isNotBlank()) {
                        commit(service, withOptionalSpace(lastCommitted, older))
                        lastCommitted = older
                        committedAny = true
                    }
                    held = finalText
                }
                val last = VoiceText.finishHeld(held, punct)
                if (last.isNotBlank()) {
                    commit(service, withOptionalSpace(lastCommitted, last))
                    committedAny = true
                }
            }
            showComposing(service, "")
            if (committedAny) {
                toast(context, "已完成")
            } else {
                toast(context, if (holdMode) "没有识别到内容，请按住空格再说一次" else "没有识别到内容，点语音键再说一次")
            }
        } finally {
            record?.let {
                if (recordingStarted) runCatching { it.stop() }
                runCatching { it.release() }
            }
            runCatching { createdStream?.release() }
        }
    }

    /** The model may be packaged inside the APK (assets/MODEL_DIR_NAME). */
    private fun hasBundledModel(context: Context): Boolean = runCatching {
        context.assets.list(MODEL_DIR_NAME)?.toSet()?.containsAll(MODEL_FILES) == true
    }.getOrDefault(false)

    private fun installBundledModel(
        context: Context,
        dir: File,
    ) {
        dir.mkdirs()
        for (name in MODEL_FILES) {
            val tmp = File(dir, "$name.part")
            context.assets.open("$MODEL_DIR_NAME/$name").use { input ->
                tmp.outputStream().use { output -> input.copyTo(output, 1 shl 20) }
            }
            val target = File(dir, name)
            target.delete()
            check(tmp.renameTo(target)) { "无法写入 $name" }
        }
    }
}
