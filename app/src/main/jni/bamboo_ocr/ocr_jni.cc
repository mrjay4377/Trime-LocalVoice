// SPDX-FileCopyrightText: 2026 BambooIME contributors
//
// SPDX-License-Identifier: GPL-3.0-or-later
//
// 拍照识字（PP-OCRv5）推理。模型来自 PaddleOCR（Apache-2.0），
// 运行时复用 sherpa-onnx 已经下载好的 onnxruntime-android（C API），
// 所以这里不引入额外 AAR，APK 的 native 体积不增加。
//
// 流程与 CyIME（GPL-3.0）的 DocumentOcrPipeline 对齐：
//   det（DB 检测）→ 概率图二值化 → 连通域 → 最小外接框 + unclip → 按行归并
//   → 逐框裁图（高 48）→ rec（CTC 解码）。
//
// 与 CyIME 的差异（因为不能为此引入 OpenCV）：
//   * 外接框用轴对齐矩形，不做旋转矩形 / 透视矫正 —— 只保证水平拍摄的文字；
//   * 归一化、缩放、阈值、unclip 公式、CTC 规则全部照抄 CyIME。

#include <android/log.h>
#include <jni.h>

#include <algorithm>
#include <cmath>
#include <cstring>
#include <map>
#include <mutex>
#include <string>
#include <utility>
#include <vector>

#include "onnxruntime_c_api.h"

#define LOG_TAG "bamboo_ocr"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

const OrtApi* g_api = nullptr;
OrtEnv* g_env = nullptr;
OrtSessionOptions* g_opts = nullptr;
OrtMemoryInfo* g_meminfo = nullptr;
OrtSession* g_det = nullptr;
OrtSession* g_rec = nullptr;
OrtSession* g_cls = nullptr;  // 文本行方向分类（0/90/180/270），可缺省
std::string g_det_in, g_det_out, g_rec_in, g_rec_out, g_cls_in, g_cls_out;
std::vector<std::string> g_alphabet;
std::mutex g_mutex;

// 检测阶段的输入限制，照抄 CyIME。最大面积由设置页档位调整（见 gDetMaxArea）。
constexpr float kDetMinSide = 320.f;
constexpr float kDetMaxSide = 2560.f;
// 下面这些阈值/开关可由设置页调整，所以不能是 constexpr。
float gDetMaxArea = 1048576.f;   // 默认 1M；高精度档放宽到 4M 以保留密排小字
float gDetThreshold = .3f;
float gDetBoxScore = .5f;
constexpr int kRecHeight = 48;
constexpr int kRecMaxWidth = 1600;
constexpr int kRecMinTensorWidth = 320;
float gRecMinConfidence = .6f;
bool gUseCls = true;             // 方向分类：带 cls 模型时对每行自动摆正
bool gUseBeamSearch = true;      // CTC prefix beam search（false 时退回贪心）
bool gUseDeskew = true;          // 旋转框矫正：按文本行主轴角度做小角度摆正
constexpr float kClsMinConfidence = .7f;  // cls 判定确定度低于此值时不做方向旋转，避免误转

struct RgbImage {
    int width = 0;
    int height = 0;
    std::vector<uint8_t> pixels;  // RGBRGB...
};

bool ensureApi() {
    if (g_api != nullptr) return true;
    g_api = OrtGetApiBase()->GetApi(ORT_API_VERSION);
    if (g_api == nullptr) {
        LOGE("OrtGetApiBase() returned null");
        return false;
    }
    OrtStatus* status = g_api->CreateEnv(ORT_LOGGING_LEVEL_WARNING, "bamboo_ocr", &g_env);
    if (status != nullptr) {
        LOGE("CreateEnv failed: %s", g_api->GetErrorMessage(status));
        g_api->ReleaseStatus(status);
        g_env = nullptr;
        return false;
    }
    status = g_api->CreateCpuMemoryInfo(OrtArenaAllocator, OrtMemTypeDefault, &g_meminfo);
    if (status != nullptr) {
        LOGE("CreateCpuMemoryInfo failed: %s", g_api->GetErrorMessage(status));
        g_api->ReleaseStatus(status);
        return false;
    }
    return true;
}

/** 取会话第一个输入/输出名（两个模型的输入输出都只有一个）。 */
bool queryIoNames(OrtSession* session, std::string& in_name, std::string& out_name) {
    size_t count = 0;
    if (g_api->SessionGetInputCount(session, &count) != nullptr || count == 0) return false;
    OrtAllocator* allocator = nullptr;
    if (g_api->GetAllocatorWithDefaultOptions(&allocator) != nullptr) return false;
    char* name = nullptr;
    if (g_api->SessionGetInputName(session, 0, allocator, &name) != nullptr || name == nullptr) return false;
    in_name.assign(name);
    g_api->AllocatorFree(allocator, name);

    if (g_api->SessionGetOutputCount(session, &count) != nullptr || count == 0) return false;
    if (g_api->SessionGetOutputName(session, 0, allocator, &name) != nullptr || name == nullptr) {
        return false;
    }
    out_name.assign(name);
    g_api->AllocatorFree(allocator, name);
    return true;
}

