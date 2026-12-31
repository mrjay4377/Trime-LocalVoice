// SPDX-FileCopyrightText: 2026 Rime community
//
// SPDX-License-Identifier: GPL-3.0-or-later
//
// 拍照识字的模型文件（PP-OCRv6 small det + rec + 字典）。
//
// 目录：`<模型根目录>/ocr/ppocr-v6/`。模型根目录跟随语音「模型存放用户目录」策略
// （开启且已授权「所有文件访问」时为使用者资料夹，否则应用私有 filesDir），
// 与 OCR / 标点 / 翻译 / 朗读模型一致。模型不打包进 APK（省约 31MB），
// 首次使用时从 ModelScope / HF 镜像双源下载，之后一直用磁盘上的副本 ——
// onnxruntime 直接从文件加载，省一份内存。
// 模型来自 PaddleOCR（Apache-2.0），本仓仅做转发托管，NOTICE 见 assets/ocr/PP-OCR-NOTICE.txt。
package com.osfans.trime.actions.ocr

import android.content.Context
import android.net.Uri
import com.osfans.trime.ime.voice.ModelStorageRoots
import com.osfans.trime.ime.voice.StrictOfflineGuard
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import timber.log.Timber

object OcrModelStore {
    const val VERSION_V5 = "ppocr-v5" // 旧版目录保留兼容，仅用于读取/删除旧模型
    const val VERSION_V6 = "ppocr-v6"
    const val VERSION = VERSION_V6

    // PP-OCRv6 small（PaddleOCR 官方 ONNX，经 neavo/neavo 镜像，Apache-2.0）。
    // 输出为纯 CTC [1,T,18709]，与 V5 native 解码完全兼容（blank=0）。
    const val DET_FILE = "PP-OCRv6_det_small.onnx"
    const val REC_FILE = "PP-OCRv6_rec_small.onnx"
    const val CHARS_FILE = "ppocrv6_dict.txt"
    /** 文本行方向分类模型（PP-OCR mobile v2 cls，0/90/180/270），可选，约 0.56MB。 */
    const val CLS_FILE = "ch_ppocr_mobile_v2.0_cls_infer.onnx"

    /** 主源：ModelScope RapidAI/RapidOCR v3.9.2 官方模型库（国内直连，与原 neavo 镜像逐字节一致）。 */
    private const val MODELSCOPE_BASE =
        "https://www.modelscope.cn/models/RapidAI/RapidOCR/resolve/v3.9.2/onnx/PP-OCRv6"

    /** 备源：HF 镜像的 RapidOCR 3.9.2 模型副本（SHA 与 ModelScope 一致）。 */
    private const val HF_MIRROR_BASE =
        "https://hf-mirror.com/haotruong-hitlab/pp-ocrv6-small-onnx/resolve/38790089c2e81a6e9acc30a61c74e1488c6e3c91"

    /** 字典来自 PaddleOCR 官方仓库（jsdelivr 镜像）。 */
    private const val DICT_URL =
        "https://cdn.jsdelivr.net/gh/PaddlePaddle/PaddleOCR@main/ppocr/utils/dict/ppocrv6_dict.txt"

    /** cls 方向模型双源（HF 镜像 / GitHub jsdelivr，SHA 一致）。 */
    private const val CLS_HF_BASE =
        "https://hf-mirror.com/xberg-io/paddleocr-onnx-models/resolve/main"
    private const val CLS_JSDELIVR_BASE =
        "https://cdn.jsdelivr.net/gh/sakullla/cropmark@main/src-tauri/models"

    /** 逐文件规格（大小 / SHA-256），来源 PaddleOCR 官方 / RapidAI 镜像（Apache-2.0）。 */
    private data class Spec(val fileName: String, val sizeBytes: Long, val sha256: String)

    private val DET_SPEC = Spec(DET_FILE, 9_929_594L, "090f04abcd9d9a7498bc4ebf677e4cb9bdce1fe4197ddb7e529f1ef44e1ff94f")
    private val REC_SPEC = Spec(REC_FILE, 21_234_383L, "6f327246b50388f3c176ae304bd95767ea6dc0c9ae92153ef8cbe210b3c14884")
    private val CHARS_SPEC = Spec(CHARS_FILE, 74_947L, "b5f2bfe2bdd9448429e3e82b51c789775d9b42f2403d082b00662eb77e401c5d")
    private val CLS_SPEC = Spec(CLS_FILE, 585_532L, "e47acedf663230f8863ff1ab0e64dd2d82b838fceb5957146dab185a89d6215c")

