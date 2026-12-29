package com.cobbledex

import com.cobbledex.platform.PlatformHelper
import com.google.gson.GsonBuilder
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.platform.NativeImage
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.renderer.texture.DynamicTexture
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.packs.PackResources
import net.minecraft.server.packs.PackType
import java.awt.image.BufferedImage
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.imageio.ImageIO

object PokemonSpriteAtlas {
    // Bump when sprites already in someone's cache would be wrong, not just incomplete. That throws out
    // the shipped atlas too: run /cobbledex sprites build on a profile with the full roster and no
    // fakemon, copy its atlas and manifest over the ones in resources, and commit them with the bump.
    internal const val ATLAS_VERSION = 4
    internal const val SPRITE_SIZE = 64
    private const val ATLAS_COLUMNS = 32
    private const val CACHE_DIR = "cobbledex-sprites"
    private const val CAPTURE_OWNER = "sprite-atlas"
    private const val ATLAS_FILE = "pokemon_atlas.png"
    private const val MANIFEST_FILE = "pokemon_atlas.json"
    private const val SAVE_EVERY = 250
    private val bundledAtlasPath = ResourceLocation.fromNamespaceAndPath(CobbleDexMod.MOD_ID, "sprites/$ATLAS_FILE")
    private val bundledManifestPath = ResourceLocation.fromNamespaceAndPath(CobbleDexMod.MOD_ID, "sprites/$MANIFEST_FILE")

    /** Where the shipped manifest sits on the classpath - same path a plain JUnit test can read. */
    internal const val SHIPPED_MANIFEST_RESOURCE = "assets/${CobbleDexMod.MOD_ID}/sprites/pokemon_atlas.json"

    private val gson = GsonBuilder().setPrettyPrinting().create()
    private val ASPECT_JUNK = Regex("[^a-z0-9_=.-]")

    data class SpriteKey(val species: String, val aspects: Set<String> = emptySet()) {
        val id: String = buildString {
            append(SpeciesNameNormalizer.normalize(species))
            val normalizedAspects = normalizeAspects(aspects)
            if (normalizedAspects.isNotEmpty()) {
                append("__")
                append(normalizedAspects.joinToString("_"))
            }
        }
    }

    data class ResolvedSpriteKey(
        val key: SpriteKey,
        val renderSpecies: String,
        val renderAspects: Set<String>,
    )

    internal data class SpriteEntry(
        val id: String,
        val species: String,
        val aspects: List<String>,
        val x: Int,
        val y: Int,
        val width: Int = SPRITE_SIZE,
        val height: Int = SPRITE_SIZE,
    )

    internal data class Manifest(
        val version: Int,
        val spriteSize: Int,
        val atlas: String,
        val width: Int,
        val height: Int,
        val entries: List<SpriteEntry>,
        /** What the bake saw, see [installFingerprint]. Null in anything older. */
        val fingerprint: String? = null,
        /** Sprites that couldn't be captured, so a join doesn't keep retrying them. */
        val failed: List<String>? = null,
    )

    /** The shipped manifest without a running game, for ShippedAtlasTest. */
    internal fun readShippedManifestFromClasspath(): Manifest {
        val stream = PokemonSpriteAtlas::class.java.classLoader.getResourceAsStream(SHIPPED_MANIFEST_RESOURCE)
            ?: error("Shipped atlas manifest not found on the classpath: $SHIPPED_MANIFEST_RESOURCE")
        return stream.bufferedReader().use { gson.fromJson(it, Manifest::class.java) }
    }

    private data class LoadedAtlas(
        val textureId: ResourceLocation,
        val width: Int,
        val height: Int,
        val entriesById: Map<String, SpriteEntry>,
    )

    private class DecodedAtlas(val name: String, val manifest: Manifest, val image: NativeImage)

    /**
     * One cached atlas on disk. There are two, so going back and forth between singleplayer and a
     * server whose pack changes models doesn't bake everything again each time.
     */
    private class CacheSlot(suffix: String) {
        val atlasPath: Path = PlatformHelper.getGameDir().resolve(CACHE_DIR).resolve("pokemon_atlas$suffix.png")
        val manifestPath: Path = atlasPath.resolveSibling("pokemon_atlas$suffix.json")

        fun lastSaved(): Long = if (Files.exists(manifestPath)) Files.getLastModifiedTime(manifestPath).toMillis() else 0L

