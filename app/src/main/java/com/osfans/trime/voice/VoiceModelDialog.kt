/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.voice

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import splitties.dimensions.dp

/**
 * In-keyboard quick popup for switching the voice recognition model, toggling SenseVoice
 * second-pass correction, and downloading (Plan A) or importing local archives (Plan B)
 * for any model not yet installed.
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
        val paraformerReady = SherpaVoice.isParaformerInstalled(context)
        val xAsrReady = SherpaVoice.isXAsrInstalled(context)
        val senseVoiceReady = SherpaVoice.isSenseVoiceInstalled(context)
        val secondPassChecked = SherpaVoice.isSecondPassEnabled(context)

        fun isReady(model: SherpaVoice.PrimaryModel): Boolean =
            when (model) {
                SherpaVoice.PrimaryModel.PARAFORMER -> paraformerReady
                SherpaVoice.PrimaryModel.XASR -> xAsrReady
                SherpaVoice.PrimaryModel.SENSEVOICE -> senseVoiceReady
            }

        var focusedModel = selectedModel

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
                    if (paraformerReady) "Paraformer int8（已安装）" else "Paraformer int8（未安装）",
                    "边说边出字，轻量省内存",
                ),
                Triple(
                    SherpaVoice.PrimaryModel.XASR,
                    if (xAsrReady) "X-ASR 480ms int8（已安装）" else "X-ASR 480ms int8（未安装）",
                    "中英流式自带标点，推荐主力",
                ),
                Triple(
                    SherpaVoice.PrimaryModel.SENSEVOICE,
                    if (senseVoiceReady) "SenseVoice int8（已安装）" else "SenseVoice int8（未安装）",
                    "整句识别，支持粤/日/韩",
                ),
            )

        val buttonIdByModel = HashMap<SherpaVoice.PrimaryModel, Int>()
        for ((model, title, subtitle) in options) {
            val rb =
                RadioButton(context).apply {
                    id = View.generateViewId()
                    text = "$title\n$subtitle"
                    textSize = 14f
                    setPadding(context.dp(4), context.dp(8), context.dp(4), context.dp(8))
                }
            buttonIdByModel[model] = rb.id
            radioGroup.addView(rb)
        }
        buttonIdByModel[selectedModel]?.let { radioGroup.check(it) }
        container.addView(radioGroup)

        // Plan A + B install panel (shown when the selected model isn't installed yet)
        val installPanel =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, context.dp(10), 0, context.dp(4))
            }
        val installHint =
            TextView(context).apply {
                textSize = 12f
                alpha = 0.85f
                setPadding(0, 0, 0, context.dp(6))
            }
        val progressBar =
            ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                visibility = View.GONE
            }
        val progressText =
            TextView(context).apply {
                textSize = 12f
                visibility = View.GONE
                setPadding(0, context.dp(2), 0, context.dp(6))
            }
        val actionRow =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
            }
        val btnDownload =
            Button(context).apply {
                text = "下载并安装"
                textSize = 12f
                isAllCaps = false
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
        val btnImport =
            Button(context).apply {
                text = "导入本地包"
                textSize = 12f
                isAllCaps = false
                layoutParams =
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = context.dp(6)
                    }
            }
        val btnOpenBrowser =
            Button(context).apply {
                text = "浏览器下载"
                textSize = 12f
                isAllCaps = false
                layoutParams =
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = context.dp(6)
                    }
            }
        actionRow.addView(btnDownload)
        actionRow.addView(btnImport)
        actionRow.addView(btnOpenBrowser)
        installPanel.addView(installHint)
        installPanel.addView(progressBar)
        installPanel.addView(progressText)
        installPanel.addView(actionRow)
        container.addView(installPanel)

        val secondPassSwitch =
            Switch(context).apply {
                text =
                    if (senseVoiceReady) {
                        "SenseVoice 二次矫正（停顿/整句精修）"
                    } else {
                        "SenseVoice 二次矫正（需先安装 SenseVoice）"
                    }
                textSize = 14f
                isEnabled = senseVoiceReady && selectedModel != SherpaVoice.PrimaryModel.SENSEVOICE
                isChecked = senseVoiceReady && secondPassChecked && selectedModel != SherpaVoice.PrimaryModel.SENSEVOICE
                setPadding(0, context.dp(12), 0, context.dp(4))
            }
        container.addView(secondPassSwitch)

        val tipText =
            TextView(context).apply {
                textSize = 12f
                alpha = 0.72f
                setPadding(0, context.dp(4), 0, 0)
            }
        container.addView(tipText)

        var dialogRef: AlertDialog? = null

        fun refreshUi(model: SherpaVoice.PrimaryModel) {
            focusedModel = model
            val ready = isReady(model)
            val spec = VoiceModelDownloader.SPECS.getValue(model)
            installPanel.visibility = if (ready) View.GONE else View.VISIBLE
            installHint.text = "未安装 ${model.displayName}（${spec.approxSize}）。可直接下载自动解压，或先用浏览器下载后导入本地包（支持 .tar.bz2 / .zip）。"

            val allowSecondPass = senseVoiceReady && model != SherpaVoice.PrimaryModel.SENSEVOICE
            secondPassSwitch.isEnabled = allowSecondPass
            if (!allowSecondPass) secondPassSwitch.isChecked = false

            tipText.text =
                when {
                    !ready -> "安装完成后会自动启用，无需手动拷进 Android/data 目录"
                    model == SherpaVoice.PrimaryModel.SENSEVOICE -> "当前已是整句模式，无需额外二次矫正"
                    model == SherpaVoice.PrimaryModel.XASR -> "X-ASR 已自带标点；一般无需开启 SenseVoice 二次矫正"
                    senseVoiceReady -> "开启后流式边说边出字，停顿和结束时用 SenseVoice 重认一遍"
                    else -> "如需二次矫正，请先点选 SenseVoice 并完成下载或导入"
                }

            dialogRef?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = ready
        }

        btnDownload.setOnClickListener {
            val target = focusedModel
            progressBar.visibility = View.VISIBLE
            progressText.visibility = View.VISIBLE
            progressBar.isIndeterminate = false
            progressBar.progress = 0
            btnDownload.isEnabled = false
            btnImport.isEnabled = false
            btnOpenBrowser.isEnabled = false
            VoiceModelDownloader.downloadAndInstall(
                context = context,
                model = target,
                onProgress = { pct, status ->
                    progressText.text = status
                    if (pct < 0) {
                        progressBar.isIndeterminate = true
                    } else {
                        progressBar.isIndeterminate = false
                        progressBar.progress = pct
                    }
                },
                onComplete = { result ->
                    progressBar.visibility = View.GONE
                    btnDownload.isEnabled = true
                    btnImport.isEnabled = true
                    btnOpenBrowser.isEnabled = true
                    result
                        .onSuccess {
                            SherpaVoice.setSelectedPrimaryModel(context, target)
                            Toast.makeText(context.applicationContext, "${target.displayName} 安装成功，已切换！", Toast.LENGTH_SHORT).show()
                            dialogRef?.dismiss()
                        }.onFailure { err ->
                            progressText.text = "失败：${err.message ?: err.javaClass.simpleName}"
                        }
                },
            )
        }

        btnImport.setOnClickListener {
            val target = focusedModel
            dialogRef?.dismiss()
            VoiceModelImportActivity.launch(context, target)
        }

        btnOpenBrowser.setOnClickListener {
            val spec = VoiceModelDownloader.SPECS.getValue(focusedModel)
            runCatching {
                val intent =
                    Intent(Intent.ACTION_VIEW, Uri.parse(spec.downloadUrl)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                context.startActivity(intent)
                dialogRef?.dismiss()
            }.onFailure {
                Toast.makeText(context.applicationContext, "无法打开浏览器", Toast.LENGTH_SHORT).show()
            }
        }

        radioGroup.setOnCheckedChangeListener { _, checkedId ->
            val picked = buttonIdByModel.entries.firstOrNull { it.value == checkedId }?.key ?: return@setOnCheckedChangeListener
            refreshUi(picked)
        }

        val dialog =
            AlertDialog
                .Builder(context)
                .setTitle("语音识别模型")
                .setView(container)
                .setNegativeButton("关闭") { _, _ -> VoiceModelDownloader.cancelActiveDownload() }
                .setPositiveButton("确定") { _, _ ->
                    val checkedId = radioGroup.checkedRadioButtonId
                    val newModel =
                        buttonIdByModel.entries.firstOrNull { it.value == checkedId }?.key
                            ?: SherpaVoice.PrimaryModel.XASR
                    if (!isReady(newModel)) {
                        Toast.makeText(context.applicationContext, "请先下载或导入 ${newModel.displayName}", Toast.LENGTH_SHORT).show()
                        return@setPositiveButton
                    }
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

        dialogRef = dialog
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
        refreshUi(selectedModel)
    }
}