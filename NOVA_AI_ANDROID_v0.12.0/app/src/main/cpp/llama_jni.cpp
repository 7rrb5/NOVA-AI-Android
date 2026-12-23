#include <jni.h>
#include "llama.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <mutex>
#include <numeric>
#include <random>
#include <string>
#include <vector>

namespace {
std::mutex g_mutex;
std::once_flag g_backend_once;
llama_model * g_model = nullptr;
llama_context * g_context = nullptr;
const llama_vocab * g_vocab = nullptr;
std::atomic<bool> g_cancelled{false};
uint32_t g_context_size = 4096;

void throw_java(JNIEnv * env, const char * message) {
    jclass type = env->FindClass("java/lang/IllegalStateException");
    if (type != nullptr) env->ThrowNew(type, message);
}

std::vector<llama_token> tokenize(const std::string & prompt) {
    const int32_t capacity = static_cast<int32_t>(std::max<size_t>(prompt.size() + 32, 128));
    std::vector<llama_token> tokens(static_cast<size_t>(capacity));
    int32_t count = llama_tokenize(g_vocab, prompt.c_str(),
        static_cast<int32_t>(prompt.size()), tokens.data(), capacity, true, false);
    if (count < 0) {
        tokens.resize(static_cast<size_t>(-count));
        count = llama_tokenize(g_vocab, prompt.c_str(),
            static_cast<int32_t>(prompt.size()), tokens.data(),
            static_cast<int32_t>(tokens.size()), true, false);
    }
    if (count <= 0) return {};
    tokens.resize(static_cast<size_t>(count));
    return tokens;
}

bool process_token(llama_token token, llama_pos position, bool output_logits) {
    llama_batch_ext * batch = llama_batch_ext_init(g_context);
    if (batch == nullptr) return false;
    const int32_t index = llama_batch_ext_add_token(batch, 0, token);
    bool configured = index >= 0;
    if (configured) configured = llama_batch_ext_set_pos(batch, index, &position);
    if (configured) configured = llama_batch_ext_set_output_logits(batch, index, output_logits);
    const int32_t result = configured
        ? llama_process(g_context, LLAMA_PROCESS_TYPE_DECODE, batch)
        : -1;
    llama_batch_ext_free(batch);
    return result == 0;
}

llama_token sample_token(const float * logits, int32_t vocab_size, float temperature,
                         float top_p, std::mt19937 & rng) {
    if (logits == nullptr || vocab_size <= 0) return LLAMA_TOKEN_NULL;
    if (temperature <= 0.001f) {
        return static_cast<llama_token>(std::max_element(logits, logits + vocab_size) - logits);
    }

    struct Candidate { llama_token id; double weight; };
    std::vector<Candidate> candidates;
    candidates.reserve(static_cast<size_t>(vocab_size));
    const float max_logit = *std::max_element(logits, logits + vocab_size);
    double total = 0.0;
    for (int32_t i = 0; i < vocab_size; ++i) {
        const double weight = std::exp((static_cast<double>(logits[i]) - max_logit) / temperature);
        if (std::isfinite(weight) && weight > 0.0) {
            candidates.push_back({static_cast<llama_token>(i), weight});
            total += weight;
        }
    }
    if (candidates.empty() || total <= 0.0) return LLAMA_TOKEN_NULL;

    std::sort(candidates.begin(), candidates.end(),
        [](const Candidate & a, const Candidate & b) { return a.weight > b.weight; });

    const double cutoff = std::clamp(static_cast<double>(top_p), 0.01, 1.0) * total;
    double cumulative = 0.0;
    size_t keep = 0;
    do {
        cumulative += candidates[keep].weight;
        ++keep;
    } while (keep < candidates.size() && cumulative < cutoff);
    candidates.resize(keep);

    std::vector<double> weights;
    weights.reserve(candidates.size());
    for (const auto & item : candidates) weights.push_back(item.weight);
    std::discrete_distribution<size_t> distribution(weights.begin(), weights.end());
    return candidates[distribution(rng)].id;
}

std::string token_piece(llama_token token) {
    std::vector<char> buffer(256);
    int32_t size = llama_token_to_piece(g_vocab, token, buffer.data(),
        static_cast<int32_t>(buffer.size()), 0, true);
    if (size < 0) {
        buffer.resize(static_cast<size_t>(-size));
        size = llama_token_to_piece(g_vocab, token, buffer.data(),
            static_cast<int32_t>(buffer.size()), 0, true);
    }
    if (size <= 0) return {};
    return std::string(buffer.data(), static_cast<size_t>(size));
}
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_nova_ai_model_NativeLlamaCppProvider_nativeLoad(
    JNIEnv * env, jobject, jstring path, jint context_size) {
    if (path == nullptr || context_size < 512 || context_size > 32768) return JNI_FALSE;
    const char * chars = env->GetStringUTFChars(path, nullptr);
    if (chars == nullptr) return JNI_FALSE;
    const std::string model_path(chars);
    env->ReleaseStringUTFChars(path, chars);

    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_context != nullptr) { llama_free(g_context); g_context = nullptr; }
    if (g_model != nullptr) { llama_model_free(g_model); g_model = nullptr; }
    g_vocab = nullptr;