bool createSession(const std::string& path, OrtSession** out_session, std::string& in_name,
                   std::string& out_name) {
    OrtStatus* status = g_api->CreateSession(g_env, path.c_str(), g_opts, out_session);
    if (status != nullptr) {
        LOGE("CreateSession(%s) failed: %s", path.c_str(), g_api->GetErrorMessage(status));
        g_api->ReleaseStatus(status);
        return false;
    }
    if (!queryIoNames(*out_session, in_name, out_name)) {
        LOGE("queryIoNames(%s) failed", path.c_str());
        g_api->ReleaseSession(*out_session);
        *out_session = nullptr;
        return false;
    }
    return true;
}

void releaseSessions() {
    if (g_det != nullptr) {
        g_api->ReleaseSession(g_det);
        g_det = nullptr;
    }
    if (g_rec != nullptr) {
        g_api->ReleaseSession(g_rec);
        g_rec = nullptr;
    }
    if (g_cls != nullptr) {
        g_api->ReleaseSession(g_cls);
        g_cls = nullptr;
    }
    if (g_opts != nullptr) {
        g_api->ReleaseSessionOptions(g_opts);
        g_opts = nullptr;
    }
}

std::string fromJString(JNIEnv* env, jstring value) {
    if (value == nullptr) return {};
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

/** 双线性缩放（输入 RGB，输出 RGB）。 */
void resizeRgb(const RgbImage& src, RgbImage& dst, int width, int height) {
    dst.width = width;
    dst.height = height;
    dst.pixels.assign(static_cast<size_t>(width) * height * 3, 0);
    if (src.width <= 0 || src.height <= 0) return;
    const float sx = static_cast<float>(src.width) / width;
    const float sy = static_cast<float>(src.height) / height;
    for (int y = 0; y < height; y++) {
        float fy = (y + .5f) * sy - .5f;
        if (fy < 0) fy = 0;
        int y0 = static_cast<int>(fy);
        int y1 = std::min(y0 + 1, src.height - 1);
        float wy = fy - y0;
        for (int x = 0; x < width; x++) {
            float fx = (x + .5f) * sx - .5f;
            if (fx < 0) fx = 0;
            int x0 = static_cast<int>(fx);
            int x1 = std::min(x0 + 1, src.width - 1);
            float wx = fx - x0;
            const uint8_t* p00 = &src.pixels[(static_cast<size_t>(y0) * src.width + x0) * 3];
            const uint8_t* p01 = &src.pixels[(static_cast<size_t>(y0) * src.width + x1) * 3];
            const uint8_t* p10 = &src.pixels[(static_cast<size_t>(y1) * src.width + x0) * 3];
            const uint8_t* p11 = &src.pixels[(static_cast<size_t>(y1) * src.width + x1) * 3];
            uint8_t* out = &dst.pixels[(static_cast<size_t>(y) * width + x) * 3];
            for (int c = 0; c < 3; c++) {
                float top = p00[c] * (1 - wx) + p01[c] * wx;
                float bottom = p10[c] * (1 - wx) + p11[c] * wx;
                out[c] = static_cast<uint8_t>(std::lround(top * (1 - wy) + bottom * wy));
            }
        }
    }
}

/**
 * 组装 CHW 浮点张量。
 * detection=true：整幅缩放到 width×height，按 ImageNet 均值方差归一化，右/下补零到 padded；
 * detection=false：内容占左侧 width 列，其余补零（rec 的宽度可变，最短 320）。
 */
std::vector<float> buildTensor(const RgbImage& image, int width, int height, int padded_width,
                               bool detection) {
    std::vector<float> tensor(static_cast<size_t>(3) * height * padded_width, 0.f);
    const float mean[3] = {.485f, .456f, .406f};
    const float stddev[3] = {.229f, .224f, .225f};
    for (int c = 0; c < 3; c++) {
        for (int y = 0; y < height; y++) {
            const uint8_t* row = &image.pixels[(static_cast<size_t>(y) * image.width) * 3];
            float* out = &tensor[(static_cast<size_t>(c) * height + y) * padded_width];
            for (int x = 0; x < width; x++) {
                float pixel = row[x * 3 + c] / 255.f;
                out[x] = detection ? (pixel - mean[c]) / stddev[c] : (pixel - .5f) / .5f;
            }
        }
    }
    return tensor;
}

/** 跑一次模型，返回输出的 float 数据与形状。 */
bool runModel(OrtSession* session, const std::string& in_name, const std::string& out_name,
              std::vector<float>& input, const std::vector<int64_t>& shape,
              std::vector<float>& output, std::vector<int64_t>& out_shape) {
    OrtValue* in_tensor = nullptr;
    OrtStatus* status = g_api->CreateTensorWithDataAsOrtValue(
        g_meminfo, input.data(), input.size() * sizeof(float), shape.data(),
        static_cast<size_t>(shape.size()), ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT, &in_tensor);
    if (status != nullptr) {
        LOGE("create tensor failed: %s", g_api->GetErrorMessage(status));
        g_api->ReleaseStatus(status);
        return false;
    }
    const char* in_names[1] = {in_name.c_str()};
    const OrtValue* in_values[1] = {in_tensor};
    const char* out_names[1] = {out_name.c_str()};
    OrtValue* out_tensor = nullptr;
    status = g_api->Run(session, nullptr, in_names, in_values, 1, out_names, 1, &out_tensor);
    g_api->ReleaseValue(in_tensor);
    if (status != nullptr) {
        LOGE("Run failed: %s", g_api->GetErrorMessage(status));
        g_api->ReleaseStatus(status);
        return false;
    }
    float* data = nullptr;
    status = g_api->GetTensorMutableData(out_tensor, reinterpret_cast<void**>(&data));
    if (status != nullptr || data == nullptr) {
        if (status != nullptr) g_api->ReleaseStatus(status);
        g_api->ReleaseValue(out_tensor);
        return false;
    }
    OrtTensorTypeAndShapeInfo* info = nullptr;
    out_shape.clear();
    if (g_api->GetTensorTypeAndShape(out_tensor, &info) == nullptr) {
        size_t dims = 0;
        if (g_api->GetDimensionsCount(info, &dims) == nullptr && dims > 0) {
            out_shape.resize(dims);
            g_api->GetDimensions(info, out_shape.data(), dims);
        }
        g_api->ReleaseTensorTypeAndShapeInfo(info);
    }
    if (out_shape.empty()) {
        g_api->ReleaseValue(out_tensor);
        return false;
    }
    size_t total = 1;
    for (int64_t dim : out_shape) total *= static_cast<size_t>(dim);
    output.assign(data, data + total);
    g_api->ReleaseValue(out_tensor);
    return true;
}

int multiple32(double size) {
    return std::max(32, static_cast<int>(std::lrint(size / 32.0) * 32));
}

/** 按角度把图像旋转到水平（任意角度，双线性采样，四周补 0）。angle 单位为度。 */
RgbImage rotateRgb(const RgbImage& src, float angle) {
    if (src.width <= 0 || src.height <= 0) return src;
    const float rad = angle * 3.14159265f / 180.f;
    const float c = std::cos(rad);
    const float s = std::sin(rad);
    const float cx = (src.width - 1) / 2.f;
    const float cy = (src.height - 1) / 2.f;
    // 旋转后的外接矩形尺寸，保证内容不裁切。
    const int out_w = static_cast<int>(std::ceil(std::fabs(src.width * c) + std::fabs(src.height * s)));
    const int out_h = static_cast<int>(std::ceil(std::fabs(src.width * s) + std::fabs(src.height * c)));
    RgbImage dst;
    dst.width = std::max(1, out_w);
    dst.height = std::max(1, out_h);
    dst.pixels.assign(static_cast<size_t>(dst.width) * dst.height * 3, 0);
    const float ocx = (dst.width - 1) / 2.f;
    const float ocy = (dst.height - 1) / 2.f;
    for (int y = 0; y < dst.height; y++) {
        for (int x = 0; x < dst.width; x++) {
            // 反向映射：目标点 -> 源点（绕各自中心）。
            const float dx = x - ocx;
            const float dy = y - ocy;
            const float sx = dx * c + dy * s + cx;
            const float sy = -dx * s + dy * c + cy;
            if (sx < 0 || sy < 0 || sx >= src.width - 1 || sy >= src.height - 1) continue;
            const int x0 = static_cast<int>(sx), y0 = static_cast<int>(sy);
            const int x1 = std::min(x0 + 1, src.width - 1), y1 = std::min(y0 + 1, src.height - 1);
            const float wx = sx - x0, wy = sy - y0;
            const uint8_t* p00 = &src.pixels[(static_cast<size_t>(y0) * src.width + x0) * 3];
            const uint8_t* p01 = &src.pixels[(static_cast<size_t>(y0) * src.width + x1) * 3];
            const uint8_t* p10 = &src.pixels[(static_cast<size_t>(y1) * src.width + x0) * 3];
            const uint8_t* p11 = &src.pixels[(static_cast<size_t>(y1) * src.width + x1) * 3];
            uint8_t* out = &dst.pixels[(static_cast<size_t>(y) * dst.width + x) * 3];
            for (int ch = 0; ch < 3; ch++) {
                const float top = p00[ch] * (1 - wx) + p01[ch] * wx;
                const float bottom = p10[ch] * (1 - wx) + p11[ch] * wx;
                out[ch] = static_cast<uint8_t>(std::lround(top * (1 - wy) + bottom * wy));
            }
        }
    }
    return dst;
}

/**
 * CTC prefix beam search。比逐帧贪心更能纠正形近字/同音字：合并所有映射到同一前缀的路径概率。
 * 返回最优标签序列；置信度取最优路径归一化后的平均字符概率。
 */
std::vector<int> ctcBeamSearch(const std::vector<float>& output, int steps, int classes,
                               const int alphabet_size, int beam_width, float& confidence) {
    struct Hyp {
        std::string key;                 // 标签序列的二进制 key（每个 int 4 字节）
        std::vector<int> labels;
        float p_blank = 0.f;
        float p_non = 0.f;
        float prob_sum = 0.f;            // 各字符概率累加（用于置信度）
        int added = 0;
    };
    auto total = [](const Hyp& h) { return h.p_blank + h.p_non; };
    std::vector<Hyp> beam(1);
    beam[0].key = "";
    beam[0].p_blank = 1.f;

    for (int t = 0; t < steps; t++) {
        const float* row = &output[static_cast<size_t>(t) * classes];
        // 每帧取概率最高的若干候选类（避免遍历 18710 类 × beam）。
        const int topk = std::min(12, classes);
        std::vector<std::pair<float, int>> top;
        top.reserve(topk);
        for (int c = 1; c < classes; c++) {
            if (c >= alphabet_size) break;
            top.emplace_back(row[c], c);
        }
        std::partial_sort(top.begin(), top.end(), top.begin() + std::min(topk, static_cast<int>(top.size())),
                          std::greater<std::pair<float, int>>());
        if (top.size() > static_cast<size_t>(topk)) top.resize(topk);
        const float p_blank = row[0];

        std::map<std::string, Hyp> next;
        auto merge = [&](const std::string& key, float blank, float non, float prob, bool add) {
            auto it = next.find(key);
            if (it == next.end()) {
                Hyp h;
                h.key = key;
                h.p_blank = blank;
                h.p_non = non;
                h.prob_sum = add ? prob : 0.f;
                h.added = add ? 1 : 0;
                // labels 从 key 还原（4 字节一组）。
                for (size_t i = 0; i + 3 < key.size(); i += 4) {
                    int v = 0;
                    std::memcpy(&v, &key[i], 4);
                    h.labels.push_back(v);
                }
                next.emplace(key, std::move(h));
            } else {
                it->second.p_blank += blank;
                it->second.p_non += non;
                if (add) {
                    it->second.prob_sum += prob;
                    it->second.added++;
                }
            }
        };

        for (const Hyp& h : beam) {
            const float pt = total(h);
            if (pt <= 0.f) continue;
            // 路径以 blank 结束：扩展 blank 概率。
            merge(h.key, pt * p_blank, 0.f, 0.f, false);
            for (const auto& pr : top) {
                const float pc = pr.first;
                const int c = pr.second;
                if (pc <= 0.f) continue;
                const bool same_as_last = !h.labels.empty() && h.labels.back() == c;
                if (same_as_last) {
                    // 连续相同标签：只能由 non-blank 路径延续（CTC 折叠规则）。
                    merge(h.key, 0.f, h.p_non * pc, pc, true);
                    // blank 路径则产生一个新标签。
                    std::string nk = h.key;
                    const char* bytes = reinterpret_cast<const char*>(&c);
                    nk.append(bytes, 4);
                    merge(nk, 0.f, h.p_blank * pc, pc, true);
                } else {
                    std::string nk = h.key;
                    const char* bytes = reinterpret_cast<const char*>(&c);
                    nk.append(bytes, 4);
                    merge(nk, 0.f, pt * pc, pc, true);
                }
            }
        }
        // 保留概率最高的 beam_width 个前缀。
        std::vector<Hyp> cand;
        cand.reserve(next.size());
        for (auto& kv : next) cand.push_back(std::move(kv.second));
        std::partial_sort(cand.begin(), cand.end(),
                          cand.begin() + std::min(static_cast<size_t>(beam_width), cand.size()),
                          [&total](const Hyp& a, const Hyp& b) { return total(a) > total(b); });
        if (cand.size() > static_cast<size_t>(beam_width)) cand.resize(beam_width);
        beam = std::move(cand);
        if (beam.empty()) break;
    }

    if (beam.empty()) {
        confidence = 0.f;
        return {};
    }
    const Hyp* best = &beam[0];
    // 若 blank 概率明显更高，说明结尾是 blank；不影响标签序列本身。
    float avg = 0.f;
    if (best->added > 0) avg = best->prob_sum / best->added;
    confidence = avg;
    return best->labels;
}

struct TextLine {
    float left = 0, top = 0, right = 0, bottom = 0;
    float score = 0;
    float angle = 0;  // 主轴倾斜角（度），供旋转框矫正使用
};

/**
 * 用连通域内二值像素的二阶矩估计文本行主轴倾斜角（度）。
 * cov = [[sxx, sxy],[sxy, syy]]，主轴方向 = 0.5 * atan2(2*sxy, sxx - syy)。
 * 返回相对水平的夹角；水平为 0，顺时针为负。只在倾斜 3°~45° 时有效，其余返回 0。
 */
float estimateSkew(const std::vector<uint8_t>& binary, int width, int height,
                   int min_x, int max_x, int min_y, int max_y) {
    double sxx = 0, syy = 0, sxy = 0, count = 0;
    const double cx = (min_x + max_x) / 2.0;
    const double cy = (min_y + max_y) / 2.0;
    for (int y = min_y; y <= max_y; y++) {
        for (int x = min_x; x <= max_x; x++) {
            if (!binary[static_cast<size_t>(y) * width + x]) continue;
            const double dx = x - cx, dy = y - cy;
            sxx += dx * dx;
            syy += dy * dy;
            sxy += dx * dy;
            count += 1;
        }
    }
    if (count < 8) return 0.f;
    // 长宽比太接近 1 的团块（如单个方块字）主轴无意义。
    const double ratio = std::max(sxx, syy) / std::max(1e-6, std::min(sxx, syy));
    if (ratio < 1.6) return 0.f;
    const double theta = 0.5 * std::atan2(2.0 * sxy, sxx - syy) * 180.0 / 3.14159265;
    const double a = std::fabs(theta);
    if (a < 3.0 || a > 45.0) return 0.f;
    return static_cast<float>(theta);
}

/** det 概率图 → 文本行框（det 图坐标）。 */
std::vector<TextLine> detectLines(const std::vector<float>& map, int width, int height) {
    std::vector<uint8_t> binary(static_cast<size_t>(width) * height, 0);
    for (size_t i = 0; i < binary.size(); i++) binary[i] = map[i] > gDetThreshold ? 1 : 0;

    // 2×2 膨胀：把断开的笔画连起来（与 CyIME 的 dilate(2×2) 等价）。
    std::vector<uint8_t> dilated(binary.size(), 0);
    for (int y = 0; y < height; y++) {
        for (int x = 0; x < width; x++) {
            if (!binary[static_cast<size_t>(y) * width + x]) continue;
            dilated[static_cast<size_t>(y) * width + x] = 1;
            if (x + 1 < width) dilated[static_cast<size_t>(y) * width + x + 1] = 1;
            if (y + 1 < height) {
                dilated[static_cast<size_t>(y + 1) * width + x] = 1;
                if (x + 1 < width) dilated[static_cast<size_t>(y + 1) * width + x + 1] = 1;
            }
        }
    }

    // 连通域（8 邻域，迭代式洪水填充，避免递归爆栈）。
    std::vector<int> labels(dilated.size(), 0);
    std::vector<TextLine> lines;
    std::vector<int> stack;
    int next_label = 0;
    for (int y = 0; y < height; y++) {
        for (int x = 0; x < width; x++) {
            const size_t start = static_cast<size_t>(y) * width + x;
            if (!dilated[start] || labels[start] != 0) continue;
            next_label++;
            stack.clear();
            stack.push_back(static_cast<int>(start));
            labels[start] = next_label;
            int min_x = x, max_x = x, min_y = y, max_y = y;
            double score_sum = 0;
            int count = 0;
            while (!stack.empty()) {
                int index = stack.back();
                stack.pop_back();
                int px = index % width;
                int py = index / width;
                min_x = std::min(min_x, px);
                max_x = std::max(max_x, px);
                min_y = std::min(min_y, py);
                max_y = std::max(max_y, py);
                score_sum += map[index];
                count++;
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        int nx = px + dx, ny = py + dy;
                        if (nx < 0 || ny < 0 || nx >= width || ny >= height) continue;
                        const size_t ni = static_cast<size_t>(ny) * width + nx;
                        if (!dilated[ni] || labels[ni] != 0) continue;
                        labels[ni] = next_label;
                        stack.push_back(static_cast<int>(ni));
                    }
                }
            }
            if (count <= 0) continue;
            const int box_w = max_x - min_x + 1;
            const int box_h = max_y - min_y + 1;
            if (std::min(box_w, box_h) < 3) continue;
            const double score = score_sum / count;
            if (score < gDetBoxScore) continue;
            // DB 的 unclip：周长外扩 offset（CyIME 用 rect 面积 ×1.4 / 周长）。
            const double offset = static_cast<double>(box_w) * box_h * 1.4 / (2.0 * (box_w + box_h));
            TextLine line;
            line.left = static_cast<float>(std::max(0.0, min_x - offset));
            line.top = static_cast<float>(std::max(0.0, min_y - offset));
            line.right = static_cast<float>(std::min<double>(width - 1, max_x + offset));
            line.bottom = static_cast<float>(std::min<double>(height - 1, max_y + offset));
            if (line.right - line.left < 5 || line.bottom - line.top < 5) continue;
            line.score = static_cast<float>(score);
            if (gUseDeskew) line.angle = estimateSkew(binary, width, height, min_x, max_x, min_y, max_y);
            lines.push_back(line);
        }
    }

    // 同一行被拆成多块时按「纵向重叠 + 横向相邻」归并。
    std::sort(lines.begin(), lines.end(), [](const TextLine& a, const TextLine& b) {
        return a.top < b.top;
    });
    std::vector<TextLine> merged;
    for (const TextLine& line : lines) {
        bool absorbed = false;
        for (TextLine& target : merged) {
            const float overlap_top = std::max(target.top, line.top);
            const float overlap_bottom = std::min(target.bottom, line.bottom);
            const float overlap = overlap_bottom - overlap_top;
            const float min_height = std::min(target.bottom - target.top, line.bottom - line.top);
            const float gap = std::max(target.left, line.left) - std::min(target.right, line.right);
            if (min_height > 0 && overlap > min_height * .5f && gap < min_height) {
                target.left = std::min(target.left, line.left);
                target.top = std::min(target.top, line.top);
                target.right = std::max(target.right, line.right);
                target.bottom = std::max(target.bottom, line.bottom);
                absorbed = true;
                break;
            }
        }
        if (!absorbed) merged.push_back(line);
    }

    std::sort(merged.begin(), merged.end(), [](const TextLine& a, const TextLine& b) {
        if (std::fabs(a.top - b.top) > 8.f) return a.top < b.top;
        return a.left < b.left;
    });
    return merged;
}

