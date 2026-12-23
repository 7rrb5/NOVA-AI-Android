#include <jni.h>
#include "llama.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace {
std::mutex g_mutex;
std::once_flag g_backend_once;
llama_model * g_model = nullptr;
llama_context * g_context = nullptr;
const llama_vocab * g_vocab = nullptr;
std::atomic<bool> g_cancelled{false};
uint32_t g_context_size = 2048;

void throw_java(JNIEnv * env, const char * message) {
    jclass type = env->FindClass("java/lang/IllegalStateException");
    if (type != nullptr) env->ThrowNew(type, message);
}

bool is_complete_utf8(const std::string & value) {
    size_t i = 0;
    while (i < value.size()) {
        const uint8_t first = static_cast<uint8_t>(value[i]);
        size_t count = 0;
        uint32_t codepoint = 0;
        if (first <= 0x7F) { count = 1; codepoint = first; }
        else if ((first & 0xE0) == 0xC0) { count = 2; codepoint = first & 0x1F; }
        else if ((first & 0xF0) == 0xE0) { count = 3; codepoint = first & 0x0F; }
        else if ((first & 0xF8) == 0xF0) { count = 4; codepoint = first & 0x07; }
        else return false;
        if (i + count > value.size()) return false;
        for (size_t j = 1; j < count; ++j) {
            const uint8_t next = static_cast<uint8_t>(value[i + j]);
            if ((next & 0xC0) != 0x80) return false;
            codepoint = (codepoint << 6) | (next & 0x3F);
        }
        if ((count == 2 && codepoint < 0x80) ||
            (count == 3 && codepoint < 0x800) ||
            (count == 4 && codepoint < 0x10000) ||
            codepoint > 0x10FFFF ||
            (codepoint >= 0xD800 && codepoint <= 0xDFFF)) return false;
        i += count;
    }
    return true;
}

jstring to_java_string(JNIEnv * env, const std::string & value) {
    std::vector<jchar> utf16;
    utf16.reserve(value.size());
    size_t i = 0;
    while (i < value.size()) {
        const uint8_t first = static_cast<uint8_t>(value[i]);
        size_t count = 0;
        uint32_t cp = 0;
        if (first <= 0x7F) { count = 1; cp = first; }
        else if ((first & 0xE0) == 0xC0) { count = 2; cp = first & 0x1F; }
        else if ((first & 0xF0) == 0xE0) { count = 3; cp = first & 0x0F; }
        else if ((first & 0xF8) == 0xF0) { count = 4; cp = first & 0x07; }
        else { utf16.push_back(0xFFFD); ++i; continue; }

        bool valid = i + count <= value.size();
        if (valid) {
            for (size_t j = 1; j < count; ++j) {
                const uint8_t next = static_cast<uint8_t>(value[i + j]);
                if ((next & 0xC0) != 0x80) { valid = false; break; }
                cp = (cp << 6) | (next & 0x3F);
            }
        }
        if (valid) {
            valid = !((count == 2 && cp < 0x80) ||
                      (count == 3 && cp < 0x800) ||
                      (count == 4 && cp < 0x10000) ||
                      cp > 0x10FFFF ||
                      (cp >= 0xD800 && cp <= 0xDFFF));
        }
        if (!valid) { utf16.push_back(0xFFFD); ++i; continue; }
        if (cp <= 0xFFFF) {
            utf16.push_back(static_cast<jchar>(cp));
        } else {
            cp -= 0x10000;
            utf16.push_back(static_cast<jchar>(0xD800 + (cp >> 10)));
            utf16.push_back(static_cast<jchar>(0xDC00 + (cp & 0x3FF)));
        }
        i += count;
    }
    return env->NewString(utf16.data(), static_cast<jsize>(utf16.size()));
}

void emit_chunk(JNIEnv * env, jobject callback, jmethodID accept_method, const std::string & chunk) {
    if (callback == nullptr || accept_method == nullptr || chunk.empty()) return;
    jstring text = to_java_string(env, chunk);
    if (text == nullptr) return;
    env->CallVoidMethod(callback, accept_method, text);
    env->DeleteLocalRef(text);
}

