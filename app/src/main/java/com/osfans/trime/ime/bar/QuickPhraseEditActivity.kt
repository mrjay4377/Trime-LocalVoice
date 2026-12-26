/*
 * 键盘「快捷工具 → 管理常用语」的透明宿主 Activity。
 *
 * IME（Service）自己弹的可编辑 Dialog 永远拿不到键盘输入：IME 窗口本身不可获焦，
 * 输入法输入连接不会切到它弹出的对话框（v167 两次尝试都打不进字）。所以从键盘拉起
 * 这个透明 Activity，让编辑框在**它自己的正常 App 窗口**里弹出——EditText 获焦后
 * IME 会自动重新绑定到对话框的输入连接，用户就能用键盘打字新增了。与
 * `OcrPermissionActivity`（透明 Activity 从 IME 拉起）同一模式。
 */
package com.osfans.trime.ime.bar

import android.app.Activity
import android.os.Bundle
import android.widget.FrameLayout

class QuickPhraseEditActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 空内容，界面完全由下面的对话框呈现（透明主题 + 0 尺寸内容）。
        setContentView(FrameLayout(this))
        val dialog = QuickPhraseStore.buildEditor(this)
        dialog.setOnDismissListener { finish() }
        dialog.show()
    }
}
