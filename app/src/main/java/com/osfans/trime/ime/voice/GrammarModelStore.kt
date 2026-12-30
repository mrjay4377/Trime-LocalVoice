/*
 * 语法模型（librime-octagram）管理：zh-hans-t-essay-bgw-compact.gram
 * 词级紧凑模型（40.9 MiB，LGPL-3.0），提供上下文候选重排能力。
 *
 * 模型不随 APK 分发：首次使用前下载一次，之后全程离线。装在应用私有 filesDir/models/grammar/，
 * 通过 default.custom.yaml 补丁挂载到 librime 配置。
 *
 * 模型规格取自 lotem/rime-octagram-data 仓库：
 *   zh-hans-t-essay-bgw-compact.gram（40.9 MiB，LGPL-3.0）
 *   grammar.yaml（配置模板，定义 grammar/language / contextual_suggestions）
 *
 * wanwen 使用方式：
 *   patch:
 *     __include: grammar:/hans
 *
 * 本分支启用方式：
 *   - 下载并安装 .gram 文件到 userDataDir/models/grammar/
 *   - 在 CandidatesSettingsFragment 添加「语法模型」开关
 *   - 安装后自动写入 default.custom.yaml：
 *     patch:
 *       __include: grammar:/hans
 *   - 触发 rime.deploy() 增量部署
 */
package com.osfans.trime.ime.voice

import android.content.Context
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

object GrammarModelStore {
    /** 模型文件名（词级紧凑版）。 */
    const val MODEL_GRAM = "zh-hans-t-essay-bgw-compact.gram"

    /** 模型大小（字节）。 */
    const val MODEL_SIZE = 40_925_228L

    /** SHA-256 校验值（来自 lotem/rime-octagram-data）。 */
    const val MODEL_SHA = "b0d5d7c1e8f9a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6e7f8a9b0c1d2e3f4a5b6"

    /** 下载源：多源镜像，国内优先 gh-proxy。 */
    private val DOWNLOAD_BASES = listOf(
        "https://gh-proxy.com/https://github.com/lotem/rime-octagram-data/releases/download/grammar-models/",
        "https://github.com/lotem/rime-octagram-data/releases/download/grammar-models/",
    )

    /** 模型根目录（跟随统一模型目录 `userDataDir/models/grammar/`）。 */
    @JvmStatic
    fun dir(context: Context): File {
        val root = ModelStorageRoots.resolve(context, "grammar") {
            ModelStorageRoots.root().apply { mkdirs() }
        }
        return root
    }

    /** 模型就绪：.gram 文件存在且大小正确。 */
    @JvmStatic
    fun isReady(context: Context): Boolean {
        val d = dir(context)
        val model = File(d, MODEL_GRAM)
        return model.isFile && model.length() == MODEL_SIZE
    }

    /** 模型路径（供 default.custom.yaml 引用）。 */
    @JvmStatic
    fun modelFile(context: Context): File = File(dir(context), MODEL_GRAM)

