/*
 * 可下载的离线语音模型目录。
 * 规格（包名 / 文件大小 / SHA-256）与下载源移植自 trime-mie / BiBi-Keyboard 的
 * LocalAsrModels（Apache-2.0）；模型包托管在 BiBi-Keyboard 的 models release。
 * 这里只描述模型，不做任何联网操作；识别仍然完全在设备本地进行。
 */
package com.osfans.trime.ime.voice

data class ModelFileSpec(val name: String, val sizeBytes: Long, val sha256: String)

data class ModelVariant(
    val familyId: String,
    val key: String,
    val label: String,
    val zipName: String,
    val downloadMiB: Int,
    val files: List<ModelFileSpec>,
    /**
     * 自定义下载基址（以 / 结尾）。为空时走默认的 BiBi-Keyboard models release。
     * 用于本仓自行打包的模型包（如 X-ASR punct / Zipformer-zh，官方只发 tar.bz2，
     * 这里转成 installer 可识别的 ZIP 后托管在本仓 release）。
     */
    val baseUrl: String = "",
    /** 自定义基址全部失败时，是否回退到 BiBi-Keyboard 官方 release 的同名 ZIP。 */
    val fallbackToBibi: Boolean = false,
    /**
     * CNB 国内直连基址（以 / 结尾）：腾讯云 CNB 仓库 Release 附件，下载会 302 跳到
     * asset.cnb.cool（腾讯 CDN），国内无代理直连。用于本仓自打包的模型；为空则不启用。
     * 与 [baseUrl]（GitHub 兜底）并存：自动模式下 CNB 会参与并发测速，国内用户通常最快。
     */
    val cnbBaseUrl: String = "",
) {
    /** 设置页列表使用的复合值：家族 / 变体。 */
    val id: String get() = "$familyId/$key"

    val familyLabel: String
        get() = VoiceModels.family(familyId)?.label?.substringBefore("（") ?: familyId

    val displayName: String get() = "$familyLabel · $label"
}

object ModelCatalog {
    private const val RELEASE_BASE =
        "https://github.com/BryceWG/BiBi-Keyboard/releases/download/models/"

    /**
     * 本仓自打包模型的下载基址。官方只发 tar.bz2 的模型（X-ASR punct / Zipformer-zh）
     * 转成 installer 可识别的 ZIP 后托管于此，避免改动解压层。
     */
    private const val LOCAL_RELEASE_BASE =
        "https://github.com/mrjay4377/Trime-LocalVoice/releases/download/asr-models/"

    /**
     * CNB 国内直连基址（腾讯云 CNB 仓库 Release 附件，302 → asset.cnb.cool CDN）。
     * 实测：https://cnb.cool/trime-models/trime/-/releases/download/asr-models/<file>
     * 302 跳 asset.cnb.cool，Content-Length 与上传一致，国内直连无需任何代理。
     */
    private const val CNB_BASE =
        "https://cnb.cool/trime-models/trime/-/releases/download/asr-models/"

    /**
     * 0 = 自动（并发测速选最快，失败再按速度回退），1 = 官方，2..4 = 镜像。
     *
     * 国内网络下 GitHub 官方会 302 跳到 objects.githubusercontent.com，多数情况直接超时。
     * 自动模式不再按固定顺序尝试：下载前并发探测各源实际吞吐（各取 256KB），按速度排序后
     * 再逐个回退，避免卡在名义靠前但实际很慢的镜像上（实测 ghproxy.net 约 30KB/s，
     * ghfast.top / fastgit.cc 约 1.3–1.4MB/s）。
     * hub.gitmirror.com / github.moeyy.xyz / mirror.ghproxy.com 已实测失效，不再使用。
     */
    val SOURCES = listOf(
        "自动（测速选最快，失败再逐个回退）",
        "GitHub 官方",
        "镜像 1 · ghproxy.net",
        "镜像 2 · ghfast.top",
        "镜像 3 · fastgit.cc",
    )

    private val PREFIXES = listOf(
        "",
        "",
        "https://ghproxy.net/",
        "https://ghfast.top/",
        "https://fastgit.cc/",
    )

    /** 自动模式额外尝试的备用镜像（实测可返回 206 分片）。 */
    private val EXTRA_MIRRORS = listOf(
        "https://gh-proxy.com/",
        "https://ghproxy.cn/",
    )

