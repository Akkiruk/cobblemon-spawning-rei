package com.cobbledex

import com.cobblemon.mod.common.api.pokemon.PokemonSpecies
import com.cobblemon.mod.common.client.render.models.blockbench.FloatingState
import com.cobblemon.mod.common.client.render.models.blockbench.repository.VaryingModelRepository
import com.cobblemon.mod.common.pokemon.RenderablePokemon
import com.cobblemon.mod.common.pokemon.Species
import com.mojang.blaze3d.pipeline.TextureTarget
import com.mojang.blaze3d.platform.GlStateManager
import com.mojang.blaze3d.platform.NativeImage
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexSorting
import net.minecraft.client.Minecraft
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.item.ItemStack
import org.joml.Matrix4f
import org.joml.Quaternionf
import org.lwjgl.opengl.GL11C
import org.lwjgl.opengl.GL15C
import org.lwjgl.opengl.GL21C
import org.lwjgl.opengl.GL32C
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

object IconCapture {

    const val ICON_SIZE = 32
    private const val RENDER_SIZE = 512

    private const val BASE_SCALE = 210f

    // a model that runs off the canvas is drawn again, this much smaller each time
    private const val SHRINK_FACTOR = 0.65f
    private const val MAX_RENDER_PASSES = 7

    /** Fainter than this doesn't count as part of the model when finding its bounds. */
    private const val ALPHA_THRESHOLD = 10

    /**
     * Half the depth the projection covers. Has to be huge: model depth grows with our scale and with
     * how far the profile view shrinks the model. At 10000 Dialga lost its neck and Ultra Necrozma
     * half its body, and GL says nothing when it clips.
     */
    private const val DEPTH_RANGE = 1_000_000f

    private var fbo: TextureTarget? = null
    private val owners = mutableSetOf<String>()

    /** Set when Cobblemon's draw call can't be bound at all, so a bake can report that once. */
    @Volatile
    var bindingFailure: String? = null
        private set

    /**
     * Claims the off-screen target for [owner]. The atlas bake and the spreadsheet export can run
     * at the same time and each releases on its own schedule, so the target has to outlive whichever
     * finishes first. Without this, an export finishing mid-bake failed every sprite left in the bake.
     */
    fun init(owner: String) {
        if (owners.isEmpty()) bindingFailure = null
        owners += owner
        if (fbo == null) {
            // setClearColor, not RenderSystem.clearColor: RenderTarget.clear() uses its own colour,
            // which defaults to transparent white, and that bled into everything translucent.
            fbo = TextureTarget(RENDER_SIZE, RENDER_SIZE, true, false).apply { setClearColor(0f, 0f, 0f, 0f) }
        }
    }

    // drawProfilePokemon's signature moves between Cobblemon versions, so it's looked up at runtime.
    // Built against 1.8.0, a direct call failed every sprite on 1.7.3. This goes through Kotlin's
    // $default bridge, where a bitmask says which parameters should use their own defaults.
    private const val GUI_UTILS = "com.cobblemon.mod.common.client.gui.PokemonGuiUtilsKt"

    /** Argument slots this supplies; everything else is left to Cobblemon's defaults. */
    private val SUPPLIED_SLOTS = setOf(0, 1, 2, 4, 5, 6)

    private val profileMethod: java.lang.reflect.Method? by lazy {
        try {
            val clazz = Class.forName(GUI_UTILS)
            clazz.methods.firstOrNull { method ->
                method.name == "drawProfilePokemon\$default" &&
                    method.parameterTypes.firstOrNull() == RenderablePokemon::class.java
            } ?: run {
                bindingFailure = "Cobblemon's drawProfilePokemon(RenderablePokemon, ...) was not found"
                null
            }
        } catch (t: Throwable) {
            bindingFailure = "Could not load $GUI_UTILS: ${t.javaClass.simpleName}: ${t.message}"
            null
        }
    }

    /** A harmless placeholder for a slot the mask tells Kotlin to overwrite with its own default. */
    private fun placeholderFor(type: Class<*>): Any? = when {
        !type.isPrimitive -> null
        type == java.lang.Float.TYPE -> 0f
        type == java.lang.Integer.TYPE -> 0
        type == java.lang.Boolean.TYPE -> false
        type == java.lang.Double.TYPE -> 0.0
        type == java.lang.Long.TYPE -> 0L
        else -> 0
    }

