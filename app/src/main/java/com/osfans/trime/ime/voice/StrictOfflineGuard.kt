/*
 * 严格离线守卫：在代码层拦截全部模型下载网络请求，并统计会话联网次数。
 *
 * 与设置页文案不同，这里是机制级保证：开启「严格离线」后，语音 / 翻译 / 朗读 /
 * 标点 / 手写 / OCR 所有下载入口在连接网络之前就被拒绝；本地 ZIP 导入不经过网络，
 * 仍可正常安装模型。
 */
package com.osfans.trime.ime.voice

import android.content.Context
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

class StrictOfflineException(message: String = "严格离线模式已开启，已阻止模型下载") : IOException(message)

object StrictOfflineGuard {
    @Volatile
    private var appContext: Context? = null

    /** 本次进程会话中实际发起的模型下载请求数（含失败请求）。 */
    private val requests = AtomicLong(0)

    /** 本次进程会话中被严格离线拦截的下载次数。 */
    private val blocked = AtomicLong(0)

    fun attach(context: Context) {
        appContext = context.applicationContext
    }

    fun isEnabled(context: Context): Boolean = LocalVoiceSettings.isStrictOffline(context)

    /** 在设置页点击下载前调用：返回 false 时调用方应直接提示并退出，不弹进度条。 */
    fun ensureAllowed(context: Context): Boolean {
        if (!isEnabled(context)) return true
        blocked.incrementAndGet()
        return false
    }

    /** 在下载协程内调用：严格离线时直接抛异常终止，绝不打开网络连接。 */
    @Throws(StrictOfflineException::class)
    fun assertAllowed(context: Context) {
        if (!isEnabled(context)) return
        blocked.incrementAndGet()
        throw StrictOfflineException()
    }

    /** 底层兜底：已 attach 时用进程上下文再查一次，防止某个入口漏传 context。 */
    @Throws(StrictOfflineException::class)
    fun assertAttachedAllowed() {
        val ctx = appContext ?: return
        assertAllowed(ctx)
    }

    /** 每次真正打开 HTTP 连接前调用，供自检页显示「本次会话 N 次联网请求」。 */
    fun recordRequest() {
        requests.incrementAndGet()
    }

    fun sessionRequests(): Long = requests.get()

    fun blockedRequests(): Long = blocked.get()

    fun resetSession() {
        requests.set(0)
        blocked.set(0)
    }
}
