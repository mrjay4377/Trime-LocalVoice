// SPDX-FileCopyrightText: 2015 - 2024 Rime community
//
// SPDX-License-Identifier: GPL-3.0-or-later

package com.osfans.trime.daemon

import android.content.Context
import android.widget.Toast
import com.osfans.trime.core.RimeApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

fun RimeSession.launchOnReady(block: suspend CoroutineScope.(RimeApi) -> Unit) {
    lifecycleScope.launch {
        runOnReady { block(this) }
    }
}

/**
 * 部署失败不再抛出到协程顶层（那会触发系统的「应用程序崩溃了」对话框），
 * 只在日志里留下堆栈，并给用户一条能指向错误配置的提示。
 */
fun RimeSession.launchDeploy(context: Context) {
    val app = context.applicationContext
    launchOnReady { api ->
        runCatching { api.deploy() }.onFailure { t ->
            Timber.w(t, "Rime deploy failed")
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    app,
                    "部署失败：请检查新增方案的 YAML（default.yaml / *.schema.yaml / *.dict.yaml）",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }
}
