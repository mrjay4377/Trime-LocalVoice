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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

object OfflineTranslator {
    private const val SRC_ZH = "zh-Hans"
    private const val PIVOT = "en"

    /**
     * 自建翻译语言包（整包 ZIP）托管地址：CNB 国内直连优先，GitHub 兜底。
     * 与语音模型共用下载策略（测速选源、断点续传、失败回退），但使用独立 release。
     */
    private const val PACK_CNB_BASE =
        "https://cnb.cool/trime-models/trime/-/releases/download/translation-models/"
    private const val PACK_GITHUB_BASE =
        "https://github.com/mrjay4377/Trime-LocalVoice/releases/download/translation-models/"
    private val PACK_MIRROR_PREFIXES = listOf(
        "",
        "",
        "https://ghproxy.net/",
        "https://ghfast.top/",
        "https://fastgit.cc/",
    )

    private val LANG_LABELS = mapOf(
        "ja" to "日语",
        "ko" to "韩语",
        "fr" to "法语",
        "de" to "德语",
        "es" to "西班牙语",
        "ru" to "俄语",
        "it" to "意大利语",
        "pt" to "葡萄牙语",
        "ar" to "阿拉伯语",
        "th" to "泰语",
        "vi" to "越南语",
        "nl" to "荷兰语",
        "tr" to "土耳其语",
        "pl" to "波兰语",
    )

    private fun zhTo(code: String): Pair<String, Pair<String, List<LanguagePair>>> =
        "zh_$code" to (
            "中文 → ${LANG_LABELS[code] ?: code}（经英文 · 需 2 包）" to
                listOf(LanguagePair(SRC_ZH, PIVOT), LanguagePair(PIVOT, code))
            )

    private fun toZh(code: String): Pair<String, Pair<String, List<LanguagePair>>> =
        "${code}_zh" to (
            "${LANG_LABELS[code] ?: code} → 中文（经英文 · 需 2 包）" to
                listOf(LanguagePair(code, PIVOT), LanguagePair(PIVOT, SRC_ZH))
            )

    private fun toEn(code: String): Pair<String, Pair<String, List<LanguagePair>>> =
        "${code}_en" to (
            "${LANG_LABELS[code] ?: code} → 英文" to
                listOf(LanguagePair(code, PIVOT))
            )

    private fun pivotPair(
        src: String,
        tgt: String,
    ): Pair<String, Pair<String, List<LanguagePair>>> =
        "${src}_$tgt" to (
            "${LANG_LABELS[src] ?: src} → ${LANG_LABELS[tgt] ?: tgt}（经英文 · 需 2 包）" to
                listOf(LanguagePair(src, PIVOT), LanguagePair(PIVOT, tgt))
            )

    /** 全部可选方向（auto 另算）：每项为 显示标签 → 所需语向链。 */
    private val DIRECTIONS: LinkedHashMap<String, Pair<String, List<LanguagePair>>> = linkedMapOf(
        "zh_en" to ("中文 → 英文" to listOf(LanguagePair(SRC_ZH, PIVOT))),
        "en_zh" to ("英文 → 中文" to listOf(LanguagePair(PIVOT, SRC_ZH))),
        // 中文 → 各语种（经英文中转）
        zhTo("ja"),
        zhTo("ko"),
        zhTo("fr"),
        zhTo("de"),
        zhTo("es"),
        zhTo("ru"),
        zhTo("it"),
        zhTo("pt"),
        zhTo("ar"),
        zhTo("th"),
        zhTo("vi"),
        zhTo("nl"),
        zhTo("tr"),
        zhTo("pl"),
        // 中日韩互通（经英文中转）
        toZh("ja"),
        toZh("ko"),
        pivotPair("ja", "ko"),
        pivotPair("ko", "ja"),
        // 各语种 → 英文
        toEn("ja"),
        toEn("ko"),
        toEn("fr"),
        toEn("de"),
        toEn("es"),
        toEn("ru"),
    )

    val DIRECTION_VALUES: Array<String> = arrayOf("auto") + DIRECTIONS.keys
    val DIRECTION_LABELS: Array<String> = arrayOf("自动（中文 ⇄ 英文）") + DIRECTIONS.values.map { it.first }