        /** Null unless this version of the mod can use it. */
        fun readManifest(): Manifest? {
            if (!Files.exists(manifestPath) || !Files.exists(atlasPath)) return null
            return try {
                gson.fromJson(Files.readString(manifestPath), Manifest::class.java)
                    ?.takeIf { it.version == ATLAS_VERSION && it.spriteSize == SPRITE_SIZE }
            } catch (e: Exception) {
                DebugLog.warn("Pokemon sprite manifest unreadable: ${e.message}")
                null
            }
        }
    }

    private val slots by lazy { listOf(CacheSlot(""), CacheSlot("_2")) }

    /** The local bake first, since that's what this install really draws, then the shipped atlas. */
    @Volatile private var loadedAtlases: List<LoadedAtlas>? = null
    @Volatile private var loadedSlot: CacheSlot? = null
    private val loadStarted = AtomicBoolean(false)
    @Volatile private var buildInProgress = false
    private val ensureAttempted = AtomicBoolean(false)

    /**
     * Runs once per world join, when the species data is in. Bakes everything when no cache was made
     * from the models in use, and only the gaps when the world has species the cache is missing.
     */
    fun ensureAtlas() {
        // a pack that's still loading would change the models halfway through
        if (Minecraft.getInstance().overlay != null || buildInProgress) return
        if (!ensureAttempted.compareAndSet(false, true)) return
        prepareBake(rebuild = false) { DebugLog.info(it) }
    }

    /** Finds the right cache slot off the render thread, then starts a bake if there's anything to do. */
    private fun prepareBake(rebuild: Boolean, sender: DiagnosticService.MessageSender) {
        val mc = Minecraft.getInstance()
        buildInProgress = true
        SpriteBake.worker.execute {
            try {
                val keys = collectSpriteKeys()
                val fingerprint = installFingerprint()
                val slot = slots.firstOrNull { it.readManifest()?.fingerprint == fingerprint } ?: slots.minBy { it.lastSaved() }
                val cached = slot.readManifest()
                val wanted = keys.mapTo(mutableSetOf()) { it.key.id }
                val toBake = if (rebuild) wanted else spritesToBake(cached, fingerprint, wanted)
                val keep = !rebuild && cacheStillApplies(cached, fingerprint)

                if (loadedAtlases == null || (keep && slot != loadedSlot)) loadFromDisk(if (keep) slot else newestSlot())

                val session = BakeSession(slot, fingerprint, rebuild, sender)
                if (keep && toBake.isNotEmpty()) {
                    readCachedSprites(slot).associateByTo(session.sprites) { it.id }
                    session.failed += cached?.failed.orEmpty()
                }
                mc.execute {
                    if (toBake.isEmpty()) {
                        buildInProgress = false
                    } else if (mc.level == null || mc.overlay != null) {
                        buildInProgress = false
                        ensureAttempted.set(false)
                    } else {
                        sender.send("Drawing ${toBake.size} Pokemon sprites" + if (keep) " the cache doesn't have yet" else "")
                        startBake(session, keys.filter { it.key.id in toBake })
                    }
                }
            } catch (e: Exception) {
                DebugLog.warn("Couldn't check the sprite cache: $e")
                buildInProgress = false
            }
        }
    }

    private fun cacheStillApplies(cached: Manifest?, fingerprint: String): Boolean =
        cached != null && cached.entries.isNotEmpty() && cached.fingerprint == fingerprint

    /** Ids the next bake has to produce. Everything in [wanted] unless the cache can be added to. */
    internal fun spritesToBake(cached: Manifest?, fingerprint: String, wanted: Set<String>): Set<String> {
        if (!cacheStillApplies(cached, fingerprint)) return wanted
        return wanted - cached!!.entries.mapTo(mutableSetOf()) { it.id } - cached.failed.orEmpty().toSet()
    }

    private val MODEL_FOLDERS = listOf(
        "bedrock/pokemon", "bedrock/species", "bedrock/posers", "bedrock/models", "bedrock/animations", "textures/pokemon"
    )