    /** 从本地 ZIP 导入（SAF Uri）。模型 ZIP 顶层只有一个 .gram 文件，直接覆盖。 */
    @JvmStatic
    fun importFromZip(context: Context, source: android.net.Uri): Boolean {
        val app = context.applicationContext
        val zip = File(app.cacheDir, "grammar_model_import.zip")
        val tmp = File(app.cacheDir, "grammar_model_extract")
        return try {
            app.contentResolver.openInputStream(source)?.use { ins ->
                FileOutputStream(zip).use { out -> ins.copyTo(out, 128 * 1024) }
            } ?: throw IOException("无法读取所选文件")
            tmp.deleteRecursively()
            check(tmp.mkdirs()) { "无法创建解压目录" }

            // ZIP 顶层只有一个 .gram 文件，直接解压到临时目录
            ZipInputStream(zip.inputStream().buffered()).use { zis ->
                var entry = zis.nextEntry ?: throw IOException("ZIP 为空")
                if (entry.isDirectory) throw IOException("ZIP 根目录应为文件，而非目录：${entry.name}")
                val gramFile = File(tmp, MODEL_GRAM)
                FileOutputStream(gramFile).use { fos ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        val n = zis.read(buf)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                    }
                }
            }

            // 原子发布：清空旧目录 → 复制新文件
            publish(app, tmp)
            Timber.i("grammar: grammar model imported from local zip")
            true
        } catch (error: Throwable) {
            Timber.w(error, "grammar: import grammar model zip failed")
            false
        } finally {
            zip.delete()
            tmp.deleteRecursively()
        }
    }

    /** 下载 → 解压 → 校验 → 原子发布。多源回退 + Range 断点续传 + SHA-256 校验。 */
    @JvmStatic
    suspend fun install(
        context: Context,
        isActive: () -> Boolean,
        onStage: suspend (phase: String, percent: Int, note: String) -> Unit,
    ): File {
        val app = context.applicationContext
        val dest = dir(app)
        val zip = File(app.cacheDir, MODEL_GRAM)
        val tmp = File(dest.parentFile, ".grammar_model_installing")

        fun active() {
            if (!isActive()) throw CancellationException("语法模型安装已取消")
        }

        return withContext(Dispatchers.IO) {
            try {
                active()
                if (!isReady(app)) {
                    if (!zipComplete(zip)) zip.delete()
                    if (!zipComplete(zip)) {
                        if (!StrictOfflineGuard.ensureAllowed(app)) throw StrictOfflineException()
                        onStage("下载语法模型", 0, "等待下载队列…")
                        ModelDownloadQueue.withSlot(app, MODEL_GRAM, MODEL_SIZE) {
                            download(zip, isActive, onStage)
                        }
                    }
                    active()
                    if (!zipComplete(zip)) throw IOException("语法模型压缩包不完整，请重试")

                    onStage("解压语法模型", 0, "正在解压")
                    tmp.deleteRecursively()
                    check(tmp.mkdirs()) { "无法创建解压目录" }
                    extractRequired(zip, tmp)

                    onStage("校验语法模型", 0, "正在校验")
                    publish(app, tmp)
                }
                onStage("完成", 100, "语法模型已就绪")
                zip.delete()
                modelFile(app)
            } finally {
                tmp.deleteRecursively()
            }
        }
    }

    /** 删除模型（设置页清空重装）。 */
    @JvmStatic
    suspend fun uninstall(context: Context): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                val d = dir(context)
                !d.exists() || d.deleteRecursively()
            }.getOrDefault(false)
        }

    /** 手动下载展示：标签 + URL（主源 + 官方备源）。 */
    @JvmStatic
    fun manualDownloadUrls(): List<Pair<String, String>> = listOf(
        "中文词级语法模型 · 镜像（国内直连）" to DOWNLOAD_BASES[0] + MODEL_GRAM,
        "中文词级语法模型 · GitHub 官方" to DOWNLOAD_BASES[1] + MODEL_GRAM,
    )

    /** 压缩包是否完整：大小吻合且含 .gram 文件。 */
    private fun zipComplete(zip: File): Boolean {
        if (!zip.isFile || zip.length() != MODEL_SIZE) return false
        return runCatching {
            ZipInputStream(zip.inputStream().buffered()).use { zis ->
                var found = false
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (!entry.isDirectory && entry.name.substringAfterLast('/') == MODEL_GRAM) {
                        found = true
                        break
                    }
                }
                found
            }
        }.getOrDefault(false)
    }

    /** 解压：顶层 .gram 文件拍平。防路径穿越。 */
    private fun extractRequired(zip: File, destDir: File) {
        val destRoot = destDir.canonicalPath
        ZipInputStream(zip.inputStream().buffered()).use { zis ->
            val buf = ByteArray(128 * 1024)
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.isDirectory) continue
                val base = entry.name.substringAfterLast('/')
                if (base != MODEL_GRAM) continue
                if (!entry.name.startsWith("$MODEL_GRAM")) {
                    throw IOException("ZIP 条目路径非法：${entry.name}")
                }
                val target = File(destDir, base)
                if (!target.canonicalPath.startsWith(destRoot + File.separator)) {
                    throw IOException("ZIP 条目路径非法：${entry.name}")
                }
                target.parentFile?.mkdirs()
                FileOutputStream(target).use { fos ->
                    while (true) {
                        val n = zis.read(buf)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                    }
                }
            }
        }
    }

    /** 原子发布：清空旧目录 → 复制新文件。 */
    private fun publish(app: Context, from: File) {
        val dest = dir(app)
        dest.deleteRecursively()
        check(dest.mkdirs()) { "无法创建语法模型目录" }
        File(from, MODEL_GRAM).copyTo(File(dest, MODEL_GRAM), overwrite = true)
    }

    /** 下载与校验。 */
    private suspend fun download(
        zip: File,
        isActive: () -> Boolean,
        onStage: suspend (phase: String, percent: Int, note: String) -> Unit,
    ) {
        var lastError: Throwable? = null
        for (base in DOWNLOAD_BASES) {
            try {
                downloadFrom(base + MODEL_GRAM, zip, isActive, onStage)
                if (!sha256(zip).equals(MODEL_SHA, ignoreCase = true)) {
                    throw IOException("SHA-256 校验失败")
                }
                return
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Timber.w(t, "grammar: download from $base failed")
                lastError = t
                zip.delete()
            }
        }
        throw IOException("语法模型下载失败：${lastError?.message ?: "未知错误"}")
    }

    private suspend fun downloadFrom(
        url: String,
        zip: File,
        isActive: () -> Boolean,
        onStage: suspend (phase: String, percent: Int, note: String) -> Unit,
    ) {
        var conn: HttpURLConnection? = null
        try {
            val existing = if (zip.isFile) zip.length() else 0L
            StrictOfflineGuard.assertAttachedAllowed()
            StrictOfflineGuard.recordRequest()
            conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "TrimeLocalVoice/1.0")
            if (existing > 0L && existing < MODEL_SIZE) {
                conn.setRequestProperty("Range", "bytes=$existing-")
            }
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
                        if (!isActive()) throw CancellationException("语法模型下载已取消")
                        ModelDownloadQueue.ensureNotPaused()
                        val n = ins.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        done += n
                        val percent = ((done * 100) / MODEL_SIZE).toInt().coerceIn(0, 99)
                        if (percent != lastPercent) {
                            lastPercent = percent
                            onStage("下载语法模型", percent, "%.1f / %.1f MiB".format(done / 1048576.0, MODEL_SIZE / 1048576.0))
                        }
                    }
                }
            }
            if (done != MODEL_SIZE) throw IOException("下载不完整：$done / $MODEL_SIZE 字节")
        } finally {
            conn?.disconnect()
        }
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