    /** Foxlet 每个进程只允许一个活动客户端；输入法服务内统一复用。 */
    @Volatile
    private var client: Foxlet? = null
    private val clientMutex = Mutex()

    // ---- 驻留生命周期（与语音 Sherpa 引擎同一套档位语义）----
    // -1 常驻；-2 跟随键盘（键盘弹出预热 / 收起延迟卸载）；0 用完即卸；>0 空闲 N 分钟后卸载。
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var unloadJob: Job? = null

    /** 当前方向所需语向，用于预热时把所有包加载进内存。 */
    private fun activePairs(context: Context): List<LanguagePair> {
        val direction =
            if (LocalVoiceSettings.isTextTranslateEnabled(context)) {
                LocalVoiceSettings.textTranslateDirection(context)
            } else {
                LocalVoiceSettings.translateDirection(context)
            }
        return pairsFor(direction)
    }

    /** 键盘弹出 / 设置变更后的后台预热：创建客户端并把当前方向的语言包加载进内存。 */
    fun prewarm(context: Context) {
        if (!isAvailable()) return
        if (!LocalVoiceSettings.isTranslateEnabled(context) &&
            !LocalVoiceSettings.isTextTranslateEnabled(context)
        ) return
        scope.launch {
            runCatching {
                cancelScheduledUnload()
                val f = obtain(context)
                // findUsable 会让 Foxlet 校验并把模型句柄驻留；任一方向都会预热。
                activePairs(context.applicationContext).forEach { pair -> f.models.findUsable(pair) }
            }.onFailure { Timber.w(it, "foxlet prewarm failed") }
        }
    }

    /** 每次翻译使用后调度卸载；必须与 [prewarm] / [onKeyboardShown] 的取消配合。 */
    private fun scheduleUnloadByPolicy(context: Context) {
        val minutes = LocalVoiceSettings.translateKeepAliveMinutes(context)
        cancelScheduledUnload()
        when {
            // 跟随键盘：卸载只由键盘隐藏事件驱动，这里不安排。
            minutes == LocalVoiceSettings.MODE_FOLLOW_KEYBOARD || minutes == -1 -> Unit
            // 用完即卸：立即释放（翻译结果已返回，不影响本次调用）。
            minutes == 0 -> scope.launch { shutdown() }
            // 空闲 N 分钟：从本次使用重新计时。
            minutes > 0 -> {
                val job =
                    scope.launch {
                        delay(minutes.toLong() * 60_000L)
                        shutdown()
                    }
                unloadJob = job
            }
        }
    }

    /** 取消待执行的空闲卸载（键盘弹出 / 再次使用 / 切换策略）。 */
    fun cancelScheduledUnload() {
        unloadJob?.cancel()
        unloadJob = null
    }

    /** 键盘隐藏：仅「跟随键盘」档安排延迟卸载，复用语音的关闭延迟值。 */
    fun onKeyboardHidden(context: Context) {
        if (LocalVoiceSettings.translateKeepAliveMinutes(context) != LocalVoiceSettings.MODE_FOLLOW_KEYBOARD) return
        if (!LocalVoiceSettings.isTranslateEnabled(context) &&
            !LocalVoiceSettings.isTextTranslateEnabled(context)
        ) return
        cancelScheduledUnload()
        val delayMs = LocalVoiceSettings.unloadDelayMinutes(context).toLong() * 60_000L
        unloadJob =
            scope.launch {
                delay(delayMs)
                shutdown()
            }
    }

    /** 键盘弹出：取消待卸载并预热（跟随键盘档）。 */
    fun onKeyboardShown(context: Context) {
        if (LocalVoiceSettings.translateKeepAliveMinutes(context) != LocalVoiceSettings.MODE_FOLLOW_KEYBOARD) return
        prewarm(context)
    }

    /** 设置页切换驻留档位后立即收敛：取消计时、释放客户端，并按新档位重新预热。 */
    fun onPolicyChanged(context: Context) {
        cancelScheduledUnload()
        val ctx = context.applicationContext
        scope.launch {
            shutdown()
            val mode = LocalVoiceSettings.translateKeepAliveMinutes(ctx)
            // 常驻 / 跟随键盘：设置页返回时键盘往往已弹着，不会再触发键盘事件，主动补预热。
            if (mode == -1 || mode == LocalVoiceSettings.MODE_FOLLOW_KEYBOARD) prewarm(ctx)
        }
    }

