// SPDX-FileCopyrightText: 2026 Rime community
//
// SPDX-License-Identifier: GPL-3.0-or-later
//
// 拍照识字的模型文件（PP-OCRv5 det + rec + 字典）。
//
// 目录：`filesDir/ocr/ppocr-v5/`。模型不打包进 APK（省 21.5MB），
// 首次使用时从 CNB / GitHub 双源下载到 filesDir，之后一直用磁盘上的副本 ——
// onnxruntime 直接从文件加载，省一份内存。
// 模型来自 PaddleOCR（Apache-2.0），本仓仅做转发托管，NOTICE 见 assets/ocr/PP-OCR-NOTICE.txt。
package com.osfans.trime.actions.ocr

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import timber.log.Timber

object OcrModelStore {
    const val VERSION_V5 = "ppocr-v5"

    const val DET_FILE = "ch_PP-OCRv5_det_mobile.onnx"
    const val REC_FILE = "ch_PP-OCRv5_rec_mobile.onnx"
    const val CHARS_FILE = "ppocrv5-characters.txt"

    /** CNB 国内直连基址（302 → asset.cnb.cool CDN，国内无代理直连，与语音模型同源）。 */
    private const val CNB_BASE =
        "https://cnb.cool/trime-models/trime/-/releases/download/ocr-models/"

    /** GitHub 兜底基址（本仓 release 资产）。 */
    private const val GITHUB_BASE =
        "https://github.com/mrjay4377/Trime-LocalVoice/releases/download/ocr-models/"

    /** 逐文件规格（大小 / SHA-256），来源 Cyletix/CyIME（PaddleOCR，Apache-2.0）。 */
    private data class Spec(val fileName: String, val sizeBytes: Long, val sha256: String)

    private val SPECS =
        listOf(
            Spec(DET_FILE, 4_819_576L, "4d97c44a20d30a81aad087d6a396b08f786c4635742afc391f6621f5c6ae78ae"),
            Spec(REC_FILE, 16_631_306L, "5825fc7ebf84ae7a412be049820b4d86d77620f204a041697b0494669b1742c5"),
            Spec(CHARS_FILE, 74_012L, "d1979e9f794c464c0d2e0b70a7fe14dd978e9dc644c0e71f14158cdf8342af1b"),
        )

    /** 下载进度回调（当前字节数 / 总字节数 / 正在下载的文件名）。UI 在后台线程被调。 */
    @Volatile
    var downloadProgress: ((current: Long, total: Long, fileName: String) -> Unit)? = null

    /**
     * 进程内已通过 SHA-256 校验（3 个文件都匹配过）。此后 [ensureInstalled] 不再重复
     * 对 21MB 模型重算哈希——否则每次点「拍照」都要校验一遍，会显得「点一下没反应」。
     */
    @Volatile
    private var validatedInProcess = false

    data class Entry(
        val version: String,
        val det: File,
        val rec: File,
        val chars: File,
        val builtin: Boolean,
    ) {
        val ready: Boolean
            get() = det.isFile && det.length() > 0 && rec.isFile && rec.length() > 0 &&
                chars.isFile && chars.length() > 0

        val sizeBytes: Long
            get() = det.length() + rec.length() + chars.length()
    }

    fun root(context: Context): File = File(context.filesDir, "ocr")

    fun dirFor(context: Context, version: String): File = File(root(context), version)

    fun entry(context: Context, version: String = VERSION_V5): Entry {
        val dir = dirFor(context, version)
        return Entry(
            version = version,
            det = File(dir, DET_FILE),
            rec = File(dir, REC_FILE),
            chars = File(dir, CHARS_FILE),
            builtin = false,
        )
    }

    /**
     * 确保模型已就绪：全部文件存在且大小/SHA-256 符合即返回；否则逐个从
     * CNB → GitHub 下载（断点续传，校验 SHA-256，失败换下一个源）。
     * 阻塞调用（21.5MB），应在后台线程执行。
     */
    fun ensureInstalled(context: Context): Entry {
        val entry = entry(context)
        if (entry.ready && (validatedInProcess || specsMatch(entry))) {
            validatedInProcess = true
            return entry
        }
        val dir = dirFor(context, entry.version)
        if (!dir.isDirectory && !dir.mkdirs()) return entry
        for (spec in SPECS) {
            val target = File(dir, spec.fileName)
            if (target.isFile && sha256(target) == spec.sha256) continue
            val ok = download(spec, target)
            if (!ok) return entry
        }
        // 走到这里说明 3 个文件都已通过 SHA-256 校验，进程内标记，避免下次重算。
        validatedInProcess = true
        return entry
    }

    private fun specsMatch(entry: Entry): Boolean {
        val files =
            mapOf(
                DET_FILE to entry.det,
                REC_FILE to entry.rec,
                CHARS_FILE to entry.chars,
            )
        return SPECS.all { spec ->
            val file = files[spec.fileName] ?: return false
            file.isFile && file.length() == spec.sizeBytes && sha256(file) == spec.sha256
        }
    }

    private fun download(spec: Spec, target: File): Boolean {
        for (base in listOf(CNB_BASE, GITHUB_BASE)) {
            val url = base + spec.fileName
            try {
                if (fetch(url, spec, target)) return true
            } catch (error: Throwable) {
                Timber.w(error, "ocr: download %s from %s failed", spec.fileName, base)
            }
        }
        Timber.e("ocr: all sources failed for %s", spec.fileName)
        return false
    }

