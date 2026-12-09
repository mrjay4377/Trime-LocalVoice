/*
 * SPDX-FileCopyrightText: 2015 - 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.main.settings.schema

import android.view.View
import android.widget.Toast
import androidx.lifecycle.viewModelScope
import com.osfans.trime.core.SchemaItem
import com.osfans.trime.core.data.UserDataManager
import com.osfans.trime.ui.common.OnItemChangedListener
import com.osfans.trime.ui.main.settings.ProgressFragment
import com.osfans.trime.util.NaiveDustman
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

class SchemaListFragment :
    ProgressFragment(),
    OnItemChangedListener<SchemaItem> {
    private lateinit var ui: SchemaListUi

    private val dustman = NaiveDustman<SchemaItem>()

    override suspend fun initialize(): View {
        val available = rime.runOnReady { availableSchemata().toSet() }
        val enabled = rime.runOnReady { enabledSchemata().map { it.id } }
        val entries = available.filter { enabled.contains(it.id) }
        ui =
            SchemaListUi(
                requireContext(),
                initialEntries = entries,
                contentSource = { (available - adapter.items.toSet()).toTypedArray() },
            )
        resetDustman()
        ui.adapter.setViewModel(viewModel)
        ui.adapter.addOnItemChangedListener(this)
        viewModel.enableToolbarEditButton(enabled.isNotEmpty()) {
            ui.adapter.enterMultiSelect(requireActivity().onBackPressedDispatcher)
        }
        return ui.root
    }

    override fun onStart() {
        super.onStart()
        if (::ui.isInitialized) {
            viewModel.enableToolbarEditButton(ui.adapter.items.isNotEmpty()) {
                ui.adapter.enterMultiSelect(requireActivity().onBackPressedDispatcher)
            }
        }
    }

    override fun onStop() {
        persistSchemaList()
        if (::ui.isInitialized) {
            ui.adapter.exitMultiSelect()
        }
        viewModel.disableToolbarEditButton()
        super.onStop()
    }

    override fun onDestroy() {
        if (::ui.isInitialized) {
            ui.adapter.removeItemChangedListener()
        }
        super.onDestroy()
    }

    override fun onItemAdded(
        idx: Int,
        item: SchemaItem,
    ) {
        dustman.addOrUpdate(item.toString(), item)
    }

    override fun onItemRemoved(
        idx: Int,
        item: SchemaItem,
    ) {
        dustman.remove(item.toString())
    }

    override fun onItemAddedBatch(items: List<SchemaItem>) {
        items.forEach { dustman.addOrUpdate(it.toString(), it) }
    }

    override fun onItemRemovedBatch(items: List<SchemaItem>) {
        items.forEach { dustman.remove(it.toString()) }
    }

    private fun persistSchemaList() {
        if (!dustman.dirty) return
        val schemaIds = ui.adapter.items.map { it.id }.toTypedArray()
        resetDustman()
        Timber.d("Persisting schema list: ${schemaIds.joinToString()}")
        viewModel.viewModelScope.launch {
            viewModel.rime.runOnReady {
                setEnabledSchemata(schemaIds)
                // 新增方案若带坏 YAML，librime 部署会报 Failure；原来直接抛到协程顶层，
                // 结果是系统的「应用程序崩溃了」。这里吞掉异常并给出可操作的提示。
                val result = runCatching { deploy() }
                if (result.isFailure) {
                    Timber.w(result.exceptionOrNull(), "Schema deploy failed")
                    withContext(Dispatchers.Main) {
                        context?.let { ctx ->
                            Toast.makeText(
                                ctx.applicationContext,
                                "部署失败：请检查新增方案的 YAML（default.yaml / *.schema.yaml / *.dict.yaml）",
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                    }
                } else {
                    UserDataManager.sync()
                }
            }
        }
    }

    private fun resetDustman() {
        dustman.reset(ui.adapter.items.associateBy { it.toString() })
    }
}