std::string format_chat_prompt(const std::string & input) {
    const char * chat_template = llama_model_chat_template(g_model, nullptr);
    if (chat_template == nullptr || chat_template[0] == '\0') return input;

    llama_chat_message message{};
    message.role = "user";
    message.content = input.c_str();

    size_t capacity = std::max<size_t>(4096, input.size() * 4 + 2048);
    std::vector<char> buffer(capacity, '\0');
    int32_t written = llama_chat_apply_template(
        chat_template, &message, 1, true, buffer.data(), static_cast<int32_t>(buffer.size()));
    if (written < 0) return input;
    if (static_cast<size_t>(written) >= buffer.size()) {
        buffer.resize(static_cast<size_t>(written) + 1, '\0');
        written = llama_chat_apply_template(
            chat_template, &message, 1, true, buffer.data(), static_cast<int32_t>(buffer.size()));
        if (written < 0 || static_cast<size_t>(written) >= buffer.size()) return input;
    }
    return std::string(buffer.data(), static_cast<size_t>(written));
}

std::vector<llama_token> tokenize(const std::string & prompt) {
    const int32_t capacity = static_cast<int32_t>(std::max<size_t>(prompt.size() + 32, 128));
    std::vector<llama_token> tokens(static_cast<size_t>(capacity));
    int32_t count = llama_tokenize(g_vocab, prompt.c_str(),
        static_cast<int32_t>(prompt.size()), tokens.data(), capacity, true, true);
    if (count < 0) {
        tokens.resize(static_cast<size_t>(-count));
        count = llama_tokenize(g_vocab, prompt.c_str(),
            static_cast<int32_t>(prompt.size()), tokens.data(),
            static_cast<int32_t>(tokens.size()), true, true);
    }
    if (count <= 0) return {};
    tokens.resize(static_cast<size_t>(count));
    return tokens;
}

bool fill_batch(llama_batch_ext * batch, const llama_token * tokens,
                size_t count, llama_pos start_position, bool output_last) {
    llama_batch_ext_clear(batch);
    for (size_t i = 0; i < count; ++i) {
        const int32_t index = llama_batch_ext_add_token(batch, 0, tokens[i]);
        if (index < 0) return false;
        const llama_pos position = start_position + static_cast<llama_pos>(i);
        if (!llama_batch_ext_set_pos(batch, index, &position)) return false;
        if (!llama_batch_ext_set_output_logits(batch, index, output_last && i + 1 == count)) return false;
    }
    return count > 0;
}

