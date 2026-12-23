package com.nova.ai.model

import java.io.File
import java.util.function.Consumer

/**
 * JNI boundary for the on-device llama.cpp runtime.
 * Generation runs on a worker thread and emits small text chunks as they are ready.
 */
class NativeLlamaCppProvider : ModelProvider {
    private var loaded = false
    private var loadedName: String? = null

    override fun load(modelPath: String, contextSize: Int): ModelLoadResult {
        if (contextSize !in 512..8192) {
            return ModelLoadResult.Failed("حجم السياق خارج النطاق المدعوم.")
        }
        val file = File(modelPath)
        if (!file.isFile || !file.extension.equals("gguf", ignoreCase = true)) {
            return ModelLoadResult.Failed("ملف GGUF غير موجود أو غير صالح.")
        }
        return try {
            System.loadLibrary("nova_llama")
            val result = nativeLoad(file.absolutePath, contextSize)
            if (result) {
                loaded = true
                loadedName = file.name
                ModelLoadResult.Loaded(file.name)
            } else {
                ModelLoadResult.Failed("تعذر على محرك llama.cpp تحميل النموذج.")
            }
        } catch (_: UnsatisfiedLinkError) {
            ModelLoadResult.Failed("محرك التشغيل المحلي غير مضمّن في هذا الإصدار.")
        } catch (error: Exception) {
            ModelLoadResult.Failed(error.message ?: "فشل تحميل النموذج.")
        }
    }

    override fun generate(prompt: String, options: GenerationOptions): String =
        generate(prompt, options) { }

    fun generate(
        prompt: String,
        options: GenerationOptions = GenerationOptions(),
        onChunk: (String) -> Unit
    ): String {
        check(loaded) { "لا يوجد نموذج محمّل." }
        require(prompt.isNotBlank()) { "النص المطلوب فارغ." }
        val callback = Consumer<String> { chunk ->
            if (chunk.isNotEmpty()) onChunk(chunk)
        }
        return nativeGenerate(
            prompt, options.maxTokens, options.temperature, options.topP,
            options.repeatPenalty, callback
        )
    }

    override fun cancel() {
        if (loaded) nativeCancel()
    }

    override fun unload() {
        if (loaded) runCatching { nativeUnload() }
        loaded = false
        loadedName = null
    }

    override fun stats(): ModelRuntimeStats =
        ModelRuntimeStats(loaded = loaded, modelName = loadedName, runtimeName = "llama.cpp")

    private external fun nativeLoad(path: String, contextSize: Int): Boolean
    private external fun nativeGenerate(
        prompt: String,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        repeatPenalty: Float,
        onChunk: Consumer<String>
    ): String
    private external fun nativeCancel()
    private external fun nativeUnload()
}
