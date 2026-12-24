/*
 * 神经自动标点模型（CT-Transformer 中英标点）。
 *
 * 与语音引擎模型彻底分离：不放进 voice/<家族>/、不影响引擎选择，只装在应用私有
 * filesDir/punct/ 下，由 NeuralPunctuator 独立加载。模型规格（zip 大小 / SHA-256、
 * 包内模型名与大小）取自 BambooIME 的 SherpaModelPack.PUNCT_ZH_EN（GPL-3.0 同许可，
 * 模型本身 MIT / Apache-2.0，无法律障碍）。下载基址为该项目的 CNB release 镜像（实测可达）。
 */
package com.osfans.trime.ime.voice

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream

object PunctuationModels {
    const val ZIP_NAME = "punct-ct-transformer-zh-en-vocab272727-int8.zip"
    const val ZIP_SIZE = 75_519_326L
    const val ZIP_SHA256 = "1d1708995f5c557d7efec0e31cdbd25ee32f2e0f89bc61317686e91b525b145b"
    const val MODEL_NAME = "model.int8.onnx"
    const val MODEL_SIZE = 75_519_198L

    const val PHASE_DOWNLOAD = "下载标点模型"
    const val PHASE_EXTRACT = "解压标点模型"
    const val PHASE_VERIFY = "校验标点模型"
    const val PHASE_READY = "完成"

    private const val BASE_URL =
        "https://cnb.cool/renwei.co/BambooIME/-/releases/download/sherpa-models-2026-11/"
    private const val USER_AGENT = "TrimeLocalVoice/1.0"

    /** 模型目录：跟随语音「模型存放用户目录」策略，优先使用者资料夹 / punct。 */
    fun dir(context: Context): File =
        ModelStorageRoots.resolve(context, "punct") { File(context.filesDir, "punct") }

    fun modelFile(context: Context): File = File(dir(context), MODEL_NAME)

    /** 模型就绪：包内模型已落盘且大小吻合（76 MB 单文件，大小是可靠的粗校验）。 */
    fun isReady(context: Context): Boolean =
        modelFile(context).let { it.isFile && it.length() == MODEL_SIZE }

    fun officialUrl(): String = BASE_URL + ZIP_NAME

    /**
     * 从本地 ZIP 导入标点模型（SAF Uri，无需存储权限）。
     * 解压包内 model.int8.onnx（任意层级），按大小校验后原子发布到 filesDir/punct/。
     * 阻塞调用，应在后台线程执行；成功返回 true。
     */
    fun importFromZip(context: Context, source: Uri): Boolean {
        val app = context.applicationContext
        val zip = File(app.cacheDir, "punct_import.zip")
        val tmp = File(app.cacheDir, "punct_import_extract")
        return try {
            val input = app.contentResolver.openInputStream(source)
                ?: throw IOException("无法读取所选文件")
            input.use { ins ->
                FileOutputStream(zip).use { out -> ins.copyTo(out, 128 * 1024) }
            }
            tmp.deleteRecursively()
            check(tmp.mkdirs()) { "无法创建解压目录" }
            extractModel(zip, tmp) {}
            val model = File(tmp, MODEL_NAME)
            if (!model.isFile || model.length() != MODEL_SIZE) {
                throw IOException("标点模型校验失败：文件大小不符")
            }
            NeuralPunctuator.release()
            dir(app).deleteRecursively()
            check(dir(app).mkdirs()) { "无法创建标点模型目录" }
            model.copyTo(File(dir(app), MODEL_NAME), overwrite = true)
            Timber.i("punct: model imported from local zip")
            true
        } catch (error: Throwable) {
            Timber.w(error, "punct: import zip failed")
            false
        } finally {
            zip.delete()
            tmp.deleteRecursively()
        }
    }

    /** 释放已加载的 native 标点器并删除模型（设置页可清空重装）。 */
    suspend fun uninstall(context: Context): Boolean {
        NeuralPunctuator.release()
        return runCatching {
            val d = dir(context)
            !d.exists() || d.deleteRecursively()
        }.getOrDefault(false)
    }

