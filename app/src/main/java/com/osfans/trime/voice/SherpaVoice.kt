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
import com.k2fsa.sherpa.onnx.OfflinePunctuation
import com.k2fsa.sherpa.onnx.OfflinePunctuationConfig
import com.k2fsa.sherpa.onnx.OfflinePunctuationModelConfig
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
 * Offline streaming voice input powered by sherpa-onnx (prebuilt libraries).
 *
 * Supports the bundled Paraformer model (`sherpa-paraformer-zh-en`) and an optional external
 * X-ASR streaming transducer placed in `sherpa-x-asr-zh-en` under the app's external files dir.
 * When `sherpa-x-asr-zh-en` contains encoder/decoder/joiner `.onnx` files and `tokens.txt`, it
 * is used automatically (and skips separate punctuation because X-ASR emits punctuation/casing).
 * Rename the folder (e.g. to `sherpa-x-asr-zh-en.off`) to switch back to Paraformer for comparison.
 */
object SherpaVoice {
    private const val SAMPLE_RATE = 16000
    private const val STATUS_LOADING = "正在准备语音识别…"
    private const val NO_SPEECH_REMINDER_MS = 6_000L
    private const val AUTO_STOP_AFTER_SPEECH_SILENCE_MS = 2_500L
    private const val AUTO_STOP_NO_SPEECH_MS = 12_000L
    private const val MAX_SECONDS = 300
    private const val IDLE_RELEASE_MS = 10 * 60_000L
    private const val PUNCT = "punct.int8.onnx"
    private const val MODEL_DIR_NAME = "sherpa-paraformer-zh-en"
    private const val XASR_DIR_NAME = "sherpa-x-asr-zh-en"
    private const val ENCODER = "encoder.int8.onnx"
    private const val DECODER = "decoder.int8.onnx"
    private const val TOKENS = "tokens.txt"
    private val MODEL_FILES = listOf(ENCODER, DECODER, TOKENS)

