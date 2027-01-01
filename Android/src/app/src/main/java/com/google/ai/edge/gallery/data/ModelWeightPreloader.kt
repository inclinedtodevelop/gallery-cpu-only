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

import android.app.ActivityManager
import android.content.Context
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap

object ModelWeightPreloader {
  private const val CHUNK_SIZE_BYTES = 256L * 1024 * 1024
  private const val PAGE_SIZE_BYTES = 4096
  private val mappings = ConcurrentHashMap<String, List<MappedByteBuffer>>()

  @Throws(IOException::class)
  fun preload(context: Context, modelPath: String, modelKey: String) {
    if (mappings.containsKey(modelKey)) return
    val modelFile = File(modelPath)
    if (!modelFile.isFile || modelFile.length() <= 0L) {
      throw IOException("Cannot preload model weights: model file is missing or empty.")
    }

    val memoryInfo = ActivityManager.MemoryInfo()
    context.getSystemService(ActivityManager::class.java).getMemoryInfo(memoryInfo)
    if (modelFile.length() > memoryInfo.availMem / 2) {
      throw IOException(
        "Not enough currently available RAM to preload this model safely. " +
          "Choose demand-page from disk or close other apps and try again."
      )
    }

    val newMappings = mutableListOf<MappedByteBuffer>()
    RandomAccessFile(modelFile, "r").use { file ->
      val channel = file.channel
      var offset = 0L
      while (offset < channel.size()) {
        val chunkLength = minOf(CHUNK_SIZE_BYTES, channel.size() - offset)
        val mapping = channel.map(FileChannel.MapMode.READ_ONLY, offset, chunkLength)
        for (pageOffset in 0 until chunkLength step PAGE_SIZE_BYTES.toLong()) {
          mapping.get(pageOffset.toInt())
        }
        newMappings.add(mapping)
        offset += chunkLength
      }
    }
    mappings[modelKey] = newMappings
  }

  fun release(modelKey: String) {
    mappings.remove(modelKey)
  }
}