    private fun drawProfile(
        renderable: RenderablePokemon,
        poseStack: PoseStack,
        rotation: Quaternionf,
        state: FloatingState,
        partialTicks: Float,
        scale: Float,
    ): Boolean {
        val method = profileMethod ?: return false
        val args = defaultedArgs(
            method.parameterTypes,
            mapOf(
                0 to renderable,
                1 to poseStack,
                2 to rotation,
                4 to state,
                5 to partialTicks,
                6 to scale,
            ),
        )
        method.invoke(null, *args)
        return true
    }

    /**
     * Lays out a call to a Kotlin `$default` bridge: [supplied] values in their slots, a placeholder
     * in every other slot, and the trailing (bitmask, marker) pair the bridge itself takes.
     *
     * A set mask bit means "ignore what I passed for this slot and use the declared default", which
     * is what lets one call satisfy signatures of different lengths and parameter types. Separated
     * from the reflection so the bit arithmetic - the part that silently produces a wrong render
     * rather than an error if it's off by one - can be tested against real signatures.
     */
    internal fun defaultedArgs(parameterTypes: Array<Class<*>>, supplied: Map<Int, Any?>): Array<Any?> {
        // The bridge's own two trailing parameters: the defaults bitmask and an unused marker.
        val realParamCount = parameterTypes.size - 2
        val args = arrayOfNulls<Any?>(parameterTypes.size)
        var mask = 0
        for (slot in 0 until realParamCount) {
            if (supplied.containsKey(slot)) {
                args[slot] = supplied[slot]
            } else {
                mask = mask or (1 shl slot)
                args[slot] = placeholderFor(parameterTypes[slot])
            }
        }
        args[realParamCount] = mask
        args[realParamCount + 1] = null
        return args
    }

    /** Safe to call more than once for the same [owner]. */
    fun cleanup(owner: String) {
        owners -= owner
        if (owners.isNotEmpty()) return
        fbo?.destroyBuffers()
        fbo = null
        spareFrames.forEach { it.delete() }
        spareFrames.clear()
    }

