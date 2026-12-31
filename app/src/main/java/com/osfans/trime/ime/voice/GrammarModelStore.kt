/*
 * 语法模型（librime-octagram）管理：zh-hans-t-essay-bgw-compact.gram
 * 词级紧凑模型（40.9 MiB，LGPL-3.0），提供上下文候选重排能力。
 *
 * 模型不随 APK 分发：首次使用前下载一次，之后全程离线。
 *
 * 关键约束（octagram 解析链路，改动前务必理解）：
 * - librime-octagram 通过 CreateResourceResolver(kGramDbType) 解析模型路径，
 *   ResolvePath(language) = user_data_dir / "<language>.gram"。
 *   => .gram 必须放在 **user_data_dir 根目录**，且文件名 == grammar/language。
 * - default.custom.yaml 通过 `__include: grammar:/hans` 引入 grammar.yaml 的 hans 节；
 *   grammar.yaml 同样须位于 user_data_dir 根（config resource resolver root）。
 * - grammar.yaml 的 grammar.language 必须与模型文件名一致（compact 词级紧凑版）。
 *
 * 模型规格取自 lotem/rime-octagram-data release tag 20260712：
 *   zh-hans-t-essay-bgw-compact.gram（40,925,228 B，裸 .gram 文件，非 ZIP）
 */
package com.osfans.trime.ime.voice

