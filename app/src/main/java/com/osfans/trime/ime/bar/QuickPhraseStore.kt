/*
 * 键盘快捷工具条的常用语（纯本地 SharedPreferences，不联网）。
 * 地址、邮箱、常用回复等一键上屏；与 Rime 用户词库独立，改起来更直观。
 */
package com.osfans.trime.ime.bar

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.widget.EditText

object QuickPhraseStore {
    private const val PREFS = "quick_phrases"
    private const val KEY_LIST = "items"
    private const val SEP = "\n"

    private val DEFAULTS = listOf(
        "好的，稍后回复你",
        "稍等一下",
        "谢谢！",
        "我的手机号：",
    )

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun list(context: Context): List<String> {
        val raw = prefs(context).getString(KEY_LIST, null)
        // 未设置过 → 给一组可直接用的示例；用户删空后保存 ""，不再回填示例。
        val items = if (raw == null) DEFAULTS else raw.split(SEP).filter { it.isNotBlank() }
        return items.distinct().take(30)
    }

    fun save(
        context: Context,
        items: List<String>,
    ) {
        val clean = items.map { it.trim() }.filter { it.isNotBlank() }.distinct().take(30)
        prefs(context).edit().putString(KEY_LIST, clean.joinToString(SEP)).apply()
    }

    fun add(
        context: Context,
        text: String,
    ): Boolean {
        val value = text.trim()
        if (value.isBlank()) return false
        val current = list(context).toMutableList()
        if (value in current) return false
        current.add(value)
        save(context, current)
        return true
    }

    fun remove(
        context: Context,
        text: String,
    ) {
        save(context, list(context).filterNot { it == text })
    }

    /** 清除自定义列表，恢复内置示例常用语。 */
    fun resetDefaults(context: Context) {
        prefs(context).edit().remove(KEY_LIST).apply()
    }

    /**
     * 构建常用语编辑对话框（一行一条），不 show，由调用方决定显示方式。
     *
     * 键盘「快捷工具」里的「管理常用语」和设置页的「常用语管理」共用这一份，
     * 点一下就地弹出修改界面，不用跳到设置页。
     *
     * 注意：返回的是**系统 [android.app.AlertDialog]**（不用 AppCompat 的）——
     * 键盘里它会被 [TrimeInputMethodService.showDialog] 重挂到 IME 窗口 token 上；
     * 若用 AppCompat 版，IME 上下文无 Theme.AppCompat 会在 ensureSubDecor 崩。
     */
    fun buildEditor(context: Context): AlertDialog {
        val edit =
            EditText(context).apply {
                setText(list(context).joinToString("\n"))
                hint = "每行一条，例如：\n好的，稍后回复你\n我的地址："
                setPadding(32, 24, 32, 16)
                minLines = 6
                maxLines = 12
                // 明确声明可触摸获焦 + 多行，键盘才能把光标打进这里
                isFocusable = true
                isFocusableInTouchMode = true
                inputType =
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            }
        val dialog =
            AlertDialog.Builder(context)
                .setTitle("常用语管理")
                .setView(edit)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    val lines = edit.text?.toString().orEmpty().split("\n")
                    save(context, lines)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .setNeutralButton("恢复默认") { _, _ -> resetDefaults(context) }
                .create()
        // 对话框弹出后立刻把焦点给输入框：否则焦点落在标题/按钮上，
        // 用户只能在设置页用键盘加，键盘上打开时打不进去。
        dialog.setOnShowListener { edit.requestFocus() }
        return dialog
    }
}
