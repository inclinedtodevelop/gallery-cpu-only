/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.ai.edge.gallery.common.metrics

import android.util.Log
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.proto.LlmConfig
import java.util.Locale
import kotlin.time.Duration

private const val TAG = "AGMetricsLogger"

/**
 * Local inference metrics logger that provides:
 *
 * 1. Logging to device log for debugging.
 */
internal class MetricsLogger(internal val model: Model, internal val taskId: String) {

  internal fun formatSamplerConfig(llmConfig: LlmConfig): String {
    return buildString {
        if (llmConfig.defaultTopk > 0) append("top_k=${llmConfig.defaultTopk}, ")
        if (llmConfig.defaultTopp > 0f) {
          append("top_p=%.2f, ".format(Locale.US, llmConfig.defaultTopp))
        }
        if (llmConfig.defaultTemperature > 0f) {
          append("temp=%.2f, ".format(Locale.US, llmConfig.defaultTemperature))
        }
        if (llmConfig.defaultMaxTokens > 0) {
          append("max_tokens=${llmConfig.defaultMaxTokens}, ")
        }
      }
      .trimEnd(',', ' ')
  }

  internal fun formatModelCapabilities(llmConfig: LlmConfig): String {
    val thinking = if (llmConfig.supportThinking) 1 else 0
    val specDecode = if (llmConfig.supportSpeculativeDecoding) 1 else 0
    val image = if (llmConfig.supportImage) 1 else 0
    val audio = if (llmConfig.supportAudio) 1 else 0
    return "thinking=$thinking, spec_decode=$specDecode, image=$image, audio=$audio"
  }

  private fun formatStatus(status: InferenceStatus): String {
    var message: String = status.code.name
    val hasCancellation =
      status.cancellationReason != CancellationReason.CANCELLATION_REASON_UNSPECIFIED
    val hasError = status.errorMessage.isNotEmpty()
    when {
      hasCancellation && hasError ->
        message += " (${status.cancellationReason.name}, ${status.errorMessage})"
      hasCancellation -> message += " (${status.cancellationReason.name})"
      hasError -> message += " (${status.errorMessage})"
    }
    return message
  }

  private fun formatLatency(latency: LatencyMetrics): String {
    return buildString {
      append(
        "total=${if (latency.hasTotalLatencyMs()) "${latency.totalLatencyMs} ms" else "N/A"}, "
      )
      append("ttft=${if (latency.hasTtftMs()) "${latency.ttftMs} ms" else "N/A"}, ")
      append(
        "decode=${if (latency.hasDecodeDurationMs()) "${latency.decodeDurationMs} ms" else "N/A"}, "
      )
      append(
        "prefill=${if (latency.hasPrefillSpeedTps()) "%.2f tps".format(Locale.US, latency.prefillSpeedTps) else "N/A"}, "
      )
      append(
        "decode_speed=${if (latency.hasDecodeSpeedTps()) "%.2f tps".format(Locale.US, latency.decodeSpeedTps) else "N/A"}"
      )
    }
  }

  private fun formatTokens(tokens: TurnTokenMetrics): String {
    return buildString {
      append("prompt=${if (tokens.hasPromptTokens()) tokens.promptTokens.toString() else "N/A"}, ")
      append("output=${if (tokens.hasOutputTokens()) tokens.outputTokens.toString() else "N/A"}, ")
      append("turn_total=${if (tokens.hasTotalTokens()) tokens.totalTokens.toString() else "N/A"}")
    }
  }

  private fun formatContext(tokenContext: ContextMetrics): String {
    return buildString {
      append(
        "consumed=${if (tokenContext.hasConsumedContextTokens()) tokenContext.consumedContextTokens.toString() else "N/A"}, "
      )
      append(
        "max=${if (tokenContext.hasMaxContextTokens()) tokenContext.maxContextTokens.toString() else "N/A"}"
      )
    }
  }

  private fun formatMemory(memory: MemoryMetrics): String {
    return buildString {
      append(
        "peak=${if (memory.hasPeakMemoryMb()) "%.2f MB".format(Locale.US, memory.peakMemoryMb) else "N/A"}, "
      )
      append(
        "avg=${if (memory.hasAverageMemoryMb()) "%.2f MB".format(Locale.US, memory.averageMemoryMb) else "N/A"}"
      )
    }
  }

  /**
   * Logs model initialization metrics locally based on the current [Model.initStatusFlow] state
   * (`Initialized` or `Failed`) and active [Model] configuration.
   */
  fun logModelInitialization() {
    val (status, initDuration, errorMessage) =
      when (val initStatus = model.initStatusFlow.value) {
        is Model.InitializationStatus.Initialized ->
          Triple(InferenceStatus.Code.SUCCESS, initStatus.duration, null)
        is Model.InitializationStatus.Failed ->
          Triple(InferenceStatus.Code.ERROR, initStatus.duration, initStatus.error.message)
        else -> return
      }
    val llmConfig = model.toLlmConfig()
    logModelInitToLogcat(initDuration, status, llmConfig, errorMessage)
  }

  /** Logs model initialization telemetry to Logcat for debugging. */
  internal fun logModelInitToLogcat(
    initDuration: Duration,
    status: InferenceStatus.Code,
    llmConfig: LlmConfig,
    errorMessage: String? = null,
  ) {
    val accelerator = model.currentAccelerator?.name ?: "N/A"
    Log.d(
      TAG,
      "[Model Init Telemetry]\n" +
        "  • Model:         ${model.name}\n" +
        "  • Accelerator:   $accelerator\n" +
        "  • Task:          ${taskId}\n" +
        "  • Status:        ${status.name}${if (!errorMessage.isNullOrEmpty()) " ($errorMessage)" else ""}\n" +
        "  • Duration:      ${initDuration.inWholeMilliseconds} ms\n" +
        "  • SamplerConfig: ${formatSamplerConfig(llmConfig).ifEmpty { "N/A" }}\n" +
        "  • Capabilities:  ${formatModelCapabilities(llmConfig)}",
    )
  }

  /** Logs turn-end inference metrics locally. */
  fun logMetrics(metrics: InferenceMetrics, isLiveMetricsEnabled: Boolean) {
    logToLogcat(metrics, isLiveMetricsEnabled = isLiveMetricsEnabled)
  }

  /** Logs the turn-end inference metrics to Logcat for debugging. */
  internal fun logToLogcat(metrics: InferenceMetrics, isLiveMetricsEnabled: Boolean) {
    Log.d(
      TAG,
      "[Inference Telemetry]\n" +
        "  • Task:          ${taskId} (Model: ${model.name}, Accelerator: ${metrics.metadata.accelerator})\n" +
        "  • Turn:          ${metrics.inference.turnIndex}\n" +
        "  • Status:        ${if (metrics.inference.hasStatus()) formatStatus(metrics.inference.status) else "N/A"}\n" +
        "  • Live Metrics:  ${if (isLiveMetricsEnabled) "on" else "off"}\n" +
        "  • Latency:       ${if (metrics.inference.hasLatency()) formatLatency(metrics.inference.latency) else "N/A"}\n" +
        "  • Tokens:        ${if (metrics.inference.hasTokens()) formatTokens(metrics.inference.tokens) else "N/A"}\n" +
        "  • Context:       ${if (metrics.inference.hasContext()) formatContext(metrics.inference.context) else "N/A"}\n" +
        "  • Memory:        ${if (metrics.hasMemory()) formatMemory(metrics.memory) else "N/A"}",
    )
  }
}
