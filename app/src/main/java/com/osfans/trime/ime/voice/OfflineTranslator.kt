/*
 * 语音输入后的离线翻译：Foxlet Translate 0.5.0（Bergamot / Marian + Mozilla Firefox
 * Translations 模型，MIT / MPL-2.0）。思路与说点啥 v4.6.0 的离线翻译一致，但只保留
 * 纯离线链路：模型首次使用前联网下载一次，之后翻译全程在设备本地完成。
 *
 * AAR 声明 minSdk 28 且只有 arm64 native 库，宿主 minSdk 21 仍保持兼容：
 * 只引 classes.jar 与 arm64 .so，运行时通过 isAvailable() 做门槛判断。
 */
package com.osfans.trime.ime.voice

import android.content.Context
import android.net.Uri
import android.os.Build
import io.github.yinvoker.foxlet.ExternalModel
import io.github.yinvoker.foxlet.Foxlet
import io.github.yinvoker.foxlet.InstalledModel
import io.github.yinvoker.foxlet.LanguagePair
import io.github.yinvoker.foxlet.LocalModel
import io.github.yinvoker.foxlet.ModelFiles
import io.github.yinvoker.foxlet.TextFormat
import io.github.yinvoker.foxlet.Threading
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream

object OfflineTranslator {
    private const val SRC_ZH = "zh-Hans"
    private const val PIVOT = "en"

    val DIRECTION_VALUES = arrayOf("auto", "zh_en", "en_zh", "zh_ja", "zh_ko", "zh_fr", "zh_de", "zh_es", "zh_ru")
    val DIRECTION_LABELS = arrayOf(
        "自动（中文 ⇄ 英文）",
        "中文 → 英文",
        "英文 → 中文",
        "中文 → 日语（经英文中转）",
        "中文 → 韩语（经英文中转）",
        "中文 → 法语（经英文中转）",
        "中文 → 德语（经英文中转）",
        "中文 → 西班牙语（经英文中转）",
        "中文 → 俄语（经英文中转）",
    )

    private val TARGET_LABELS = mapOf(
        "ja" to "日语",
        "ko" to "韩语",
        "fr" to "法语",
        "de" to "德语",
        "es" to "西班牙语",
        "ru" to "俄语",
    )

    /** Foxlet 每个进程只允许一个活动客户端；输入法服务内统一复用。 */
    @Volatile
    private var client: Foxlet? = null
    private val clientMutex = Mutex()

