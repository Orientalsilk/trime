/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.voice

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast

/**
 * Tiny transparent trampoline activity so the IME window ([VoiceModelDialog]) can open
 * the system Storage Access Framework (SAF) file picker without needing storage permissions.
 *
 * Register in AndroidManifest.xml inside <application>:
 *   <activity
 *       android:name=".voice.VoiceModelImportActivity"
 *       android:exported="false"
 *       android:excludeFromRecents="true"
 *       android:theme="@android:style/Theme.Translucent.NoTitleBar" />
 */
class VoiceModelImportActivity : Activity() {
    private var targetModel: SherpaVoice.PrimaryModel = SherpaVoice.PrimaryModel.XASR

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val modelId = intent.getStringExtra(EXTRA_MODEL_ID)
        targetModel = SherpaVoice.PrimaryModel.fromId(modelId)

        if (savedInstanceState == null) {
            val pickIntent =
                Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
            @Suppress("DEPRECATION")
            startActivityForResult(pickIntent, REQ_PICK_ARCHIVE)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?,
    ) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri: Uri? = if (requestCode == REQ_PICK_ARCHIVE && resultCode == RESULT_OK) data?.data else null
        if (uri == null) {
            finish()
            return
        }

        val name = queryDisplayName(uri) ?: "model.tar.bz2"
        val app = applicationContext
        Toast.makeText(app, "开始导入 ${targetModel.displayName}，请稍候…", Toast.LENGTH_SHORT).show()
        VoiceModelDownloader.importFromUri(
            context = app,
            model = targetModel,
            uri = uri,
            displayName = name,
            onStatus = {},
            onComplete = { result ->
                result.onSuccess {
                    Toast.makeText(app, "${targetModel.displayName} 导入成功！可返回模型弹窗选择使用", Toast.LENGTH_LONG).show()
                }.onFailure { err ->
                    Toast.makeText(app, "导入失败：${err.message ?: err.javaClass.simpleName}", Toast.LENGTH_LONG).show()
                }
            },
        )
        finish()
    }

    private fun queryDisplayName(uri: Uri): String? =
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()

    companion object {
        private const val EXTRA_MODEL_ID = "extra_model_id"
        private const val REQ_PICK_ARCHIVE = 0x56A1

        fun launch(
            context: Context,
            model: SherpaVoice.PrimaryModel,
        ) {
            val intent =
                Intent(context, VoiceModelImportActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(EXTRA_MODEL_ID, model.id)
                }
            context.startActivity(intent)
        }
    }
}