/** 对一张已摆正的裁图跑 rec（beam search 或贪心），返回 (文本, 平均置信度)。 */
std::pair<std::string, float> recognizeCrop(const RgbImage& crop) {
    if (crop.width <= 1 || crop.height <= 1) return {};
    int content_width = static_cast<int>(std::ceil(
        static_cast<double>(kRecHeight) * crop.width / crop.height));
    content_width = std::max(1, std::min(kRecMaxWidth, content_width));
    const int tensor_width = std::max(kRecMinTensorWidth, content_width);

    RgbImage resized;
    resizeRgb(crop, resized, content_width, kRecHeight);
    std::vector<float> input = buildTensor(resized, content_width, kRecHeight, tensor_width, false);

    std::vector<float> output;
    std::vector<int64_t> shape;
    const std::vector<int64_t> input_shape = {1, 3, kRecHeight, tensor_width};
    if (!runModel(g_rec, g_rec_in, g_rec_out, input, input_shape, output, shape)) return {};
    if (shape.size() != 3) return {};
    const int steps = static_cast<int>(shape[1]);
    const int classes = static_cast<int>(shape[2]);
    static bool warned = false;
    if (!warned && classes != static_cast<int>(g_alphabet.size())) {
        warned = true;
        LOGE("alphabet size %zu != model classes %d (out-of-range -> blank)",
             g_alphabet.size(), classes);
    }
    const int alphabet_size = static_cast<int>(g_alphabet.size());

    if (gUseBeamSearch) {
        float beam_conf = 0.f;
        std::vector<int> labels = ctcBeamSearch(output, steps, classes, alphabet_size, 8, beam_conf);
        std::string text;
        for (int label : labels) {
            if (label >= 0 && label < alphabet_size) text.append(g_alphabet[label]);
        }
        if (text.empty()) return {};
        // ctcBeamSearch 的 beam_conf 是「每帧 top-12 候选概率的平均」，远低于贪心口径的
        // 「每字符最大概率平均」（0.9+）。直接拿它比 gRecMinConfidence(默认 0.5) 会把
        // 每一行都判为低置信度丢弃 → native 返回空 → 表现为「不白屏、不崩溃、完全没结果」。
        // 这里按与贪心完全一致的口径重算置信度，让两条路径共用同一个阈值。
        float confidence = 0.f;
        int chars = 0;
        int previous = -1;
        for (int t = 0; t < steps; t++) {
            const float* row = &output[static_cast<size_t>(t) * classes];
            int best = 0;
            for (int c = 1; c < classes; c++) {
                if (row[c] > row[best]) best = c;
            }
            if (best != 0 && best != previous && best < alphabet_size) {
                confidence += row[best];
                chars++;
            }
            previous = best;
        }
        if (chars == 0) return {};
        confidence /= chars;
        if (confidence < gRecMinConfidence) return {};
        return {text, confidence};
    }

    // 贪心解码（对照组 / 低配）。
    std::string text;
    float confidence = 0;
    int chars = 0;
    int previous = -1;
    for (int t = 0; t < steps; t++) {
        const float* row = &output[static_cast<size_t>(t) * classes];
        int best = 0;
        for (int c = 1; c < classes; c++) {
            if (row[c] > row[best]) best = c;
        }
        if (best != 0 && best != previous && best < alphabet_size) {
            text.append(g_alphabet[best]);
            confidence += row[best];
            chars++;
        }
        previous = best;
    }
    if (chars == 0) return {};
    confidence /= chars;
    if (confidence < gRecMinConfidence) return {};
    return {text, confidence};
}