    fun isAvailable(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            runCatching { Class.forName("io.github.yinvoker.foxlet.Foxlet") }.isSuccess

    data class Chain(val pairs: List<LanguagePair>, val label: String)

    /** 中文到非英语语种走 pivot：zh-Hans → en → 目标语（Foxlet 原生支持）。 */
    fun chain(direction: String, sourceIsChinese: Boolean): Chain {
        val d = if (direction in DIRECTION_VALUES) direction else "auto"
        return when (d) {
            "zh_en" -> Chain(listOf(LanguagePair(SRC_ZH, PIVOT)), "中文 → 英文")
            "en_zh" -> Chain(listOf(LanguagePair(PIVOT, SRC_ZH)), "英文 → 中文")
            "auto" ->
                if (sourceIsChinese) {
                    Chain(listOf(LanguagePair(SRC_ZH, PIVOT)), "中文 → 英文")
                } else {
                    Chain(listOf(LanguagePair(PIVOT, SRC_ZH)), "英文 → 中文")
                }
            else -> {
                val target = d.removePrefix("zh_")
                Chain(
                    listOf(LanguagePair(SRC_ZH, PIVOT), LanguagePair(PIVOT, target)),
                    "中文 → ${TARGET_LABELS[target] ?: target}（经英文中转）",
                )
            }
        }
    }

    /**
     * 设置页显示/下载当前方向需要的语向包。
     * auto 方向会根据实际输入内容动态选 zh→en 或 en→zh，因此两个方向都要准备，
     * 否则「选中英文想译中文」时 en→zh 包缺失，翻译直接返回 null（看似没反应）。
     */
    fun pairsFor(direction: String): List<LanguagePair> =
        if (direction == "auto") {
            listOf(LanguagePair(SRC_ZH, PIVOT), LanguagePair(PIVOT, SRC_ZH))
        } else {
            chain(direction, true).pairs
        }

    fun isChinese(text: String): Boolean {
        if (text.isEmpty()) return true
        var cjk = 0
        for (c in text) {
            if (c in '\u4e00'..'\u9fff' || c in '\u3400'..'\u4dbf') cjk++
        }
        return cjk * 3 >= text.length
    }

    private suspend fun obtain(context: Context): Foxlet {
        client?.let { return it }
        return clientMutex.withLock {
            client ?: Foxlet.create(context.applicationContext) {
                translation { threading = Threading.Fixed(2) }
            }.also { client = it }
        }
    }

    /** 已就绪的本地语言包；未安装或校验失败返回 null。 */
    suspend fun installed(context: Context, pair: LanguagePair): InstalledModel? =
        runCatching { obtain(context).models.findUsable(pair) }
            .onFailure { Timber.w(it, "foxlet findUsable failed") }
            .getOrNull()

    /** 下载 / 校验语言包；失败返回 null（调用方提示用户检查网络）。 */
    suspend fun prepare(context: Context, pair: LanguagePair): InstalledModel? =
        runCatching { obtain(context).models.prepare(pair) }
            .onFailure { Timber.w(it, "foxlet prepare failed") }
            .getOrNull()

    suspend fun delete(context: Context, pair: LanguagePair): Boolean =
        runCatching {
            obtain(context).models.deleteAll(pair)
            true
        }.onFailure { Timber.w(it, "foxlet deleteAll failed") }.getOrDefault(false)

    // ---- 本地导入（ExternalModel）支持 ----
    // 与 Foxlet 自动下载目录（ModelsConfig.directory）完全分离：导入的模型放进
    // files/foxlet-import/<from>-<to>/，翻译时用 ModelFiles.fromDirectory() 构造
    // ExternalModel 直接交给 translator，绕开 Foxlet 的 identity / sha256 校验体系，
    // 这样用户手动下载的任意版本（含第三方来源）都能被接受，只要文件齐整。

    /** 本地 ZIP 导入的模型根目录。 */
    fun importRoot(context: Context): File = File(context.filesDir, "foxlet-import")

    /** 某语向的本地导入目录。 */
    fun importDir(context: Context, pair: LanguagePair): File =
        File(importRoot(context), "${pair.source}-${pair.target}")

    @Volatile
    private var externalCache: Map<LanguagePair, ExternalModel> = emptyMap()

    /** 语向文件名编码：en→zh-Hans => enzh，zh-Hans→en => zhen，en→ja => enja。 */
    private fun codeOf(pair: LanguagePair): String {
        fun core(lang: String) = lang.substringBefore('-').lowercase()
        return core(pair.source) + core(pair.target)
    }

    /** 本地导入的模型是否齐整可用（能构成 ModelFiles）。 */
    fun importedReady(context: Context, pair: LanguagePair): Boolean =
        runCatching { ModelFiles.fromDirectory(importDir(context, pair)) }.isSuccess

    /** 构造本地导入的外部模型；目录不齐整返回 null。 */
    private fun externalModel(context: Context, pair: LanguagePair): ExternalModel? {
        externalCache[pair]?.let { return it }
        val files =
            runCatching { ModelFiles.fromDirectory(importDir(context, pair)) }.getOrNull()
                ?: return null
        return ExternalModel(pair, files).also { externalCache = externalCache + (pair to it) }
    }

    /**
     * 各语向的模型文件下载规格（文件名 + Mozilla CDN URL）。
     * 来源：Foxlet 0.5.0 AAR 内置 models.tsv（Catalog 为 internal，宿主无法直接读取，
     * 故在此镜像 App 实际用到的 8 个语向）。URL 与自动下载走同一份规格，不会漂移。
     */
    private val MANUAL_URLS: Map<Pair<String, String>, List<Pair<String, String>>> = mapOf(
        ("zh-Hans" to "en") to
            listOf(
                "lex.50.50.zhen.s2t.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/ae5f53d2-59ec-4aad-944d-999e50d6a65c.bin",
                "model.zhen.intgemm.alphas.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/715efbde-c974-4696-981a-83c0c5f82ad5.bin",
                "vocab.zhen.spm" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/17ff5d42-6d4c-42f8-ad3c-b8042b5bafa7.spm",
            ),
        ("en" to "zh-Hans") to
            listOf(
                "lex.50.50.enzh.s2t.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/da8fccc0-31df-4665-9703-96d36606e019.bin",
                "model.enzh.intgemm.alphas.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/a7ff7d5e-e67e-406c-a34b-a7edea35b10e.bin",
                "srcvocab.enzh.spm" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/ea98c52c-58dc-45d5-af23-38f2b029d020.spm",
                "trgvocab.enzh.spm" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/bddbda68-d4d2-4317-a0a1-119caa47525e.spm",
            ),
        ("en" to "ja") to
            listOf(
                "lex.50.50.enja.s2t.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/87258444-8fac-4d3c-a175-9275e9d10ffa.bin",
                "model.enja.intgemm.alphas.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/4e19636e-4644-4072-8a05-9ef695d4a3ae.bin",
                "srcvocab.enja.spm" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/cdea5422-fe0d-4941-a653-ca090423e8f8.spm",
                "trgvocab.enja.spm" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/5c1a663f-5736-4100-b681-c6737fe79cb5.spm",
            ),
        ("en" to "ko") to
            listOf(
                "lex.50.50.enko.s2t.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/85738400-bea4-4284-ba4c-e47e465f5331.bin",
                "model.enko.intgemm.alphas.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/29e88605-8576-4a8e-be94-a5ebb4a738f7.bin",
                "srcvocab.enko.spm" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/3d9dfbda-cd4f-445e-a69b-19e21e071385.spm",
                "trgvocab.enko.spm" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/bef3bc40-bc91-4739-981d-c82a9d22fd31.spm",
            ),
        ("en" to "fr") to
            listOf(
                "lex.50.50.enfr.s2t.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/293d1823-ff05-48c9-837b-cff8fd33f197.bin",
                "model.enfr.intgemm.alphas.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/e0d7f3ee-163a-4b0a-8e44-8b208b39477d.bin",
                "vocab.enfr.spm" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/c7c1bcf3-71f6-425a-a6ed-403bd9a0a759.spm",
            ),
        ("en" to "de") to
            listOf(
                "lex.50.50.ende.s2t.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/bc072b1a-7749-43f7-9fe0-34a6dff10c4a.bin",
                "model.ende.intgemm.alphas.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/23db71e7-b6d9-45eb-a47d-0290d7d8ef63.bin",
                "vocab.ende.spm" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/261225ea-5a52-455b-981c-7d09c6e6da3c.spm",
            ),
        ("en" to "es") to
            listOf(
                "lex.50.50.enes.s2t.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/1834a61e-0331-4c4a-bbc0-dda02afa8188.bin",
                "model.enes.intgemm.alphas.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/a4ba0e94-16de-4058-9a44-5bbbbb3c8640.bin",
                "vocab.enes.spm" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/170634fd-511a-4a28-b723-0a1025c67feb.spm",
            ),
        ("en" to "ru") to
            listOf(
                "lex.50.50.enru.s2t.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/e88cc45c-0e0b-45d3-a957-8d1ba3a9b5aa.bin",
                "model.enru.intgemm.alphas.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/db6b48bb-b563-4ea1-bbf4-b033fa9cc482.bin",
                "vocab.enru.spm" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/568807dd-9620-4c4d-a0b5-d651d64c0ab0.spm",
            ),
    )

    /** 设置页「手动下载」：当前所需各语向的下载 URL（标签 + 链接）。 */
    fun manualDownloadUrls(pairs: List<LanguagePair>): List<Pair<String, String>> =
        pairs.flatMap { pair ->
            MANUAL_URLS[pair.source to pair.target].orEmpty().map { (name, url) ->
                "${pair.source} → ${pair.target} · $name" to url
            }
        }

    /**
     * 从本地 ZIP 导入指定语向模型。SAF 读 ZIP → 拍平解压到临时目录 → 按语向 code 过滤
     * 其它语向的文件（容忍一个 ZIP 含多语向）→ ModelFiles.fromDirectory 校验 → 原子落盘。
     * 成功返回 true；任何一步失败回滚并返回 false。
     */
    suspend fun importFromZip(context: Context, uri: Uri, pair: LanguagePair): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                val dest = importDir(context, pair)
                val tmp = File(dest, ".tmp-${System.currentTimeMillis()}")
                tmp.mkdirs()
                try {
                    // 流式解压并「拍平」：只用文件名，忽略 ZIP 目录层级（用户常从文件夹压缩，
                    // 文件可能在任意子目录）。File(name).name 同时天然过滤掉 ../ 与绝对路径。
                    ZipInputStream(context.contentResolver.openInputStream(uri)).use { zis ->
                        var entry = zis.nextEntry
                        while (entry != null) {
                            val base = File(entry.name).name
                            if (base.isNotEmpty() && base != "." && !entry.isDirectory) {
                                FileOutputStream(File(tmp, base)).use { out ->
                                    val buf = ByteArray(64 * 1024)
                                    var n = zis.read(buf)
                                    while (n > 0) {
                                        out.write(buf, 0, n)
                                        n = zis.read(buf)
                                    }
                                }
                            }
                            zis.closeEntry()
                            entry = zis.nextEntry
                        }
                    }
                    // 只保留目标语向的文件；若一个都不剩（用户重命名过），不删，交给 fromDirectory 判断。
                    val code = codeOf(pair)
                    val matched = tmp.listFiles()?.filter { it.name.contains(code, ignoreCase = true) }
                    if (matched != null && matched.isNotEmpty()) {
                        (tmp.listFiles() ?: emptyArray()).filter { it !in matched }.forEach { it.delete() }
                    }
                    // 目录里能构成一套模型才继续；否则抛异常回滚。
                    ModelFiles.fromDirectory(tmp)
                    // 原子替换旧模型。
                    dest.deleteRecursively()
                    dest.mkdirs()
                    (tmp.listFiles() ?: emptyArray()).forEach { f ->
                        f.copyTo(File(dest, f.name), overwrite = true)
                    }
                    tmp.deleteRecursively()
                    externalCache = externalCache - pair
                    true
                } catch (t: Throwable) {
                    tmp.deleteRecursively()
                    false
                }
            }.getOrDefault(false)
        }

    /** 删除本地导入的模型。 */
    fun deleteImported(context: Context, pair: LanguagePair): Boolean =
        runCatching {
            val d = importDir(context, pair)
            val ok = d.deleteRecursively()
            externalCache = externalCache - pair
            ok
        }.getOrDefault(false)

    /**
     * 翻译整句。任一语言包缺失时返回 null，由调用方按原文上屏并提示先下载，
     * 绝不让翻译失败吃掉用户的识别结果。
     */
    suspend fun translate(context: Context, text: String, direction: String): String? =
        runCatching {
            val c = chain(direction, isChinese(text))
            val f = obtain(context)
            // 优先 Foxlet 自动下载/校验过的包；缺失时回退到本地 ZIP 导入的外部模型。
            val models: List<LocalModel> =
                c.pairs.map {
                    val auto = f.models.findUsable(it)
                    if (auto != null) auto
                    else externalModel(context, it) ?: return@runCatching null
                }
            val result =
                if (models.size == 1) {
                    f.translator.translate(text, models[0])
                } else {
                    f.translator.translatePivot(text, models[0], models[1])
                }
            restoreDecimalPeriod(result).takeIf { it.isNotBlank() }
        }.onFailure { Timber.w(it, "foxlet translate failed") }.getOrNull()

    /**
     * 英译汉时 Foxlet/Marian 会把小数、版本号里的半角句点也归一化成中文句号
     * （"1.5" → "1。5"、"2.0.1" → "2。0。1"）。中文里数字与数字之间不会出现句号，
     * 因此只还原「数字。数字」这一处为半角句点；句子正常收尾的中文句号保持不动。
     * 放在翻译出口做，语音翻译与选中文本翻译两条链路同时受益。
     */
    private val DECIMAL_PERIOD = Regex("(?<=\\d)。(?=\\d)")

    private fun restoreDecimalPeriod(text: String): String =
        DECIMAL_PERIOD.replace(text, ".")

    suspend fun shutdown() {
        clientMutex.withLock {
            client?.let { runCatching { it.shutdown() } }
            client = null
        }
        externalCache = emptyMap()
    }
}
