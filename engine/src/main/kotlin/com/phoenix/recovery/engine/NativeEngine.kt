package com.phoenix.recovery.engine

import com.phoenix.recovery.core.json.MiniJson
import com.phoenix.recovery.core.json.NativeResults
import com.phoenix.recovery.core.model.MediaFacts

/** Raw JNI surface (see engine/src/main/cpp/jni/jni_bridge.cpp). Use [RecoveryEngine] instead. */
internal object NativeEngine {
    init {
        System.loadLibrary("phoenix")
    }

    external fun version(): String
    external fun analyzeFd(fd: Int, offset: Long, length: Long): String
    external fun volumeInfo(fd: Int): String
    external fun scanVolume(fd: Int, partitionOffset: Long, includeLive: Boolean): String
    external fun carveStart(
        fd: Int, start: Long, end: Long, alignment: Int, threads: Int, partitionOffset: Long,
        allSpace: Boolean, keepDamaged: Boolean,
    ): Long
    external fun carvePoll(handle: Long, maxHits: Int): String
    external fun carveControl(handle: Long, state: Int, throttleMs: Int)
    external fun carveRelease(handle: Long)
}

class EngineException(msg: String) : RuntimeException(msg)

private fun checkError(json: String): String {
    if (json.startsWith("{\"error\"")) throw EngineException(MiniJson.obj(json)["error"] as? String ?: "engine error")
    return json
}

/**
 * Typed, read-only access to the native engine. All descriptors must be opened read-only; the engine
 * duplicates them, never writes, and never closes the caller's descriptor.
 */
object RecoveryEngine {
    val version: String by lazy { NativeEngine.version() }

    /** Validates the media starting at [offset]; [length] <= 0 means to the end of the descriptor. */
    fun analyze(fd: Int, offset: Long = 0, length: Long = 0): MediaFacts =
        NativeResults.facts(checkError(NativeEngine.analyzeFd(fd, offset, length)))

    fun volumeInfo(fd: Int): NativeResults.VolumeInfo = NativeResults.volume(checkError(NativeEngine.volumeInfo(fd)))

    fun scanVolume(fd: Int, partitionOffset: Long, includeLive: Boolean = false): NativeResults.FsScan =
        NativeResults.fsScan(checkError(NativeEngine.scanVolume(fd, partitionOffset, includeLive)))

    data class CarveOptions(
        val start: Long = 0,
        val end: Long = 0,
        val alignment: Int = 512,
        val threads: Int = 2,
        /** >= 0: carve that FAT/exFAT partition's free clusters at cluster alignment. */
        val partitionOffset: Long = -1,
        val allSpace: Boolean = false,
        val keepDamaged: Boolean = true,
    )

    fun carve(fd: Int, options: CarveOptions): CarveSession {
        val h = NativeEngine.carveStart(
            fd, options.start, options.end, options.alignment, options.threads, options.partitionOffset,
            options.allSpace, options.keepDamaged,
        )
        if (h == 0L) throw EngineException("could not start carving")
        return CarveSession(h)
    }
}

/** A running native carve. Poll it; close it when done (cancels if still running). */
class CarveSession internal constructor(private var handle: Long) : AutoCloseable {
    enum class State(val code: Int) { RUN(0), PAUSE(1), CANCEL(2) }

    @Synchronized
    fun poll(maxHits: Int = 256): NativeResults.CarveProgress {
        check(handle != 0L) { "closed" }
        return NativeResults.carveProgress(checkError(NativeEngine.carvePoll(handle, maxHits)))
    }

    @Synchronized
    fun control(state: State, throttleMs: Int = 0) {
        if (handle != 0L) NativeEngine.carveControl(handle, state.code, throttleMs)
    }

    @Synchronized
    override fun close() {
        if (handle != 0L) {
            NativeEngine.carveRelease(handle)
            handle = 0
        }
    }
}
