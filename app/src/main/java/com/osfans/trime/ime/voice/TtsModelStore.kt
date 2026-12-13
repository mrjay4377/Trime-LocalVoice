/*
 * 离线朗读（TTS）模型管理：sherpa-onnx piper-zh_CN VITS int8 中文女声。
 *
 * 模型不随 APK 分发：首次使用前下载一次，之后全程离线。与语音引擎模型彻底分离，
 * 装在应用私有 filesDir/tts/ 下，由 OfflineTtsEngine 独立加载。
 *
 * 模型规格取自 sherpa-onnx 官方 tts-models release（Apache-2.0 代码 / 模型 CC-BY 4.0）：
 *   vits-piper-zh_CN-xiao_ya-medium-int8.tar.bz2（ GitHub 官方源，13.4 MiB，
 *   SHa256 见下），转成 ZIP 后结构为 7 个平铺文件。
 * 中文 piper 走 lexicon + phone/date/number FST（不能用英文的 phonemize 前端）。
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
    /** 模型目录名 / 安装目录名。 */
    const val MODEL_DIR_NAME = "vits-piper-zh_CN-xiao_ya-medium-int8"
    const val ONNX_NAME = "zh_CN-xiao_ya-medium.onnx" // int8 包内仍用此文件名（官方 demo 确认）
    const val TOKENS_NAME = "tokens.txt"
    const val LEXICON_NAME = "lexicon.txt"
    val FST_NAMES = arrayOf("phone.fst", "date.fst", "number.fst")

    /** 全部必要文件（缺一不可）。 */
    val REQUIRED_FILES: List<String> = listOf(ONNX_NAME, TOKENS_NAME, LEXICON_NAME) + FST_NAMES

    /** 转换后的 ZIP：官方 tar.bz2 → 平铺 ZIP，便于 installer 统一解压与本地导入。 */
    const val ZIP_NAME = "tts-zh-xiaoya-int8.zip"
    const val ZIP_SIZE = 13_770_350L
    const val ZIP_SHA256 = "0506531a2484a27809c1fb54ccebd0412394ce2483314080dba2bb60e4d06c5f"

    const val PHASE_DOWNLOAD = "下载朗读模型"
    const val PHASE_EXTRACT = "解压朗读模型"
    const val PHASE_VERIFY = "校验朗读模型"
    const val PHASE_READY = "完成"

    private const val USER_AGENT = "TrimeLocalVoice/1.0"

    /**
     * 下载源：与 ASR 模型一致的多源镜像。官方 tar.bz2 直连慢，这里用已转好的 ZIP。
     * 国内优先 gh-proxy.com（实测可达），官方 GitHub 作为备源。
     */
    private val DOWNLOAD_BASES = listOf(
        "https://gh-proxy.com/https://github.com/mrjay4377/Trime-LocalVoice/releases/download/tts-models/",
        "https://github.com/mrjay4377/Trime-LocalVoice/releases/download/tts-models/",
        "https://ghfast.top/https://github.com/mrjay4377/Trime-LocalVoice/releases/download/tts-models/",
    )

    /** 手动下载展示：标签 + URL（主源 + 官方备源）。 */
    fun manualDownloadUrls(): List<Pair<String, String>> =
        listOf(
            "镜像（国内直连）· $ZIP_NAME" to DOWNLOAD_BASES[0] + ZIP_NAME,
            "GitHub 官方 · $ZIP_NAME" to DOWNLOAD_BASES[1] + ZIP_NAME,
        )

    /** 模型根目录：应用私有 filesDir/tts/。 */
    fun dir(context: Context): File = File(context.filesDir, "tts")

    fun modelFile(context: Context): File = File(dir(context), ONNX_NAME)

    /** 模型就绪：全部必要文件都在且 onnx 大小吻合（约 18 MiB 单文件，大小是可靠粗校验）。 */
    fun isReady(context: Context): Boolean {
        val d = dir(context)
        val model = File(d, ONNX_NAME)
        return model.isFile && model.length() > 10L * 1024 * 1024 &&
            REQUIRED_FILES.all { File(d, it).isFile }
    }

    /** 供 OfflineTtsEngine 构造 config 的绝对路径。未就绪返回 null。 */
    fun paths(context: Context): Map<String, String>? {
        val d = dir(context)
        if (!isReady(context)) return null
        return buildMap {
            put("model", File(d, ONNX_NAME).absolutePath)
            put("tokens", File(d, TOKENS_NAME).absolutePath)
            put("lexicon", File(d, LEXICON_NAME).absolutePath)
            put("fst", FST_NAMES.joinToString(",") { File(d, it).absolutePath })
        }
    }

    /**
     * 从本地 ZIP 导入（SAF Uri，无需存储权限）。
     * 解压全部必要文件（任意层级，拍平），校验后原子发布到 filesDir/tts/。
     * 阻塞调用，应在后台线程执行；成功返回 true。
     */
    fun importFromZip(context: Context, source: Uri): Boolean {
        val app = context.applicationContext
        val zip = File(app.cacheDir, "tts_import.zip")
        val tmp = File(app.cacheDir, "tts_import_extract")
        return try {
            app.contentResolver.openInputStream(source)?.use { ins ->
                FileOutputStream(zip).use { out -> ins.copyTo(out, 128 * 1024) }
            } ?: throw IOException("无法读取所选文件")
            tmp.deleteRecursively()
            check(tmp.mkdirs()) { "无法创建解压目录" }
            extractRequired(zip, tmp)
            publish(app, tmp)
            Timber.i("tts: model imported from local zip")
            true
        } catch (error: Throwable) {
            Timber.w(error, "tts: import zip failed")
            false
        } finally {
            zip.delete()
            tmp.deleteRecursively()
        }
    }

    /**
     * 下载 → 解压 → 校验 → 原子发布到 filesDir/tts/。
     * 多源回退 + Range 断点续传 + SHA-256 校验。
     */
    suspend fun install(
        context: Context,
        isActive: () -> Boolean,
        onStage: suspend (phase: String, percent: Int, note: String) -> Unit,
    ): File {
        val app = context.applicationContext
        val dest = dir(app)
        val zip = File(app.cacheDir, ZIP_NAME)
        val tmp = File(dest.parentFile, ".tts.installing")

        fun active() {
            if (!isActive()) throw CancellationException("朗读模型安装已取消")
        }

        return withContext(Dispatchers.IO) {
            try {
                active()
                if (!isReady(app)) {
                    if (!zipComplete(zip)) zip.delete()
                    if (!zipComplete(zip)) {
                        onStage(PHASE_DOWNLOAD, 0, "正在下载 $ZIP_NAME")
                        download(zip, isActive, onStage)
                    }
                    active()
                    if (!zipComplete(zip)) throw IOException("朗读模型压缩包不完整，请重试")

                    onStage(PHASE_EXTRACT, 0, "正在解压朗读模型")
                    tmp.deleteRecursively()
                    check(tmp.mkdirs()) { "无法创建解压目录" }
                    extractRequired(zip, tmp)

                    onStage(PHASE_VERIFY, 0, "校验朗读模型文件")
                    verifyExtracted(tmp)
                    publish(app, tmp)
                }
                onStage(PHASE_READY, 100, "朗读模型已就绪（中文女声 · 约 14 MB）")
                zip.delete()
                modelFile(app)
            } finally {
                tmp.deleteRecursively()
            }
        }
    }

    /** 删除模型（设置页可清空重装）；先由调用方释放 native 引擎。 */
    suspend fun uninstall(context: Context): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                val d = dir(context)
                !d.exists() || d.deleteRecursively()
            }.getOrDefault(false)
        }

    /** 多源下载：逐个尝试，成功且校验通过即返回；全部失败抛最后一个异常。 */
    private suspend fun download(
        zip: File,
        isActive: () -> Boolean,
        onStage: suspend (phase: String, percent: Int, note: String) -> Unit,
    ) {
        var lastError: Throwable? = null
        for (base in DOWNLOAD_BASES) {
            try {
                downloadFrom(base + ZIP_NAME, zip, isActive, onStage)
                if (!sha256(zip).equals(ZIP_SHA256, ignoreCase = true)) {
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
            conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", USER_AGENT)
            if (existing > 0L && existing < ZIP_SIZE) {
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
                        val n = ins.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        done += n
                        val percent = ((done * 100) / ZIP_SIZE).toInt().coerceIn(0, 99)
                        if (percent != lastPercent) {
                            lastPercent = percent
                            onStage(PHASE_DOWNLOAD, percent, "%.1f / 13.1 MiB".format(done / 1048576.0))
                        }
                    }
                }
            }
            if (done != ZIP_SIZE) throw IOException("下载不完整：$done / $ZIP_SIZE 字节")
        } finally {
            conn?.disconnect()
        }
    }

    /** 压缩包是否完整：大小吻合且含 onnx 文件。 */
    private fun zipComplete(zip: File): Boolean {
        if (!zip.isFile || zip.length() != ZIP_SIZE) return false
        return runCatching {
            ZipInputStream(zip.inputStream().buffered()).use { zis ->
                var found = false
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (!entry.isDirectory && entry.name.substringAfterLast('/') == ONNX_NAME) {
                        found = true
                        break
                    }
                }
                found
            }
        }.getOrDefault(false)
    }

    /** 解压全部必要文件（任意层级，拍平到 destDir）。 */
    private fun extractRequired(zip: File, destDir: File) {
        val wanted = REQUIRED_FILES.toSet()
        ZipInputStream(zip.inputStream().buffered()).use { zis ->
            val buf = ByteArray(128 * 1024)
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.isDirectory) continue
                val base = entry.name.substringAfterLast('/')
                if (base !in wanted) continue
                FileOutputStream(File(destDir, base)).use { fos ->
                    while (true) {
                        val n = zis.read(buf)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                    }
                }
            }
        }
        verifyExtracted(destDir)
    }

    private fun verifyExtracted(dir: File) {
        val model = File(dir, ONNX_NAME)
        if (!model.isFile || model.length() < 10L * 1024 * 1024) {
            throw IOException("朗读模型校验失败：$ONNX_NAME 缺失或大小不符")
        }
        for (name in REQUIRED_FILES) {
            if (!File(dir, name).isFile) throw IOException("朗读模型校验失败：缺少 $name")
        }
    }

    /** 原子发布：清空旧目录 → 复制新文件。 */
    private fun publish(app: Context, from: File) {
        val dest = dir(app)
        dest.deleteRecursively()
        check(dest.mkdirs()) { "无法创建朗读模型目录" }
        for (name in REQUIRED_FILES) {
            File(from, name).copyTo(File(dest, name), overwrite = true)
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
