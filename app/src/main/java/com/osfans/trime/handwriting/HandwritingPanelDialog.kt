/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.handwriting

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.osfans.trime.ime.core.TrimeInputMethodService
import splitties.dimensions.dp

/**
 * In-keyboard handwriting panel attached to the IME window token.
 * Downloads the ML Kit `zh-Hani-CN` model on first open and runs offline thereafter.
 */
object HandwritingPanelDialog {
    @Volatile
    private var activeDialog: AlertDialog? = null

    fun show(
        context: Context,
        anchorView: View,
        service: TrimeInputMethodService,
    ) {
        val windowToken = anchorView.windowToken ?: return
        activeDialog?.dismiss()

        val root =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
            }

        val statusView =
            TextView(context).apply {
                text = "正在检查中文手写模型…"
                textSize = 12f
                alpha = 0.78f
                setPadding(context.dp(4), 0, context.dp(4), context.dp(6))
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
                context.dp(44),
            ),
        )

        val canvasView =
            HandwritingCanvasView(context).apply {
                applyColors(Color.parseColor("#222222"), Color.parseColor("#F3F4F6"))
            }
        root.addView(
            canvasView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                context.dp(220),
            ).apply {
                topMargin = context.dp(6)
                bottomMargin = context.dp(8)
            },
        )

        fun renderCandidates(candidates: List<String>) {
            candidateRow.removeAllViews()
            for (word in candidates) {
                val btn =
                    Button(context).apply {
                        text = word
                        isAllCaps = false
                        textSize = 16f
                        minWidth = context.dp(48)
                        setOnClickListener {
                            service.currentInputConnection?.commitText(word, 1)
                            canvasView.clear()
                            candidateRow.removeAllViews()
                        }
                    }
                candidateRow.addView(btn)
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
            setOnClickListener { onClick() }
        }

        val dialogRef = arrayOfNulls<AlertDialog>(1)
        actionBar.addView(
            makeAction("清空") {
                canvasView.clear()
                candidateRow.removeAllViews()
            },
        )
        actionBar.addView(
            makeAction("撤销") {
                canvasView.undo()
                if (!canvasView.hasStrokes()) candidateRow.removeAllViews()
            },
        )
        actionBar.addView(
            makeAction("退格") {
                service.currentInputConnection?.let { ic ->
                    ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
                    ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
                }
            },
        )
        actionBar.addView(
            makeAction("关闭") { dialogRef[0]?.dismiss() },
        )
        root.addView(actionBar)

        val dialog =
            AlertDialog
                .Builder(context)
                .setTitle("手写输入")
                .setView(root)
                .create()
        dialogRef[0] = dialog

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