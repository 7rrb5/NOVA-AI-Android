package com.nova.ai.model

/**
 * Contract for on-device language-model runtimes.
 *
 * Implementations must never silently route prompts to a remote provider.
 * All methods are called from a worker thread, not the Android main thread.
 */
interface ModelProvider {
    fun load(modelPath: String, contextSize: Int = 4096): ModelLoadResult
    fun generate(prompt: String, options: GenerationOptions = GenerationOptions()): String
    fun cancel()
    fun unload()
    fun stats(): ModelRuntimeStats
}

data class GenerationOptions(
    val maxTokens: Int = 512,
    val temperature: Float = 0.7f,
    val topP: Float = 0.9f,
    val repeatPenalty: Float = 1.1f
) {
    init {
        require(maxTokens in 1..8192) { "maxTokens must be between 1 and 8192." }
        require(temperature in 0.0f..2.0f) { "temperature must be between 0 and 2." }
        require(topP in 0.0f..1.0f) { "topP must be between 0 and 1." }
        require(repeatPenalty in 0.5f..2.0f) { "repeatPenalty must be between 0.5 and 2." }
    }
}

sealed interface ModelLoadResult {
    data class Loaded(val modelName: String) : ModelLoadResult
    data class Failed(val reason: String) : ModelLoadResult
}

data class ModelRuntimeStats(
    val loaded: Boolean,
    val modelName: String? = null,
    val tokensPerSecond: Double? = null,
    val memoryBytes: Long? = null,
    val runtimeName: String = "none"
)