    private fun spec(name: String, size: Long, sha: String) = ModelFileSpec(name, size, sha)

    private val SENSE_VOICE_TOKENS =
        spec("tokens.txt", 315_894L, "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc")

    private val QWEN_TOKENIZER = listOf(
        spec("vocab.json", 2_776_833L, "ca10d7e9fb3ed18575dd1e277a2579c16d108e32f27439684afa0e10b1440910"),
        spec("merges.txt", 1_671_853L, "8831e4f1a044471340f7c0a83d7bd71306a5b867e95fd870f74d0c5308a904d5"),
        spec("tokenizer_config.json", 12_487L, "4942d005604266809309cabc9f4e9cb89ce855d59b14681fdc0e1cc62ea26c4c"),
    )

    val VARIANTS: List<ModelVariant> = listOf(
        ModelVariant(
            familyId = "sensevoice",
            key = "small-int8",
            label = "标准版 int8（中文推荐）",
            zipName = "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17.zip",
            downloadMiB = 153,
            cnbBaseUrl = CNB_BASE,
            files = listOf(
                SENSE_VOICE_TOKENS,
                spec("model.int8.onnx", 239_233_841L, "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51"),
            ),
        ),
        ModelVariant(
            familyId = "sensevoice",
            key = "small-full",
            label = "高精度版 fp32",
            zipName = "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17.zip",
            downloadMiB = 828,
            files = listOf(
                SENSE_VOICE_TOKENS,
                spec("model.onnx", 937_617_178L, "977016bd9c79f9eb343430b5cc305e07ab64d5212dff41b0dcfa1694bee9a8cb"),
            ),
        ),
        ModelVariant(
            familyId = "qwen3_asr",
            key = "qwen3-0.6b-int8",
            label = "0.6B int8（中文准确）",
            zipName = "sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25.zip",
            downloadMiB = 806,
            files = listOf(
                spec("conv_frontend.onnx", 44_148_281L, "d22dc4423e0940e49884e903d2ea2f7e5567c14fc1aed97e4e26d6b8f208ef9e"),
                spec("encoder.int8.onnx", 182_491_662L, "60748d3e6744a57c9c91e1b17424a6c2990567e8adceb0783940c03ed98fa9d9"),
                spec("decoder.int8.onnx", 755_914_231L, "4f6885be5959ae26af3089d38ee7972c5fafbeeb1cf8d5e76eab6d8b61ca5771"),
            ) + QWEN_TOKENIZER,
        ),
        ModelVariant(
            familyId = "qwen3_asr",
            key = "qwen3-1.7b-int8",
            label = "1.7B int8（大模型，需充足内存）",
            zipName = "sherpa-onnx-qwen3-asr-1.7B-int8-2026-08-04.zip",
            downloadMiB = 1970,
            files = listOf(
                spec("conv_frontend.onnx", 48_080_441L, "3cb27a9fe94d95c938e476f2012b21aba2ec0bfceef33b0e58acd208946bafdd"),
                spec("encoder.int8.onnx", 314_222_162L, "a5deedae034ece715de8ed204378d8c77f889af3a60c2566581135e84cced7cd"),
                spec("decoder.int8.onnx", 2_037_091_087L, "41eafdf582b124c5fb050a59ca3331a6ec62db0d5ce35d456e9f999f7e6ad042"),
            ) + QWEN_TOKENIZER,
        ),
        ModelVariant(
            familyId = "funasr_nano",
            key = "nano-int8",
            label = "Nano int8（中英）",
            zipName = "sherpa-onnx-funasr-nano-int8-2025-12-30.zip",
            downloadMiB = 691,
            files = listOf(
                spec("embedding.int8.onnx", 155_584_380L, "95e61cd0c9c3b9543339a4cf973c95c116815e745ccc1e0285cbd81f76d18644"),
                spec("encoder_adaptor.int8.onnx", 237_792_748L, "f36dea2e30fbc33b5db1d7a7265cc976c5e5586c77b042d5adb1ad27c72db422"),
                spec("llm.int8.onnx", 600_356_593L, "dfbf9aa3be41bccc257587f151e15c63fbe1b549f2b517f5ccd5bdce3bf4322a"),
                spec("tokenizer.json", 11_422_654L, "aeb13307a71acd8fe81861d94ad54ab689df773318809eed3cbe794b4492dae4"),
            ),
        ),
        ModelVariant(
            familyId = "funasr_nano",
            key = "mlt-int8",
            label = "MLT Nano int8（多语种）",
            zipName = "sherpa-onnx-funasr-mlt-nano-int8-2026-03-21.zip",
            downloadMiB = 722,
            files = listOf(
                spec("embedding.int8.onnx", 155_583_106L, "2eb6f47e9119b0e92cb38caea8d41505d446c7ee829a44f91619498a6ec7594b"),
                spec("encoder_adaptor.int8.onnx", 237_792_749L, "0ccd6c75ffe07d724921fd0787389479c3ae8d84e60f55508f43d87c0f02bc85"),
                spec("llm.int8.onnx", 600_356_593L, "2e54f5d0e7a7147df785a8318d8680a582678f95fb3dfbb5b9aa2d4e55e6ff6c"),
                spec("tokenizer.json", 11_422_654L, "aeb13307a71acd8fe81861d94ad54ab689df773318809eed3cbe794b4492dae4"),
            ),
        ),
        ModelVariant(
            familyId = "parakeet",
            key = "0.6b-v2-int8",
            label = "0.6B V2 int8（英语）",
            zipName = "sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8.zip",
            downloadMiB = 451,
            files = listOf(
                spec("tokens.txt", 9_384L, "ec182b70dd42113aff6c5372c75cac58c952443eb22322f57bbd7f53977d497d"),
                spec("encoder.int8.onnx", 652_184_296L, "a32b12d17bbbc309d0686fbbcc2987b5e9b8333a7da83fa6b089f0a2acd651ab"),
                spec("decoder.int8.onnx", 7_257_753L, "b6bb64963457237b900e496ee9994b59294526439fbcc1fecf705b31a15c6b4e"),
                spec("joiner.int8.onnx", 1_739_080L, "7946164367946e7f9f29a122407c3252b680dbae9a51343eb2488d057c3c43d2"),
            ),
        ),
        ModelVariant(
            familyId = "parakeet",
            key = "0.6b-v3-int8",
            label = "0.6B V3 int8（欧洲语言）",
            zipName = "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8.zip",
            downloadMiB = 456,
            files = listOf(
                spec("tokens.txt", 93_939L, "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d"),
                spec("encoder.int8.onnx", 652_184_281L, "acfc2b4456377e15d04f0243af540b7fe7c992f8d898d751cf134c3a55fd2247"),
                spec("decoder.int8.onnx", 11_845_275L, "179e50c43d1a9de79c8a24149a2f9bac6eb5981823f2a2ed88d655b24248db4e"),
                spec("joiner.int8.onnx", 6_355_277L, "3164c13fc2821009440d20fcb5fdc78bff28b4db2f8d0f0b329101719c0948b3"),
            ),
        ),
        ModelVariant(
            familyId = "firered_asr",
            key = "ctc-int8",
            label = "FireRedASR V2 CTC int8（中英）",
            zipName = "sherpa-onnx-fire-red-asr2-ctc-zh_en-int8-2026-02-25.zip",
            downloadMiB = 496,
            files = listOf(
                spec("tokens.txt", 79_172L, "1bc613de2112d257e61a349c3e72d1b1a9cf19c33d3ca954197ad2171e5ea07b"),
                spec("model.int8.onnx", 775_861_420L, "ca3dbabd82170110cc0b343c2890866d449984bc9cd92b9a18371ff80a81bb99"),
            ),
        ),
        // TeleSpeech CTC：纯中文小模型，压缩包仅 180 MiB，是本机最省空间/内存的离线模型。
        // 文件名与解压后大小取自 release 包中央目录（实测）。上游未提供 SHA-256，
        // ModelInstaller 会按「同名 + 大小一致」降级校验，不影响安装与识别。
        ModelVariant(
            familyId = "telespeech",
            key = "ctc-int8",
            label = "TeleSpeech CTC int8（中文，体积最小）",
            zipName = "sherpa-onnx-telespeech-ctc-int8-zh-2024-06-04.zip",
            downloadMiB = 180,
            cnbBaseUrl = CNB_BASE,
            files = listOf(
                spec("tokens.txt", 66_642L, ""),
                spec("model.int8.onnx", 340_990_949L, ""),
            ),
        ),
        // 原生流式 Transducer（X-ASR 480ms chunk）。包内文件名带 -480ms 后缀，
        // 大小取自 release 包中央目录实测；上游未提供 SHA-256，按「同名 + 大小一致」校验。
        // 该包 encoder 为 fp32，故体积偏大；代价是按住语音键就能逐块出字，无需等松手。
        ModelVariant(
            familyId = VoiceModels.STREAMING_FAMILY,
            key = "480ms-zh-en",
            label = "X-ASR 480ms（中英，边说边出字）",
            zipName = "sherpa-onnx-streaming-x-asr-480ms-zh-en.zip",
            downloadMiB = 529,
            cnbBaseUrl = CNB_BASE,
            files = listOf(
                spec("tokens.txt", 58_806L, ""),
                spec("encoder-480ms.onnx", 592_968_361L, ""),
                spec("decoder-480ms.onnx", 11_309_084L, ""),
                spec("joiner-480ms.onnx", 10_260_467L, ""),
            ),
        ),
        // BiBi-Keyboard models release 里另外两套「原生流式」ZIP：Paraformer 架构，
        // 用 OnlineParaformerModelConfig 加载。包内同时有 fp32 与 int8，这里只装 int8
        // 三件套（约 230MB），下载包本身约 1GB。文件名/大小取自 ZIP 中央目录实测。
        ModelVariant(
            familyId = VoiceModels.STREAMING_PARAFORMER_FAMILY,
            key = "bilingual-zh-en",
            label = "Paraformer 中英 int8（边说边出字）",
            zipName = "sherpa-onnx-streaming-paraformer-bilingual-zh-en.zip",
            downloadMiB = 973,
            cnbBaseUrl = CNB_BASE,
            files = listOf(
                spec("tokens.txt", 75_756L, ""),
                spec("encoder.int8.onnx", 165_462_184L, ""),
                spec("decoder.int8.onnx", 71_664_561L, ""),
            ),
        ),
        ModelVariant(
            familyId = VoiceModels.STREAMING_PARAFORMER_FAMILY,
            key = "trilingual-zh-cantonese-en",
            label = "Paraformer 中粤英 int8（边说边出字）",
            zipName = "sherpa-onnx-streaming-paraformer-trilingual-zh-cantonese-en.zip",
            downloadMiB = 974,
            files = listOf(
                spec("tokens.txt", 81_289L, ""),
                spec("encoder.int8.onnx", 166_362_800L, ""),
                spec("decoder.int8.onnx", 72_062_549L, ""),
            ),
        ),
        // ===== 本仓自打包的流式模型（官方只发 tar.bz2，这里转成 ZIP 托管在本仓 release）=====
        // X-ASR 480ms 中英带标点 int8：与下方 zipformer-zh 同为 Transducer 三件套，
        // 但词表含标点 token，输出自带中英文标点；体积比旧的 480ms fp32 版小一半。
        // 逐文件 SHA-256 取自官方 HF 仓库（lorneluo/...-2026-06-05）。
        ModelVariant(
            familyId = VoiceModels.STREAMING_FAMILY,
            key = "xasr-punct-int8",
            label = "X-ASR 中英带标点 int8（边说边出字，自动标点）",
            zipName = "sherpa-onnx-x-asr-480ms-punct-int8.zip",
            downloadMiB = 148,
            baseUrl = LOCAL_RELEASE_BASE,
            cnbBaseUrl = CNB_BASE,
            files = listOf(
                spec("tokens.txt", 58_806L, ""),
                spec("encoder.int8.onnx", 155_278_641L, "908596dcc137a73b95be908ca55e88caa1b3dbbe8027c171615f4b0609c5eb1e"),
                spec("decoder.onnx", 11_309_084L, "a1cbc9eac2d5e3fb6617a218c67ad6daaa7f4e0fd225f08b2c22ab0413c8c257"),
                spec("joiner.int8.onnx", 2_581_422L, "aedb7fa697b2ab43f20499826fff7c997eea7d67db77be97769aeeeb726e63b3"),
            ),
        ),
        // 中文 Zipformer int8（2025-06-30）：XIME 当前默认模型，字级词表、纯中文、
        // 无标点输出，体积小、加载快。逐文件 SHA-256 取自官方 HF 仓库（csukuangfj）。
        ModelVariant(
            familyId = VoiceModels.STREAMING_FAMILY,
            key = "zipformer-zh-int8",
            label = "中文 Zipformer int8（体积小，边说边出字）",
            zipName = "sherpa-onnx-streaming-zipformer-zh-int8.zip",
            downloadMiB = 154,
            baseUrl = LOCAL_RELEASE_BASE,
            cnbBaseUrl = CNB_BASE,
            files = listOf(
                spec("tokens.txt", 20_628L, ""),
                spec("encoder.int8.onnx", 161_141_793L, "5ac51e27981bb4dab01bb9be4958453ba50c3b61c063ddda0eab23fd3671aa4f"),
                spec("decoder.onnx", 5_165_083L, "06522ad63cec0fdf6809f4e1db9bb4f7d710c34582e3b35db62ac60eccafac7e"),
                spec("joiner.int8.onnx", 1_033_416L, "b34584dc6f561089e1d747fedebb3765f2caa72c927ef54d7ca55e5ae40a814b"),
            ),
        ),
    )

