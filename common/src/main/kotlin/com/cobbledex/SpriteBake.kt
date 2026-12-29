package com.cobbledex

import com.cobbledex.PokemonSpriteAtlas.ResolvedSpriteKey
import java.awt.image.BufferedImage
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Draws a list of sprites over many ticks. Each one goes from the render thread to the GPU, and is
 * cropped and shrunk on [worker] once the GPU hands it back.
 */
internal class SpriteBake(
    private val keys: List<ResolvedSpriteKey>,
    private val outputSize: Int,
    /** Someone typed the command and is waiting for it, so spend more of each tick on it. */
    private val hurry: Boolean,
    private val onEach: (ResolvedSpriteKey, BufferedImage?) -> Unit,
) {
    private class Shot(val key: ResolvedSpriteKey, val attempt: Int, val frame: IconCapture.PendingFrame)

    private var next = 0
    private val retries = ArrayDeque<Pair<ResolvedSpriteKey, Int>>()
    private val onGpu = ArrayDeque<Shot>()
    private val cropped = ConcurrentLinkedQueue<() -> Unit>()
    private val cropping = mutableSetOf<IconCapture.PendingFrame>()

    var done = 0
        private set
    val total get() = keys.size
    val finished get() = done >= keys.size

    fun tick() {
        while (true) {
            val collect = cropped.poll() ?: break
            collect()
        }
        while (onGpu.isNotEmpty()) {
            val pixels = onGpu.first().frame.poll() ?: break
            crop(onGpu.removeFirst(), pixels)
        }

        val deadline = System.nanoTime() + HURRY_NANOS
        do {
            if (onGpu.size + cropping.size >= MAX_IN_FLIGHT) return
            val (key, attempt) = retries.removeFirstOrNull() ?: keys.getOrNull(next++)?.let { it to 0 } ?: return
            val frame = IconCapture.startCapture(key.renderSpecies, key.renderAspects, attempt)
            if (frame == null) finish(key, null) else onGpu += Shot(key, attempt, frame)
        } while (hurry && System.nanoTime() < deadline)
    }

    private fun crop(shot: Shot, pixels: IntArray) {
        cropping += shot.frame
        worker.execute {
            val captured = try {
                IconCapture.finishCapture(pixels, shot.attempt, outputSize)
            } catch (e: Exception) {
                DebugLog.warn("Couldn't crop the sprite of ${shot.key.key.id}: ${e.message}")
                IconCapture.Captured(null)
            }
            cropped += {
                cropping -= shot.frame
                IconCapture.recycle(shot.frame)
                if (captured.retry) retries += shot.key to shot.attempt + 1 else finish(shot.key, captured.image)
            }
        }
    }

    private fun finish(key: ResolvedSpriteKey, image: BufferedImage?) {
        done++
        onEach(key, image)
    }

    fun stop() {
        onGpu.forEach { it.frame.delete() }
        onGpu.clear()
        cropping.forEach { it.delete() }
        cropping.clear()
    }

    companion object {
        private const val HURRY_NANOS = 12_000_000L
        private const val MAX_IN_FLIGHT = 8

        /** Everything slow about sprites, in order: cropping, reading and writing the cache. */
        val worker: ExecutorService = Executors.newSingleThreadExecutor { task ->
            Thread(task, "CobbleDex-Sprites").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }
    }
}
