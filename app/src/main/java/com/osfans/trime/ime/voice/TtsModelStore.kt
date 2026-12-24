/*
 * 离线朗读（TTS）模型管理：sherpa-onnx Kokoro multi-lang v1_1 int8 单模型，
 * 一个模型直接合成中英混排文本，音色统一、不再分段切换。
 *
 * 模型不随 APK 分发：首次使用前下载一次，之后全程离线。装在应用私有 filesDir/tts/kokoro/，
 * 由 OfflineTtsEngine 独立加载。Kokoro 配置需要 model + voices + tokens + dataDir
 * + 逗号分隔的双 lexicon（us-en + zh），无需 lang / dictDir / ruleFsts。
 *
 * Lang 枚举仅为兼容旧调用保留（ZH/EN 都指向同一 Kokoro 模型）。
 * 模型规格取自 sherpa-onnx 官方 tts-models release（Apache-2.0 代码 / 模型 CC-BY 4.0）：
 *   kokoro-int8-multi-lang-v1_1（103 说话人，解压后约 190 MiB，ZIP 约 138 MiB）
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

object TtsModelStore {
    /** 兼容旧调用：Kokoro 单模型通吃中英，ZH/EN 都指向同一份模型。 */
    enum class Lang(val label: String) {
        ZH("中英双语"),
        EN("中英双语"),
        ;

        companion object {
            fun from(value: String?): Lang = entries.firstOrNull { it.name == value } ?: ZH
        }
    }

    // ---- Kokoro 模型规格 ----
    private const val MODEL_ONNX = "model.int8.onnx"
    private const val VOICES = "voices.bin"
    private const val TOKENS = "tokens.txt"
    private const val LEXICON_EN = "lexicon-us-en.txt"
    private const val LEXICON_ZH = "lexicon-zh.txt"
    private const val ESPEAK = "espeak-ng-data"
    private const val DICT = "dict"
    private val REQUIRED_TOP = listOf(MODEL_ONNX, VOICES, TOKENS, LEXICON_EN, LEXICON_ZH)

    /**
     * 模型版本标记：v1.0 与 v1.1 的文件名完全相同（model.int8.onnx 等），
     * 旧版 isReady 只看文件存在 → 升级后仍用旧 v1.0 模型（53 音色），
     * 而音色表已按 v1.1（103 音色）配置，编号错位导致英文朗读失效。
     * 写入版本标记后，旧模型会被判为未就绪，自动触发下载/导入 v1.1。
     */
    private const val VERSION_FILE = ".model-version"
    private const val MODEL_VERSION = "v11"

    private const val MODEL_ZIP = "tts-kokoro-v11-int8.zip"
    private const val MODEL_ZIP_SIZE = 145_113_612L
    private const val MODEL_ZIP_SHA = "ff9e601c5ca0ff483178ca4f7a178d6792431ab7ba7c18f7367358d5a45266f7"

    const val PHASE_DOWNLOAD = "下载朗读模型"
    const val PHASE_EXTRACT = "解压朗读模型"
    const val PHASE_VERIFY = "校验朗读模型"
    const val PHASE_READY = "完成"

    private const val USER_AGENT = "TrimeLocalVoice/1.0"

    /** 下载源：多源镜像，国内优先 gh-proxy，GitHub 官方备源。 */
    private val DOWNLOAD_BASES = listOf(
        "https://gh-proxy.com/https://github.com/mrjay4377/Trime-LocalVoice/releases/download/tts-models/",
        "https://github.com/mrjay4377/Trime-LocalVoice/releases/download/tts-models/",
        "https://ghfast.top/https://github.com/mrjay4377/Trime-LocalVoice/releases/download/tts-models/",
    )

    /** 手动下载展示：标签 + URL（主源 + 官方备源）。lang 保留兼容，忽略。 */
    @JvmOverloads
    fun manualDownloadUrls(lang: Lang = Lang.ZH): List<Pair<String, String>> = listOf(
        "Kokoro 中英双语 · 镜像（国内直连）· $MODEL_ZIP" to DOWNLOAD_BASES[0] + MODEL_ZIP,
        "Kokoro 中英双语 · GitHub 官方 · $MODEL_ZIP" to DOWNLOAD_BASES[1] + MODEL_ZIP,
    )

    /** 模型根目录（兼容旧签名，忽略 lang）。 */
    @JvmOverloads
    fun dir(context: Context, lang: Lang = Lang.ZH): File {
        // 根目录跟随语音「模型存放用户目录」策略（优先使用者资料夹 / tts），Kokoro 固定放其下。
        val root = ModelStorageRoots.resolve(context, "tts") { File(context.filesDir, "tts") }
        return File(root, "kokoro")
    }

    @JvmOverloads
    fun modelFile(context: Context, lang: Lang = Lang.ZH): File = File(dir(context, lang), MODEL_ONNX)

    /** 模型就绪：onnx + voices + tokens + 双 lexicon + espeak-ng-data 齐全，且版本标记为 v11。 */
    @JvmOverloads
    fun isReady(context: Context, lang: Lang = Lang.ZH): Boolean {
        val d = dir(context, lang)
        val model = File(d, MODEL_ONNX)
        if (!model.isFile || model.length() < 100L * 1024 * 1024) return false
        // 旧 v1.0 模型没有版本标记 → 判为未就绪，触发重新下载 v1.1，
        // 避免音色编号（0-52 vs 0-102）错位导致朗读异常。
        val marker = File(d, VERSION_FILE)
        if (!marker.isFile || runCatching { marker.readText().trim() }.getOrNull() != MODEL_VERSION) {
            return false
        }
        return REQUIRED_TOP.all { File(d, it).isFile } &&
            File(d, ESPEAK).isDirectory &&
            File(File(d, ESPEAK), "en_dict").isFile
    }

    /** 供 OfflineTtsEngine 构造 Kokoro config 的绝对路径。未就绪返回 null。 */
    @JvmOverloads
    fun paths(context: Context, lang: Lang = Lang.ZH): Map<String, String>? {
        val d = dir(context, lang)
        if (!isReady(context, lang)) return null
        return buildMap {
            put("model", File(d, MODEL_ONNX).absolutePath)
            put("voices", File(d, VOICES).absolutePath)
            put("tokens", File(d, TOKENS).absolutePath)
            // 官方配置：逗号分隔的两份 lexicon（美式英文 + 中文）。
            put("lexicon", listOf(LEXICON_EN, LEXICON_ZH).joinToString(",") { File(d, it).absolutePath })
            put("dataDir", File(d, ESPEAK).absolutePath)
        }
    }

    /**
     * 从本地 ZIP 导入（SAF Uri）。顶层文件拍平，espeak-ng-data / dict 保留目录层级。
     * 阻塞调用，应在后台线程执行；lang 保留兼容，忽略。
     */
    @JvmOverloads
    fun importFromZip(context: Context, source: Uri, lang: Lang = Lang.ZH): Boolean {
        val app = context.applicationContext
        val zip = File(app.cacheDir, "tts_kokoro_import.zip")
        val tmp = File(app.cacheDir, "tts_kokoro_extract")
        return try {
            app.contentResolver.openInputStream(source)?.use { ins ->
                FileOutputStream(zip).use { out -> ins.copyTo(out, 128 * 1024) }
            } ?: throw IOException("无法读取所选文件")
            tmp.deleteRecursively()
            check(tmp.mkdirs()) { "无法创建解压目录" }
            extractRequired(zip, tmp)
            publish(app, tmp)
            Timber.i("tts: Kokoro model imported from local zip")
            true
        } catch (error: Throwable) {
            Timber.w(error, "tts: import Kokoro zip failed")
            false
        } finally {
            zip.delete()
            tmp.deleteRecursively()
        }
    }

    /** 下载 → 解压 → 校验 → 原子发布。多源回退 + Range 断点续传 + SHA-256 校验。 */
    suspend fun install(
        context: Context,
        isActive: () -> Boolean,
        onStage: suspend (phase: String, percent: Int, note: String) -> Unit,
        lang: Lang = Lang.ZH,
    ): File {
        val app = context.applicationContext
        val dest = dir(app, lang)
        val zip = File(app.cacheDir, MODEL_ZIP)
        val tmp = File(dest.parentFile, ".tts_kokoro_installing")

        fun active() {
            if (!isActive()) throw CancellationException("朗读模型安装已取消")
        }

        return withContext(Dispatchers.IO) {
            try {
                active()
                if (!isReady(app, lang)) {
                    if (!zipComplete(zip)) zip.delete()
                    if (!zipComplete(zip)) {
                        if (!StrictOfflineGuard.ensureAllowed(app)) throw StrictOfflineException()
                        onStage(PHASE_DOWNLOAD, 0, "等待下载队列…")
                        ModelDownloadQueue.withSlot(app, MODEL_ZIP, MODEL_ZIP_SIZE) {
                            download(zip, isActive, onStage)
                        }
                    }
                    active()
                    if (!zipComplete(zip)) throw IOException("朗读模型压缩包不完整，请重试")

                    onStage(PHASE_EXTRACT, 0, "正在解压 Kokoro 模型")
                    tmp.deleteRecursively()
                    check(tmp.mkdirs()) { "无法创建解压目录" }
                    extractRequired(zip, tmp)

                    onStage(PHASE_VERIFY, 0, "校验 Kokoro 模型文件")
                    publish(app, tmp)
                }
                onStage(PHASE_READY, 100, "Kokoro 中英双语模型已就绪")
                zip.delete()
                modelFile(app, lang)
            } finally {
                tmp.deleteRecursively()
            }
        }
    }

    /** 删除模型（设置页清空重装）；调用方应先释放 native 引擎。 */
    @JvmOverloads
    suspend fun uninstall(context: Context, lang: Lang = Lang.ZH): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                val d = dir(context, lang)
                !d.exists() || d.deleteRecursively()
            }.getOrDefault(false)
        }

    /** 删除全部朗读模型。 */
    suspend fun uninstallAll(context: Context): Boolean = withContext(Dispatchers.IO) {
        val root = ModelStorageRoots.resolve(context, "tts") { File(context.filesDir, "tts") }
        runCatching { !root.exists() || root.deleteRecursively() }.getOrDefault(false)
    }

    private suspend fun download(
        zip: File,
        isActive: () -> Boolean,
        onStage: suspend (phase: String, percent: Int, note: String) -> Unit,
    ) {
        var lastError: Throwable? = null
        for (base in DOWNLOAD_BASES) {
            try {
                downloadFrom(base + MODEL_ZIP, zip, isActive, onStage)
                if (!sha256(zip).equals(MODEL_ZIP_SHA, ignoreCase = true)) {
                    throw IOException("SHA-256 校验失败")
                }
                return
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Timber.w(t, "tts: download from $base failed")
                lastError = t
                zip.delete()
            }
        }
        throw IOException("朗读模型下载失败：${lastError?.message ?: "未知错误"}")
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
            conn.setRequestProperty("User-Agent", USER_AGENT)
            if (existing > 0L && existing < MODEL_ZIP_SIZE) {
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
                        if (!isActive()) throw CancellationException("朗读模型下载已取消")
                        ModelDownloadQueue.ensureNotPaused()
                        val n = ins.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        done += n
                        val percent = ((done * 100) / MODEL_ZIP_SIZE).toInt().coerceIn(0, 99)
                        if (percent != lastPercent) {
                            lastPercent = percent
                            onStage(PHASE_DOWNLOAD, percent, "%.1f / %.1f MiB".format(done / 1048576.0, MODEL_ZIP_SIZE / 1048576.0))
                        }
                    }
                }
            }
            if (done != MODEL_ZIP_SIZE) throw IOException("下载不完整：$done / $MODEL_ZIP_SIZE 字节")
        } finally {
            conn?.disconnect()
        }
    }

    /** 压缩包是否完整：大小吻合且含 Kokoro onnx。 */
    private fun zipComplete(zip: File): Boolean {
        if (!zip.isFile || zip.length() != MODEL_ZIP_SIZE) return false
        return runCatching {
            ZipInputStream(zip.inputStream().buffered()).use { zis ->
                var found = false
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (!entry.isDirectory && entry.name.substringAfterLast('/') == MODEL_ONNX) {
                        found = true
                        break
                    }
                }
                found
            }
        }.getOrDefault(false)
    }

    /** 解压：顶层 5 个必要文件拍平；espeak-ng-data / dict 保留层级。防路径穿越。 */
    private fun extractRequired(zip: File, destDir: File) {
        val destRoot = destDir.canonicalPath
        ZipInputStream(zip.inputStream().buffered()).use { zis ->
            val buf = ByteArray(128 * 1024)
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.isDirectory) continue
                val base = entry.name.substringAfterLast('/')
                val target = when {
                    entry.name.startsWith("$ESPEAK/") || entry.name.startsWith("$DICT/") ->
                        File(destDir, entry.name)
                    base in REQUIRED_TOP -> File(destDir, base)
                    else -> continue
                }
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

    /** 原子发布：清空旧目录 → 复制新文件/目录。 */
    private fun publish(app: Context, from: File) {
        val dest = dir(app)
        dest.deleteRecursively()
        check(dest.mkdirs()) { "无法创建朗读模型目录" }
        for (name in REQUIRED_TOP) {
            File(from, name).copyTo(File(dest, name), overwrite = true)
        }
        File(from, ESPEAK).copyRecursively(File(dest, ESPEAK), overwrite = true)
        val dictDir = File(from, DICT)
        if (dictDir.isDirectory) dictDir.copyRecursively(File(dest, DICT), overwrite = true)
        // 标记本次发布为 v11：下载与本地 zip 导入都经由此处，统一打标。
        File(dest, VERSION_FILE).writeText(MODEL_VERSION)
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