std::string token_piece(llama_token token) {
    std::vector<char> buffer(128);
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
    if (path == nullptr || context_size < 512 || context_size > 8192) return JNI_FALSE;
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
    model_params.n_gpu_layers = 0;
    g_model = llama_model_load_from_file(model_path.c_str(), model_params);
    if (g_model == nullptr) return JNI_FALSE;

    const unsigned int cores = std::max(1u, std::thread::hardware_concurrency());
    const int generation_threads = static_cast<int>(std::clamp((cores + 2u) / 3u, 1u, 3u));
    const int batch_threads = std::max(1, generation_threads - 1);

    auto context_params = llama_context_default_params();
    context_params.n_ctx = static_cast<uint32_t>(context_size);
    context_params.n_batch = 128;
    context_params.n_ubatch = 128;
    context_params.n_threads = generation_threads;
    context_params.n_threads_batch = batch_threads;
    g_context = llama_init_from_model(g_model, context_params);
    if (g_context == nullptr) {
        llama_model_free(g_model);
        g_model = nullptr;
        return JNI_FALSE;
    }
    g_vocab = llama_model_get_vocab(g_model);
    g_context_size = static_cast<uint32_t>(context_size);
    g_cancelled.store(false);
    return JNI_TRUE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_nova_ai_model_NativeLlamaCppProvider_nativeGenerate(
    JNIEnv * env, jobject, jstring prompt, jint max_tokens,
    jfloat temperature, jfloat top_p, jfloat repeat_penalty, jobject on_chunk) {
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
    if (input.empty() || max_tokens < 1 || max_tokens > 512 ||
        temperature < 0.0f || temperature > 2.0f ||
        top_p <= 0.0f || top_p > 1.0f ||
        repeat_penalty < 0.5f || repeat_penalty > 2.0f) {
        throw_java(env, "إعدادات التوليد غير صالحة.");
        return nullptr;
    }

    jclass callback_class = on_chunk != nullptr ? env->GetObjectClass(on_chunk) : nullptr;
    jmethodID accept_method = callback_class != nullptr
        ? env->GetMethodID(callback_class, "accept", "(Ljava/lang/Object;)V")
        : nullptr;
    if (callback_class != nullptr) env->DeleteLocalRef(callback_class);

    g_cancelled.store(false);
    llama_memory_clear(llama_get_memory(g_context), true);

    const std::string formatted_prompt = format_chat_prompt(input);
    const auto tokens = tokenize(formatted_prompt);
    if (tokens.empty() || tokens.size() >= g_context_size) {
        throw_java(env, "تعذر ترميز الطلب أو أن النص أطول من سعة السياق.");
        return nullptr;
    }

    llama_batch_ext * batch = llama_batch_ext_init(g_context);
    if (batch == nullptr) {
        throw_java(env, "تعذر تجهيز ذاكرة المعالجة.");
        return nullptr;
    }

    bool prompt_ok = true;
    constexpr size_t kBatchTokens = 128;
    llama_pos position = 0;
    for (size_t offset = 0; offset < tokens.size(); offset += kBatchTokens) {
        const size_t count = std::min(kBatchTokens, tokens.size() - offset);
        const bool is_final_prompt_batch = offset + count == tokens.size();
        if (!fill_batch(batch, tokens.data() + offset, count, position, is_final_prompt_batch) ||
            llama_process(g_context, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) {
            prompt_ok = false;
            break;
        }
        position += static_cast<llama_pos>(count);
        if (g_cancelled.load()) break;
    }

    if (!prompt_ok || g_cancelled.load()) {
        llama_batch_ext_free(batch);
        if (!prompt_ok) throw_java(env, "فشل تجهيز نص الطلب داخل المحرك المحلي.");
        return to_java_string(env, "");
    }

    const int32_t vocab_size = llama_vocab_n_tokens(g_vocab);
    auto sampler_params = llama_sampler_chain_default_params();
    auto sampler = llama_sampler_chain_init(sampler_params);
    if (sampler == nullptr) {
        llama_batch_ext_free(batch);
        throw_java(env, "تعذر تهيئة أخذ عينات النص.");
        return nullptr;
    }

    // Top-K first keeps later sampling operations small and avoids sorting the full vocabulary.
    llama_sampler_chain_add(sampler, llama_sampler_init_top_k(40));
    llama_sampler_chain_add(sampler, llama_sampler_init_penalties(
        vocab_size, 48, repeat_penalty, 0.0f, 0.0f));
    llama_sampler_chain_add(sampler, llama_sampler_init_top_p(top_p, 1));
    llama_sampler_chain_add(sampler, llama_sampler_init_temp(temperature));
    llama_sampler_chain_add(sampler, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    const size_t prompt_history_start = tokens.size() > 48 ? tokens.size() - 48 : 0;
    for (size_t i = prompt_history_start; i < tokens.size(); ++i) {
        llama_sampler_accept(sampler, tokens[i]);
    }

    std::string output;
    std::string pending_chunk;
    output.reserve(static_cast<size_t>(max_tokens) * 8);
    pending_chunk.reserve(128);
    int tokens_since_emit = 0;
    auto last_emit = std::chrono::steady_clock::now();

    for (int step = 0; step < max_tokens && position < static_cast<llama_pos>(g_context_size); ++step) {
        if (g_cancelled.load()) break;
        const llama_token next = llama_sampler_sample(sampler, g_context, -1);
        if (next == LLAMA_TOKEN_NULL || llama_vocab_is_eog(g_vocab, next)) break;

        const std::string piece = token_piece(next);
        output += piece;
        pending_chunk += piece;
        ++tokens_since_emit;

        const auto now = std::chrono::steady_clock::now();
        const bool time_to_emit =
            std::chrono::duration_cast<std::chrono::milliseconds>(now - last_emit).count() >= 100;
        if (on_chunk != nullptr && (tokens_since_emit >= 4 || time_to_emit) &&
            is_complete_utf8(pending_chunk)) {
            emit_chunk(env, on_chunk, accept_method, pending_chunk);
            pending_chunk.clear();
            tokens_since_emit = 0;
            last_emit = now;
        }

        if (step + 1 < max_tokens && position < static_cast<llama_pos>(g_context_size)) {
            if (!fill_batch(batch, &next, 1, position, true) ||
                llama_process(g_context, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) {
                break;
            }
            ++position;
        }
    }

    if (on_chunk != nullptr && !pending_chunk.empty() && is_complete_utf8(pending_chunk)) {
        emit_chunk(env, on_chunk, accept_method, pending_chunk);
    }

    llama_sampler_free(sampler);
    llama_batch_ext_free(batch);
    return to_java_string(env, output);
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
