/*
 * SPDX-FileCopyrightText: 2024 - 2026 k2-fsa / Rime community
 * SPDX-License-Identifier: Apache-2.0
 */

package com.k2fsa.sherpa.onnx

class OfflineStream(
    @Volatile
    var ptr: Long,
) {
    private val lock = Any()

    fun acceptWaveform(
        samples: FloatArray,
        sampleRate: Int,
    ) = synchronized(lock) {
        check(ptr != 0L) { "OfflineStream has already been released" }
        acceptWaveform(ptr, samples, sampleRate)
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

    private external fun acceptWaveform(
        ptr: Long,
        samples: FloatArray,
        sampleRate: Int,
    )

    private external fun delete(ptr: Long)

    companion object {
        init {
            System.loadLibrary("sherpa-onnx-jni")
        }
    }
}
