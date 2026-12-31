package com.bartixxx.oneplusarbchecker.utils

import android.content.Context
import android.util.Log
import java.io.File

/**
 * New root-mode ARB check.
 *
 * Reads every relevant signed bootloader partition present on the device,
 * parses each image with [ArbExtractor] (including hash-table v8 and embedded
 * ELF64 images) and reports the maximum ARB index. Checking only xbl_config
 * can miss an ARB bump that only landed in tz or another partition.
 *
 * Dead models (OnePlus 8 / 8 Pro / 8T NA) are checked on xbl_config only,
 * matching the checker's XBL_ONLY_MODELS rule.
 */
object RootArbChecker {
    private const val TAG = "ARB_CHECKER"

    val PARTITION_CANDIDATES = listOf(
        "xbl_config",
        "tz",
        "xbl",
        "abl",
        "uefi",
        "hyp",
        "keymaster",
        "xbl_ramdump"
    )

    // Dead models (OnePlus 8 / 8 Pro / 8T NA): xbl_config only.
    val XBL_ONLY_MODELS = setOf("IN2015", "IN2025", "KB2005")

    private const val MAX_PARTITION_BYTES = 10 * 1024 * 1024
    private const val DD_BLOCK_SIZE = 4096
    private const val DD_BLOCK_COUNT = MAX_PARTITION_BYTES / DD_BLOCK_SIZE

    data class RootArbResult(
        val arb: Int,
        val major: Int,
        val minor: Int,
        val partition: String,
        val partitions: Map<String, Int>
    )

    fun candidatesFor(model: String?, version: String? = null): List<String> {
        return if (isXblOnly(model, version)) {
            listOf("xbl_config")
        } else {
            PARTITION_CANDIDATES
        }
    }

    fun isXblOnly(model: String?, version: String? = null): Boolean {
        return listOf(model, version).any { value ->
            val prefix = value
                ?.trim()
                ?.substringBefore("_")
                ?.uppercase()
                .orEmpty()
            prefix in XBL_ONLY_MODELS
        }
    }

    fun checkRootArb(
        context: Context,
        model: String? = null,
        version: String? = null
    ): RootArbResult? {
        val parsed = linkedMapOf<String, ArbExtractor.ArbMetadata>()

        for (name in candidatesFor(model, version)) {
            val path = SystemUtils.getPartitionPath(name) ?: continue
            val tempFile = File(context.cacheDir, "root_arb_$name.img")
            try {
                tempFile.delete()
                if (!dumpPartition(path, tempFile)) {
                    Log.e(TAG, "Root ARB: failed to read present partition $name at $path")
                    // Fail closed: a max over a partial set could hide a bump.
                    return null
                }
                val metadata = ArbExtractor.parseFile(tempFile)
                if (metadata == null) {
                    if (name == "tz") {
                        Log.e(TAG, "Root ARB: tz present but ARB unparseable")
                        return null
                    }
                    Log.d(TAG, "Root ARB: $name present but ARB unparseable; skipping")
                    continue
                }
                parsed[name] = metadata
                Log.d(
                    TAG,
                    "Root ARB: $name -> arb=${metadata.arb} " +
                        "(major=${metadata.major}, minor=${metadata.minor})"
                )
            } finally {
                tempFile.delete()
            }
        }

        if (parsed.isEmpty()) {
            Log.e(TAG, "Root ARB: no candidate partition produced an ARB record")
            return null
        }

        val best = parsed.maxByOrNull { it.value.arb } ?: return null
        val bestMetadata = best.value
        val partitions = parsed.mapValues { it.value.arb }
        Log.d(TAG, "Root ARB: max=${bestMetadata.arb} from ${best.key}, partitions=$partitions")
        return RootArbResult(
            arb = bestMetadata.arb,
            major = bestMetadata.major,
            minor = bestMetadata.minor,
            partition = best.key,
            partitions = partitions
        )
    }

    private fun dumpPartition(path: String, output: File): Boolean {
        val command = "dd if='$path' of='${output.absolutePath}' " +
            "bs=$DD_BLOCK_SIZE count=$DD_BLOCK_COUNT 2>/dev/null"
        if (!SystemUtils.runRootCommand(command)) return false
        return output.exists() && output.length() > 0L
    }
}