    fun isAvailable(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            runCatching { Class.forName("io.github.yinvoker.foxlet.Foxlet") }.isSuccess

    data class Chain(val pairs: List<LanguagePair>, val label: String)

    /** 按方向取模型链：英文为中转枢纽，非英语互译走两跳。 */
    fun chain(direction: String, sourceIsChinese: Boolean): Chain {
        if (direction == "auto") {
            return if (sourceIsChinese) {
                Chain(listOf(LanguagePair(SRC_ZH, PIVOT)), "中文 → 英文")
            } else {
                Chain(listOf(LanguagePair(PIVOT, SRC_ZH)), "英文 → 中文")
            }
        }
        val spec = DIRECTIONS[direction] ?: DIRECTIONS["zh_en"]!!
        return Chain(spec.second, spec.first)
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
                // 自动下载模型统一落到 models/foxlet（与老 noBackupFilesDir/translation-models 隔离）。
                models { directory = modelRoot(context.applicationContext) }
                translation { threading = Threading.Fixed(2) }
            }.also { client = it }
        }
    }

    /** 已就绪的本地语言包；未安装或校验失败返回 null。 */
    suspend fun installed(context: Context, pair: LanguagePair): InstalledModel? =
        runCatching { obtain(context).models.findUsable(pair) }
            .onFailure { Timber.w(it, "foxlet findUsable failed") }
            .getOrNull()

    /**
     * 统一的「该语向是否可用」判定：Foxlet 自动下载包或本地 ZIP 导入包任一齐整即可。
     * 翻译链路 [translate] 正是按这个顺序回退，所以状态提示与诊断必须用同一口径，
     * 否则会出现「设置里已导入、翻译却提示缺包」。
     */
    suspend fun ready(context: Context, pair: LanguagePair): Boolean =
        installed(context, pair) != null || importedReady(context, pair)

    /** 语种代码转中文名，供缺包提示、诊断报告与设置页统一使用。 */
    fun langLabel(code: String): String =
        when {
            code.startsWith("zh") -> "中文"
            code == "en" -> "英文"
            else -> LANG_LABELS[code] ?: code
        }

    fun pairLabel(pair: LanguagePair): String = "${langLabel(pair.source)} → ${langLabel(pair.target)}"

    /** 单个语向包的精确状态；需在 Dispatchers.IO 调用。 */
    enum class PairState { AUTO_READY, IMPORTED_READY, MISPLACED, MISSING }

    suspend fun pairState(context: Context, pair: LanguagePair): PairState =
        when {
            installed(context, pair) != null -> PairState.AUTO_READY
            importedReady(context, pair) -> PairState.IMPORTED_READY
            findLooseImported(context, pair) != null -> PairState.MISPLACED
            else -> PairState.MISSING
        }

    /** Foxlet 内置源下载 / 校验语言包；失败返回 null（作为自建 ZIP 失败后的兜底）。 */
    private suspend fun prepareOfficial(context: Context, pair: LanguagePair): InstalledModel? {
        if (!StrictOfflineGuard.ensureAllowed(context)) return null
        return runCatching { obtain(context).models.prepare(pair) }
            .onFailure { Timber.w(it, "foxlet prepare failed") }
            .getOrNull()
    }

    /** 兼容旧调用：仍走 Foxlet 内置源。设置页已改用 [ensurePack]。 */
    suspend fun prepare(context: Context, pair: LanguagePair): InstalledModel? = prepareOfficial(context, pair)

    /** 语向对应的整包 ZIP 名，与上传 CNB/GitHub 的命名一致。 */
    fun packZipName(pair: LanguagePair): String = "foxlet-${codeOf(pair)}.zip"

    /**
     * 与语音「下载源」完全一致的档位映射：自动 = CNB + GitHub 并发测速；
     * 官方 = GitHub；镜像 1-3 = GitHub 前缀镜像。
     */
    fun packUrls(pair: LanguagePair, sourceIndex: Int): List<String> {
        val name = packZipName(pair)
        val github = PACK_GITHUB_BASE + name
        return when (sourceIndex) {
            0 -> listOf(PACK_CNB_BASE + name, github)
            1 -> listOf(github)
            in PACK_MIRROR_PREFIXES.indices -> listOf(PACK_MIRROR_PREFIXES[sourceIndex] + github)
            else -> listOf(PACK_CNB_BASE + name, github)
        }
    }

    /** 设置页「手动下载」展示的整包链接：国内直连放前面，GitHub 兜底。 */
    fun manualPackUrls(pairs: List<LanguagePair>): List<Pair<String, String>> =
        pairs.flatMap { pair ->
            listOf(
                "${pair.source} → ${pair.target} · 整包 ZIP（CNB 国内直连）" to
                    (PACK_CNB_BASE + packZipName(pair)),
                "${pair.source} → ${pair.target} · 整包 ZIP（GitHub）" to
                    (PACK_GITHUB_BASE + packZipName(pair)),
            )
        }

    /**
     * 下载整包 ZIP 并安装为本地导入模型；已安装时直接返回 true。
     * 下载走 ModelInstaller 的双源测速/断点续传；自建包不可用时回退 Foxlet 内置源。
     */
    suspend fun ensurePack(
        context: Context,
        pair: LanguagePair,
        sourceIndex: Int,
        isActive: () -> Boolean = { true },
        onStage: suspend (phase: String, percent: Int, note: String) -> Unit = { _, _, _ -> },
    ): Boolean =
        withContext(Dispatchers.IO) {
            if (installed(context, pair) != null || importedReady(context, pair)) return@withContext true
            val app = context.applicationContext
            // 严格离线：下载与内置源回退都必须止步，不能绕过守卫去连 Mozilla CDN。
            if (!StrictOfflineGuard.ensureAllowed(app)) return@withContext false
            val name = packZipName(pair)
            val zip = File(ModelInstaller.packCacheRoot(app), name)
            val meta = File(zip.path + ".url")
            var ok = false
            var aborted = false
            runCatching {
                ModelInstaller.downloadWithFallback(
                    context = app,
                    urls = packUrls(pair, sourceIndex),
                    dest = zip,
                    resumeMeta = meta,
                    isActive = isActive,
                    onStage = onStage,
                    requiredBytes = 60L * 1024 * 1024,
                )
                onStage(ModelInstaller.PHASE_EXTRACT, 0, "正在解压 $name")
                ok = installPackZip(app, zip, pair)
            }.onFailure {
                if (it is StrictOfflineException || it is CancellationException) {
                    aborted = true
                } else {
                    Timber.w(it, "translation pack install failed: $name")
                }
            }
            zip.delete()
            meta.delete()
            if (aborted) return@withContext false
            if (ok) {
                true
            } else {
                Timber.i("translation pack unavailable, fallback to foxlet catalog: $name")
                prepareOfficial(app, pair) != null
            }
        }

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

    /**
     * Foxlet 自动下载模型的统一根目录：`models/foxlet`。
     * create 时通过 ModelsConfig.directory 显式指定，不再走 Foxlet 默认的
     * noBackupFilesDir/translation-models。设置页「模型存放位置」也展示此目录。
     */
    fun modelRoot(context: Context): File =
        ModelStorageRoots.resolve(context, "foxlet") {
            File(context.applicationContext.noBackupFilesDir, "translation-models")
        }

    /** 本地 ZIP 导入的模型根目录：`models/foxlet-import`，与自动下载分开，避免互相污染。 */
    fun importRoot(context: Context): File =
        ModelStorageRoots.resolve(context, "foxlet-import") { File(context.filesDir, "foxlet-import") }

    /** 兼容旧调用名：自动下载目录（设置页展示用）。 */
    fun autoDownloadRoot(context: Context): File = modelRoot(context)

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

    /** 本地导入的模型是否齐整可用（能构成 ModelFiles）。只看规范子目录——翻译真正读取的位置。 */
    fun importedReady(context: Context, pair: LanguagePair): Boolean =
        runCatching { ModelFiles.fromDirectory(importDir(context, pair)) }.isSuccess

    /**
     * 在导入根目录（含根目录本身、历史遗留 filesDir/foxlet-import，深度 ≤3）里递归寻找
     * 该语向的完整模型集。用于诊断「磁盘明明有文件、规范子目录却为空」的错位/手放情况——
     * 例如把 ZIP 直接解压进 models/foxlet-import 根目录（没有 <from>-<to> 子目录）。
     * 只读，不改动文件；找到即返回所在目录，找不到返回 null。
     */
    fun findLooseImported(context: Context, pair: LanguagePair): File? {
        val code = codeOf(pair)
        val canonical = importDir(context, pair)
        val roots = buildList {
            add(importRoot(context))
            runCatching { File(context.filesDir, "foxlet-import") }.getOrNull()?.let { add(it) }
        }
        for (root in roots) {
            if (!root.isDirectory) continue
            for (dir in walkDirs(root, 3).sortedBy { it.path.length }) {
                if (dir.absolutePath == canonical.absolutePath) continue
                if (hasCompleteModelSet(dir, code)) return dir
            }
        }
        return null
    }

    /** 递归收集目录及其子目录（深度限制），按路径长度升序（浅目录优先）。 */
    private fun walkDirs(dir: File, maxDepth: Int): List<File> = buildList {
        add(dir)
        if (maxDepth <= 0) return@buildList
        (dir.listFiles() ?: emptyArray()).filter { it.isDirectory }.forEach { child ->
            addAll(walkDirs(child, maxDepth - 1))
        }
    }

    /**
     * 把错位的模型集搬进规范子目录 `<from>-<to>/`，让导入模型立即可用。
     * 只复制属于该语向的文件（model/lex/vocab），避免把根目录里其它语向的文件也一起搬走。
     * 成功返回 true。
     */
    fun adoptImported(context: Context, pair: LanguagePair): Boolean {
        val found = findLooseImported(context, pair) ?: return false
        val canonical = importDir(context, pair)
        val parent = canonical.parentFile ?: return false
        if (!parent.isDirectory && !parent.mkdirs()) return false
        val code = codeOf(pair)
        val tmp = File(parent, ".tmp-${canonical.name}-${System.currentTimeMillis()}")
        return try {
            tmp.mkdirs()
            var copied = 0
            modelFilesIn(found, code).forEach { f ->
                f.copyTo(File(tmp, f.name), overwrite = true)
                copied++
            }
            if (copied == 0) return false
            ModelFiles.fromDirectory(tmp) // 校验齐整
            val previous = File(parent, ".${canonical.name}.previous")
            previous.deleteRecursively()
            if (canonical.exists() && !canonical.renameTo(previous)) return false
            if (!tmp.renameTo(canonical)) {
                if (previous.exists()) previous.renameTo(canonical)
                return false
            }
            previous.deleteRecursively()
            externalCache = externalCache - pair
            // 规范位置已齐整，清掉原处的副本，避免「已就绪」却仍占着两份空间。
            modelFilesIn(found, code).forEach { f ->
                if (File(canonical, f.name).isFile) f.delete()
            }
            Timber.i("adopt imported %s-%s from %s", pair.source, pair.target, found.absolutePath)
            true
        } catch (t: Throwable) {
            Timber.w(t, "adopt imported failed: %s-%s", pair.source, pair.target)
            false
        } finally {
            tmp.deleteRecursively()
        }
    }

    /** 目录里属于某语向的模型文件（model/lex/vocab 三类），按文件名里是否含该语向 code 匹配。 */
    private fun modelFilesIn(dir: File, code: String): List<File> =
        (dir.listFiles() ?: emptyArray()).filter { f ->
            val n = f.name
            val isModelBin = (n.startsWith("model.") || n.startsWith("lex.")) && n.endsWith(".bin")
            val isVocab = n.contains("vocab") && n.endsWith(".spm")
            (isModelBin || isVocab) && n.contains(code, ignoreCase = true)
        }

    /** 目录是否含该语向完整的模型文件集（model + lex + 非 trg 的 vocab）。 */
    private fun hasCompleteModelSet(dir: File, code: String): Boolean {
        val files = modelFilesIn(dir, code)
        if (files.isEmpty()) return false
        return files.any { it.name.startsWith("model.") } &&
            files.any { it.name.startsWith("lex.") } &&
            files.any { it.name.contains("vocab") && !it.name.startsWith("trg") }
    }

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
        ("ja" to "en") to
            listOf(
                "lex.50.50.jaen.s2t.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/4e6b3270-8a2f-491d-b717-f99749328622.bin",
                "model.jaen.intgemm.alphas.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/2b066368-11b5-4cee-92e8-e6156b334f80.bin",
                "vocab.jaen.spm" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/6f4898e3-ebaa-4a79-a1af-93a4f65b96fa.spm",
            ),
        ("ko" to "en") to
            listOf(
                "lex.50.50.koen.s2t.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/66a51334-41dd-4f08-bd22-6016035d6904.bin",
                "model.koen.intgemm.alphas.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/bf6d1f85-351f-4934-934d-8a7b0d118270.bin",
                "vocab.koen.spm" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/409950da-3a7f-4a0a-bd3e-9f655d7150eb.spm",
            ),
        ("fr" to "en") to
            listOf(
                "lex.50.50.fren.s2t.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/c4d99496-81bf-480f-b0bb-3aebacdcbe8e.bin",
                "model.fren.intgemm.alphas.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/8ef78b1c-df6c-49fc-8cae-cf8c0c2a6630.bin",
                "vocab.fren.spm" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/11ecb9da-60dd-4b39-aa12-27883099294b.spm",
            ),
        ("de" to "en") to
            listOf(
                "lex.50.50.deen.s2t.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/d0e4efcb-6145-43db-a69e-568904cc2925.bin",
                "model.deen.intgemm.alphas.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/f44b1b1b-9df6-4ece-971e-0e5ce96fae54.bin",
                "vocab.deen.spm" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/8ad4d93e-21e6-4862-81d5-c1c3a7d0767b.spm",
            ),
        ("es" to "en") to
            listOf(
                "lex.50.50.esen.s2t.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/a55a9cf2-8a8c-4942-a528-91e93d081746.bin",
                "model.esen.intgemm.alphas.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/d7256ea9-7731-4f15-866c-62998eef93b9.bin",
                "vocab.esen.spm" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/8695cc3d-7897-4c29-808b-bc983a93d1cd.spm",
            ),
        ("ru" to "en") to
            listOf(
                "lex.50.50.ruen.s2t.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/20260901210100--fd808a7b-0081-427d-83a5-7043bdd97a87--215ca362-0436-495d-b89d-542187b696cb.bin",
                "model.ruen.intgemm.alphas.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/20260901210056--9781ee2a-d15e-4fe8-893d-687193373fff--37b65106-c6cd-4ed2-a28e-3acd72725429.bin",
                "vocab.ruen.spm" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/20260901210058--222363ca-4a98-48a9-9162-65acdffc2572--ba370dc8-709d-42cd-b68c-83b912bd3e38.spm",
            ),
        ("en" to "it") to
            listOf(
                "lex.50.50.enit.s2t.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/3730ff60-2291-4c87-888d-2dc4593b20db.bin",
                "model.enit.intgemm.alphas.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/29ae0d70-5e37-49e8-8da6-3e2c58da61d1.bin",
                "vocab.enit.spm" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/d9d5ffa9-b919-4491-9ab6-3dec34459768.spm",
            ),
        ("en" to "pt") to
            listOf(
                "lex.50.50.enpt.s2t.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/c4192576-e76a-4edc-9346-1f90af10f6ae.bin",
                "model.enpt.intgemm.alphas.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/357d1004-e004-4f93-bbb5-b6b90641e9b4.bin",
                "vocab.enpt.spm" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/e5688e52-a5c1-458b-9dbb-459fdcec0b7d.spm",
            ),
        ("en" to "ar") to
            listOf(
                "lex.50.50.enar.s2t.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/d821aec4-485b-4747-b643-6e63cda5117d.bin",
                "model.enar.intgemm.alphas.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/e282aa49-a77e-466e-b1b7-f98f34a9ea58.bin",
                "vocab.enar.spm" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/793d9667-7929-4375-855d-96bbed2f113d.spm",
            ),
        ("en" to "th") to
            listOf(
                "lex.50.50.enth.s2t.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/20260522192813--1deee5a6-eaef-4499-9443-20093491c48e--6300f5fe-62db-4288-8c14-7f1cee1b6a97.bin",
                "model.enth.intgemm.alphas.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/20260522192810--5cccab3e-c1fb-4de9-b2a1-607dc2280cb2--f3cb18dc-47f6-4ad8-bede-9319e0e6c88c.bin",
                "vocab.enth.spm" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/20260522192803--a787bf34-c470-405e-a69c-83fa1f38afe4--bf006223-e68d-4785-b86a-040edbb6a6a4.spm",
            ),
        ("en" to "vi") to
            listOf(
                "lex.50.50.envi.s2t.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/20260522192836--32f34bd8-c481-4c26-aad9-eeddaac9cd79--cd40019d-37ce-4a14-8f11-ccddc804e7a2.bin",
                "model.envi.intgemm.alphas.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/20260522192834--e5c737d0-a39d-4bb8-8832-2bcc5ef45e5c--991fc4d6-87c3-476d-b879-ddeff0b6cae0.bin",
                "vocab.envi.spm" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/20260522192839--8cf85580-732e-484a-8b75-7417bbef3c69--a5f5c4c0-3c8f-452d-ba95-68948247d1a4.spm",
            ),
        ("en" to "nl") to
            listOf(
                "lex.50.50.ennl.s2t.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/c1f02d64-5e29-4181-b85a-0f70a9ac1c70.bin",
                "model.ennl.intgemm.alphas.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/f0f9326d-b77a-4c9f-92ac-2c9bc62e16bc.bin",
                "vocab.ennl.spm" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/aea15ce7-3431-4186-b922-29b3f5d687ee.spm",
            ),
        ("en" to "tr") to
            listOf(
                "lex.50.50.entr.s2t.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/ed96fb89-d560-415b-9391-e5dc8edd13fa.bin",
                "model.entr.intgemm.alphas.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/f48948a5-06b1-465b-a0dc-ea1a1a52323d.bin",
                "vocab.entr.spm" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/462a6fc1-0f2d-4b61-ae3f-147bd9f9d588.spm",
            ),
        ("en" to "pl") to
            listOf(
                "lex.50.50.enpl.s2t.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/12451e17-4901-4327-b78d-903e9ff7529d.bin",
                "model.enpl.intgemm.alphas.bin" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/640bd7ef-a977-417f-903c-00b5217cb7de.bin",
                "vocab.enpl.spm" to "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/dd8a3019-bd2f-405e-b95d-0cce7a29be2d.spm",
            ),
    )

    /** 全部可下载的语向包（设置页「全部语言包」入口使用）。 */
    fun allPairs(): List<LanguagePair> = CODE_PAIRS.values.distinct()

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
     */
    suspend fun importFromZip(context: Context, uri: Uri, pair: LanguagePair): Boolean =
        withContext(Dispatchers.IO) {
            val stream = context.contentResolver.openInputStream(uri) ?: return@withContext false
            stream.use { installPackStream(context, it, pair) }
        }

    /** ZIP 内模型文件名里的语向 code 与 LanguagePair 的对应（与 [MANUAL_URLS] 一致）。 */
    private val CODE_PAIRS: Map<String, LanguagePair> = mapOf(
        "zhen" to LanguagePair(SRC_ZH, PIVOT),
        "enzh" to LanguagePair(PIVOT, SRC_ZH),
        "enja" to LanguagePair(PIVOT, "ja"),
        "enko" to LanguagePair(PIVOT, "ko"),
        "enfr" to LanguagePair(PIVOT, "fr"),
        "ende" to LanguagePair(PIVOT, "de"),
        "enes" to LanguagePair(PIVOT, "es"),
        "enru" to LanguagePair(PIVOT, "ru"),
        "jaen" to LanguagePair("ja", PIVOT),
        "koen" to LanguagePair("ko", PIVOT),
        "fren" to LanguagePair("fr", PIVOT),
        "deen" to LanguagePair("de", PIVOT),
        "esen" to LanguagePair("es", PIVOT),
        "ruen" to LanguagePair("ru", PIVOT),
        "enit" to LanguagePair(PIVOT, "it"),
        "enpt" to LanguagePair(PIVOT, "pt"),
        "enar" to LanguagePair(PIVOT, "ar"),
        "enth" to LanguagePair(PIVOT, "th"),
        "envi" to LanguagePair(PIVOT, "vi"),
        "ennl" to LanguagePair(PIVOT, "nl"),
        "entr" to LanguagePair(PIVOT, "tr"),
        "enpl" to LanguagePair(PIVOT, "pl"),
    )

    private val MODEL_CODE = Regex("(?:model|lex|srcvocab|vocab)\\.[A-Za-z0-9.]*?([a-z]{4})[A-Za-z0-9.]*\\.(?:bin|spm)", RegexOption.IGNORE_CASE)

    /** 从 ZIP 条目名里识别语向，识别不出返回 null。 */
    private fun detectPairFromNames(names: List<String>): LanguagePair? {
        for (name in names) {
            val m = MODEL_CODE.find(name) ?: continue
            CODE_PAIRS[m.groupValues[1].lowercase()]?.let { return it }
        }
        return null
    }

    /**
     * 自动识别本地 ZIP 的语向并导入；识别失败返回 null（由调用方让用户手选语向）。
     * 只遍历 ZIP 目录项，不解压，速度很快。
     */
    suspend fun detectPairFromZip(context: Context, uri: Uri): LanguagePair? =
        withContext(Dispatchers.IO) {
            runCatching {
                val stream = context.contentResolver.openInputStream(uri) ?: return@withContext null
                stream.use { input ->
                    ZipInputStream(input).use { zis ->
                        val names = mutableListOf<String>()
                        var entry = zis.nextEntry
                        while (entry != null && names.size < 64) {
                            names += File(entry.name).name
                            zis.closeEntry()
                            entry = zis.nextEntry
                        }
                        detectPairFromNames(names)
                    }
                }
            }.onFailure { Timber.w(it, "detect translation zip pair failed") }.getOrNull()
        }

    /** 下载缓存里的整包 ZIP 走同一套解压/校验/发布逻辑。 */
    private fun installPackZip(context: Context, zip: File, pair: LanguagePair): Boolean =
        zip.inputStream().buffered().use { installPackStream(context, it, pair) }

    /**
     * 解压任意 ZIP 流并安装到 [pair]。临时目录是 dest 的兄弟目录——放在 dest 内部会在
     * 原子替换时被 deleteRecursively() 一起删掉，这是旧导入偶发「成功但目录为空」的根因。
     */
    private fun installPackStream(context: Context, stream: InputStream, pair: LanguagePair): Boolean {
        val dest = importDir(context, pair)
        val parent = dest.parentFile ?: return false
        if (!parent.isDirectory && !parent.mkdirs()) return false
        val tmp = File(parent, ".tmp-${dest.name}-${System.currentTimeMillis()}")
        return try {
            tmp.mkdirs()
            ZipInputStream(stream).use { zis ->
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
            // 只保留目标语向的文件；若一个都不剩（用户重命名过），交给 fromDirectory 判断。
            val code = codeOf(pair)
            val matched = tmp.listFiles()?.filter { it.name.contains(code, ignoreCase = true) }
            if (!matched.isNullOrEmpty()) {
                (tmp.listFiles() ?: emptyArray()).filter { it !in matched }.forEach { it.delete() }
            }
            ModelFiles.fromDirectory(tmp)
            val previous = File(parent, ".${dest.name}.previous")
            previous.deleteRecursively()
            if (dest.exists() && !dest.renameTo(previous)) return false
            if (!tmp.renameTo(dest)) {
                if (previous.exists()) previous.renameTo(dest)
                return false
            }
            previous.deleteRecursively()
            externalCache = externalCache - pair
            true
        } catch (t: Throwable) {
            Timber.w(t, "translation pack import failed: ${pair.source}-${pair.target}")
            false
        } finally {
            tmp.deleteRecursively()
        }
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
            // 按驻留策略重新计时；结果已算出，卸载即使立即执行也不影响本次返回。
            scheduleUnloadByPolicy(context)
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
        cancelScheduledUnload()
        clientMutex.withLock {
            client?.let { runCatching { it.shutdown() } }
            client = null
        }
        externalCache = emptyMap()
    }
}
