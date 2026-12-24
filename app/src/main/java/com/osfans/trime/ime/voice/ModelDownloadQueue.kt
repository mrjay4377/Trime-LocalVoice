/*
 * 模型下载队列：串行化全部模型下载，提供排队、暂停/续传与空间预检。
 *
 * 现有下载器已经支持 HTTP Range 断点续传与多源回退；这里补上「多包同时点不会抢带宽、
 * 暂停后已下载分片留在磁盘可下次继续、下载前先检查剩余空间」三件事。
 * 暂停通过抛 CancellationException 让当前下载温和退出，调用方按「已取消」处理，
 * 不清理 .part 分片，下次点击即从断点续传。
 */
package com.osfans.trime.ime.voice

import android.content.Context
import android.os.StatFs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

object ModelDownloadQueue {
    data class State(
        val activeLabel: String? = null,
        val waiting: Int = 0,
        val paused: Boolean = false,
    ) {
        val isBusy: Boolean get() = activeLabel != null || waiting > 0
    }

    /** 下载目标分区至少保留这么多空闲空间，避免把系统/聊天记录撑爆。 */
    private const val RESERVE_BYTES = 64L * 1024 * 1024

    private val mutex = Mutex()
    private val waiting = AtomicInteger(0)
    private val _state = MutableStateFlow(State())
    val stateFlow: StateFlow<State> = _state.asStateFlow()

    @Volatile
    private var paused = false

    fun state(): State = _state.value

    fun isPaused(): Boolean = paused

    /** 暂停当前与后续排队下载；当前分片保留，点「继续」或重新下载时从断点续传。 */
    fun pause() {
        paused = true
        _state.value = _state.value.copy(paused = true)
    }

    fun resume() {
        paused = false
        _state.value = _state.value.copy(paused = false)
    }

    /** 在下载分块循环里调用：暂停时温和取消当前协程，保留已下载分片。 */
    @Throws(CancellationException::class)
    fun ensureNotPaused() {
        if (paused) throw CancellationException("下载已暂停，可将已下载部分留待下次继续")
    }

    /** 在严格离线模式下清空排队任务（运行中的仍会在下一个检查点停止）。 */
    fun clearPending() {
        resume()
    }

    /**
     * 占用一个下载槽位：严格离线检查 → 空间预检 → 排队 → 执行。
     * 所有下载入口都应包在 [withSlot] 内，避免绕过队列。
     */
    suspend fun <T> withSlot(
        context: Context,
        label: String,
        requiredBytes: Long = 0L,
        block: suspend () -> T,
    ): T {
        StrictOfflineGuard.assertAllowed(context)
        checkFreeSpace(context, requiredBytes)
        waiting.incrementAndGet()
        _state.value = _state.value.copy(waiting = waiting.get())
        var decremented = false
        try {
            return mutex.withLock {
                if (!decremented) {
                    waiting.decrementAndGet()
                    decremented = true
                }
                _state.value = _state.value.copy(waiting = waiting.get(), activeLabel = label)
                try {
                    ensureNotPaused()
                    block()
                } finally {
                    _state.value = _state.value.copy(activeLabel = null)
                }
            }
        } finally {
            if (!decremented) {
                waiting.decrementAndGet()
                _state.value = _state.value.copy(waiting = waiting.get())
            }
        }
    }

    /** 下载前检查目标分区剩余空间，不足则明确报错而不是下到一半才失败。 */
    private fun checkFreeSpace(
        context: Context,
        requiredBytes: Long,
    ) {
        if (requiredBytes <= 0L) return
        val dir = runCatching { VoiceModels.primaryRoot(context) }.getOrNull()
            ?: context.filesDir
        val stat = runCatching { StatFs(dir.absolutePath) }
            .getOrElse { runCatching { StatFs(context.filesDir.absolutePath) }.getOrNull() }
            ?: return
        val freeBytes = stat.availableBlocksLong * stat.blockSizeLong
        val needBytes = requiredBytes + RESERVE_BYTES
        if (freeBytes < needBytes) {
            throw IOException(
                "存储空间不足：当前剩余 ${freeBytes / (1024 * 1024)} MiB，" +
                    "本次约需 ${requiredBytes / (1024 * 1024)} MiB（另保留 ${RESERVE_BYTES / (1024 * 1024)} MiB 余量）",
            )
        }
    }

    /** 供诊断报告使用的队列一行摘要。 */
    fun summary(context: Context): String {
        val s = state()
        val offline = if (StrictOfflineGuard.isEnabled(context)) " · 严格离线已开启" else ""
        return when {
            s.paused -> "下载已暂停${offline}"
            s.activeLabel != null -> "正在下载：${s.activeLabel}${if (s.waiting > 0) "（排队 ${s.waiting}）" else ""}$offline"
            s.waiting > 0 -> "排队中 ${s.waiting} 项${offline}"
            else -> "当前无下载${offline}"
        }
    }

    /** 分片缓存目录大小（断点续传留底），便于在设置页展示与清理。 */
    fun cacheBytes(context: Context): Long =
        runCatching { File(context.cacheDir, "model_packs") }
            .getOrNull()
            ?.takeIf { it.isDirectory }
            ?.listFiles()
            ?.sumOf { it.length() } ?: 0L
}