/**
 * cls 方向分类：PP-OCR 的 textline 方向模型是二分类（0=正立 / 1=倒置180°），
 * 90/270 竖排不在其能力范围（由 det 阶段 / 文档方向分类处理）。
 * 返回 {是否需要旋转180°, 置信度}；模型缺失/输出异常返回 {false, 0}。
 */
std::pair<bool, float> classifyOrientation(const RgbImage& crop) {
    if (g_cls == nullptr || crop.width <= 1 || crop.height <= 1) return {false, 0.f};
    // ch_ppocr_mobile_v2.0_cls_infer 输入 [1,3,48,192]，(x-0.5)/0.5 归一化。
    RgbImage resized;
    resizeRgb(crop, resized, 192, 48);
    std::vector<float> input = buildTensor(resized, 192, 48, 192, false);
    std::vector<float> output;
    std::vector<int64_t> shape;
    const std::vector<int64_t> cls_shape = {1, 3, 48, 192};
    if (!runModel(g_cls, g_cls_in, g_cls_out, input, cls_shape, output, shape)) return {false, 0.f};
    if (output.size() < 2) return {false, 0.f};
    // 取两类的 softmax（模型通常已含 softmax，这里再归一化一次以兼容 logits）。
    const float e0 = std::exp(output[0]);
    const float e1 = std::exp(output[1]);
    const float sum = e0 + e1;
    const float p1 = sum > 0.f ? e1 / sum : 0.f;
    return {p1 >= .5f, std::max(p1, 1.f - p1)};
}