    fun captureItemToPng(stack: ItemStack): ByteArray? {
        if (stack.isEmpty) return null
        val mc = Minecraft.getInstance()

        return try {
            val model = mc.itemRenderer.getModel(stack, null, null, 0)
            val sprite = model.particleIcon ?: return null
            val spriteId = sprite.contents().name()

            val textureLoc = ResourceLocation.fromNamespaceAndPath(
                spriteId.namespace,
                "textures/${spriteId.path}.png"
            )

            val resource = mc.resourceManager.getResource(textureLoc).orElse(null) ?: run {
                DebugLog.warn("No texture resource for: $textureLoc")
                return null
            }

            val image = resource.open().use { NativeImage.read(it) }
            val fileW = image.getWidth()
            val fileH = image.getHeight()
            if (fileW <= 0 || fileH <= 0) { image.close(); return null }

            // Animated textures: frames stacked vertically - use first frame only
            val frameW = fileW
            val frameH = if (fileH > fileW) fileW else fileH

            if (frameW > 64 || frameH > 64) {
                image.close()
                return null
            }

            val raw = BufferedImage(frameW, frameH, BufferedImage.TYPE_INT_ARGB)
            for (y in 0 until frameH) {
                for (x in 0 until frameW) {
                    val pixel = image.getPixelRGBA(x, y)
                    val r = pixel and 0xFF
                    val g = (pixel shr 8) and 0xFF
                    val b = (pixel shr 16) and 0xFF
                    val a = (pixel shr 24) and 0xFF
                    raw.setRGB(x, y, (a shl 24) or (r shl 16) or (g shl 8) or b)
                }
            }
            image.close()

            val scaled = if (frameW == ICON_SIZE && frameH == ICON_SIZE) raw else {
                val img = BufferedImage(ICON_SIZE, ICON_SIZE, BufferedImage.TYPE_INT_ARGB)
                val g2d = img.createGraphics()
                g2d.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR)
                g2d.drawImage(raw, 0, 0, ICON_SIZE, ICON_SIZE, null)
                g2d.dispose()
                img
            }

            val out = ByteArrayOutputStream()
            ImageIO.write(scaled, "PNG", out)
            out.toByteArray()
        } catch (e: Exception) {
            DebugLog.warn("Item icon failed for ${stack.item}: ${e.message}")
            null
        }
    }

    fun captureSpeciesToPng(speciesId: String, aspects: Set<String> = emptySet(), outputSize: Int = ICON_SIZE): ByteArray? {
        val image = captureSpecies(speciesId, aspects, outputSize) ?: return null
        val out = ByteArrayOutputStream()
        ImageIO.write(image, "PNG", out)
        return out.toByteArray()
    }

    /** Scale of each render attempt, in order. */
    internal fun renderScales(): Sequence<Float> =
        generateSequence(BASE_SCALE) { it * SHRINK_FACTOR }.take(MAX_RENDER_PASSES)

    /** Where the visible part of a frame sits. */
    internal data class ContentBounds(val minX: Int, val minY: Int, val maxX: Int, val maxY: Int) {
        /** True when the model may carry on past the canvas, so this frame could be cut off. */
        fun touchesEdge(size: Int): Boolean = minX <= 0 || minY <= 0 || maxX >= size - 1 || maxY >= size - 1
    }

    // getRGB makes a new array for every pixel, which was enough garbage to stall the game
    private fun BufferedImage.argb(): IntArray = (raster.dataBuffer as DataBufferInt).data

    /** Null for a frame with nothing visible in it. */
    internal fun contentBounds(frame: BufferedImage): ContentBounds? {
        var minX = frame.width; var minY = frame.height; var maxX = -1; var maxY = -1
        val pixels = frame.argb()
        for (y in 0 until frame.height) {
            for (x in 0 until frame.width) {
                if ((pixels[y * frame.width + x] ushr 24) <= ALPHA_THRESHOLD) continue
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
        }
        return if (maxX < 0) null else ContentBounds(minX, minY, maxX, maxY)
    }

    /**
     * Undoes what blending over a transparent target does to a translucent pixel: the colour comes
     * back already multiplied by its alpha, and PNG wants it straight, or glows and ghosts turn dark.
     */
    internal fun unpremultiply(channel: Int, alpha: Int): Int = when (alpha) {
        0, 255 -> channel
        else -> (channel * 255 / alpha).coerceAtMost(255)
    }

    /**
     * Scales in halves, then a final step. One bilinear jump from a 500px crop to 64px only ever
     * samples four source pixels per target pixel, so thin parts broke into noise. Goes through a
     * premultiplied copy so transparent pixels can't tint the edges.
     */
    internal fun resample(source: BufferedImage, size: Int): BufferedImage {
        var current = BufferedImage(source.width, source.height, BufferedImage.TYPE_INT_ARGB_PRE)
        current.createGraphics().apply { drawImage(source, 0, 0, null); dispose() }
        while (current.width / 2 >= size) {
            current = drawScaled(current, current.width / 2, BufferedImage.TYPE_INT_ARGB_PRE)
        }
        return drawScaled(current, size, BufferedImage.TYPE_INT_ARGB)
    }

    private fun drawScaled(source: BufferedImage, size: Int, type: Int): BufferedImage {
        val scaled = BufferedImage(size, size, type)
        val g2d = scaled.createGraphics()
        g2d.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g2d.drawImage(source, 0, 0, size, size, null)
        g2d.dispose()
        return scaled
    }

    /** Draws the model into [target] and leaves the game's own render state as it was. */
    private fun drawModel(target: TextureTarget, model: RenderablePokemon, scale: Float, afterDraw: () -> Unit): Boolean {
        val mc = Minecraft.getInstance()
        RenderSystem.backupProjectionMatrix()
        try {
            target.clear(false)
            target.bindWrite(true)
            val proj = Matrix4f().setOrtho(
                0f, RENDER_SIZE.toFloat(),
                RENDER_SIZE.toFloat(), 0f,
                -DEPTH_RANGE, DEPTH_RANGE
            )
            RenderSystem.setProjectionMatrix(proj, VertexSorting.ORTHOGRAPHIC_Z)

            val poseStack = PoseStack()
            poseStack.translate(RENDER_SIZE / 2.0, RENDER_SIZE * 0.1, 0.0)
            val rotation = Quaternionf().rotationXYZ(
                Math.toRadians(13.0).toFloat(),
                Math.toRadians(35.0).toFloat(),
                0f
            )
            if (!drawProfile(model, poseStack, rotation, FloatingState(), partialTicks = 0f, scale = scale)) return false
            mc.renderBuffers().bufferSource().endBatch()
            afterDraw()
            return true
        } finally {
            // a draw that threw leaves vertices queued and this target bound, and the next thing
            // drawn would land in the wrong place
            mc.renderBuffers().bufferSource().endBatch()
            target.unbindWrite()
            mc.mainRenderTarget.bindWrite(true)
            RenderSystem.restoreProjectionMatrix()
        }
    }

    private val scratchFrame = ThreadLocal.withInitial { BufferedImage(RENDER_SIZE, RENDER_SIZE, BufferedImage.TYPE_INT_ARGB) }

    /** GL's pixels (bottom row first, ABGR) as a normal image, good until this thread's next one. */
    private fun toFrame(pixels: IntArray): BufferedImage {
        val frame = scratchFrame.get()
        val argb = frame.argb()
        for (y in 0 until RENDER_SIZE) {
            val from = y * RENDER_SIZE
            val to = (RENDER_SIZE - 1 - y) * RENDER_SIZE
            for (x in 0 until RENDER_SIZE) {
                val pixel = pixels[from + x]
                val a = pixel ushr 24
                val r = unpremultiply(pixel and 0xFF, a)
                val g = unpremultiply((pixel shr 8) and 0xFF, a)
                val b = unpremultiply((pixel shr 16) and 0xFF, a)
                argb[to + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return frame
    }

    private val spareFrames = ArrayDeque<PendingFrame>()

    /** Gives back a frame from [startCapture] once nothing reads its pixels anymore. */
    fun recycle(frame: PendingFrame) {
        spareFrames += frame
    }

    /** A drawn model on its way back from the GPU. A megabyte twice over, so they get reused. */
    class PendingFrame internal constructor() {
        private val buffer = GlStateManager._glGenBuffers()
        private val pixels = IntArray(RENDER_SIZE * RENDER_SIZE)
        private var fence = 0L

        init {
            GlStateManager._glBindBuffer(GL21C.GL_PIXEL_PACK_BUFFER, buffer)
            GlStateManager._glBufferData(GL21C.GL_PIXEL_PACK_BUFFER, pixels.size * 4L, GL15C.GL_STREAM_READ)
            GlStateManager._glBindBuffer(GL21C.GL_PIXEL_PACK_BUFFER, 0)
        }

        /** Asks for a copy of what's drawn in the bound target. */
        internal fun request() {
            GlStateManager._glBindBuffer(GL21C.GL_PIXEL_PACK_BUFFER, buffer)
            GlStateManager._readPixels(0, 0, RENDER_SIZE, RENDER_SIZE, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, 0L)
            GlStateManager._glBindBuffer(GL21C.GL_PIXEL_PACK_BUFFER, 0)
            fence = GL32C.glFenceSync(GL32C.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
        }

        /** The pixels, or null while the GPU isn't done with them. */
        fun poll(): IntArray? {
            if (GL32C.glClientWaitSync(fence, GL32C.GL_SYNC_FLUSH_COMMANDS_BIT, 0L) == GL32C.GL_TIMEOUT_EXPIRED) return null
            GlStateManager._glBindBuffer(GL21C.GL_PIXEL_PACK_BUFFER, buffer)
            GL15C.glGetBufferSubData(GL21C.GL_PIXEL_PACK_BUFFER, 0L, pixels)
            GlStateManager._glBindBuffer(GL21C.GL_PIXEL_PACK_BUFFER, 0)
            GL32C.glDeleteSync(fence)
            fence = 0L
            return pixels
        }

        fun delete() {
            if (fence != 0L) GL32C.glDeleteSync(fence)
            GlStateManager._glDeleteBuffers(buffer)
        }
    }

    /**
     * False when Cobblemon would draw the green Substitute doll in place of this Pokemon: it does
     * that without a word when nothing in the installed resources gives the species a model, the
     * same two ways round as `VaryingModelRepository.getPoser`. A doll in the atlas looks like a real
     * sprite and would hide the shipped sprite of the actual Pokemon behind it.
     */
    private fun hasOwnModel(species: Species, aspects: Set<String>): Boolean {
        val resolver = VaryingModelRepository.variations[species.resourceIdentifier] ?: return false
        val state = FloatingState().apply { currentAspects = aspects }
        return try {
            resolver.getPoser(state)
            true
        } catch (_: IllegalStateException) {
            false
        }
    }

    private fun findModel(speciesId: String, aspects: Set<String>): RenderablePokemon? {
        val species = PokemonSpecies.getByName(speciesId.lowercase().replace(Regex("[^a-z0-9]"), "")) ?: return null
        if (!hasOwnModel(species, aspects)) {
            DebugLog.info("No model for $speciesId $aspects, leaving it out of the atlas")
            return null
        }
        return RenderablePokemon(species, aspects)
    }

    /**
     * Draws a species without waiting for the GPU to finish, which is what made each sprite a stutter.
     * [attempt] counts up when the last try ran off the canvas. Null when it can't be drawn.
     */
    fun startCapture(speciesId: String, aspects: Set<String>, attempt: Int): PendingFrame? {
        val target = fbo ?: return null
        return try {
            val model = findModel(speciesId, aspects) ?: return null
            var frame: PendingFrame? = null
            drawModel(target, model, renderScales().elementAt(attempt)) {
                frame = (spareFrames.removeLastOrNull() ?: PendingFrame()).also { it.request() }
            }
            frame
        } catch (e: Throwable) {
            captureFailed(speciesId, e)
            null
        }
    }

    /** What came out of a finished frame. No [image] means blank, unless it should be [retry]-ed smaller. */
    class Captured(val image: BufferedImage?, val retry: Boolean = false)

    /** The slow half of a capture, fine on any thread. */
    fun finishCapture(pixels: IntArray, attempt: Int, outputSize: Int): Captured {
        val frame = toFrame(pixels)
        val bounds = contentBounds(frame) ?: return Captured(null)
        if (bounds.touchesEdge(RENDER_SIZE) && attempt < MAX_RENDER_PASSES - 1) return Captured(null, retry = true)
        return Captured(crop(frame, bounds, outputSize))
    }

    private fun crop(frame: BufferedImage, bounds: ContentBounds, outputSize: Int): BufferedImage {
        val content = maxOf(bounds.maxX - bounds.minX + 1, bounds.maxY - bounds.minY + 1)
        val side = (content + 4).coerceAtMost(RENDER_SIZE)
        val left = ((bounds.minX + bounds.maxX) / 2 - side / 2).coerceIn(0, RENDER_SIZE - side)
        val top = ((bounds.minY + bounds.maxY) / 2 - side / 2).coerceIn(0, RENDER_SIZE - side)
        return resample(frame.getSubimage(left, top, side, side), outputSize)
    }

    private fun captureSpecies(speciesId: String, aspects: Set<String>, outputSize: Int): BufferedImage? {
        val target = fbo ?: return null
        return try {
            val model = findModel(speciesId, aspects) ?: return null
            for ((attempt, scale) in renderScales().withIndex()) {
                val drawn = drawModel(target, model, scale) {}
                if (!drawn) return null
                val pixels = NativeImage(RENDER_SIZE, RENDER_SIZE, false).use {
                    RenderSystem.bindTexture(target.colorTextureId)
                    it.downloadTexture(0, false)
                    it.pixelsRGBA
                }
                val captured = finishCapture(pixels, attempt, outputSize)
                if (!captured.retry) return captured.image
            }
            null
        } catch (e: Throwable) {
            captureFailed(speciesId, e)
            null
        }
    }

    private fun captureFailed(speciesId: String, thrown: Throwable) {
        val cause = (thrown as? java.lang.reflect.InvocationTargetException)?.targetException ?: thrown
        // a LinkageError means the installed Cobblemon doesn't fit this build, so every sprite will fail
        if (cause is LinkageError && bindingFailure == null) {
            bindingFailure = "${cause.javaClass.simpleName}: ${cause.message}"
        }
        DebugLog.warnOnce("icon-capture-${cause.javaClass.simpleName}") {
            "Species icon failed for $speciesId: ${cause.javaClass.simpleName}: ${cause.message}"
        }
    }
}
