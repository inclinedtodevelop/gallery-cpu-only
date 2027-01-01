/*
 * Copyright 2025 Google LLC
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

package com.google.ai.edge.gallery.data

import android.content.Context
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.os.Build
import com.google.ai.edge.litertlm.ModelInfo
import com.google.ai.edge.litertlm.Modality
import com.google.ai.edge.litertlm.NpuBrand
import java.io.File
import java.io.IOException

data class ComputeCapabilityReport(
  val coreCount: Int,
  val cpuDescription: String,
  val cpuCoreSpecs: String,
  val gpuDescription: String?,
  val npuDescription: String,
  val textBackends: List<Accelerator>,
  val visionBackends: List<Accelerator>,
  val audioBackends: List<Accelerator>,
) {
  fun summary(): String =
    buildString {
      appendLine("CPU: $cpuDescription; $coreCount logical cores; $cpuCoreSpecs")
      appendLine("Text CPU backend: ${backendStatus(Accelerator.CPU, textBackends)}")
      appendLine(
        "GPU: ${gpuDescription ?: "not detected by the graphics probe"}; " +
          "text ${backendStatus(Accelerator.GPU, textBackends)}; " +
          "vision ${backendStatus(Accelerator.GPU, visionBackends)}"
      )
      appendLine(
        "NPU: $npuDescription; text ${backendStatus(Accelerator.NPU, textBackends)}; " +
          "vision ${backendStatus(Accelerator.NPU, visionBackends)}"
      )
      appendLine("Audio backends: CPU only (${backendStatus(Accelerator.CPU, audioBackends)})")
      append("Device/model probes are preliminary; engine initialization verifies driver support.")
    }

  private fun backendStatus(accelerator: Accelerator, backends: List<Accelerator>): String =
    when {
      accelerator in backends -> "compatible candidate (model metadata and device probe passed)"
      accelerator == Accelerator.GPU && gpuDescription == null ->
        "unavailable: no hardware GPU was detected"
      accelerator == Accelerator.NPU -> "unavailable: $npuDescription"
      accelerator == Accelerator.CPU -> "unavailable: model file does not advertise CPU support"
      else -> "unavailable: not advertised by this model/device"
    }
}

object ComputeCapabilities {
  fun inspect(context: Context, model: Model): ComputeCapabilityReport {
    val coreCount = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
    val cpuDescription =
      File("/proc/cpuinfo")
        .takeIf { it.isFile }
        ?.useLines { lines ->
          lines
            .firstOrNull { it.startsWith("Hardware") || it.startsWith("model name") }
            ?.substringAfter(':')
            ?.trim()
        }
        .orEmpty()
        .ifBlank { "${Build.HARDWARE} / ${Build.SOC_MODEL}".trim(' ', '/') }
    val cpuCoreSpecs = detectCpuCoreSpecs(coreCount)
    val gpuDescription = detectGpu()
    var supportedText = emptyList<Accelerator>()
    var supportedVision = emptyList<Accelerator>()
    var supportedAudio = emptyList<Accelerator>()
    var npuBrand = ""
    var modelSoc = ""

    ModelInfo.from(model.getPath(context)).use { info ->
      supportedText = info.supportedBackends(Modality.TEXT).mapNotNull { it.toAccelerator() }
      if (model.supportImage) {
        supportedVision = info.supportedBackends(Modality.VISION).mapNotNull { it.toAccelerator() }
      }
      if (model.supportAudio) {
        supportedAudio = info.supportedBackends(Modality.AUDIO).mapNotNull { it.toAccelerator() }
      }
      npuBrand = info.npuBrand(Modality.TEXT).takeIf { it != NpuBrand.UNKNOWN }?.name.orEmpty()
      modelSoc = info.socName(Modality.TEXT).orEmpty()
    }

    val allowlisted = model.backendSpec.accelerators.toSet()
    val availableText =
      filterDetectedBackends(
        modelBackends = mapNpuForDevice(supportedText, allowlisted),
        allowlisted = allowlisted,
        gpuDescription = gpuDescription,
        modelSoc = modelSoc,
      )
    val availableVision =
      filterDetectedBackends(
        modelBackends = mapNpuForDevice(supportedVision, model.backendSpec.visionAccelerator),
        allowlisted = supportedVision.mapTo(mutableSetOf()) {
          if (it == Accelerator.NPU && model.backendSpec.visionAccelerator == Accelerator.TPU) {
            Accelerator.TPU
          } else {
            it
          }
        },
        gpuDescription = gpuDescription,
        modelSoc = modelSoc,
      )
    val availableAudio =
      filterDetectedBackends(
        modelBackends = supportedAudio,
        allowlisted = supportedAudio.toSet(),
        gpuDescription = gpuDescription,
        modelSoc = modelSoc,
      )
        .filter { it == Accelerator.CPU }
    val npuDetails =
      when {
        modelSoc.isBlank() || npuBrand.isBlank() ->
          "not confirmed (model/device NPU metadata is missing)"
        !socMatches(modelSoc, Build.SOC_MODEL) ->
          "not detected for this model (model requires $npuBrand $modelSoc; device reports ${Build.SOC_MODEL})"
        Accelerator.NPU !in availableText && Accelerator.TPU !in availableText ->
          "$npuBrand on ${Build.SOC_MODEL}; this model does not expose a usable NPU text backend"
        else -> "$npuBrand on ${Build.SOC_MODEL}; model and SoC match"
      }

    return ComputeCapabilityReport(
      coreCount = coreCount,
      cpuDescription = cpuDescription,
      cpuCoreSpecs = cpuCoreSpecs,
      gpuDescription = gpuDescription,
      npuDescription = npuDetails,
      textBackends = availableText,
      visionBackends = availableVision,
      audioBackends = availableAudio,
    )
  }

  private fun detectCpuCoreSpecs(coreCount: Int): String {
    val clusters =
      (0 until coreCount).mapNotNull { core ->
        val cpuDir = File("/sys/devices/system/cpu/cpu$core")
        val frequencyKHz =
          File(cpuDir, "cpufreq/cpuinfo_max_freq").readTextOrNull()?.toLongOrNull()
        val capacity = File(cpuDir, "cpu_capacity").readTextOrNull()?.toIntOrNull()
        if (frequencyKHz == null && capacity == null) null
        else (frequencyKHz?.let { "${it / 1000} MHz" } ?: "frequency unknown") to capacity
      }
    if (clusters.isEmpty()) return "per-core frequency data unavailable"
    return clusters
      .groupingBy { it.first to it.second }
      .eachCount()
      .entries
      .joinToString(", ") { (spec, count) ->
        val capacity = spec.second?.let { ", capacity $it" }.orEmpty()
        "$count cores at ${spec.first}$capacity"
      }
  }

  private fun File.readTextOrNull(): String? =
    try {
      if (isFile) readText().trim() else null
    } catch (_: IOException) {
      null
    }

  private fun filterDetectedBackends(
    modelBackends: List<Accelerator>,
    allowlisted: Set<Accelerator>,
    gpuDescription: String?,
    modelSoc: String,
  ): List<Accelerator> =
    modelBackends.filter { accelerator ->
      accelerator in allowlisted &&
        when (accelerator) {
          Accelerator.CPU -> true
          Accelerator.GPU -> gpuDescription != null
          Accelerator.NPU -> modelSoc.isNotBlank() && socMatches(modelSoc, Build.SOC_MODEL)
          Accelerator.TPU -> modelSoc.isNotBlank() && socMatches(modelSoc, Build.SOC_MODEL)
        }
    }

  private fun mapNpuForDevice(
    backends: List<Accelerator>,
    preferred: Accelerator,
  ): List<Accelerator> =
    backends.map {
      if (it == Accelerator.NPU && preferred == Accelerator.TPU) Accelerator.TPU else it
    }

  private fun mapNpuForDevice(
    backends: List<Accelerator>,
    allowlisted: Set<Accelerator>,
  ): List<Accelerator> =
    backends.map {
      if (it == Accelerator.NPU && Accelerator.TPU in allowlisted) Accelerator.TPU else it
    }

  private fun Any.toAccelerator(): Accelerator? {
    val typeName = "${javaClass.simpleName} $this".uppercase()
    return when {
      "CPU" in typeName -> Accelerator.CPU
      "GPU" in typeName -> Accelerator.GPU
      "NPU" in typeName -> Accelerator.NPU
      "TPU" in typeName -> Accelerator.TPU
      else -> null
    }
  }

  private fun socMatches(required: String, device: String): Boolean {
    val normalizedRequired = required.filter(Char::isLetterOrDigit).lowercase()
    val normalizedDevice = device.filter(Char::isLetterOrDigit).lowercase()
    return normalizedRequired.isNotBlank() &&
      normalizedDevice.isNotBlank() &&
      (normalizedRequired in normalizedDevice || normalizedDevice in normalizedRequired)
  }

  private fun detectGpu(): String? {
    val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    if (display == EGL14.EGL_NO_DISPLAY) return null
    val version = IntArray(2)
    if (!EGL14.eglInitialize(display, version, 0, version, 1)) return null

    var eglContext = EGL14.EGL_NO_CONTEXT
    var surface = EGL14.EGL_NO_SURFACE
    try {
      val configAttributes =
        intArrayOf(
          EGL14.EGL_RENDERABLE_TYPE,
          EGL14.EGL_OPENGL_ES2_BIT,
          EGL14.EGL_NONE,
        )
      val configs = arrayOfNulls<EGLConfig>(1)
      val configCount = IntArray(1)
      if (!EGL14.eglChooseConfig(display, configAttributes, 0, configs, 0, 1, configCount, 0)) {
        return null
      }
      val config = configs.firstOrNull() ?: return null
      eglContext =
        EGL14.eglCreateContext(
          display,
          config,
          EGL14.EGL_NO_CONTEXT,
          intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
          0,
        )
      if (eglContext == EGL14.EGL_NO_CONTEXT) return null
      surface =
        EGL14.eglCreatePbufferSurface(
          display,
          config,
          intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
          0,
        )
      if (
        surface == EGL14.EGL_NO_SURFACE ||
          !EGL14.eglMakeCurrent(display, surface, surface, eglContext)
      ) {
        return null
      }
      val renderer = GLES20.glGetString(GLES20.GL_RENDERER)?.trim().orEmpty()
      val versionString = GLES20.glGetString(GLES20.GL_VERSION)?.trim().orEmpty()
      if (renderer.isBlank() || renderer.contains("swiftshader", ignoreCase = true) ||
        renderer.contains("llvmpipe", ignoreCase = true)
      ) {
        return null
      }
      return "$renderer ($versionString)"
    } finally {
      EGL14.eglMakeCurrent(
        display,
        EGL14.EGL_NO_SURFACE,
        EGL14.EGL_NO_SURFACE,
        EGL14.EGL_NO_CONTEXT,
      )
      if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
      if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, eglContext)
      EGL14.eglTerminate(display)
    }
  }

  fun configureModel(model: Model, report: ComputeCapabilityReport): Map<String, Any> {
    val configs = model.configs.toMutableList()
    val values = model.configValues.toMutableMap()
    configs.removeAll {
      it.key == ConfigKeys.COMPUTE_DEVICE_INFO || it.key == ConfigKeys.CPU_AFFINITY_INFO
    }

    configureBackend(
      configs = configs,
      values = values,
      key = ConfigKeys.ACCELERATOR,
      available = report.textBackends,
      preferred = model.backendSpec.defaultAccelerator,
    )
    configureBackend(
      configs = configs,
      values = values,
      key = ConfigKeys.VISION_ACCELERATOR,
      available = report.visionBackends,
      preferred = model.backendSpec.visionAccelerator,
    )
    configureBackend(
      configs = configs,
      values = values,
      key = ConfigKeys.AUDIO_ACCELERATOR,
      available = report.audioBackends,
      preferred = model.backendSpec.audioAccelerator,
    )

    val cpuThreadsIndex = configs.indexOfFirst { it.key == ConfigKeys.CPU_THREADS }
    if (Accelerator.CPU !in report.textBackends) {
      if (cpuThreadsIndex >= 0) configs.removeAt(cpuThreadsIndex)
      values.remove(ConfigKeys.CPU_THREADS.label)
    } else {
      val cpuThreadsConfig =
        NumberSliderConfig(
          key = ConfigKeys.CPU_THREADS,
          sliderMin = 1f,
          sliderMax = report.coreCount.toFloat(),
          defaultValue = report.coreCount.toFloat(),
          valueType = ValueType.INT,
        )
      if (cpuThreadsIndex >= 0) configs[cpuThreadsIndex] = cpuThreadsConfig
      else configs.add(cpuThreadsConfig)
      val currentThreads = values[ConfigKeys.CPU_THREADS.label]?.toString()?.toFloatOrNull()
      if (currentThreads == null || currentThreads !in 1f..report.coreCount.toFloat()) {
        values[ConfigKeys.CPU_THREADS.label] = report.coreCount.toFloat()
      } else {
        values[ConfigKeys.CPU_THREADS.label] = currentThreads
      }
    }

    val infoConfigs =
      listOf(
        LabelConfig(ConfigKeys.COMPUTE_DEVICE_INFO, report.summary()),
        LabelConfig(
          ConfigKeys.CPU_AFFINITY_INFO,
          "LiteRT-LM 0.21 does not expose big-core thread pinning. CPU worker count is configurable, but physical core affinity cannot be selected.",
        ),
      )
    configs.addAll(0, infoConfigs)
    model.configs = configs
    return values
  }

  private fun configureBackend(
    configs: MutableList<Config>,
    values: MutableMap<String, Any>,
    key: ConfigKey,
    available: List<Accelerator>,
    preferred: Accelerator?,
  ) {
    val existingIndex = configs.indexOfFirst { it.key == key }
    if (existingIndex < 0) return
    if (available.isEmpty()) {
      configs.removeAt(existingIndex)
      values.remove(key.label)
      return
    }
    val options = available.map { it.label }
    val current = values[key.label]?.toString()
    val defaultValue =
      current?.takeIf { it in options }
        ?: preferred?.label?.takeIf { it in options }
        ?: options.first()
    configs[existingIndex] =
      SegmentedButtonConfig(key = key, defaultValue = defaultValue, options = options)
    values[key.label] = defaultValue
  }
}