    /**
     * Identifies what Pokemon look like right now, from the Cobblemon version and the model files in
     * every pack. Pack names are no good for this: Minecraft puts a counter in a server pack's name, so
     * it's different on every join.
     */
    private fun installFingerprint(): String {
        val packs = Minecraft.getInstance().resourceManager.listPacks().toList()
        return fingerprintOf(PlatformHelper.getLoadedMods()["cobblemon"].orEmpty(), packs.map(::modelFiles))
    }

    private fun modelFiles(pack: PackResources): Map<String, Int> {
        val files = sortedMapOf<String, Int>()
        for (namespace in pack.getNamespaces(PackType.CLIENT_RESOURCES)) {
            for (folder in MODEL_FOLDERS) {
                pack.listResources(PackType.CLIENT_RESOURCES, namespace, folder) { id, file ->
                    // the size is close enough to a hash, and it doesn't mean reading 100 MB of models
                    files[id.toString()] = file.get().use { it.available() }
                }
            }
        }
        return files
    }

    /** [packs] is each pack's model files with their sizes. Packs without any don't count. */
    internal fun fingerprintOf(cobblemonVersion: String, packs: List<Map<String, Int>>): String {
        val sha = MessageDigest.getInstance("SHA-256")
        sha.update(cobblemonVersion.toByteArray())
        for (files in packs) {
            if (files.isEmpty()) continue
            sha.update("|".toByteArray())
            for ((file, size) in files) sha.update("$file=$size,".toByteArray())
        }
        return sha.digest().joinToString("") { "%02x".format(it) }
    }

    /** The next world can be a server with other packs, so the cache gets checked again. */
    fun onJoinedWorld() = ensureAttempted.set(false)

    /** Keeps what's been baked so far. The next join carries on from there. */
    fun onLeftWorld() {
        ensureAttempted.set(false)
        Minecraft.getInstance().execute(::pauseBake)
    }

    /**
     * Runs for every visible icon on every frame, and working a key out from scratch means cleaning
     * up the name and every aspect each time. Cleared by [resetResolved] alongside the data it reads.
     */
    private val resolvedKeys = ConcurrentHashMap<Pair<String, Set<String>>, ResolvedSpriteKey>()

    fun resetResolved() = resolvedKeys.clear()

    fun resolve(species: String, explicitAspects: Set<String> = emptySet()): ResolvedSpriteKey =
        resolvedKeys.getOrPut(species to explicitAspects) { resolveKey(species, explicitAspects) }

    private fun resolveKey(species: String, explicitAspects: Set<String>): ResolvedSpriteKey {
        val normalized = SpeciesNameNormalizer.normalize(species)
        val info = SpawnDataIndex.getSpeciesInfo(normalized)
        val decomp = SpeciesNameNormalizer.decomposeFormSpecies(normalized)

        val renderSpecies = info?.baseSpeciesName
            ?.let(SpeciesNameNormalizer::normalize)
            ?: decomp.baseName

        val aspects = normalizeAspects(
            explicitAspects.ifEmpty {
                info?.formAspects?.ifEmpty { decomp.cobblemonAspects } ?: decomp.cobblemonAspects
            }
        )

        // The gender default (see PokemonItemCache.withRenderGender) is kept OUT of the SpriteKey/id
        // itself - it only affects the actual render call - so the atlas/website filenames stay exactly
        // as every other lookup already expects them.
        val renderAspects = PokemonItemCache.withRenderGender(normalized, aspects)

        return ResolvedSpriteKey(SpriteKey(renderSpecies, aspects), renderSpecies, renderAspects)
    }

    fun renderIfAvailable(
        graphics: GuiGraphics,
        species: String,
        aspects: Set<String>,
        x: Int,
        y: Int,
        size: Int,
    ): Boolean {
        val resolved = resolve(species, aspects)
        val atlases = loadedAtlases
        if (atlases == null) {
            // an empty slot for a moment beats a stutter while two big images decode
            if (loadStarted.compareAndSet(false, true)) SpriteBake.worker.execute { loadFromDisk(newestSlot()) }
            return true
        }
        for (atlas in atlases) {
            val entry = atlas.entriesById[resolved.key.id] ?: continue
            // blit doesn't set blending, it uses whatever was left on. A tooltip turns it off, so
            // without this the soft sprite edges went opaque as soon as you hovered the panel.
            RenderSystem.enableBlend()
            RenderSystem.defaultBlendFunc()
            graphics.blit(
                atlas.textureId,
                x,
                y,
                size,
                size,
                entry.x.toFloat(),
                entry.y.toFloat(),
                entry.width,
                entry.height,
                atlas.width,
                atlas.height,
            )
            RenderSystem.disableBlend()
            return true
        }
        return false
    }