    /** 该变体的下载基址：自定义优先，否则默认 BiBi release。 */
    private fun baseOf(variant: ModelVariant): String =
        variant.baseUrl.ifEmpty { RELEASE_BASE }

    /** 官方原始地址，供「手动下载」展示与复制。 */
    fun officialUrl(variant: ModelVariant): String = baseOf(variant) + variant.zipName

    /**
     * 「手动下载」逐源复制用：返回 (源名称, 该源的完整下载地址)。
     * 官方 + 三个主镜像 + 自动模式的两个备用镜像，地址去重后按官方 → 镜像排序。
     * 点某一项就复制那一项的地址，不用再从一大段文字里找 URL。
     */
    fun sourceUrls(variant: ModelVariant): List<Pair<String, String>> {
        val official = officialUrl(variant)
        val rows = mutableListOf(SOURCES[1] to official)
        PREFIXES.drop(2).forEachIndexed { index, prefix ->
            rows += SOURCES[index + 2] to (prefix + official)
        }
        EXTRA_MIRRORS.forEachIndexed { index, prefix ->
            val host = prefix.removePrefix("https://").trimEnd('/')
            rows += "备用镜像 ${index + 1} · $host" to (prefix + official)
        }
        return rows.distinctBy { it.second }
    }

    /**
     * 「模型下载源」弹窗用：把每个下载源都用一个示例模型拼出完整地址。
     * 自动模式显示它优先尝试的第一条镜像；其余显示各自前缀 + 官方地址。
     */
    fun sourceExamples(variant: ModelVariant): List<Pair<String, String>> {
        val official = officialUrl(variant)
        return SOURCES.mapIndexed { index, name ->
            val url = when (index) {
                0 -> (PREFIXES.drop(2) + EXTRA_MIRRORS).first() + official
                else -> PREFIXES.getOrElse(index) { "" } + official
            }
            name to url
        }
    }

