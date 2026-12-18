/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.voice

import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import splitties.dimensions.dp

/**
 * In-keyboard quick popup for switching the voice recognition model and toggling
 * SenseVoice second-pass whole-sentence correction without leaving the input field.
 *
 * Attach it to an anchor view inside the IME window (e.g. a toolbar button click or
 * voice key long-press) so the dialog attaches to the IME window token cleanly.
 */
object VoiceModelDialog {
    @Volatile
    private var activeDialog: AlertDialog? = null

    fun show(
        context: Context,
        anchorView: View,
    ) {
        val windowToken = anchorView.windowToken ?: return
        activeDialog?.dismiss()

        val selectedModel = SherpaVoice.getSelectedPrimaryModel(context)
        val xAsrReady = SherpaVoice.isXAsrInstalled(context)
        val senseVoiceReady = SherpaVoice.isSenseVoiceInstalled(context)
        val secondPassChecked = SherpaVoice.isSecondPassEnabled(context)

        val paddingH = context.dp(20)
        val paddingV = context.dp(12)

        val container =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(paddingH, paddingV, paddingH, paddingV / 2)
            }

        val modelLabel =
            TextView(context).apply {
                text = "主识别模型"
                textSize = 13f
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, 0, 0, context.dp(6))
            }
        container.addView(modelLabel)

        val radioGroup =
            RadioGroup(context).apply {
                orientation = RadioGroup.VERTICAL
            }

        val options =
            listOf(
                Triple(
                    SherpaVoice.PrimaryModel.PARAFORMER,
                    "Paraformer int8（内置）",
                    "边说边出字，快且省内存",
                ),
                Triple(
                    SherpaVoice.PrimaryModel.XASR,
                    if (xAsrReady) "X-ASR 流式" else "X-ASR 流式（未安装）",
                    if (xAsrReady) "自带标点，外部模型较重" else "请放到 sherpa-x-asr-zh-en 目录",
                ),
                Triple(
                    SherpaVoice.PrimaryModel.SENSEVOICE,
                    if (senseVoiceReady) "SenseVoice int8（整句）" else "SenseVoice int8（未安装）",
                    if (senseVoiceReady) "说完后整句出字，更快更准" else "请放到 sherpa-sense-voice-zh-en-ja-ko-yue 目录",
                ),
            )

        val buttonIdByModel = HashMap<SherpaVoice.PrimaryModel, Int>()
        for ((model, title, subtitle) in options) {
            val available =
                when (model) {
                    SherpaVoice.PrimaryModel.PARAFORMER -> true
                    SherpaVoice.PrimaryModel.XASR -> xAsrReady
                    SherpaVoice.PrimaryModel.SENSEVOICE -> senseVoiceReady
                }
            val rb =
                RadioButton(context).apply {
                    id = View.generateViewId()
                    text = "$title\n$subtitle"
                    textSize = 14f
                    isEnabled = available
                    setPadding(context.dp(4), context.dp(8), context.dp(4), context.dp(8))
                }
            buttonIdByModel[model] = rb.id
            radioGroup.addView(rb)
        }
        buttonIdByModel[selectedModel]?.let { radioGroup.check(it) }
        container.addView(radioGroup)

        val secondPassSwitch =
            Switch(context).apply {
                text =
                    if (senseVoiceReady) {
                        "SenseVoice 二次矫正（停顿/整句精修）"
                    } else {
                        "SenseVoice 二次矫正（需先放置模型）"
                    }
                textSize = 14f
                isEnabled = senseVoiceReady && selectedModel != SherpaVoice.PrimaryModel.SENSEVOICE
                isChecked = senseVoiceReady && secondPassChecked && selectedModel != SherpaVoice.PrimaryModel.SENSEVOICE
                setPadding(0, context.dp(14), 0, context.dp(4))
            }
        container.addView(secondPassSwitch)

        val tipText =
            TextView(context).apply {
                textSize = 12f
                alpha = 0.72f
                text =
                    when {
                        selectedModel == SherpaVoice.PrimaryModel.SENSEVOICE ->
                            "当前已是整句模式，无需额外二次矫正"
                        senseVoiceReady ->
                            "开启后流式边说边出字，停顿和结束时用 SenseVoice 重认一遍"
                        else ->
                            "将 model.int8.onnx 与 tokens.txt 放入 Android/data/com.osfans.trime/files/sherpa-sense-voice-zh-en-ja-ko-yue"
                    }
                setPadding(0, context.dp(4), 0, 0)
            }
        container.addView(tipText)

        radioGroup.setOnCheckedChangeListener { _, checkedId ->
            val picked = buttonIdByModel.entries.firstOrNull { it.value == checkedId }?.key ?: return@setOnCheckedChangeListener
            val allowSecondPass = senseVoiceReady && picked != SherpaVoice.PrimaryModel.SENSEVOICE
            secondPassSwitch.isEnabled = allowSecondPass
            if (!allowSecondPass) {
                secondPassSwitch.isChecked = false
            }
            tipText.text =
                when {
                    picked == SherpaVoice.PrimaryModel.SENSEVOICE ->
                        "当前已是整句模式，无需额外二次矫正"
                    senseVoiceReady ->
                        "开启后流式边说边出字，停顿和结束时用 SenseVoice 重认一遍"
                    else ->
                        "请先放入 SenseVoice 模型目录后再开启二次矫正"
                }
        }

        val dialog =
            AlertDialog
                .Builder(context)
                .setTitle("语音识别模型")
                .setView(container)
                .setNegativeButton("取消", null)
                .setPositiveButton("确定") { _, _ ->
                    val checkedId = radioGroup.checkedRadioButtonId
                    val newModel =
                        buttonIdByModel.entries.firstOrNull { it.value == checkedId }?.key
                            ?: SherpaVoice.PrimaryModel.PARAFORMER
                    val newSecondPass = secondPassSwitch.isEnabled && secondPassSwitch.isChecked
                    SherpaVoice.setSelectedPrimaryModel(context, newModel)
                    SherpaVoice.setSecondPassEnabled(context, newSecondPass)
                    val summary =
                        buildString {
                            append("已切换：")
                            append(newModel.displayName)
                            if (newSecondPass) append(" + SenseVoice 矫正")
                        }
                    Toast.makeText(context.applicationContext, summary, Toast.LENGTH_SHORT).show()
                }.create()

        dialog.window?.apply {
            attributes =
                attributes.apply {
                    token = windowToken
                    type = WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG
                }
            addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        }
        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
        }
        activeDialog = dialog
        dialog.show()
    }
}