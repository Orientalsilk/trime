/*
 * SPDX-FileCopyrightText: 2024 - 2026 k2-fsa / Rime community
 * SPDX-License-Identifier: Apache-2.0
 */

package com.k2fsa.sherpa.onnx

class OfflineStream(
    var ptr: Long,
) {
    fun acceptWaveform(
        samples: FloatArray,
        sampleRate: Int,
    ) = acceptWaveform(ptr, samples, sampleRate)

    protected fun finalize() {
        if (ptr != 0L) {
            delete(ptr)
            ptr = 0L
        }
    }

    fun release() = finalize()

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