/** 一条文本行 → 识别结果（空字符串表示没认出来）。 */
std::string readLine(const RgbImage& image, const TextLine& line) {
    const int left = static_cast<int>(std::floor(line.left));
    const int top = static_cast<int>(std::floor(line.top));
    const int right = static_cast<int>(std::ceil(line.right));
    const int bottom = static_cast<int>(std::ceil(line.bottom));
    const int box_w = right - left + 1;
    const int box_h = bottom - top + 1;
    if (box_w <= 1 || box_h <= 1) return {};

    RgbImage crop;
    crop.width = box_w;
    crop.height = box_h;
    crop.pixels.resize(static_cast<size_t>(box_w) * box_h * 3);
    for (int y = 0; y < box_h; y++) {
        const int src_y = std::min(image.height - 1, top + y);
        std::memcpy(&crop.pixels[static_cast<size_t>(y) * box_w * 3],
                    &image.pixels[(static_cast<size_t>(src_y) * image.width + left) * 3],
                    static_cast<size_t>(box_w) * 3);
    }

    // 第三档：小角度倾斜矫正（主轴角 → 旋转到水平）。
    if (gUseDeskew && std::fabs(line.angle) >= 3.f) {
        crop = rotateRgb(crop, -line.angle);
    }

    // 第二档：方向分类（二分类 0/180）。cls 判定倒置时转 180° 再识别；
    // 同时把"未旋转"也作为候选跑一次，取置信度高者，避免 cls 误判反而变差。
    int candidates[2] = {0, 180};
    int count = 1;
    if (gUseCls) {
        auto orient = classifyOrientation(crop);
        if (orient.second >= kClsMinConfidence && orient.first) {
            count = 2;  // 判定倒置：两个方向都试，择优
        }
    }

    std::string best_text;
    float best_conf = -1.f;
    for (int i = 0; i < count; i++) {
        RgbImage rotated = candidates[i] == 0 ? crop : rotateRgb(crop, 180.f);
        auto result = recognizeCrop(rotated);
        if (!result.first.empty() && result.second > best_conf) {
            best_conf = result.second;
            best_text = result.first;
        }
    }
    return best_text;
}

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_com_osfans_trime_actions_ocr_OcrNative_nativeInit(JNIEnv* env, jobject /*unused*/,
                                                       jstring det_path, jstring rec_path,
                                                       jstring cls_path) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!ensureApi()) return JNI_FALSE;
    const std::string det = fromJString(env, det_path);
    const std::string rec = fromJString(env, rec_path);
    const std::string cls = fromJString(env, cls_path);
    if (det.empty() || rec.empty()) return JNI_FALSE;

    releaseSessions();
    OrtStatus* status = g_api->CreateSessionOptions(&g_opts);
    if (status != nullptr) {
        LOGE("CreateSessionOptions failed: %s", g_api->GetErrorMessage(status));
        g_api->ReleaseStatus(status);
        return JNI_FALSE;
    }
    g_api->SetIntraOpNumThreads(g_opts, 2);
    g_api->SetSessionGraphOptimizationLevel(g_opts, ORT_ENABLE_ALL);

    if (!createSession(det, &g_det, g_det_in, g_det_out)) {
        releaseSessions();
        return JNI_FALSE;
    }
    if (!createSession(rec, &g_rec, g_rec_in, g_rec_out)) {
        releaseSessions();
        return JNI_FALSE;
    }
    // cls 可选：加载失败不影响 det/rec 主链路，只是不摆正方向。
    if (!cls.empty()) {
        if (!createSession(cls, &g_cls, g_cls_in, g_cls_out)) {
            LOGE("optional cls model failed to load: %s", cls.c_str());
            g_cls = nullptr;
        }
    }
    LOGI("ocr models loaded: det=%s rec=%s cls=%s", det.c_str(), rec.c_str(),
         g_cls != nullptr ? "yes" : "no");
    return JNI_TRUE;
}