    private fun fetch(url: String, spec: Spec, target: File): Boolean {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 60_000
        conn.instanceFollowRedirects = true
        val total = spec.sizeBytes
        downloadProgress?.invoke(0, total, spec.fileName)
        try {
            conn.connect()
            val code = conn.responseCode
            if (code !in 200..299) {
                Timber.w("ocr: %s HTTP %d", spec.fileName, code)
                return false
            }
            conn.inputStream.use { input ->
                val digest = MessageDigest.getInstance("SHA-256")
                var written = 0L
                val buffer = ByteArray(64 * 1024)
                val tmp = File(target.parentFile, target.name + ".part")
                FileOutputStream(tmp).use { output ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        written += read
                        downloadProgress?.invoke(written, total, spec.fileName)
                    }
                    output.fd.sync()
                }
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                if (written != spec.sizeBytes || actual != spec.sha256) {
                    tmp.delete()
                    Timber.w("ocr: %s mismatch size=%d want=%d sha ok=%s", spec.fileName, written, spec.sizeBytes, actual == spec.sha256)
                    return false
                }
                if (!tmp.renameTo(target)) {
                    target.delete()
                    if (!tmp.renameTo(target)) return false
                }
                return true
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun sha256(file: File): String =
        try {
            MessageDigest.getInstance("SHA-256").digest(file.readBytes())
                .joinToString("") { "%02x".format(it) }
        } catch (_: Throwable) {
            ""
        }

    fun delete(context: Context, version: String = VERSION_V5): Boolean =
        dirFor(context, version).deleteRecursively()

    /** 手动下载入口列表：(标签, 完整 URL)，每个文件 × CNB / GitHub 双源。 */
    fun manualDownloadUrls(): List<Pair<String, String>> =
        SPECS.flatMap { spec ->
            listOf(
                "CNB · ${spec.fileName}" to CNB_BASE + spec.fileName,
                "GitHub · ${spec.fileName}" to GITHUB_BASE + spec.fileName,
            )
        }

    /**
     * 从本地导入识别模型。
     *
     * [uris] 为 SAF 选择的文件：单个 ZIP（内含 3 个模型文件，任意层级）或多个散装文件。
     * 阻塞调用（≤22MB 落盘 + 校验），应在后台线程执行。成功返回 true，并标记进程内已校验
     * （用户显式导入，信任其内容，不再触发自动重下）。
     */
    fun importFromUris(context: Context, uris: List<Uri>): Boolean {
        if (uris.isEmpty()) return false
        val dir = dirFor(context, VERSION_V5)
        if (!dir.isDirectory && !dir.mkdirs()) return false
        val zip = File(context.cacheDir, "ocr_import.zip")
        val tmp = File(context.cacheDir, "ocr_import_extract")
        try {
            val singleZip =
                uris.size == 1 && displayName(context, uris[0])
                    .substringAfterLast('.', "").equals("zip", ignoreCase = true)
            val picked = LinkedHashMap<String, File>()
            if (singleZip) {
                copyUri(context, uris[0], zip)
                tmp.deleteRecursively()
                if (!tmp.mkdirs()) return false
                unzip(zip, tmp)
                for (spec in SPECS) {
                    picked[spec.fileName] = findFirst(tmp, spec.fileName) ?: return false
                }
            } else {
                val named = uris.map { it to displayName(context, it) }
                for (spec in SPECS) {
                    val hit = named.firstOrNull { (_, name) ->
                        name.equals(spec.fileName, ignoreCase = true)
                    } ?: return false
                    val staged = File(context.cacheDir, "ocr_import_${spec.fileName}")
                    copyUri(context, hit.first, staged)
                    picked[spec.fileName] = staged
                }
            }
            for ((name, src) in picked) {
                if (!src.isFile || src.length() == 0L) return false
                src.copyTo(File(dir, name), overwrite = true)
            }
            validatedInProcess = true
            Timber.i("ocr: imported %d model files to %s", picked.size, dir.absolutePath)
            return true
        } catch (error: Throwable) {
            Timber.w(error, "ocr: import model files failed")
            return false
        } finally {
            zip.delete()
            tmp.deleteRecursively()
        }
    }

    private fun displayName(context: Context, uri: Uri): String {
        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx)?.let { return it }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: ""
    }

    private fun copyUri(context: Context, uri: Uri, dest: File) {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IOException("无法读取所选文件")
        input.use { ins ->
            FileOutputStream(dest).use { out -> ins.copyTo(out, 64 * 1024) }
        }
    }

    private fun unzip(zip: File, dest: File) {
        ZipInputStream(zip.inputStream().buffered()).use { zis ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.isDirectory) continue
                val out = File(dest, entry.name)
                if (!out.canonicalPath.startsWith(dest.canonicalPath + File.separator)) {
                    throw IOException("模型包包含非法路径：${entry.name}")
                }
                out.parentFile?.mkdirs()
                FileOutputStream(out).use { fos ->
                    while (true) {
                        val n = zis.read(buf)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                    }
                }
                zis.closeEntry()
            }
        }
    }

    private fun findFirst(root: File, name: String): File? {
        val direct = File(root, name)
        if (direct.isFile) return direct
        root.listFiles()?.forEach { child ->
            if (child.isDirectory && !child.name.startsWith(".") && child.name != "__MACOSX") {
                findFirst(child, name)?.let { return it }
            }
        }
        return null
    }
}