    fun reload(): Boolean {
        val slot = newestSlot()
        useAtlases(slot, decodeSlot(slot), decodeBundled())
        return loadedAtlases.orEmpty().isNotEmpty()
    }

    fun buildAtlas(sender: DiagnosticService.MessageSender): Int {
        if (!canStart(sender)) return 0
        prepareBake(rebuild = true, sender)
        return 1
    }

    private fun canStart(sender: DiagnosticService.MessageSender): Boolean {
        if (buildInProgress) {
            sender.send("§eCobbleDex is already drawing sprites. Try again when it's done.")
            return false
        }
        if (!SpawnDataIndex.hasData()) {
            sender.send(tr("cobbledex-rei-emi-jei.cmd.no_data_short"))
            return false
        }
        return true
    }

    private class AtlasSprite(val id: String, val species: String, val aspects: List<String>, val image: BufferedImage)

    /** A bake into [slot]. Starts out with the sprites the slot already has, when those still apply. */
    private class BakeSession(
        val slot: CacheSlot,
        val fingerprint: String,
        val rebuild: Boolean,
        val sender: DiagnosticService.MessageSender,
    ) {
        val sprites = sortedMapOf<String, AtlasSprite>()
        val failed = mutableSetOf<String>()
        var drawn = 0
    }

    // both only touched on the render thread
    private var bake: SpriteBake? = null
    private var session: BakeSession? = null

    private fun startBake(started: BakeSession, keys: List<ResolvedSpriteKey>) {
        IconCapture.init(CAPTURE_OWNER)
        session = started
        bake = SpriteBake(keys, SPRITE_SIZE, hurry = started.rebuild) { resolved, image ->
            val id = resolved.key.id
            if (image == null) {
                started.failed += id
            } else {
                started.sprites[id] = AtlasSprite(id, resolved.renderSpecies, resolved.renderAspects.sorted(), image)
                started.drawn++
                if (!started.rebuild && started.drawn % SAVE_EVERY == 0) save(started) {}
            }
        }
    }

    /** Moves a running bake or export along. Called every client tick. */
    fun continueCapture() {
        val running = bake ?: return
        if (Minecraft.getInstance().overlay != null) {
            // Packs are changing. Our own bake starts over from the cache with the new models.
            if (session?.rebuild == false) {
                pauseBake()
                ensureAttempted.set(false)
            }
            return
        }
        val before = running.done
        running.tick()
        if (running.done / 100 != before / 100) session?.sender?.send("§7Sprites: ${running.done}/${running.total}")
        if (!running.finished) return

        val ended = session
        stopBake()
        if (ended == null) buildInProgress = false else finishBake(ended, running.total)
    }

    private fun stopBake() {
        bake?.stop()
        bake = null
        session = null
        IconCapture.cleanup(CAPTURE_OWNER)
    }

    private fun pauseBake() {
        val paused = session?.takeIf { !it.rebuild } ?: return
        stopBake()
        buildInProgress = false
        if (paused.drawn > 0) save(paused) {}
    }

    private fun finishBake(ended: BakeSession, requested: Int) {
        val sender = ended.sender
        // an atlas with nothing in it would only replace a good one
        if (ended.drawn == 0 && (ended.sprites.isEmpty() || IconCapture.bindingFailure != null)) {
            buildInProgress = false
            sender.send("§cNone of the $requested sprites could be drawn, keeping the ones there were.")
            IconCapture.bindingFailure?.let { sender.send("§cCobbleDex can't use this Cobblemon version's model renderer: $it") }
            return
        }
        save(ended) {
            loadFromDisk(ended.slot)
            Minecraft.getInstance().execute {
                buildInProgress = false
                sender.send("§aSprites ready: ${ended.drawn} of $requested drawn")
                sender.send("§7${ended.slot.atlasPath.toAbsolutePath()}")
            }
        }
    }

    /** Writes everything [from] has so far, on the worker, then runs [after] there. */
    private fun save(from: BakeSession, after: () -> Unit) {
        val sprites = from.sprites.values.toList()
        val failed = from.failed.toList()
        SpriteBake.worker.execute {
            try {
                writeSlot(from.slot, sprites, failed, from.fingerprint)
                after()
            } catch (e: Exception) {
                DebugLog.warn("Couldn't save the sprite cache: $e")
                if (session !== from) buildInProgress = false
            }
        }
    }