    private data class VoiceModel(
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

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessionStarting = AtomicBoolean(false)
    private val stateListeners = CopyOnWriteArraySet<() -> Unit>()

    /** What the voice session is doing, for the on-key indicator. */
    enum class Phase { IDLE, PREPARING, LISTENING, FINISHING }

    @Volatile
    var phase: Phase = Phase.IDLE
        private set

    /** Smoothed microphone level in 0..1, drives the waveform. */
    @Volatile
    var level: Float = 0f
        private set

    private fun setPhase(value: Phase) {
        phase = value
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

    @Volatile
    private var activeToast: Toast? = null

    @Volatile
    private var recognizer: OnlineRecognizer? = null

    @Volatile
    private var activeModelKey: String? = null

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

    private fun getPunctuation(dir: File): OfflinePunctuation? = synchronized(this) {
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

    @Volatile
    private var downloading = false

    private val nativeOk: Boolean by lazy {
        runCatching { System.loadLibrary("sherpa-onnx-jni") }
            .onFailure { Timber.w(it, "sherpa-onnx native library not available") }
            .isSuccess
    }

    private val releaseIdle =
        Runnable {
            if (listenJob?.isActive != true) {
                synchronized(this) {
                    recognizer?.release()
                    recognizer = null
                    activeModelKey = null
                    punctuation?.release()
                    punctuation = null
                }
            }
        }

    val isListening: Boolean
        get() = listenJob?.isActive == true

    private val installLock = Any()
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
     * Gets the model ready in the background (unpack on first run, then load it into memory) so that
     * pressing the voice key can start listening at once. Cheap when everything is already loaded.
     * The model is still dropped after [IDLE_RELEASE_MS] without use, or under memory pressure.
     */
    fun warmUp(context: Context) {
        if (!nativeOk || isListening || sessionStarting.get()) return
        val app = context.applicationContext
        val externalModel = findXAsrModel(app)
        if (
            recognizer != null &&
            activeModelKey == (externalModel?.key ?: paraformerModel(modelDir(app)).key) &&
            (externalModel != null || punctuation != null)
        ) {
            mainHandler.removeCallbacks(releaseIdle)
            mainHandler.postDelayed(releaseIdle, IDLE_RELEASE_MS)
            return
        }
        if (!warming.compareAndSet(false, true)) return
        mainHandler.removeCallbacks(releaseIdle)
        scope.launch(Dispatchers.IO) {
            try {
                if (externalModel != null) {
                    getRecognizer(externalModel)
                } else {
                    val dir = modelDir(app)
                    if (ensureInstalled(app, dir)) {
                        getRecognizer(paraformerModel(dir))
                        getPunctuation(dir)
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

    // Set by the key that is being held, consumed by the next toggle(): the session then runs
    // until the key is released instead of stopping after a pause.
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
            name = XASR_DIR_NAME,
            dir = dir,
            isTransducer = true,
            encoder = encoder,
            decoder = decoder,
            joiner = joiner,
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
        val externalModel = findXAsrModel(context)
        val dir = modelDir(context)
        val bundled = hasBundledModel(context)
        if (externalModel == null && !modelReady(dir) && !bundled) {
            toast(context, "语音模型缺失，请重新安装完整版 APK", Toast.LENGTH_LONG)
            return
        }
        // Avoid overlapping sessions when the key is tapped quickly.
        if (!sessionStarting.compareAndSet(false, true)) {
            return
        }
        if (isListening) {
            sessionStarting.set(false)
            return
        }
        mainHandler.removeCallbacks(releaseIdle)
        stopRequested = false
        phase = Phase.PREPARING
        listenJob =
            scope.launch(Dispatchers.IO) {
                try {
                    runCatching {
                        val activeModel =
                            if (externalModel != null) {
                                Timber.i("Using external sherpa model: %s (%s)", externalModel.name, externalModel.encoder.name)
                                externalModel
                            } else {
                                if (!modelReady(dir)) toast(context, "首次使用，正在解压语音模型…")
                                ensureInstalled(context, dir)
                                Timber.i("Using bundled sherpa model: %s", MODEL_DIR_NAME)
                                paraformerModel(dir)
                            }
                        runSession(service, activeModel)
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
        notifyStateChanged()
    }

    private fun getRecognizer(model: VoiceModel): OnlineRecognizer = synchronized(this) {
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
                        numThreads = 4,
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
                        numThreads = 4,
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

    private fun commit(
        service: TrimeInputMethodService,
        text: String,
    ) {
        if (text.isBlank()) return
        mainHandler.post {
            val ic = service.currentInputConnection ?: return@post
            // commitText replaces the composing preview; finishing it first would keep the preview
            // and then insert the text a second time.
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
                // Clear the preview first: finishing it would commit it as real text.
                runCatching {
                    ic.setComposingText("", 1)
                    ic.finishComposingText()
                }
            } else {
                ic.setComposingText(text, 1)
            }
        }
    }

    /** Insert a space before [next] when the previous committed text ends with a Latin letter/digit. */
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

    // RECORD_AUDIO is checked in start() before the session begins.
    @android.annotation.SuppressLint("MissingPermission")
    private suspend fun runSession(
        service: TrimeInputMethodService,
        model: VoiceModel,
    ) {
        val context = service.applicationContext
        // Already loaded when warmUp() ran in time; otherwise it loads while the microphone is open.
        val loading = scope.async { getRecognizer(model) }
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
            val usePunctuation = !model.isTransducer
            val punct = { raw: String -> punctuate(punctDir, raw, usePunctuation) }
            var committedAny = false
            var heardSpeech = false
            var lastActivityAt = SystemClock.elapsedRealtime()
            var silenceReminderShown = false
            val startMs = SystemClock.elapsedRealtime()

            audioRecord.startRecording()
            recordingStarted = true
            setPhase(Phase.LISTENING)
            // Prefer in-field hint over a second toast so the keyboard feels quieter.
            showComposing(service, preview(held))

            // Keep what is said while the model is still loading, so no words are lost.
            val pending = ArrayList<FloatArray>()
            if (!loading.isCompleted) toast(context, STATUS_LOADING)
            while (!loading.isCompleted && currentCoroutineContext()[Job]?.isActive != false) {
                val n = audioRecord.read(buffer, 0, buffer.size)
                if (n < 0) error("microphone read failed: $n")
                if (n == 0) continue
                val samples = FloatArray(n) { buffer[it] / 32768f }
                updateLevel(samples, n)
                pending.add(samples)
            }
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

                // While the key is held, only releasing it ends the session.
                if (!holdMode) {
                    // Natural end-of-utterance: stop after a short pause once something was recognized.
                    if (heardSpeech && now - lastActivityAt >= AUTO_STOP_AFTER_SPEECH_SILENCE_MS) {
                        break
                    }
                    // No speech at all for a while, stop instead of hanging forever.
                    if (!heardSpeech && now - lastActivityAt >= AUTO_STOP_NO_SPEECH_MS) {
                        break
                    }
                }

                val n = audioRecord.read(buffer, 0, buffer.size)
                if (n < 0) error("microphone read failed: $n")
                if (n == 0) continue

                val samples = FloatArray(n) { buffer[it] / 32768f }
                updateLevel(samples, n)
                stream.acceptWaveform(samples, SAMPLE_RATE)
                while (rec.isReady(stream)) {
                    rec.decode(stream)
                }

                val text = rec.getResult(stream).text.trim()
                if (rec.isEndpoint(stream)) {
                    if (text.isNotBlank()) {
                        if (text != held) {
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

            setPhase(Phase.FINISHING)
            // Flush remaining audio for a clean final result.
            stream.acceptWaveform(FloatArray(SAMPLE_RATE / 2), SAMPLE_RATE)
            stream.inputFinished()
            while (rec.isReady(stream)) {
                rec.decode(stream)
            }
            val finalText = rec.getResult(stream).text.trim().ifBlank { lastShown.trim() }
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
            showComposing(service, "")
            if (committedAny) {
                toast(context, "已完成")
            } else {
                toast(context, if (holdMode) "没有识别到内容，请按住空格再说一次" else "没有识别到内容，点语音键再说一次")
            }
        } finally {
            record?.let {
                if (recordingStarted) {
                    runCatching { it.stop() }
                }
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