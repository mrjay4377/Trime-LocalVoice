/*
 * 模型存放位置解析：让 OCR / 标点 / 翻译 / 朗读模型以「数据存储模式」为主。
 *
 * 数据存储模式（DataStorageMode）决定 rime 数据根目录：
 * - APP_STORAGE / EXTERNAL_SYNC：应用私有外部目录 `Android/data/<包名>/files/rime`；
 * - EXTERNAL_DIRECT（直接使用外部文件夹）+「所有文件访问」：使用者资料夹的真实路径
 *   （如 `Documents/rime`），native 库（sherpa-onnx / foxlet / bamboo）按真实路径 fopen 直读；
 *   未授权时自动回退到应用私有外部目录。
 *
 * 各类模型（voice / ocr / punct / foxlet / tts）都放在该根目录的对应子目录下，
 * 与 rime 数据同位置，不再有独立的「模型存放用户目录」开关或权限门槛。
 */
package com.osfans.trime.ime.voice

import android.content.Context
import com.osfans.trime.core.data.UserDataManager
import timber.log.Timber
import java.io.File

object ModelStorageRoots {

    /** 所有离线模型统一收敛到 `userDataDir/models/` 下，便于查找、备份与整体迁移。 */
    const val MODELS_DIR = "models"

    /** 统一模型根目录：`UserDataManager.userDataDir/models`。 */
    fun root(): File = File(UserDataManager.userDataDir, MODELS_DIR)

    /**
     * 某类模型在升级前散落的历史落点。按 subDir 覆盖真实旧路径，供一次性迁移。
     * 注意旧模型既有应用私有 filesDir，也有 noBackupFilesDir / 外部私有目录，
     * 与新的 userDataDir/models 往往跨文件系统，迁移必须用 copy 而非 renameTo。
     */
    private fun legacyDirs(context: Context, subDir: String): List<File> {
        val app = context.applicationContext
        val external = runCatching { app.getExternalFilesDir(null) }.getOrNull()
        val out = mutableListOf<File>()
        out += File(UserDataManager.userDataDir, subDir)
        out += File(app.filesDir, subDir)
        if (external != null) out += File(external, subDir)
        when (subDir) {
            // Foxlet 自动下载模型：旧版写在 noBackupFilesDir/translation-models。
            "foxlet" -> out += File(app.noBackupFilesDir, "translation-models")
            // 本地导入模型：旧版写在 filesDir/foxlet-import，与自动下载分开存放。
            "foxlet-import" -> out += File(app.filesDir, "foxlet-import")
            "handwriting" -> {
                if (external != null) out += File(external, "handwriting")
                out += File(app.filesDir, "handwriting")
            }
        }
        return out.distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
    }

    /**
     * 解析某类模型的主目录：`UserDataManager.userDataDir/models/<subDir>`。
     *
     * 新目录尚无内容时，从 [legacyDirs] 中第一个有内容的旧位置整体搬迁过来，
     * 避免用户升级后重新下载（一次性、失败静默保留旧目录）。
     *
     * @param subDir 模型子目录名（如 "voice" / "ocr" / "punct" / "foxlet" / "tts"）。
     * @param fallback 兜底目录提供者；仅在新目录无法创建时使用。
     * @return 跟随数据存储模式的统一模型目录，创建失败时回退 [fallback] 目录。
     */
    fun resolve(context: Context, subDir: String, fallback: () -> File): File {
        val newRoot = root()
        val dir = File(newRoot, subDir)
        val hasContent = dir.isDirectory && dir.list()?.isNotEmpty() == true
        if (!hasContent) {
            for (legacy in legacyDirs(context, subDir)) {
                if (legacy.absolutePath == dir.absolutePath) continue
                if (!legacy.isDirectory || legacy.list()?.isNotEmpty() != true) continue
                runCatching {
                    newRoot.mkdirs()
                    if (dir.exists()) dir.deleteRecursively()
                    // filesDir → externalFilesDir 跨文件系统，renameTo 会失败，必须复制。
                    legacy.copyRecursively(dir, overwrite = true)
                    legacy.deleteRecursively()
                    Timber.i("model dir migrated: %s -> %s", legacy.absolutePath, dir.absolutePath)
                }.onFailure { Timber.w(it, "model dir migrate failed: %s", legacy.absolutePath) }
                if (dir.isDirectory && dir.list()?.isNotEmpty() == true) break
            }
        }
        if (dir.isDirectory || dir.mkdirs()) return dir
        return fallback().also { if (!it.isDirectory) it.mkdirs() }
    }
}