    private fun readCachedSprites(slot: CacheSlot): List<AtlasSprite> {
        val manifest = slot.readManifest() ?: return emptyList()
        val atlas = ImageIO.read(slot.atlasPath.toFile())
        return manifest.entries.map {
            AtlasSprite(it.id, it.species, it.aspects, atlas.getSubimage(it.x, it.y, it.width, it.height))
        }
    }

    private fun writeSlot(slot: CacheSlot, sprites: List<AtlasSprite>, failed: List<String>, fingerprint: String) {
        val rows = ((sprites.size + ATLAS_COLUMNS - 1) / ATLAS_COLUMNS).coerceAtLeast(1)
        val atlasImage = BufferedImage(ATLAS_COLUMNS * SPRITE_SIZE, rows * SPRITE_SIZE, BufferedImage.TYPE_INT_ARGB)
        val graphics = atlasImage.createGraphics()
        val entries = sprites.mapIndexed { index, sprite ->
            val x = (index % ATLAS_COLUMNS) * SPRITE_SIZE
            val y = (index / ATLAS_COLUMNS) * SPRITE_SIZE
            graphics.drawImage(sprite.image, x, y, SPRITE_SIZE, SPRITE_SIZE, null)
            SpriteEntry(sprite.id, sprite.species, sprite.aspects, x, y)
        }
        graphics.dispose()
        val manifest = Manifest(
            ATLAS_VERSION, SPRITE_SIZE, slot.atlasPath.fileName.toString(),
            atlasImage.width, atlasImage.height, entries, fingerprint, failed,
        )

        // The two files only mean anything together: a new atlas with an old manifest draws every
        // Pokemon as some other one. So both are complete before either is swapped in.
        Files.createDirectories(slot.atlasPath.parent)
        val atlasTemp = slot.atlasPath.resolveSibling("${slot.atlasPath.fileName}.tmp")
        val manifestTemp = slot.manifestPath.resolveSibling("${slot.manifestPath.fileName}.tmp")
        ImageIO.write(atlasImage, "PNG", atlasTemp.toFile())
        Files.writeString(manifestTemp, gson.toJson(manifest))
        Files.move(atlasTemp, slot.atlasPath, StandardCopyOption.REPLACE_EXISTING)
        Files.move(manifestTemp, slot.manifestPath, StandardCopyOption.REPLACE_EXISTING)
    }

    /** Full size PNGs for the Pokedex website, named by [SpriteKey.id] so it can match them up. */
    fun exportWebsiteSprites(size: Int, sender: DiagnosticService.MessageSender): Int {
        if (!canStart(sender)) return 0
        val outputDir = PlatformHelper.getGameDir().resolve(CACHE_DIR).resolve("website-sprites")
        Files.createDirectories(outputDir)
        val keys = collectSpriteKeys()
        var seen = 0
        var failed = 0

        buildInProgress = true
        sender.send("§7Exporting ${keys.size} Pokemon sprites at ${size}x$size...")
        IconCapture.init(CAPTURE_OWNER)
        bake = SpriteBake(keys, size, hurry = true) { resolved, image ->
            if (image == null) failed++ else ImageIO.write(image, "PNG", outputDir.resolve("${resolved.key.id}.png").toFile())
            if (++seen % 100 == 0) sender.send("§7Exported: $seen/${keys.size}")
            if (seen == keys.size) {
                sender.send("§aWebsite sprites done: ${seen - failed} exported, $failed failed")
                sender.send("§7${outputDir.toAbsolutePath()}")
            }
        }
        return 1
    }

    /** How a given icon will actually be painted - the branches of [PokemonIconRenderer.render]. */
    enum class IconSource {
        /** Blitted from our own baked atlas. */
        ATLAS,

        /** Drawn as Cobblemon's `PokemonItem` - correct, but a 3D item model rather than our sprite. */
        ITEM_FALLBACK,

        /** Neither path can draw it, so the viewers show nothing for it. */
        NOT_DRAWN,
    }

    data class IconCoverage(
        val atlasLoaded: Boolean,
        val atlasEntries: Int,
        val bySource: Map<IconSource, List<String>>,
    )

