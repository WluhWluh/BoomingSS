package com.mardous.booming.playback.separation

import android.os.Build
import android.os.Process

data class AbiGateResult(
    val allowed: Boolean,
    val processAbi: String?,
    val reason: String? = null,
)

/** Rejects unsupported ABIs before touching LiteRT classes, preventing x86 static init crashes. */
object SourceSeparationAbiGate {
    private val SUPPORTED_ABIS = setOf("arm64-v8a", "x86_64", "armeabi-v7a")

    fun checkCurrentProcess(): AbiGateResult {
        // Match process bitness so a 32-bit APK on a 64-bit device resolves to armeabi-v7a
        val candidates = if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS
        return evaluate(candidates.firstOrNull { it.isNotBlank() })
    }

    internal fun evaluate(processAbi: String?): AbiGateResult {
        if (processAbi == null) {
            return AbiGateResult(allowed = false, processAbi = null, reason = "Cannot determine process ABI")
        }
        if (processAbi in SUPPORTED_ABIS) {
            return AbiGateResult(allowed = true, processAbi = processAbi)
        }
        return AbiGateResult(allowed = false, processAbi = processAbi, reason = "Unsupported process ABI: $processAbi")
    }
}