    fun byId(id: String): ModelVariant? = VARIANTS.firstOrNull { it.id == id }

    fun variantsOf(familyId: String): List<ModelVariant> = VARIANTS.filter { it.familyId == familyId }

    /**
     * 按下载源返回候选 URL。自动模式镜像优先、官方兜底，避免国内先卡在官方 302 上；
     * 若变体配置了 CNB 国内直连基址，则并入候选（ModelInstaller 会用并发测速选快，
     * 国内用户通常 CNB 最快）。手动选源时保持用户指定，不擅自混入 CNB。
     */
    fun candidateUrls(variant: ModelVariant, sourceIndex: Int): List<String> {
        val official = baseOf(variant) + variant.zipName
        val cnb = variant.cnbBaseUrl.takeIf { it.isNotEmpty() }?.let { it + variant.zipName }
        // 走本仓的变体：所有本仓地址（镜像+官方）都失败后，再追加 BiBi 官方同名 ZIP 兜底。
        val bibiFallback = if (variant.fallbackToBibi) listOf(RELEASE_BASE + variant.zipName) else emptyList()
        if (sourceIndex == 0) {
            val mirrors = (PREFIXES.drop(2) + EXTRA_MIRRORS).map { it + official }
            return (listOfNotNull(cnb) + mirrors + official + bibiFallback).distinct()
        }
        val prefix = PREFIXES.getOrElse(sourceIndex) { "" }
        val primary = if (prefix.isEmpty()) official else prefix + official
        return listOf(primary) + bibiFallback
    }
}