    /** How every species is drawn right now, checked in the same order as [PokemonIconRenderer.render]. */
    fun iconCoverage(): IconCoverage {
        val atlases = loadedAtlases.orEmpty()
        val buckets = mutableMapOf<IconSource, MutableList<String>>()
        for (resolved in collectSpriteKeys()) {
            val source = when {
                atlases.any { it.entriesById.containsKey(resolved.key.id) } -> IconSource.ATLAS
                PokemonItemCache.canRender(resolved.renderSpecies, resolved.renderAspects) -> IconSource.ITEM_FALLBACK
                else -> IconSource.NOT_DRAWN
            }
            buckets.getOrPut(source) { mutableListOf() }.add(resolved.key.id)
        }
        val distinctSprites = atlases.flatMap { it.entriesById.keys }.toSet().size
        return IconCoverage(atlases.isNotEmpty(), distinctSprites, buckets)
    }

    private fun collectSpriteKeys(): List<ResolvedSpriteKey> {
        // the shared one caches in plain maps, and this also runs on the worker
        val queries = CobbleDexDataQueries(SpawnDataIndex.currentSnapshot())
        val names = SpawnDataIndex.allSpeciesNames.ifEmpty { SpawnDataIndex.speciesInfo.keys.sorted() }
        return names.asSequence()
            .map(SpeciesNameNormalizer::normalize)
            .filter(queries::shouldSurfaceSpecies)
            .map { resolve(it) }
            .distinctBy { it.key.id }
            .sortedBy { it.key.id }
            .toList()
    }

    private fun newestSlot(): CacheSlot = slots.maxBy { it.lastSaved() }

    /** Decodes on the calling thread and hands the textures over to the render thread. */
    private fun loadFromDisk(slot: CacheSlot) {
        loadStarted.set(true)
        val cached = decodeSlot(slot)
        val bundled = decodeBundled()
        Minecraft.getInstance().execute { useAtlases(slot, cached, bundled) }
    }

    private fun useAtlases(slot: CacheSlot, cached: DecodedAtlas?, bundled: DecodedAtlas?) {
        loadedSlot = slot
        loadedAtlases = listOfNotNull(cached, bundled).map { atlas ->
            val textureId = ResourceLocation.fromNamespaceAndPath(CobbleDexMod.MOD_ID, atlas.name)
            Minecraft.getInstance().textureManager.register(textureId, DynamicTexture(atlas.image))
            LoadedAtlas(textureId, atlas.manifest.width, atlas.manifest.height, atlas.manifest.entries.associateBy { it.id })
        }
    }

    private fun decodeSlot(slot: CacheSlot): DecodedAtlas? {
        val manifest = slot.readManifest() ?: return null
        return decode("pokemon_sprite_atlas_cache", manifest) { Files.newInputStream(slot.atlasPath) }
    }

    private fun decodeBundled(): DecodedAtlas? {
        val resources = Minecraft.getInstance().resourceManager
        val manifestFile = resources.getResource(bundledManifestPath).orElse(null) ?: return null
        val atlas = resources.getResource(bundledAtlasPath).orElse(null) ?: return null
        val manifest = manifestFile.openAsReader().use { gson.fromJson(it, Manifest::class.java) }
        return decode("pokemon_sprite_atlas_bundled", manifest, atlas::open)
    }

    private fun decode(name: String, manifest: Manifest, openImage: () -> InputStream): DecodedAtlas? {
        if (manifest.version != ATLAS_VERSION || manifest.spriteSize != SPRITE_SIZE) {
            DebugLog.warn("$name is version ${manifest.version} at ${manifest.spriteSize}px, need $ATLAS_VERSION at ${SPRITE_SIZE}px")
            return null
        }
        return try {
            DecodedAtlas(name, manifest, openImage().use(NativeImage::read)).also {
                DebugLog.info("Loaded $name (${manifest.entries.size} sprites)")
            }
        } catch (e: Exception) {
            DebugLog.warn("Couldn't load $name: ${e.message}")
            null
        }
    }

    private fun normalizeAspects(aspects: Set<String>): Set<String> = aspects.asSequence()
        .map { it.lowercase().replace(ASPECT_JUNK, "") }
        .filter { it.isNotBlank() }
        .toSortedSet()
}