import android.content.Context
import com.osfans.trime.core.data.UserDataManager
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

    /** 模型大小（字节，来自 release 资产实际大小）。 */
    const val MODEL_SIZE = 40_925_228L

    /** SHA-256 校验值（来自 lotem/rime-octagram-data release tag 20260712）。 */
    const val MODEL_SHA = "d3cb2438c1fdcd6a855dd6ca8f5c1060a29273c6b64c2c2c69af67cd71b6aa7e"

    /** grammar.yaml（`__include: grammar:/hans` 的加载目标，置于 user_data_dir 根）。 */
    const val GRAMMAR_YAML = "grammar.yaml"

    /**
     * grammar.yaml 内容（定制版）。`hans` 节引用词级紧凑模型，
     * grammar.language 必须与模型文件名一致（octagram 按 "<language>.gram" 查找）。
     */
    private val GRAMMAR_YAML_CONTENT = """
        # Rime 语法模型配置（Trime-LocalVoice 定制版）
        # librime-octagram 按 grammar/language 查找 "<language>.gram"（resource resolver
        # root = user_data_dir），因此 language 必须与模型文件名一致（词级紧凑版）。
        hans:
          grammar:
            language: zh-hans-t-essay-bgw-compact
          translator/contextual_suggestions: true
          translator/max_homophones: 7
          translator/max_homographs: 7
    """.trimIndent() + "\n"

    /** 下载源：多源镜像，国内优先 gh-proxy。release tag 为 20260712（仓库仅此一个 release）。 */
    private val DOWNLOAD_BASES = listOf(
        "https://gh-proxy.com/https://github.com/lotem/rime-octagram-data/releases/download/20260712/",
        "https://github.com/lotem/rime-octagram-data/releases/download/20260712/",
    )

    /**
     * 模型根目录：**user_data_dir 根**（不是 models/ 子目录）。
     * octagram 的 resource resolver root 固定为 user_data_dir，按 "<language>.gram"
     * 直接查找，子目录里放文件不会被找到。
     */
    @JvmStatic
    fun dir(context: Context): File = UserDataManager.userDataDir

    /** 模型就绪：.gram 文件存在且大小正确。 */
    @JvmStatic
    fun isReady(context: Context): Boolean {
        val model = File(dir(context), MODEL_GRAM)
        return model.isFile && model.length() == MODEL_SIZE
    }

    /** 模型路径（供 default.custom.yaml 引用）。 */
    @JvmStatic
    fun modelFile(context: Context): File = File(dir(context), MODEL_GRAM)

    /** 确保 grammar.yaml 存在于 user_data_dir 根（内容不符时覆盖写）。 */
    @JvmStatic
    fun ensureGrammarYaml(context: Context): Boolean {
        val app = context.applicationContext
        return runCatching {
            val f = File(dir(app), GRAMMAR_YAML)
            if (f.exists() && f.readText() == GRAMMAR_YAML_CONTENT) {
                true
            } else {
                f.writeText(GRAMMAR_YAML_CONTENT)
                true
            }
        }.getOrElse {
            Timber.w(it, "grammar: write grammar.yaml failed")
            false
        }
    }

    /**
     * 从本地导入（SAF Uri）。兼容两种来源：
     *  - 裸 .gram 文件（release 资产本来的形态）
     *  - 含单个 .gram 的 ZIP（旧版打包）
     * 直接覆盖已安装模型。
     */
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

            if (isZipArchive(zip)) {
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
            } else {
                // 裸 .gram 文件
                zip.copyTo(File(tmp, MODEL_GRAM), overwrite = true)
            }

            // 原子发布：只覆盖目标模型文件
            publish(app, tmp)
            ensureGrammarYaml(app)
            Timber.i("grammar: grammar model imported from local file")
            true
        } catch (error: Throwable) {
            Timber.w(error, "grammar: import grammar model failed")
            false
        } finally {
            zip.delete()
            tmp.deleteRecursively()
        }
    }

    /** 下载 → 校验 → 原子发布。多源回退 + Range 断点续传 + SHA-256 校验。
     *  release 资产是裸 .gram 文件（非 ZIP），下载完成后直接作为模型发布。 */
    @JvmStatic
    suspend fun install(
        context: Context,
        isActive: () -> Boolean,
        onStage: suspend (phase: String, percent: Int, note: String) -> Unit,
    ): File {
        val app = context.applicationContext
        val dl = File(app.cacheDir, MODEL_GRAM)

        fun active() {
            if (!isActive()) throw CancellationException("语法模型安装已取消")
        }

        return withContext(Dispatchers.IO) {
            try {
                active()
                if (!isReady(app)) {
                    if (!gramComplete(dl)) dl.delete()
                    if (!gramComplete(dl)) {
                        if (!StrictOfflineGuard.ensureAllowed(app)) throw StrictOfflineException()
                        onStage("下载语法模型", 0, "等待下载队列…")
                        ModelDownloadQueue.withSlot(app, MODEL_GRAM, MODEL_SIZE) {
                            download(dl, isActive, onStage)
                        }
                    }
                    active()
                    if (!gramComplete(dl)) throw IOException("语法模型文件不完整，请重试")

                    onStage("安装语法模型", 100, "正在安装")
                    publish(app, dl)
                    check(ensureGrammarYaml(app)) { "无法写入 grammar.yaml" }
                }
                onStage("完成", 100, "语法模型已就绪")
                modelFile(app)
            } finally {
                dl.delete()
            }
        }
    }

    /** 删除模型与 grammar.yaml（不删除 user_data_dir 根目录）。 */
    @JvmStatic
    suspend fun uninstall(context: Context): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                val d = dir(context)
                var ok = true
                for (name in listOf(MODEL_GRAM, GRAMMAR_YAML)) {
                    val f = File(d, name)
                    if (f.exists()) ok = f.delete() && ok
                }
                ok
            }.getOrDefault(false)
        }

    /** 手动下载展示：标签 + URL（主源 + 官方备源）。 */
    @JvmStatic
    fun manualDownloadUrls(): List<Pair<String, String>> = listOf(
        "中文词级语法模型 · 镜像（国内直连）" to DOWNLOAD_BASES[0] + MODEL_GRAM,
        "中文词级语法模型 · GitHub 官方" to DOWNLOAD_BASES[1] + MODEL_GRAM,
    )

    /** 模型文件是否完整：大小吻合即可（SHA-256 已在 download 里校验）。 */
    private fun gramComplete(file: File): Boolean =
        file.isFile && file.length() == MODEL_SIZE

    /** 是否 ZIP 归档（魔数 PK\x03\x04）。 */
    private fun isZipArchive(file: File): Boolean {
        if (!file.isFile || file.length() < 4) return false
        return runCatching {
            file.inputStream().use { ins ->
                val head = ByteArray(4)
                ins.read(head) == 4 &&
                    head[0] == 'P'.code.toByte() &&
                    head[1] == 'K'.code.toByte() &&
                    head[2] == 3.toByte() &&
                    head[3] == 4.toByte()
            }
        }.getOrDefault(false)
    }

    /** 原子发布：只覆盖 <user_data_dir>/MODEL_GRAM，不删目录（避免误删 rime 数据）。 */
    private fun publish(app: Context, from: File) {
        val dest = File(dir(app), MODEL_GRAM)
        from.copyTo(dest, overwrite = true)
    }

    /** 下载与校验。 */
    private suspend fun download(
        file: File,
        isActive: () -> Boolean,
        onStage: suspend (phase: String, percent: Int, note: String) -> Unit,
    ) {
        var lastError: Throwable? = null
        for (base in DOWNLOAD_BASES) {
            try {
                downloadFrom(base + MODEL_GRAM, file, isActive, onStage)
                if (!sha256(file).equals(MODEL_SHA, ignoreCase = true)) {
                    throw IOException("SHA-256 校验失败")
                }
                return
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Timber.w(t, "grammar: download from $base failed")
                lastError = t
                file.delete()
            }
        }
        throw IOException("语法模型下载失败：${lastError?.message ?: "未知错误"}")
    }

    private suspend fun downloadFrom(
        url: String,
        file: File,
        isActive: () -> Boolean,
        onStage: suspend (phase: String, percent: Int, note: String) -> Unit,
    ) {
        var conn: HttpURLConnection? = null
        try {
            val existing = if (file.isFile) file.length() else 0L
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
            if (!append) file.delete()
            var done = if (append) existing else 0L
            var lastPercent = -1
            conn.inputStream.use { ins ->
                FileOutputStream(file, append).use { out ->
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