    std::call_once(g_backend_once, [] { llama_backend_init(); });
    auto model_params = llama_model_default_params();
    model_params.n_gpu_layers = 0; // Portable CPU baseline; GPU backends can be added separately.
    g_model = llama_model_load_from_file(model_path.c_str(), model_params);
    if (g_model == nullptr) return JNI_FALSE;

    auto context_params = llama_context_default_params();
    context_params.n_ctx = static_cast<uint32_t>(context_size);
    context_params.n_batch = 512;
    context_params.n_ubatch = 512;
    context_params.n_threads = 4;
    context_params.n_threads_batch = 4;
    g_context = llama_init_from_model(g_model, context_params);
    if (g_context == nullptr) {
        llama_model_free(g_model);
        g_model = nullptr;
        return JNI_FALSE;
    }
    g_vocab = llama_model_get_vocab(g_model);
    g_context_size = context_size;
    g_cancelled.store(false);
    return JNI_TRUE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_nova_ai_model_NativeLlamaCppProvider_nativeGenerate(
    JNIEnv * env, jobject, jstring prompt, jint max_tokens,
    jfloat temperature, jfloat top_p, jfloat repeat_penalty) {
    if (prompt == nullptr) {
        throw_java(env, "النص المطلوب فارغ.");
        return nullptr;
    }
    const char * chars = env->GetStringUTFChars(prompt, nullptr);
    if (chars == nullptr) return nullptr;
    const std::string input(chars);
    env->ReleaseStringUTFChars(prompt, chars);

    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_context == nullptr || g_model == nullptr || g_vocab == nullptr) {
        throw_java(env, "لم يتم تحميل نموذج محلي.");
        return nullptr;
    }
    if (input.empty() || max_tokens < 1 || max_tokens > 8192 ||
        temperature < 0.0f || temperature > 2.0f ||
        top_p <= 0.0f || top_p > 1.0f ||
        repeat_penalty < 0.5f || repeat_penalty > 2.0f) {
        throw_java(env, "إعدادات التوليد غير صالحة.");
        return nullptr;
    }

    g_cancelled.store(false);
    llama_memory_clear(llama_get_memory(g_context), true);
    const auto tokens = tokenize(input);
    if (tokens.empty() || tokens.size() >= g_context_size) {
        throw_java(env, "تعذر ترميز الطلب أو أن النص أطول من سعة السياق.");
        return nullptr;
    }

    llama_pos position = 0;
    for (size_t i = 0; i < tokens.size(); ++i) {
        if (g_cancelled.load()) return env->NewStringUTF("");
        if (!process_token(tokens[i], position++, i + 1 == tokens.size())) {
            throw_java(env, "فشل معالجة نص الإدخال داخل المحرك المحلي.");
            return nullptr;
        }
    }

    const int32_t vocab_size = llama_vocab_n_tokens(g_vocab);
    std::mt19937 rng(std::random_device{}());
    std::vector<llama_token> recent;
    recent.reserve(64);
    const size_t history_start = tokens.size() > 64 ? tokens.size() - 64 : 0;
    for (size_t i = history_start; i < tokens.size(); ++i) recent.push_back(tokens[i]);

    std::string output;
    for (int step = 0; step < max_tokens && position < static_cast<llama_pos>(g_context_size); ++step) {
        if (g_cancelled.load()) break;
        const float * logits = llama_get_logits_ith(g_context, -1);
        if (logits == nullptr) break;

        std::vector<float> adjusted(logits, logits + vocab_size);
        if (repeat_penalty != 1.0f) {
            for (llama_token previous : recent) {
                if (previous < 0 || previous >= vocab_size) continue;
                float & value = adjusted[static_cast<size_t>(previous)];
                value = value <= 0.0f ? value * repeat_penalty : value / repeat_penalty;
            }
        }
        const llama_token next = sample_token(adjusted.data(), vocab_size,
            temperature, top_p, rng);
        if (next == LLAMA_TOKEN_NULL || llama_vocab_is_eog(g_vocab, next)) break;

        output += token_piece(next);
        recent.push_back(next);
        if (recent.size() > 64) recent.erase(recent.begin());

        if (step + 1 < max_tokens && position < static_cast<llama_pos>(g_context_size)) {
            if (!process_token(next, position++, true)) break;
        }
    }
    return env->NewStringUTF(output.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_nova_ai_model_NativeLlamaCppProvider_nativeCancel(JNIEnv *, jobject) {
    g_cancelled.store(true);
}

extern "C" JNIEXPORT void JNICALL
Java_com_nova_ai_model_NativeLlamaCppProvider_nativeUnload(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(g_mutex);
    g_cancelled.store(true);
    if (g_context != nullptr) { llama_free(g_context); g_context = nullptr; }
    if (g_model != nullptr) { llama_model_free(g_model); g_model = nullptr; }
    g_vocab = nullptr;
}