    /**
     * 下载 → 解压 → 校验 → 原子发布到 filesDir/punct/。
     *
     * 标点模型只有 76 MB、单镜像（CNB，实测可达），不走 ASR 的并发分块下载；
     * 但仍保留 Range 断点续传与 SHA-256 校验，中断后重试不必重新下载整包。
     */
    suspend fun install(
        context: Context,
        isActive: () -> Boolean,
        onStage: suspend (phase: String, percent: Int, note: String) -> Unit,
    ): File {
        val app = context.applicationContext
        val dest = dir(app)
        val zip = File(app.cacheDir, "punct_$ZIP_NAME")
        val tmp = File(dest.parentFile, ".punct.installing")

        fun active() {
            if (!isActive()) throw CancellationException("标点模型安装已取消")
        }

        return withContext(Dispatchers.IO) {
            try {
                active()
                if (!isReady(app)) {
                    if (!zipComplete(zip)) zip.delete()
                    if (!zipComplete(zip)) {
                        if (!StrictOfflineGuard.ensureAllowed(app)) throw StrictOfflineException()
                        onStage(PHASE_DOWNLOAD, 0, "等待下载队列…")
                        ModelDownloadQueue.withSlot(app, ZIP_NAME, ZIP_SIZE.toLong()) {
                            download(zip, isActive, onStage)
                        }
                    }
                    active()
                    if (!zipComplete(zip)) throw IOException("标点模型压缩包不完整，请重试")

                    onStage(PHASE_EXTRACT, 0, "正在解压标点模型")
                    tmp.deleteRecursively()
                    check(tmp.mkdirs()) { "无法创建标点模型目录" }
                    extractModel(zip, tmp, ::active)

                    onStage(PHASE_VERIFY, 0, "校验 ${MODEL_NAME}")
                    val model = File(tmp, MODEL_NAME)
                    if (!model.isFile || model.length() != MODEL_SIZE) {
                        throw IOException("标点模型校验失败：文件大小不符")
                    }

                    active()
                    dest.deleteRecursively()
                    check(dest.mkdirs()) { "无法创建标点模型目录" }
                    model.copyTo(File(dest, MODEL_NAME), overwrite = true)
                }
                onStage(PHASE_READY, 100, "标点模型已就绪（${MODEL_SIZE / 1048576} MB）")
                zip.delete()
                Timber.i("Punctuation model installed at %s", modelFile(app).absolutePath)
                modelFile(app)
            } finally {
                tmp.deleteRecursively()
            }
        }
    }

    /** 断点续传单源下载；下载完校验 SHA-256，不匹配则删除整包重来。 */
    private suspend fun download(
        zip: File,
        isActive: () -> Boolean,
        onStage: suspend (phase: String, percent: Int, note: String) -> Unit,
    ) {
        val url = officialUrl()
        var conn: HttpURLConnection? = null
        try {
            val existing = if (zip.isFile) zip.length() else 0L
            StrictOfflineGuard.assertAttachedAllowed()
            StrictOfflineGuard.recordRequest()
            conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", USER_AGENT)
            if (existing > 0L) conn.setRequestProperty("Range", "bytes=$existing-")
            conn.connect()
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                throw IOException("HTTP $code")
            }
            val append = code == HttpURLConnection.HTTP_PARTIAL && existing > 0L
            if (!append) zip.delete()
            var done = if (append) existing else 0L
            var lastPercent = -1
            conn.inputStream.use { ins ->
                FileOutputStream(zip, append).use { out ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        if (!isActive()) throw CancellationException("标点模型下载已取消")
                        ModelDownloadQueue.ensureNotPaused()
                        val n = ins.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        done += n
                        val percent = ((done * 100) / ZIP_SIZE).toInt().coerceIn(0, 99)
                        if (percent != lastPercent) {
                            lastPercent = percent
                            onStage(PHASE_DOWNLOAD, percent, "%.1f / 72 MiB".format(done / 1048576.0))
                        }
                    }
                }
            }
            if (done != ZIP_SIZE) throw IOException("下载不完整：$done / $ZIP_SIZE 字节")
            if (!sha256(zip).equals(ZIP_SHA256, ignoreCase = true)) {
                zip.delete()
                throw IOException("标点模型 SHA-256 校验失败，请重试")
            }
        } finally {
            conn?.disconnect()
        }
    }

    /** 压缩包是否完整：大小吻合且中央目录里有目标模型文件。 */
    private fun zipComplete(zip: File): Boolean {
        if (!zip.isFile || zip.length() != ZIP_SIZE) return false
        return runCatching {
            ZipInputStream(zip.inputStream().buffered()).use { zis ->
                var found = false
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (!entry.isDirectory && entry.name.substringAfterLast('/') == MODEL_NAME) {
                        found = true
                        break
                    }
                }
                found
            }
        }.getOrDefault(false)
    }

    private fun extractModel(zip: File, destDir: File, active: () -> Unit) {
        ZipInputStream(zip.inputStream().buffered()).use { zis ->
            val buf = ByteArray(128 * 1024)
            while (true) {
                active()
                val entry = zis.nextEntry ?: break
                if (entry.isDirectory) continue
                if (entry.name.substringAfterLast('/') != MODEL_NAME) continue
                val out = File(destDir, MODEL_NAME)
                FileOutputStream(out).use { fos ->
                    while (true) {
                        active()
                        val n = zis.read(buf)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                    }
                }
                return
            }
        }
        throw IOException("标点模型压缩包缺少 $MODEL_NAME")
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { ins ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}
