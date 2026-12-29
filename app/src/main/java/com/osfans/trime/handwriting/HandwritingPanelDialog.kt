/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.handwriting

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import com.osfans.trime.ime.core.TrimeInputMethodService
import splitties.dimensions.dp

/**
 * In-keyboard handwriting panel docked at the bottom over the keyboard area so the input box
 * stays visible. Adapts automatically to the active Trime theme's text/symbol/accent colors.
 */
object HandwritingPanelDialog {
    @Volatile
    private var activeDialog: AlertDialog? = null

    fun show(
        context: Context,
        anchorView: View,
        service: TrimeInputMethodService,
        textColor: Int = Color.parseColor("#222222"),
        symbolColor: Int = Color.parseColor("#666666"),
        accentBgColor: Int = Color.parseColor("#2B70EE"),
        accentTextColor: Int = Color.WHITE,
    ) {
        val windowToken = anchorView.windowToken ?: return
        activeDialog?.dismiss()

        val resolvedText = if (Color.alpha(textColor) > 0) textColor else Color.parseColor("#222222")
        val resolvedSymbol = if (Color.alpha(symbolColor) > 0) symbolColor else resolvedText
        val isDarkTheme = ColorUtils.calculateLuminance(resolvedText) > 0.45

        val panelBg = if (isDarkTheme) Color.parseColor("#1E2024") else Color.parseColor("#ECEFF1")
        val canvasBg = if (isDarkTheme) Color.parseColor("#2A2D32") else Color.WHITE
        val buttonBg = if (isDarkTheme) Color.parseColor("#353940") else Color.parseColor("#DCE0E5")
        val resolvedAccentBg = if (Color.alpha(accentBgColor) > 0) accentBgColor else buttonBg
        val resolvedAccentText = if (Color.alpha(accentTextColor) > 0) accentTextColor else resolvedText

        fun roundedBg(
            color: Int,
            radiusDp: Float = 8f,
        ): GradientDrawable = GradientDrawable().apply {
            setColor(color)
            cornerRadius = context.dp(radiusDp)
        }

        val root =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(panelBg)
                setPadding(context.dp(10), context.dp(6), context.dp(10), context.dp(8))
            }

        val statusView =
            TextView(context).apply {
                text = "正在检查中文手写模型…"
                textSize = 11.5f
                setTextColor(resolvedSymbol)
                setPadding(context.dp(4), 0, context.dp(4), context.dp(4))
            }
        root.addView(statusView)

        val candidateRow =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
        val candidateScroll =
            HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                addView(candidateRow)
            }
        root.addView(
            candidateScroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                context.dp(40),
            ),
        )

        val canvasView =
            HandwritingCanvasView(context).apply {
                background = roundedBg(canvasBg, 10f)
                applyColors(resolvedText, Color.TRANSPARENT)
                background = roundedBg(canvasBg, 10f)
            }
        root.addView(
            canvasView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                context.dp(180),
            ).apply {
                topMargin = context.dp(4)
                bottomMargin = context.dp(6)
            },
        )

        fun renderCandidates(candidates: List<String>) {
            candidateRow.removeAllViews()
            candidates.forEachIndexed { idx, word ->
                val isFirst = idx == 0
                val btn =
                    Button(context).apply {
                        text = word
                        isAllCaps = false
                        textSize = 16f
                        minWidth = context.dp(46)
                        minHeight = 0
                        minimumHeight = 0
                        setPadding(context.dp(12), context.dp(4), context.dp(12), context.dp(4))
                        setTextColor(if (isFirst) resolvedAccentText else resolvedText)
                        background = roundedBg(if (isFirst) resolvedAccentBg else buttonBg, 8f)
                        setOnClickListener {
                            service.currentInputConnection?.commitText(word, 1)
                            canvasView.clear()
                            candidateRow.removeAllViews()
                        }
                    }
                val lp =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        context.dp(34),
                    ).apply {
                        rightMargin = context.dp(6)
                    }
                candidateRow.addView(btn, lp)
            }
        }

        var modelReady = false
        canvasView.onInkReady = { ink, w, h ->
            if (modelReady) {
                HandwritingEngine.recognize(
                    ink = ink,
                    width = w,
                    height = h,
                    onResult = { candidates ->
                        renderCandidates(candidates)
                        statusView.text = if (candidates.isEmpty()) "未识别到文字，可重试" else "点候选上屏，可多字连写"
                    },
                    onError = { msg -> statusView.text = msg },
                )
            }
        }

        val actionBar =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }

        fun makeAction(
            label: String,
            onClick: () -> Unit,
        ): Button = Button(context).apply {
            text = label
            textSize = 13f
            minHeight = 0
            minimumHeight = 0
            setTextColor(resolvedText)
            background = roundedBg(buttonBg, 8f)
            setOnClickListener { onClick() }
        }

        val dialogRef = arrayOfNulls<AlertDialog>(1)
        val btnParams =
            LinearLayout.LayoutParams(0, context.dp(36), 1f).apply {
                marginStart = context.dp(4)
                marginEnd = context.dp(4)
            }
        actionBar.addView(
            makeAction("清空") {
                canvasView.clear()
                candidateRow.removeAllViews()
            },
            LinearLayout.LayoutParams(btnParams),
        )
        actionBar.addView(
            makeAction("撤销") {
                canvasView.undo()
                if (!canvasView.hasStrokes()) candidateRow.removeAllViews()
            },
            LinearLayout.LayoutParams(btnParams),
        )
        actionBar.addView(
            makeAction("退格") {
                service.currentInputConnection?.let { ic ->
                    ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
                    ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
                }
            },
            LinearLayout.LayoutParams(btnParams),
        )
        actionBar.addView(
            makeAction("关闭") { dialogRef[0]?.dismiss() },
            LinearLayout.LayoutParams(btnParams),
        )
        root.addView(actionBar)

        val dialog =
            AlertDialog
                .Builder(context)
                .setView(root)
                .create()
        dialogRef[0] = dialog

        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(panelBg))
            attributes =
                attributes.apply {
                    token = windowToken
                    type = WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG
                    gravity = Gravity.BOTTOM
                    width = WindowManager.LayoutParams.MATCH_PARENT
                    height = WindowManager.LayoutParams.WRAP_CONTENT
                    dimAmount = 0f
                    y = 0
                }
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        }
        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
        }
        activeDialog = dialog
        dialog.show()

        HandwritingEngine.ensureModelReady(
            context = context,
            onReady = {
                modelReady = true
                statusView.text = "请在下方区域书写，停顿 0.5 秒自动识别"
            },
            onDownloading = {
                statusView.text = "首次使用，正在下载中文手写模型（约 20 MB）…"
            },
            onError = { msg ->
                statusView.text = msg
            },
        )
    }
}