    /** 主模型（det/rec/字典）——缺一不可。 */
    private val SPECS = listOf(DET_SPEC, REC_SPEC, CHARS_SPEC)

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
        val cls: File,
        val builtin: Boolean,
    ) {
        val ready: Boolean
            get() = det.isFile && det.length() > 0 && rec.isFile && rec.length() > 0 &&
                chars.isFile && chars.length() > 0

        /** 方向分类模型是否已安装（可选，缺失不影响主识别）。 */
        val clsReady: Boolean
            get() = cls.isFile && cls.length() > 0

        val sizeBytes: Long
            get() = det.length() + rec.length() + chars.length() + if (clsReady) cls.length() else 0L
    }

    /** 模型根目录：跟随语音「模型存放用户目录」策略，优先使用者资料夹 / ocr。 */
    fun root(context: Context): File =
        ModelStorageRoots.resolve(context, "ocr") { File(context.filesDir, "ocr") }

    fun dirFor(context: Context, version: String): File = File(root(context), version)

    fun entry(context: Context, version: String = VERSION): Entry {
        val dir = dirFor(context, version)
        return Entry(
            version = version,
            det = File(dir, DET_FILE),
            rec = File(dir, REC_FILE),
            chars = File(dir, CHARS_FILE),
            cls = File(dir, CLS_FILE),
            builtin = false,
        )
    }

    /**
     * 确保模型已就绪：全部文件存在且大小/SHA-256 符合即返回；否则逐个从
     * ModelScope → HF 镜像下载（校验 SHA-256，失败换下一个源）。
     * 阻塞调用（约 31MB），应在后台线程执行。
     */
    fun ensureInstalled(context: Context): Entry {
        val entry = entry(context)
        if (entry.ready && (validatedInProcess || specsMatch(entry))) {
            validatedInProcess = true
            return entry
        }
        if (!StrictOfflineGuard.ensureAllowed(context)) return entry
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

    /**
     * 确保方向分类模型已就绪（可选）。失败静默返回 false，不影响主识别链路。
     * 阻塞调用，应在后台线程；下载进度同样走 [downloadProgress]。
     */
    fun ensureCls(context: Context): Boolean {
        val entry = entry(context)
        if (entry.clsReady && sha256(entry.cls) == CLS_SPEC.sha256) return true
        if (!StrictOfflineGuard.ensureAllowed(context)) return false
        val dir = entry.cls.parentFile ?: return false
        if (!dir.isDirectory && !dir.mkdirs()) return false
        return download(CLS_SPEC, entry.cls)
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

    /** 某文件的候选下载地址（优先国内镜像，逐个兜底）。 */
    private fun urlsFor(spec: Spec): List<String> =
        when (spec.fileName) {
            CHARS_FILE -> listOf(DICT_URL)
            CLS_FILE -> listOf(
                "$CLS_HF_BASE/$CLS_FILE",
                "$CLS_JSDELIVR_BASE/$CLS_FILE",
            )
            else -> {
                val path = if (spec.fileName == DET_FILE) "det" else "rec"
                listOf(
                    "$MODELSCOPE_BASE/$path/${spec.fileName}",
                    "$HF_MIRROR_BASE/${spec.fileName}",
                )
            }
        }

    private fun download(spec: Spec, target: File): Boolean {
        for (url in urlsFor(spec)) {
            try {
                if (fetch(url, spec, target)) return true
            } catch (error: Throwable) {
                Timber.w(error, "ocr: download %s from %s failed", spec.fileName, url)
            }
        }
        Timber.e("ocr: all sources failed for %s", spec.fileName)
        return false
    }

    private fun fetch(url: String, spec: Spec, target: File): Boolean {
        StrictOfflineGuard.assertAttachedAllowed()
        StrictOfflineGuard.recordRequest()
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

    fun delete(context: Context, version: String = VERSION): Boolean =
        dirFor(context, version).deleteRecursively()

    /** 手动下载入口列表：(标签, 完整 URL)，每个文件的全部候选源。 */
    fun manualDownloadUrls(): List<Pair<String, String>> =
        (SPECS + CLS_SPEC).flatMap { spec ->
            urlsFor(spec).mapIndexed { index, url ->
                val tag = when (spec.fileName) {
                    CHARS_FILE -> "字典"
                    CLS_FILE -> "方向模型"
                    else -> if (index == 0) "ModelScope" else "HF镜像"
                }
                "$tag · ${spec.fileName}" to url
            }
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
        val dir = dirFor(context, VERSION)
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