/** 下发运行选项：det 最大面积档位 + cls/beam/deskew 三个开关。 */
extern "C" JNIEXPORT void JNICALL
Java_com_osfans_trime_actions_ocr_OcrNative_nativeSetOptions(JNIEnv* /*env*/, jobject /*unused*/,
        jfloat max_area, jboolean use_cls, jboolean use_beam, jboolean use_deskew) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (max_area > 0.f) gDetMaxArea = max_area;
    gUseCls = use_cls == JNI_TRUE;
    gUseBeamSearch = use_beam == JNI_TRUE;
    gUseDeskew = use_deskew == JNI_TRUE;
    LOGI("ocr options: maxArea=%.0f cls=%d beam=%d deskew=%d",
         gDetMaxArea, gUseCls, gUseBeamSearch, gUseDeskew);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_osfans_trime_actions_ocr_OcrNative_nativeSetAlphabet(JNIEnv* env, jobject /*unused*/,
                                                              jobjectArray chars) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (chars == nullptr) return JNI_FALSE;
    const jsize count = env->GetArrayLength(chars);
    if (count <= 0) return JNI_FALSE;
    std::vector<std::string> alphabet;
    alphabet.reserve(static_cast<size_t>(count));
    for (jsize i = 0; i < count; i++) {
        auto entry = static_cast<jstring>(env->GetObjectArrayElement(chars, i));
        alphabet.push_back(fromJString(env, entry));
        env->DeleteLocalRef(entry);
    }
    g_alphabet = std::move(alphabet);
    LOGI("alphabet loaded: %zu", g_alphabet.size());
    return JNI_TRUE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_osfans_trime_actions_ocr_OcrNative_nativeRecognize(JNIEnv* env, jobject /*unused*/,
                                                            jbyteArray pixels, jint width,
                                                            jint height, jboolean single) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_det == nullptr || g_rec == nullptr || g_alphabet.empty()) {
        LOGE("ocr: not ready det=%p rec=%p alphabet=%zu", g_det, g_rec, g_alphabet.size());
        return nullptr;
    }
    if (pixels == nullptr || width <= 0 || height <= 0) return nullptr;
    const jsize size = env->GetArrayLength(pixels);
    if (size != width * height * 3) {
        LOGE("unexpected pixel buffer: %d (want %d)", size, width * height * 3);
        return nullptr;
    }

    RgbImage image;
    image.width = width;
    image.height = height;
    image.pixels.resize(static_cast<size_t>(size));
    env->GetByteArrayRegion(pixels, 0, size, reinterpret_cast<jbyte*>(image.pixels.data()));

    // 检测输入尺寸：短边不小于 320，长边不超过 2560，面积不超过 1M，最后对齐到 32。
    const int short_side = std::min(width, height);
    const int long_side = std::max(width, height);
    float scale = std::max(1.f, kDetMinSide / static_cast<float>(short_side));
    scale = std::min(scale, kDetMaxSide / static_cast<float>(long_side));
    while (static_cast<float>(width) * height * scale * scale > gDetMaxArea && scale > .05f) {
        scale *= .9f;
    }
    const int det_width = multiple32(width * scale);
    const int det_height = multiple32(height * scale);

    RgbImage det_image;
    resizeRgb(image, det_image, det_width, det_height);
    std::vector<float> det_input = buildTensor(det_image, det_width, det_height, det_width, true);

    std::vector<float> map;
    std::vector<int64_t> map_shape;
    const std::vector<int64_t> det_input_shape = {1, 3, det_height, det_width};
    if (!runModel(g_det, g_det_in, g_det_out, det_input, det_input_shape, map, map_shape)) {
        return nullptr;
    }
    if (map_shape.size() != 4) return nullptr;
    const int map_height = static_cast<int>(map_shape[2]);
    const int map_width = static_cast<int>(map_shape[3]);
    if (map_width <= 0 || map_height <= 0) return nullptr;

    std::vector<TextLine> lines = detectLines(map, map_width, map_height);
    LOGI("ocr: input %dx%d det %dx%d map %dx%d lines %d conf=%.2f detTh=%.2f box=%.2f beam=%d",
         width, height, det_width, det_height, map_width, map_height,
         static_cast<int>(lines.size()), gRecMinConfidence, gDetThreshold, gDetBoxScore,
         gUseBeamSearch ? 1 : 0);

    // 单字模式：只认离画面中心最近的那一行，避免把旁边的字一起带进来。
    if (single && lines.size() > 1) {
        const float cx = static_cast<float>(map_width) / 2.f;
        const float cy = static_cast<float>(map_height) / 2.f;
        size_t best = 0;
        float best_dist = -1.f;
        for (size_t i = 0; i < lines.size(); i++) {
            const float dx = (lines[i].left + lines[i].right) / 2.f - cx;
            const float dy = (lines[i].top + lines[i].bottom) / 2.f - cy;
            const float dist = dx * dx + dy * dy;
            if (best_dist < 0.f || dist < best_dist) {
                best_dist = dist;
                best = i;
            }
        }
        const TextLine picked = lines[best];
        lines.clear();
        lines.push_back(picked);
    }

    // det 图坐标 → 原图坐标
    const float sx = static_cast<float>(width) / map_width;
    const float sy = static_cast<float>(height) / map_height;
    std::string text;
    for (size_t li = 0; li < lines.size(); li++) {
        const TextLine& line = lines[li];
        TextLine scaled;
        scaled.left = std::max(0.f, line.left * sx);
        scaled.top = std::max(0.f, line.top * sy);
        scaled.right = std::min(static_cast<float>(width - 1), line.right * sx);
        scaled.bottom = std::min(static_cast<float>(height - 1), line.bottom * sy);
        std::string value = readLine(image, scaled);
        LOGI("ocr: line %d box(%.0f,%.0f,%.0f,%.0f) -> %d chars",
             static_cast<int>(li), scaled.left, scaled.top,
             scaled.right, scaled.bottom, static_cast<int>(value.size()));
        if (value.empty()) continue;
        if (!text.empty()) text.append("\n");
        text.append(value);
    }
    LOGI("ocr: final text %d chars", static_cast<int>(text.size()));
    if (text.empty()) return nullptr;
    return env->NewStringUTF(text.c_str());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_osfans_trime_actions_ocr_OcrNative_nativeSetThresholds(JNIEnv* /*env*/,
                                                                jobject /*unused*/,
                                                                jfloat confidence,
                                                                jfloat det,
                                                                jfloat box_score) {
    if (confidence > 0.f && confidence < 1.f) gRecMinConfidence = confidence;
    if (det > 0.f && det < 1.f) gDetThreshold = det;
    if (box_score > 0.f && box_score < 1.f) gDetBoxScore = box_score;
    LOGI("thresholds: conf=%.2f det=%.2f box=%.2f", gRecMinConfidence, gDetThreshold, gDetBoxScore);
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_osfans_trime_actions_ocr_OcrNative_nativeRelease(JNIEnv* /*env*/, jobject /*unused*/) {
    std::lock_guard<std::mutex> lock(g_mutex);
    releaseSessions();
    g_alphabet.clear();
    LOGI("ocr models released");
}
