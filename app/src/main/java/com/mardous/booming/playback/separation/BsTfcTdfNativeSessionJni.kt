package com.mardous.booming.playback.separation

internal interface BsTfcTdfNativeBridge {
    fun create(modelPath: String, numThreads: Int): Long
    fun configurePairCount(handle: Long, pairCount: Int)
    fun runPair(
        handle: Long,
        pairIndex: Int,
        packedIn: FloatArray,
        envIn: FloatArray,
        vocalOut: FloatArray,
    )
    fun resetPairCache(handle: Long, pairIndex: Int)
    fun resetCaches(handle: Long)
    fun getExecutionPlanNodes(handle: Long): Int
    fun destroy(handle: Long)
}

/**
 * Native JNI declarations bound to `libbs_tfc_tdf_cpu.so`.
 *
 * Class and method names are kept by ProGuard/R8 rules to match the library's version-script exports.
 */
internal object BsTfcTdfNativeSessionJni {
    private const val NATIVE_LIBRARY_NAME = "bs_tfc_tdf_cpu"

    private val loadLock = Any()

    @Volatile
    private var libraryLoaded = false

    fun ensureLoaded() {
        if (libraryLoaded) return
        synchronized(loadLock) {
            if (!libraryLoaded) {
                System.loadLibrary(NATIVE_LIBRARY_NAME)
                libraryLoaded = true
            }
        }
    }

    @JvmStatic
    external fun nativeCreate(modelPath: String, numThreads: Int): Long

    @JvmStatic
    external fun nativeConfigurePairCount(handle: Long, pairCount: Int)

    @JvmStatic
    external fun nativeRunPair(
        handle: Long,
        pairIndex: Int,
        packedIn: FloatArray,
        envIn: FloatArray,
        vocalOut: FloatArray,
    )

    @JvmStatic
    external fun nativeResetPairCache(handle: Long, pairIndex: Int)

    @JvmStatic
    external fun nativeResetCaches(handle: Long)

    @JvmStatic
    external fun nativeGetExecutionPlanNodes(handle: Long): Int

    @JvmStatic
    external fun nativeDestroy(handle: Long)
}

internal object DefaultBsTfcTdfNativeBridge : BsTfcTdfNativeBridge {
    override fun create(modelPath: String, numThreads: Int): Long {
        BsTfcTdfNativeSessionJni.ensureLoaded()
        return BsTfcTdfNativeSessionJni.nativeCreate(modelPath, numThreads)
    }

    override fun configurePairCount(handle: Long, pairCount: Int) {
        BsTfcTdfNativeSessionJni.nativeConfigurePairCount(handle, pairCount)
    }

    override fun runPair(
        handle: Long,
        pairIndex: Int,
        packedIn: FloatArray,
        envIn: FloatArray,
        vocalOut: FloatArray,
    ) {
        BsTfcTdfNativeSessionJni.nativeRunPair(handle, pairIndex, packedIn, envIn, vocalOut)
    }

    override fun resetPairCache(handle: Long, pairIndex: Int) {
        BsTfcTdfNativeSessionJni.nativeResetPairCache(handle, pairIndex)
    }

    override fun resetCaches(handle: Long) {
        BsTfcTdfNativeSessionJni.nativeResetCaches(handle)
    }

    override fun getExecutionPlanNodes(handle: Long): Int {
        return BsTfcTdfNativeSessionJni.nativeGetExecutionPlanNodes(handle)
    }

    override fun destroy(handle: Long) {
        BsTfcTdfNativeSessionJni.nativeDestroy(handle)
    }
}