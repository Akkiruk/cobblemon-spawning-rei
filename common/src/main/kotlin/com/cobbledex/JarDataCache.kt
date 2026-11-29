package com.cobbledex

import com.cobbledex.sync.TerrainFiles
import com.cobbledex.sync.WorldFacts
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import net.minecraft.server.packs.resources.ResourceManager
import java.io.InputStreamReader
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Self-contained data cache that loads evolution and spawn data from mod JARs
 * using raw JSON parsing (no Cobblemon class deserialization).
 *
 * Loaded once on game startup and kept across server connections.
 * Only replaced when valid server-synced data arrives.
 */
object JarDataCache {

    @Volatile
    private var cachedEvolutions: Map<String, List<EvolutionInfo>> = emptyMap()
    @Volatile
    private var cachedSpawns: Map<String, List<SpawnInfo>> = emptyMap()
    @Volatile
    private var cachedHabitatSpawns: Map<String, List<SpawnInfo>> = emptyMap()
    @Volatile
    private var cachedTms: Map<String, TmInfo> = emptyMap()
    @Volatile
    private var cachedMarks: List<MarkInfo> = emptyList()
    @Volatile
    private var cachedMoves: Map<String, JarMoveData> = emptyMap()
    @Volatile
    private var cachedFormMoves: Map<String, JarMoveData> = emptyMap()
    @Volatile
    private var cachedFossils: Map<String, List<FossilCombo>> = emptyMap()
    @Volatile
    private var cachedTraits: Map<String, JarTraitData> = emptyMap()
    @Volatile
    private var cachedFormTraits: Map<String, JarTraitData> = emptyMap()
    @Volatile
    private var cachedTypeChartOverrides: Map<String, Map<String, Float>> = emptyMap()
    @Volatile
    private var cachedSpeciesProvenance: Map<String, String> = emptyMap()
    @Volatile
    private var cachedMegaStones: Map<Pair<String, String>, String> = emptyMap()

    @Volatile
    private var cachedTerrain: WorldFacts? = null

    /** Raw move data parsed from species JSON in mod JARs. */
    data class JarMoveData(
        val levelUp: Map<Int, List<String>>,
        val egg: List<String>,
        val tutor: List<String>,
        val tm: List<String>,
        val legacy: List<String> = emptyList(),
    )

    /**
     * The species fields Cobblemon's network sync does not carry.
     *
     * Verified against Cobblemon 1.7's `Species.encode` / `FormData.encode`: neither writes
     * `catchRate`, `eggGroups`, `eggCycles`, `baseFriendship`, `evYield`, `baseExperienceYield` or
     * `labels`, so a client connected to a dedicated server has none of them. Parsed here from the
     * same species JSON so [SpeciesTraitMerger] can fill each gap individually.
     */
    data class JarTraitData(
        val catchRate: Int? = null,
        val eggGroups: List<String>? = null,
        val eggCycles: Int? = null,
        val baseFriendship: Int? = null,
        val baseExperienceYield: Int? = null,
        val evYield: Map<String, Int>? = null,
        val labels: Set<String>? = null,
    ) {
        val isEmpty: Boolean
            get() = catchRate == null && eggGroups == null && eggCycles == null &&
                baseFriendship == null && baseExperienceYield == null && evYield == null &&
                labels == null

        /** These traits, with anything unset taken from [fallback]. */
        fun orElse(fallback: JarTraitData?): JarTraitData = if (fallback == null) this else JarTraitData(
            catchRate = catchRate ?: fallback.catchRate,
            eggGroups = eggGroups ?: fallback.eggGroups,
            eggCycles = eggCycles ?: fallback.eggCycles,
            baseFriendship = baseFriendship ?: fallback.baseFriendship,
            baseExperienceYield = baseExperienceYield ?: fallback.baseExperienceYield,
            evYield = evYield ?: fallback.evYield,
            labels = labels ?: fallback.labels,
        )
    }

    /** Where this client's `datapacks/` and `resourcepacks/` live. Replaceable so tests need no platform. */
    internal var gameDirProvider: () -> Path = { com.cobbledex.platform.PlatformHelper.getGameDir() }

    private fun gameDir(): Path = gameDirProvider()

    private val initialized = AtomicBoolean(false)
    private val loading = AtomicBoolean(false)
    private val latch = CountDownLatch(1)

    @Volatile
    private var lateReadyPending = false

    fun isInitialized(): Boolean = initialized.get()

    /**
     * True at most once per occurrence: this cache finished its background scan *after*
     * [SpawnDataIndex.doLoad] had already given up waiting on [awaitReady]'s bounded 5s timeout and
     * built its snapshot without it. Cobblemon's own registries won't change again on their own to
     * trigger [CobblemonDataSignal]'s retry, so every field this cache supplies - species
     * provenance chief among them - would otherwise stay stuck on its pre-cache fallback (e.g.
     * every species reporting its bare namespace, "cobblemon", as its "Added by" source) for the
     * rest of the session on any modpack big enough that the scan genuinely outlasts the timeout.
     * Consumed like [CobblemonDataSignal.consumeChange] so [CobbleDexMod.tickClient] can trigger
     * exactly one catch-up rebuild.
     */
    fun consumeLateReady(): Boolean {
        if (!lateReadyPending) return false
        lateReadyPending = false
        return true
    }

    fun getCachedEvolutions(): Map<String, List<EvolutionInfo>> = cachedEvolutions
    fun getCachedSpawns(): Map<String, List<SpawnInfo>> = cachedSpawns
    fun getCachedHabitatSpawns(): Map<String, List<SpawnInfo>> = cachedHabitatSpawns
    fun getCachedTms(): Map<String, TmInfo> = cachedTms
    fun getCachedMarks(): List<MarkInfo> = cachedMarks
    fun hasCachedMarks(): Boolean = cachedMarks.isNotEmpty()

    fun hasCachedEvolutions(): Boolean = cachedEvolutions.isNotEmpty()
    fun hasCachedSpawns(): Boolean = cachedSpawns.isNotEmpty()
    fun hasCachedHabitatSpawns(): Boolean = cachedHabitatSpawns.isNotEmpty()
    fun hasCachedTms(): Boolean = cachedTms.isNotEmpty()
    fun hasCachedMoves(): Boolean = cachedMoves.isNotEmpty()
    fun getCachedMoves(): Map<String, JarMoveData> = cachedMoves
    fun hasCachedFormMoves(): Boolean = cachedFormMoves.isNotEmpty()
    fun getCachedFormMoves(): Map<String, JarMoveData> = cachedFormMoves
    fun hasCachedFossils(): Boolean = cachedFossils.isNotEmpty()
    fun getCachedFossils(): Map<String, List<FossilCombo>> = cachedFossils
    fun hasCachedTraits(): Boolean = cachedTraits.isNotEmpty() || cachedFormTraits.isNotEmpty()
    fun getCachedTraits(): Map<String, JarTraitData> = cachedTraits
    fun getCachedFormTraits(): Map<String, JarTraitData> = cachedFormTraits
    fun getCachedTypeChartOverrides(): Map<String, Map<String, Float>> = cachedTypeChartOverrides
    /** Species name -> the mod id or datapack/resourcepack name that declared it. See [SpeciesJsonScan.provenance]. */
    fun getCachedSpeciesProvenance(): Map<String, String> = cachedSpeciesProvenance
    /** (normalized species, aspect e.g. "mega_x") -> the item id that lets it Mega Evolve. See [parseMegaStonesFromJars]. */
    fun getCachedMegaStones(): Map<Pair<String, String>, String> = cachedMegaStones

    fun localTerrain(): WorldFacts? = cachedTerrain

    /**
     * Wait for the cache to finish initializing (up to timeout).
     * Returns true if cache is ready, false if timed out.
     */
    fun awaitReady(timeoutMs: Long = 30_000): Boolean {
        if (initialized.get()) return true
        return latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    /**
     * Initialize the cache from mod JAR files. Safe to call multiple times -
     * only the first call does work. Runs synchronously on whatever thread calls it.
     */
    fun initialize(modRootsWithIds: List<SpawnDataLoader.ModRoot>) {
        if (initialized.get()) return
        if (!loading.compareAndSet(false, true)) return

        try {
            knownModRoots = modRootsWithIds
            build(modRootsWithIds)
            initialized.set(true)
            if (SpawnDataIndex.loadState != SpawnDataIndex.LoadState.NOT_LOADED) {
                lateReadyPending = true
            }
        } catch (e: Exception) {
            DebugLog.warn("JarDataCache: initialization failed: ${e.message}")
        } finally {
            latch.countDown()
        }
        // A companion server's data can arrive while the first scan is still running.
        if (initialized.get() && rebuildRequested) rebuildForDataView()
    }

    @Volatile
    private var knownModRoots: List<SpawnDataLoader.ModRoot> = emptyList()

    @Volatile
    private var rebuildRequested = false

    private val rebuildLock = Any()

    /**
     * Rescans with whatever [ServerDataView] now holds (or with nothing, back to this client's own files).
     * Called when a companion server's data arrives and again when the player leaves it. Runs on the
     * caller's thread; the finished maps are published together and [consumeLateReady] triggers one rebuild
     * of the indexes built on top of them.
     */
    fun rebuildForDataView() {
        if (!initialized.get()) {
            rebuildRequested = true
            return
        }
        rebuildRequested = false
        synchronized(rebuildLock) {
            try {
                build(knownModRoots)
                lateReadyPending = true
            } catch (e: Exception) {
                DebugLog.warn("JarDataCache: rebuild failed: ${e.message}")
            }
        }
    }

    /** Tests only: use these mod roots from now on and rebuild, whatever the cache did before. */
    internal fun rebuildWith(roots: List<SpawnDataLoader.ModRoot>) {
        knownModRoots = roots
        synchronized(rebuildLock) { build(roots) }
        initialized.set(true)
        latch.countDown()
    }

    /**
     * Reads everything and publishes it at the end in one go, so a reader never sees half of a rebuild.
     * Mods the server did not confirm are left out while a [ServerDataView] is active.
     */
    private fun build(allRoots: List<SpawnDataLoader.ModRoot>) {
        val modRootsWithIds = allRoots.filter { ServerDataView.modAllowed(it.id) }
        val modRoots = modRootsWithIds.map { it.path }
        DebugLog.info("JarDataCache: initializing from ${modRoots.size} mod roots" + if (ServerDataView.isActive()) " (server data active)" else "")
        val startTime = System.currentTimeMillis()

        val presets = loadPresetsFromJars(modRoots)
        DebugLog.info("JarDataCache: loaded ${presets.size} spawn presets")

        val spawns = parseSpawnsFromJars(modRoots, presets)
        val habitat = parseHabitatPoolsFromJars(modRoots)
        val tms = parseTmsFromJars(modRoots)
        val marks = parseMarksFromJars(modRoots)
        val scan = parseEvolutionsAndMovesFromJars(modRootsWithIds)
        val fossils = parseFossilsFromJars(modRoots)
        val typeChart = parseTypeChartOverridesFromJars(modRoots)
        val megaStones = parseMegaStonesFromJars(modRoots)
        val terrain = allRoots.firstOrNull { it.id == TerrainFiles.NAMESPACE }?.let { readTerrain(it.path) }

        cachedSpawns = spawns
        cachedHabitatSpawns = habitat
        cachedTms = tms
        cachedMarks = marks
        cachedEvolutions = scan.evolutions
        cachedMoves = scan.moves
        cachedFormMoves = scan.formMoves
        cachedTraits = scan.traits
        cachedFormTraits = scan.formTraits
        cachedSpeciesProvenance = scan.provenance
        cachedFossils = fossils
        cachedTypeChartOverrides = typeChart
        cachedMegaStones = megaStones
        cachedTerrain = terrain

        val elapsed = System.currentTimeMillis() - startTime
        DebugLog.info("JarDataCache: ready in ${elapsed}ms - " +
            "${spawns.size} species with spawns, " +
            "${habitat.size} species with habitat spawns, " +
            "${scan.evolutions.size} species with evolutions, " +
            "${scan.moves.size} species with moves, " +
            "${scan.traits.size} species with breeding/dex traits, " +
            "${fossils.values.sumOf { it.size }} fossils for ${fossils.size} species, " +
            "${typeChart.size} type chart overrides")
    }

    // ==================== Preset Loading ====================

    private fun loadPresetsFromJars(modRoots: List<Path>): Map<String, JsonObject> {
        val presets = mutableMapOf<String, JsonObject>()

        for (root in modRoots) {
            try {
                val dataDir = root.resolve("data")
                if (!Files.exists(dataDir) || !Files.isDirectory(dataDir)) continue

                Files.list(dataDir).use { namespaces ->
                    namespaces.filter { Files.isDirectory(it) }.forEach { namespace ->
                        val presetDir = namespace.resolve("spawn_detail_presets")
                        if (!Files.exists(presetDir) || !Files.isDirectory(presetDir)) return@forEach

                        Files.walk(presetDir, 5).use { files ->
                            files.filter { it.toString().endsWith(".json") && Files.isRegularFile(it) }.forEach { file ->
                                try {
                                    val name = file.fileName.toString().removeSuffix(".json")
                                    val obj = InputStreamReader(Files.newInputStream(file), Charsets.UTF_8).use { reader ->
                                        JsonParser.parseReader(reader).asJsonObject
                                    }
                                    presets[name] = obj
                                } catch (_: Exception) {}
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        // A companion server's presets replace whatever this client's own packs would add.
        if (ServerDataView.mirrors("spawn_detail_presets")) {
            for ((id, json) in ServerDataView.files("spawn_detail_presets")) {
                presets[id.substringAfterLast('/').removeSuffix(".json")] = json
            }
            return presets
        }

        // Also scan local datapacks (directories)
        try {
            val datapacksDir = gameDir().resolve("datapacks")
            if (Files.exists(datapacksDir) && Files.isDirectory(datapacksDir)) {
                Files.list(datapacksDir).use { packs ->
                    packs.filter { Files.isDirectory(it) }.forEach { pack ->
                        val dataDir = pack.resolve("data")
                        if (!Files.exists(dataDir)) return@forEach
                        Files.list(dataDir).use { namespaces ->
                            namespaces.filter { Files.isDirectory(it) }.forEach { namespace ->
                                val presetDir = namespace.resolve("spawn_detail_presets")
                                if (!Files.exists(presetDir) || !Files.isDirectory(presetDir)) return@forEach
                                Files.walk(presetDir, 5).use { files ->
                                    files.filter { it.toString().endsWith(".json") && Files.isRegularFile(it) }.forEach { file ->
                                        try {
                                            val name = file.fileName.toString().removeSuffix(".json")
                                            val obj = InputStreamReader(Files.newInputStream(file), Charsets.UTF_8).use { reader ->
                                                JsonParser.parseReader(reader).asJsonObject
                                            }
                                            presets[name] = obj
                                        } catch (_: Exception) {}
                                    }
                                }
                            }
                        }
                    }
                }

                // Scan ZIP datapacks for presets
                scanZipDatapacks(datapacksDir, "spawn_detail_presets") { _, _, entryName, json ->
                    val name = entryName.substringAfterLast('/').removeSuffix(".json")
                    presets[name] = json
                }
            }
        } catch (_: Exception) {}

        return presets
    }

    // ==================== Spawn Parsing ====================

    /** This client's own copy of CobbleTerrain, for a server that can't say what it does. */
    private fun readTerrain(root: Path): WorldFacts? = try {
        val data = root.resolve("data")
        val base = data.resolve(TerrainFiles.NAMESPACE)
        val files = Files.walk(base.resolve(TerrainFiles.ROOT)).use { walk ->
            walk.filter { it.toString().endsWith(".json") }.toList()
        }.associate { base.relativize(it).joinToString("/") to Files.readString(it) }
        val terrain = TerrainFiles(files)
        fun file(id: String, folder: String, ext: String) =
            data.resolve(id.substringBefore(':')).resolve("$folder/${id.substringAfter(':')}.$ext")
        val finds = terrain.finds(
            exists = { Files.exists(file(it, "worldgen/structure", "json")) },
            structure = { id -> file(id, "structure", "nbt").takeIf { Files.exists(it) }?.let(Files::readAllBytes) },
            rewards = { id ->
                val dir = data.resolve(id.substringBefore(':')).resolve("loot_table/reward/${id.substringAfter(':')}")
                if (!Files.isDirectory(dir)) emptyList() else Files.list(dir).use { list -> list.toList() }.map(Files::readString)
            },
        )
        WorldFacts(places = terrain.places(), finds = finds)
    } catch (e: Exception) {
        DebugLog.warn("JarDataCache: could not read CobbleTerrain's places: ${e.message}")
        null
    }

    /**
     * A datapack file takes the place of a mod's with the same id. Only kept to where the regions need the
     * spawn list to be exact.
     */
    private fun packsReplaceFiles(): Boolean =
        ServerDataView.world() != null || knownModRoots.any { it.id == "cobbleregions" || it.id == "cobbleterrain" }

    private fun parseSpawnsFromJars(modRoots: List<Path>, presets: Map<String, JsonObject>): Map<String, List<SpawnInfo>> {
        val result = mutableMapOf<String, MutableList<SpawnInfo>>()
        var fileCount = 0
        var spawnCount = 0
        var failCount = 0

        // One spawn pool file: `{ "enabled": true, "spawns": [ ... ] }`. Every source below goes through here.
        fun ingestPool(obj: JsonObject, gatedByServer: Boolean = false) {
            if (obj.has("enabled") && !obj.get("enabled").asBoolean) return
            if (!gatedByServer && !poolAppliesToLoadedMods(obj)) return
            val spawns = obj.getAsJsonArray("spawns") ?: return
            fileCount++
            for (spawnElem in spawns) {
                try {
                    val spawn = spawnElem.asJsonObject
                    val infos = if (spawn.has("herdablePokemon")) parseHerdSpawn(spawn, presets)
                        else listOfNotNull(parseSpawnEntry(spawn, presets))
                    for (info in infos) {
                        result.getOrPut(SpeciesNameNormalizer.normalize(info.pokemon)) { mutableListOf() }.add(info)
                        spawnCount++
                    }
                } catch (_: Exception) { failCount++ }
            }
        }

        // With a companion server the spawn pools are the server's, not whatever packs this client has.
        val fromServer = ServerDataView.mirrors("spawn_pool_world")

        val sources = mutableListOf<Pair<Path, String>>() // (dataDir, namespace)
        val packSources = mutableListOf<Pair<Path, String>>()
        val replaced = HashSet<String>()
        fun fileId(spawnDir: Path, ns: String, file: Path) = "$ns:spawn_pool_world/" + spawnDir.relativize(file).joinToString("/")

        // Collect from mod JARs
        for (root in modRoots) {
            try {
                val dataDir = root.resolve("data")
                if (!Files.exists(dataDir) || !Files.isDirectory(dataDir)) continue
                Files.list(dataDir).use { namespaces ->
                    namespaces.filter { Files.isDirectory(it) }.forEach { ns ->
                        val spawnDir = ns.resolve("spawn_pool_world")
                        if (Files.exists(spawnDir) && Files.isDirectory(spawnDir)) {
                            sources.add(spawnDir to ns.fileName.toString())
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        if (fromServer) {
            val gated = ServerDataView.namespaces() != null
            replaced += ServerDataView.files("spawn_pool_world").keys
            ServerDataView.files("spawn_pool_world").values.forEach { ingestPool(it, gatedByServer = gated) }
        } else {
            // Collect from local datapacks (directories)
            try {
                val datapacksDir = gameDir().resolve("datapacks")
                if (Files.exists(datapacksDir) && Files.isDirectory(datapacksDir)) {
                    Files.list(datapacksDir).use { packs ->
                        packs.filter { Files.isDirectory(it) }.forEach { pack ->
                            val dataDir = pack.resolve("data")
                            if (!Files.exists(dataDir)) return@forEach
                            Files.list(dataDir).use { namespaces ->
                                namespaces.filter { Files.isDirectory(it) }.forEach { ns ->
                                    val spawnDir = ns.resolve("spawn_pool_world")
                                    if (Files.exists(spawnDir) && Files.isDirectory(spawnDir)) {
                                        packSources.add(spawnDir to ns.fileName.toString())
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {}

            // Collect spawns from ZIP datapacks
            try {
                val datapacksDir = gameDir().resolve("datapacks")
                if (Files.exists(datapacksDir) && Files.isDirectory(datapacksDir)) {
                    scanZipDatapacks(datapacksDir, "spawn_pool_world") { _, ns, entry, json ->
                        replaced += "$ns:" + entry.substringAfter("data/$ns/")
                        ingestPool(json)
                    }
                }
            } catch (_: Exception) {}
        }

        if (packsReplaceFiles()) {
            for ((spawnDir, ns) in packSources) {
                runCatching { Files.walk(spawnDir, 10).use { files -> files.forEach { replaced += fileId(spawnDir, ns, it) } } }
            }
        } else {
            replaced.clear()
        }

        for ((spawnDir, ns) in sources + packSources) {
            val fromMod = (spawnDir to ns) !in packSources
            try {
                Files.walk(spawnDir, 10).use { files ->
                    files.filter { it.toString().endsWith(".json") && Files.isRegularFile(it) }.forEach { file ->
                        if (fromMod && fileId(spawnDir, ns, file) in replaced) return@forEach
                        try {
                            val obj = InputStreamReader(Files.newInputStream(file), Charsets.UTF_8).use { reader ->
                                JsonParser.parseReader(reader).asJsonObject
                            }
                            ingestPool(obj)
                        } catch (_: Exception) { failCount++ }
                    }
                }
            } catch (_: Exception) {}
        }

        DebugLog.info("JarDataCache: parsed $spawnCount spawns from $fileCount files ($failCount failed)")
        return result
    }

    /** The same gate Cobblemon puts on a whole pool file, which it only applies on the server. */
    private fun poolAppliesToLoadedMods(pool: JsonObject): Boolean {
        val mods = ServerDataView.installed()
            ?: runCatching { com.cobbledex.platform.PlatformHelper.getLoadedMods().keys }.getOrNull()
            ?: return true
        val needed = pool.optStringArray("neededInstalledMods")
        val barred = pool.optStringArray("neededUninstalledMods")
        return needed.all { it in mods } && barred.none { it in mods }
    }

    /** Every `data/<namespace>` this client can see in its mods and local datapacks, zipped or not. */
    fun localDataNamespaces(): Set<String> {
        val found = mutableSetOf<String>()
        fun addFrom(root: Path) {
            val data = root.resolve("data")
            if (!Files.isDirectory(data)) return
            Files.list(data).use { dirs -> dirs.forEach { found.add(it.fileName.toString().trimEnd('/')) } }
        }
        SpawnDataLoader.getModRootPaths().forEach { root -> runCatching { addFrom(root) } }

        val datapacks = gameDir().resolve("datapacks")
        if (Files.isDirectory(datapacks)) {
            Files.list(datapacks).use { packs ->
                packs.forEach { pack ->
                    runCatching {
                        if (Files.isDirectory(pack)) {
                            addFrom(pack)
                        } else if (pack.toString().endsWith(".zip")) {
                            java.util.zip.ZipFile(pack.toFile()).use { zip ->
                                zip.entries().asSequence()
                                    .map { it.name.split('/') }
                                    .filter { it.size > 2 && it[0] == "data" }
                                    .forEach { found.add(it[1]) }
                            }
                        }
                    }
                }
            }
        }
        return found
    }

    /** A `pokemon-herd` entry, one [SpawnInfo] per member. See [HerdSpawnReader.spawnInfos]. */
    internal fun parseHerdSpawn(spawn: JsonObject, presets: Map<String, JsonObject>): List<SpawnInfo> {
        val base = parseSpawnEntry(spawn, presets, herd = true) ?: return emptyList()
        val members = spawn.optArray("herdablePokemon")?.mapNotNull { element ->
            runCatching { parseHerdMember(element.asJsonObject) }.getOrNull()
        }.orEmpty()
        if (members.isEmpty()) return emptyList()
        return HerdSpawnReader.spawnInfos(base, members, spawn.optInt("maxHerdSize") ?: 10).map { it.second }
    }

    private fun parseHerdMember(member: JsonObject): HerdSpawnReader.HerdMember? {
        val tokens = member.optString("pokemon")?.lowercase()?.split(" ")?.filter { it.isNotBlank() }.orEmpty()
        val species = tokens.firstOrNull()?.substringAfter(':') ?: return null
        val properties = tokens.drop(1)
        val isAlpha = properties.any { it == "alpha" || it == "alpha=true" }
        val variant = properties.filterNot { it == "alpha=true" || it == "alpha" || it.startsWith("held_item=") }
        val isLeader = member.optBool("isLeader") ?: false
        val isFollower = member.optBool("isFollower") ?: true
        return HerdSpawnReader.HerdMember(
            species = species,
            formAspects = (listOfNotNull("alpha".takeIf { isAlpha }) + variant).joinToString(" "),
            role = if (isLeader) HerdRole.LEADER else if (isFollower) HerdRole.FOLLOWER else HerdRole.ANY,
            isAlpha = isAlpha,
            heldItemId = properties.firstOrNull { it.startsWith("held_item=") }?.substringAfter('='),
            levelRange = member.optString("levelRange"),
            maxCount = member.optInt("maxTimes") ?: 1,
            weight = member.optFloat("weight") ?: 1f,
        )
    }

    internal fun parseSpawnEntry(spawn: JsonObject, presets: Map<String, JsonObject>, herd: Boolean = false): SpawnInfo? {
        val pokemon = spawn.optString("pokemon") ?: if (herd) "" else return null
        val species = pokemon.split(" ").firstOrNull()?.lowercase() ?: return null

        // Extract form/aspects from the pokemon property string (e.g. "raichu alolan")
        val parts = pokemon.split(" ")
        val formAspects = if (parts.size > 1) parts.drop(1).joinToString(" ").lowercase() else ""

        val bucket = spawn.optString("bucket") ?: "common"
        val levelStr = spawn.optString("level") ?: spawn.optString("levelRange") ?: "1-100"
        val weight = spawn.optFloat("weight") ?: 1.0f
        val context = spawn.optString("spawnablePositionType") ?: spawn.optString("context") ?: spawn.optString("type") ?: "grounded"

        // Load preset names and merge their conditions
        val presetNames = spawn.optStringArray("presets")
        var condition = spawn.optObject("condition")
        var anticondition = spawn.optObject("anticondition")

        for (presetName in presetNames) {
            val preset = presets[presetName]
            if (preset != null) {
                condition = mergeConditions(condition, preset.optObject("condition"))
                anticondition = mergeConditions(anticondition, preset.optObject("anticondition"))
            }
        }

        // Extract spawn condition fields
        val biomes = condition.optStringArray("biomes")
        val structures = condition.optStringArray("structures")
        val dimensions = condition.optStringArray("dimensions")
        val neededNearbyBlocks = condition.optStringArray("neededNearbyBlocks")
        // The same preset noise the runtime reader drops; see SpawnDataLoader.NATURAL_GROUND_TAG.
        val neededBaseBlocks = condition.optStringArray("neededBaseBlocks").filterNot { it == SpawnDataLoader.NATURAL_GROUND_TAG }
        val canSeeSky = condition?.optBool("canSeeSky")
        val minLight = condition?.optInt("minLight")
        val maxLight = condition?.optInt("maxLight")
        val minSkyLight = condition?.optInt("minSkyLight")
        val maxSkyLight = condition?.optInt("maxSkyLight")
        val minY = condition?.optInt("minY")
        val maxY = condition?.optInt("maxY")
        val timeRange = condition?.optString("timeRange")
        val isRaining = condition?.optBool("isRaining")
        val isThundering = condition?.optBool("isThundering")
        val moonPhase = condition?.optString("moonPhase")
        val fluid = condition?.optString("fluid")

        // Weight multipliers - handle both plural array and singular object forms
        val weightMults = mutableListOf<WeightMultiplier>()
        spawn.optArray("weightMultipliers")?.forEach { wmElem ->
            try {
                val wm = wmElem.asJsonObject
                val mult = wm.optFloat("multiplier") ?: return@forEach
                val parts = parseWeightMultiplierConditions(wm)
                weightMults.add(WeightMultiplier(multiplier = mult, conditionParts = parts))
            } catch (_: Exception) {}
        }
        // Singular "weightMultiplier" (single object, not array)
        if (weightMults.isEmpty()) {
            spawn.optObject("weightMultiplier")?.let { wm ->
                val mult = wm.optFloat("multiplier")
                if (mult != null) {
                    val parts = parseWeightMultiplierConditions(wm)
                    weightMults.add(WeightMultiplier(multiplier = mult, conditionParts = parts))
                }
            }
        }

        // Fishing lure level
        val minLureLevel = condition?.optInt("minLureLevel")

        // Anti-conditions
        val anti = if (anticondition != null) {
            SpawnAntiCondition(
                biomes = anticondition.optStringArray("biomes"),
                structures = anticondition.optStringArray("structures"),
                neededBaseBlocks = anticondition.optStringArray("neededBaseBlocks").filterNot { it == SpawnDataLoader.FARMLAND_ID },
                neededNearbyBlocks = anticondition.optStringArray("neededNearbyBlocks"),
                minY = anticondition.optInt("minY"),
                maxY = anticondition.optInt("maxY"),
                timeRange = anticondition.optString("timeRange"),
                dimensions = anticondition.optStringArray("dimensions"),
                isRaining = anticondition.optBool("isRaining"),
                isThundering = anticondition.optBool("isThundering"),
                minLight = anticondition.optInt("minLight"),
                maxLight = anticondition.optInt("maxLight"),
                moonPhase = anticondition.optString("moonPhase"),
                minLureLevel = anticondition.optInt("minLureLevel"),
                maxLureLevel = anticondition.optInt("maxLureLevel"),
                isSlimeChunk = anticondition.optBool("isSlimeChunk"),
                isPokeSnack = anticondition.optBool("isPokeSnack"),
            )
        } else null

        return SpawnInfo(
            id = spawn.optString("id") ?: species,
            pokemon = species,
            formAspects = formAspects,
            bucket = bucket,
            weight = weight,
            levelRange = levelStr,
            context = context.lowercase(),
            biomes = biomes,
            timeRange = timeRange,
            weather = SpawnWeather(isRaining, isThundering),
            dimensions = dimensions,
            structures = structures,
            canSeeSky = canSeeSky,
            minLight = minLight,
            maxLight = maxLight,
            minSkyLight = minSkyLight,
            maxSkyLight = maxSkyLight,
            minY = minY,
            maxY = maxY,
            neededNearbyBlocks = neededNearbyBlocks,
            neededBaseBlocks = neededBaseBlocks,
            moonPhase = moonPhase,
            presets = presetNames,
            fluid = fluid,
            anticondition = if (anti?.isEmpty == true) null else anti,
            weightMultipliers = weightMults,
            minLureLevel = minLureLevel,
            isPokeSnack = condition?.optBool("isPokeSnack"),
            isSlimeChunk = condition?.optBool("isSlimeChunk"),
            maxLureLevel = condition?.optInt("maxLureLevel"),
            rodType = condition?.optString("rodType"),
            bait = condition?.optString("bait"),
            minX = condition?.optInt("minX"),
            maxX = condition?.optInt("maxX"),
            minZ = condition?.optInt("minZ"),
            maxZ = condition?.optInt("maxZ"),
            minHeight = condition?.optInt("minHeight"),
            maxHeight = condition?.optInt("maxHeight"),
            spawnDrops = parseSpawnDrops(spawn),
        )
    }

    private fun parseSpawnDrops(spawn: JsonObject): List<DropEntryInfo> =
        spawn.optObject("drops")?.optArray("entries")?.mapNotNull { element ->
            val entry = runCatching { element.asJsonObject }.getOrNull() ?: return@mapNotNull null
            val item = entry.optString("item") ?: return@mapNotNull null
            DropEntryInfo(
                itemId = item,
                percentage = entry.optFloat("percentage") ?: 100f,
                quantity = entry.optInt("quantity") ?: 1,
                quantityRange = entry.optString("quantityRange"),
            )
        }.orEmpty()

    // ==================== Habitat Pool Parsing ====================

    /**
     * Habitat pools (`data/<ns>/habitat_pools/`, Cobblemon 1.8.0+). Cobblemon's [HabitatPools]
     * registry has an empty `sync()`, so - exactly like `spawn_pool_world` - the client only has these
     * from its own jars / datapacks. Each file is one habitat: `{ name, type, spawns: [ { species,
     * bucket, spawnablePositionType, weight, levelRange, phases, minLight, maxLight } ] }`. `phases`
     * (e.g. `"1-3, 5"`) selects which of the habitat's day-cycle phases the species appears in.
     */
    private fun parseHabitatPoolsFromJars(modRoots: List<Path>): Map<String, List<SpawnInfo>> {
        val result = mutableMapOf<String, MutableList<SpawnInfo>>()
        var poolCount = 0
        var spawnCount = 0

        fun ingest(json: JsonObject) {
            val nameKey = json.optString("name") ?: return
            val spawns = json.optArray("spawns") ?: return
            val spawnObjs = spawns.mapNotNull { if (it.isJsonObject) it.asJsonObject else null }
            val totalPhases = spawnObjs
                .flatMap { parsePhaseSet(it.optString("phases")) }
                .toSet().size.coerceAtLeast(1)
            poolCount++
            for (spawnObj in spawnObjs) {
                val info = parseHabitatSpawnEntry(spawnObj, nameKey, totalPhases) ?: continue
                result.getOrPut(SpeciesNameNormalizer.normalize(info.pokemon)) { mutableListOf() }.add(info)
                spawnCount++
            }
        }

        forEachDataFile(modRoots, "habitat_pools") { json -> try { ingest(json) } catch (_: Exception) {} }

        DebugLog.info("JarDataCache: parsed $spawnCount habitat spawns from $poolCount pools")
        return result
    }

    private fun parseHabitatSpawnEntry(spawn: JsonObject, habitatNameKey: String, totalPhases: Int): SpawnInfo? {
        val rawSpecies = spawn.optString("species") ?: return null
        val species = rawSpecies.split(" ").firstOrNull()?.lowercase()?.substringAfter(':') ?: return null
        val formAspects = rawSpecies.split(" ").drop(1).joinToString(" ").lowercase()

        val phaseSpec = spawn.optString("phases")?.trim().takeUnless { it.isNullOrBlank() }
        val phaseSet = parsePhaseSet(phaseSpec)

        return SpawnInfo.minimal(
            id = "habitat/${habitatNameKey.substringAfterLast('.')}/$species",
            pokemon = species,
            formAspects = formAspects,
            bucket = spawn.optString("bucket") ?: "common",
            weight = spawn.optFloat("weight") ?: 1f,
            levelRange = spawn.optString("levelRange") ?: spawn.optString("level") ?: "1-100",
            context = (spawn.optString("spawnablePositionType") ?: spawn.optString("context") ?: "grounded").lowercase(),
            minLight = spawn.optInt("minLight"),
            maxLight = spawn.optInt("maxLight"),
            habitat = HabitatContext(
                habitatNameKey = habitatNameKey,
                phases = phaseSpec ?: "",
                phaseCount = phaseSet.size.coerceAtLeast(if (phaseSpec == null) totalPhases else 1),
                totalPhases = totalPhases,
            ),
        )
    }

    /** Expands a phase spec like `"1, 3-5"` into `{1, 3, 4, 5}`. Blank / null → empty. */
    internal fun parsePhaseSet(spec: String?): Set<Int> {
        if (spec.isNullOrBlank()) return emptySet()
        val out = sortedSetOf<Int>()
        for (part in spec.split(',')) {
            val t = part.trim()
            if (t.isEmpty()) continue
            val dash = t.indexOf('-', startIndex = if (t.startsWith('-')) 1 else 0)
            if (dash > 0) {
                val lo = t.substring(0, dash).trim().toIntOrNull()
                val hi = t.substring(dash + 1).trim().toIntOrNull()
                if (lo != null && hi != null && lo <= hi) for (i in lo..hi) out.add(i)
            } else {
                t.toIntOrNull()?.let { out.add(it) }
            }
        }
        return out
    }

    // ==================== Native TM Parsing ====================

    /**
     * Cobblemon's native TM registry (`data/<ns>/tms/`, 1.8.0+). Fallback for when the client-synced
     * `TechnicalMachines` registry ([NativeTmDataLoader]) isn't available. Shape per file:
     * `{ moveName, type, obtainMethods: [{variant}], recipe: [{ item | tag, count }] }`.
     */
    private fun parseTmsFromJars(modRoots: List<Path>): Map<String, TmInfo> {
        val result = LinkedHashMap<String, TmInfo>()
        forEachDataFile(modRoots, "tms") { json ->
            try {
                parseTmObject(json)?.let { result[it.moveName] = it }
            } catch (_: Exception) {}
        }
        DebugLog.info("JarDataCache: parsed ${result.size} native TMs")
        return result
    }

    // ==================== Marks Parsing ====================

    /** Cobblemon Mark registry (`data/<ns>/marks/`, 1.8.0+). Fallback for [MarkDataLoader]. */
    private fun parseMarksFromJars(modRoots: List<Path>): List<MarkInfo> {
        val result = LinkedHashMap<String, MarkInfo>()
        forEachDataFile(modRoots, "marks") { json ->
            try {
                parseMarkObject(json)?.let { result[it.id] = it }
            } catch (_: Exception) {}
        }
        DebugLog.info("JarDataCache: parsed ${result.size} marks")
        return result.values.toList()
    }

    internal fun parseMarkObject(json: JsonObject): MarkInfo? {
        val nameKey = json.optString("name") ?: return null
        val id = "cobblemon:${nameKey.substringAfterLast('.')}"
        return MarkInfo(
            id = id,
            nameKey = nameKey,
            descriptionKey = json.optString("description") ?: "$nameKey.desc",
            titleKey = json.optString("title"),
            titleColor = json.optString("titleColor") ?: json.optString("titleColour"),
            chance = json.optFloat("chance") ?: 0f,
            group = json.optString("group"),
            sortOrder = json.optInt("sortOrder") ?: 0,
            indexNumber = json.optInt("indexNumber"),
        )
    }

    internal fun parseTmObject(json: JsonObject): TmInfo? {
        val move = (json.optString("moveName") ?: return null).lowercase()
        val type = json.optString("type")?.lowercase()?.ifBlank { null }
        val variants = json.optArray("obtainMethods")?.mapNotNull {
            if (it.isJsonObject) it.asJsonObject.optString("variant") else null
        } ?: emptyList()
        val passive = variants.any { it.substringAfterLast(':') == "default" }
        val ingredients = json.optArray("recipe")?.mapNotNull { el ->
            if (!el.isJsonObject) return@mapNotNull null
            val o = el.asJsonObject
            val count = o.optInt("count") ?: 1
            val item = o.optString("item")
            val tag = o.optString("tag")
            when {
                item != null -> TmIngredient(listOf(item), count)
                tag != null -> TmIngredient(emptyList(), count, tagId = tag)
                else -> null
            }
        } ?: emptyList()
        return TmInfo(move, type, ingredients, passive, "bundled")
    }

    /**
     * (namespace subdirectory, human-readable source label) pairs for `data/<ns>/$subPath` across
     * mod jars and directory datapacks. Shared by [forEachDataFile] and [forEachDataText] - zip
     * datapacks are collected separately since they don't expose real filesystem directories.
     */
    private fun collectNamespaceDirs(modRoots: List<Path>, subPath: String, includeLocalPacks: Boolean = true): List<Pair<Path, String>> {
        val dirs = mutableListOf<Pair<Path, String>>()
        for (root in modRoots) {
            try {
                val dataDir = root.resolve("data")
                if (!Files.isDirectory(dataDir)) continue
                Files.list(dataDir).use { it.filter { ns -> Files.isDirectory(ns) }.forEach { ns ->
                    ns.resolve(subPath).takeIf { d -> Files.isDirectory(d) }
                        ?.let { dirs.add(it to "jar:${root.fileName}") }
                } }
            } catch (_: Exception) {}
        }
        if (!includeLocalPacks) return dirs
        try {
            val datapacksDir = gameDir().resolve("datapacks")
            if (Files.isDirectory(datapacksDir)) {
                Files.list(datapacksDir).use { it.filter { p -> Files.isDirectory(p) }.forEach { pack ->
                    val dataDir = pack.resolve("data")
                    if (Files.isDirectory(dataDir)) Files.list(dataDir).use { nss ->
                        nss.filter { ns -> Files.isDirectory(ns) }.forEach { ns ->
                            ns.resolve(subPath).takeIf { d -> Files.isDirectory(d) }
                                ?.let { dirs.add(it to "datapack:${pack.fileName}") }
                        }
                    }
                } }
            }
        } catch (_: Exception) {}
        return dirs
    }

    /** Every `.zip` datapack under [datapacksDir] matching [packFilter], opened and handed to [action]. */
    private fun forEachZipDatapack(datapacksDir: Path, packFilter: (Path) -> Boolean = { true }, action: (ZipFile, Path) -> Unit) {
        try {
            Files.list(datapacksDir).use { packs ->
                packs.filter { it.toString().endsWith(".zip") && Files.isRegularFile(it) && packFilter(it) }.forEach { zipPath ->
                    try {
                        ZipFile(zipPath.toFile()).use { zip -> action(zip, zipPath) }
                    } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {}
    }

    /**
     * Walks every JSON file under `data/<ns>/<subDir>` across mod jars, directory datapacks and zip
     * datapacks, handing each parsed object to [handler]. For a flat single-object-per-file shape
     * (like habitat pools); callers that need the `spawns`-array wrapper keep their own loops.
     */
    private inline fun forEachDataFile(modRoots: List<Path>, subDir: String, crossinline handler: (JsonObject) -> Unit) {
        // A companion server's files stand in for this client's own packs (see ServerDataView).
        val fromServer = ServerDataView.mirrors(subDir)
        for ((dir, _) in collectNamespaceDirs(modRoots, subDir, includeLocalPacks = !fromServer)) {
            try {
                Files.walk(dir, 10).use { files ->
                    files.filter { it.toString().endsWith(".json") && Files.isRegularFile(it) }.forEach { file ->
                        try {
                            val obj = InputStreamReader(Files.newInputStream(file), Charsets.UTF_8).use { r ->
                                JsonParser.parseReader(r).asJsonObject
                            }
                            handler(obj)
                        } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {}
        }

        if (fromServer) {
            ServerDataView.files(subDir).values.forEach { handler(it) }
            return
        }
        try {
            val datapacksDir = gameDir().resolve("datapacks")
            if (Files.isDirectory(datapacksDir)) {
                scanZipDatapacks(datapacksDir, subDir) { _, _, _, json -> handler(json) }
            }
        } catch (_: Exception) {}
    }

    // ==================== Type Chart Override Parsing ====================

    private const val TYPE_CHART_SUBPATH = "mega_showdown/showdown/typecharts"

    /**
     * Type effectiveness overrides from `data/<ns>/mega_showdown/showdown/typecharts/<type>.js`
     * - the Showdown-style `damageTaken` scripts that mega_showdown reads to patch Cobblemon's
     * battle engine, and how rebalance packs like Project Lazuli redefine type matchups. Each file
     * is named after the *defending* type and maps each attacking type to a Showdown damage code
     * (0 = normal, 1 = super effective, 2 = not very effective, 3 = immune), so the result is keyed
     * defending-type-first to match how [TypeChart.applyOverrides] consumes it.
     *
     * Sources are scanned mod jars first, then directory datapacks, then zip datapacks - if two of
     * them define the same defending type (e.g. two rebalance packs both loaded), the later source
     * wins and a warning is logged naming both, rather than resolving silently.
     */
    private fun parseTypeChartOverridesFromJars(modRoots: List<Path>): Map<String, Map<String, Float>> {
        val result = mutableMapOf<String, Map<String, Float>>()
        val sourceOf = mutableMapOf<String, String>()
        forEachDataText(modRoots, TYPE_CHART_SUBPATH, ".js") { fileName, text, source ->
            applyTypeChartEntry(result, sourceOf, fileName, text, source)
        }
        DebugLog.info("JarDataCache: parsed type chart overrides for ${result.size} defending types")
        return result
    }

    /**
     * Re-reads the type chart overrides from the packs the hosted world actually loaded, replacing
     * whatever [parseTypeChartOverridesFromJars] found at startup.
     *
     * That startup scan runs before a world exists, so it can only ever see mod jars and
     * `<gameDir>/datapacks/` - a rebalance pack installed into the world's own `datapacks/` folder,
     * or served by a loader mod like OpenLoader, is invisible to it. That's why Project Lazuli's
     * type chart applied when it was installed as a mod but not as a datapack: same files, a
     * location the scan never looked in. See [LocalDataSource] for why asking the server is the
     * complete answer rather than one more folder to guess at.
     *
     * Returns whether the overrides actually changed, so a caller only pays for a rebuild when they
     * did - on the overwhelmingly common join, where the startup scan already had it right, this
     * finds the same chart and costs nothing further.
     */
    fun rescanTypeChartOverrides(resourceManager: ResourceManager): Boolean {
        val result = mutableMapOf<String, Map<String, Float>>()
        val sourceOf = mutableMapOf<String, String>()
        for (entry in LocalDataSource.readText(resourceManager, TYPE_CHART_SUBPATH, ".js")) {
            applyTypeChartEntry(result, sourceOf, entry.fileName, entry.text, "pack:${entry.sourcePackId}")
        }
        if (result == cachedTypeChartOverrides) return false
        DebugLog.info(
            "JarDataCache: type chart overrides refreshed from loaded datapacks - " +
                "${cachedTypeChartOverrides.size} -> ${result.size} defending types"
        )
        cachedTypeChartOverrides = result
        return true
    }

    /**
     * Merges one type chart script into [result], logging (via [sourceOf]) when [source] isn't the
     * first to define that defending type - see [parseTypeChartOverridesFromJars]. Pulled out as its
     * own function so the collision behavior is directly unit-testable without touching a filesystem.
     */
    internal fun applyTypeChartEntry(
        result: MutableMap<String, Map<String, Float>>,
        sourceOf: MutableMap<String, String>,
        fileName: String,
        text: String,
        source: String,
    ) {
        val overrides = parseDamageTakenBlock(text)
        if (overrides.isEmpty()) return
        val type = fileName.lowercase()
        sourceOf[type]?.let { existing ->
            DebugLog.warn(
                "Type chart override for '$type' defined by both $existing and $source - " +
                    "using $source (last scanned wins)"
            )
        }
        result[type] = overrides
        sourceOf[type] = source
    }

    private val DAMAGE_TAKEN_BLOCK = Regex("damageTaken\\s*:\\s*\\{([^}]*)}", RegexOption.DOT_MATCHES_ALL)
    private val DAMAGE_TAKEN_ENTRY = Regex("['\"]?(\\w+)['\"]?\\s*:\\s*(\\d)")

    internal fun parseDamageTakenBlock(text: String): Map<String, Float> {
        val block = DAMAGE_TAKEN_BLOCK.find(text)?.groupValues?.get(1) ?: return emptyMap()
        val result = mutableMapOf<String, Float>()
        for (match in DAMAGE_TAKEN_ENTRY.findAll(block)) {
            val multiplier = when (match.groupValues[2].toInt()) {
                1 -> 2f
                2 -> 0.5f
                3 -> 0f
                else -> 1f
            }
            result[match.groupValues[1].lowercase()] = multiplier
        }
        return result
    }

    /**
     * Walks every file directly under `data/<ns>/$subPath` across mod jars, directory datapacks
     * and zip datapacks, handing each file's raw text - plus a human-readable source label, for
     * collision reporting - to [handler]. Mirrors [forEachDataFile]'s three sources, but for
     * plain-text files (like the Showdown-JS type chart scripts) rather than JSON.
     */
    private fun forEachDataText(
        modRoots: List<Path>,
        subPath: String,
        extension: String,
        handler: (fileName: String, text: String, source: String) -> Unit,
    ) {
        for ((dir, source) in collectNamespaceDirs(modRoots, subPath)) {
            try {
                Files.walk(dir, 5).use { files ->
                    files.filter { it.toString().endsWith(extension) && Files.isRegularFile(it) }.forEach { file ->
                        try {
                            val text = Files.readString(file, Charsets.UTF_8)
                            handler(file.fileName.toString().removeSuffix(extension), text, source)
                        } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {}
        }

        try {
            val datapacksDir = gameDir().resolve("datapacks")
            if (Files.isDirectory(datapacksDir)) {
                scanZipDatapackTexts(datapacksDir, subPath, extension, handler)
            }
        } catch (_: Exception) {}
    }

    private fun scanZipDatapackTexts(
        datapacksDir: Path,
        subPath: String,
        extension: String,
        handler: (fileName: String, text: String, source: String) -> Unit,
    ) {
        val pattern = Regex("^data/[^/]+/${Regex.escape(subPath)}/[^/]+${Regex.escape(extension)}\$")
        forEachZipDatapack(datapacksDir) { zip, zipPath ->
            for (entry in zip.entries()) {
                if (entry.isDirectory || !pattern.matches(entry.name)) continue
                try {
                    val text = zip.getInputStream(entry).use { stream ->
                        InputStreamReader(stream, Charsets.UTF_8).readText()
                    }
                    val fileName = entry.name.substringAfterLast('/').removeSuffix(extension)
                    handler(fileName, text, "zip:${zipPath.fileName}")
                } catch (_: Exception) {}
            }
        }
    }

    /**
     * Parse conditions from a weight multiplier object. Handles both:
     * - "conditions": [...] (array of condition objects)
     * - "condition": {...} (single condition object)
     */
    private fun parseWeightMultiplierConditions(wm: JsonObject): List<WeightConditionPart> {
        // Plural arrays and singular objects both appear in the wild.
        fun objects(plural: String, singular: String): List<JsonObject> =
            wm.optArray(plural)?.mapNotNull { runCatching { it.asJsonObject }.getOrNull() }.orEmpty() +
                listOfNotNull(wm.optObject(singular))

        val conditions = objects("conditions", "condition")
        val anticonditions = objects("anticonditions", "anticondition")
        if (conditions.isEmpty() && anticonditions.isEmpty()) return WeightConditionParts.ALWAYS
        val parts = conditions.flatMap(::weightParts) + anticonditions.flatMap(::weightParts).map(WeightConditionParts::negated)
        return parts.ifEmpty { WeightConditionParts.CONDITIONAL }
    }

    private fun weightParts(cond: JsonObject): List<WeightConditionPart> =
        WeightConditionParts.of(
            WeightConditionParts.Facts(
                isThundering = cond.optBool("isThundering"),
                isRaining = cond.optBool("isRaining"),
                timeRange = weightTimeRange(cond),
                moonPhase = cond.optString("moonPhase"),
                biomes = cond.optStringArray("biomes"),
                structures = cond.optStringArray("structures"),
                nearbyBlocks = cond.optStringArray("neededNearbyBlocks"),
                minLureLevel = cond.optInt("minLureLevel"),
                maxLureLevel = cond.optInt("maxLureLevel"),
                minLight = cond.optInt("minLight"),
                maxLight = cond.optInt("maxLight"),
                minY = cond.optInt("minY"),
                maxY = cond.optInt("maxY"),
                isPokeSnack = cond.optBool("isPokeSnack"),
                isSlimeChunk = cond.optBool("isSlimeChunk"),
                canSeeSky = cond.optBool("canSeeSky"),
                minSkyLight = cond.optInt("minSkyLight"),
                maxSkyLight = cond.optInt("maxSkyLight"),
                dimensions = cond.optStringArray("dimensions"),
            )
        )

    private fun weightTimeRange(cond: JsonObject): String? {
        // timeRange can be a string ("twilight", "night") or an object with ranges
        val timeRangeElem = cond.get("timeRange") ?: return null
        if (timeRangeElem.isJsonPrimitive) return timeRangeElem.asString
        if (!timeRangeElem.isJsonObject) return null
        val ranges = timeRangeElem.asJsonObject.optArray("ranges") ?: return null
        return ranges.mapNotNull {
            if (!it.isJsonArray) return@mapNotNull null
            val arr = it.asJsonArray
            if (arr.size() < 2) return@mapNotNull null
            "${arr[0].asInt}-${arr[1].asInt}"
        }.joinToString(",").ifBlank { null }
    }

    /**
     * Merge two condition JSON objects. Values from [overlay] fill in
     * missing fields from [base]. List fields are combined.
     */
    private fun mergeConditions(base: JsonObject?, overlay: JsonObject?): JsonObject? {
        if (overlay == null) return base
        if (base == null) return overlay.deepCopy()

        val merged = base.deepCopy()
        for ((key, value) in overlay.entrySet()) {
            if (merged.has(key)) {
                // For array fields, combine them
                val existing = merged.get(key)
                if (existing.isJsonArray && value.isJsonArray) {
                    val combined = existing.asJsonArray.deepCopy()
                    for (elem in value.asJsonArray) {
                        val asStr = if (elem.isJsonPrimitive) elem.asString else elem.toString()
                        val alreadyHas = combined.any {
                            val s = if (it.isJsonPrimitive) it.asString else it.toString()
                            s == asStr
                        }
                        if (!alreadyHas) combined.add(elem)
                    }
                    merged.add(key, combined)
                }
                // For non-array, the spawn's value takes priority (don't overwrite)
            } else {
                merged.add(key, value.deepCopy())
            }
        }
        return merged
    }

    // ==================== Evolution Parsing ====================

    private class EvoMoveParseCounters {
        var fileCount = 0
        var failCount = 0
        var baseEvoCount = 0
        var formEvoCount = 0
    }

    /**
     * Everything one pass over the species JSON yields. Held as a single object so adding a field
     * doesn't mean widening four method signatures.
     */
    private class SpeciesJsonScan {
        val evolutions = mutableMapOf<String, MutableList<EvolutionInfo>>()
        val moves = mutableMapOf<String, JarMoveData>()
        val formMoves = mutableMapOf<String, JarMoveData>()
        val traits = mutableMapOf<String, JarTraitData>()
        val formTraits = mutableMapOf<String, JarTraitData>()
        val counters = EvoMoveParseCounters()
        /** Species name -> the mod id or datapack/resourcepack name whose "species" json file
         *  declared it. Only ever set from an outright declaration, never a "species_additions"
         *  patch, so a patch never misattributes a base-game species to the patching pack. */
        val provenance = mutableMapOf<String, String>()
    }

    private fun parseEvolutionsAndMovesFromJars(modRoots: List<SpawnDataLoader.ModRoot>): SpeciesJsonScan {
        val scan = SpeciesJsonScan()
        val result = scan.evolutions
        val counters = scan.counters

        // "species/*.json" files declare a species outright via a "name" field.
        // "species_additions/*.json" files patch an *existing* species (added by
        // another mod/base game) and identify their target via a "target" field
        // instead (e.g. "cobblemon:eevee") - no "name" field at all. Addon packs
        // like Extra Eeveelutions/Kazeran Eeveelutions add their evolution
        // branches this way, so both folders must be scanned or those branches
        // are silently invisible even though the base species' own evolutions
        // (from "species/") parse fine.
        for (root in modRoots) {
            try {
                scanLooseSpeciesDataDir(root.path.resolve("data"), scan, root.id)
            } catch (_: Exception) {}
        }

        // modRoots only enumerates Fabric-registered mod jars - content
        // shipped as a loose/zipped datapack or resourcepack (e.g. Fanmade
        // Form Funfair ships as a resourcepack zip, relying on the
        // ResourcePackOverrides mod to also apply its data/ folder as real
        // game data) never showed up here at all, even on setups where
        // Cobblemon's own runtime *did* load that content correctly - so
        // this raw-JSON fallback had nothing to merge in for it (confirmed
        // via /cobbledex evo: Fanmade Form Funfair's Roggenrola/Boldore
        // "Overgrown" species_additions files were invisible to JarDataCache
        // entirely, not just misparsed).
        // With a companion server the species files are the server's, not whatever packs this client has.
        if (ServerDataView.mirrors("species")) {
            for ((id, json) in ServerDataView.files("species")) {
                processSpeciesJsonObject(json, false, scan, ServerDataView.origin(id))
            }
            for (json in ServerDataView.files("species_additions").values) {
                processSpeciesJsonObject(json, true, scan, null)
            }
            DebugLog.info("JarDataCache: parsed ${counters.baseEvoCount} base + ${counters.formEvoCount} form evolutions from ${counters.fileCount} species files (${counters.failCount} failed) [server data]")
            return scan
        }

        try {
            val gameDir = gameDir()
            // Global datapacks (via the Globalpacks mod) apply unconditionally,
            // but resourcepacks are opt-in per options.txt's "resourcePacks"
            // list - the folder itself commonly holds disabled packs too (this
            // modpack keeps several "DO NOT ENABLE, credits only" packs sitting
            // right next to active ones, with hundreds of their own species
            // files). Scanning those unconditionally would silently blend in
            // evolution/move data for content the player never actually
            // enabled, so resourcepacks are filtered to the enabled set;
            // datapacks are not.
            val enabledResourcePackFiles = readEnabledResourcePackFileNames(gameDir)
            for (folderName in listOf("datapacks", "resourcepacks")) {
                val dir = gameDir.resolve(folderName)
                if (!Files.exists(dir) || !Files.isDirectory(dir)) continue
                val isResourcePacks = folderName == "resourcepacks"

                Files.list(dir).use { entries ->
                    entries.filter { Files.isDirectory(it) }
                        .filter { !isResourcePacks || it.fileName.toString() in enabledResourcePackFiles }
                        .forEach { pack ->
                            scanLooseSpeciesDataDir(pack.resolve("data"), scan, pack.fileName.toString())
                        }
                }

                val zipFilter: (Path) -> Boolean = { path ->
                    !isResourcePacks || path.fileName.toString() in enabledResourcePackFiles
                }
                for ((subFolder, isAddition) in listOf("species" to false, "species_additions" to true)) {
                    scanZipDatapacks(dir, subFolder, zipFilter) { packName, _, _, json ->
                        processSpeciesJsonObject(json, isAddition, scan, packName)
                    }
                }
            }
        } catch (_: Exception) {}

        DebugLog.info("JarDataCache: parsed ${counters.baseEvoCount} base + ${counters.formEvoCount} form evolutions from ${counters.fileCount} species files (${counters.failCount} failed)")
        return scan
    }

    private fun scanLooseSpeciesDataDir(dataDir: Path, scan: SpeciesJsonScan, origin: String? = null) {
        val counters = scan.counters
        if (!Files.exists(dataDir) || !Files.isDirectory(dataDir)) return

        Files.list(dataDir).use { namespaces ->
            namespaces.filter { Files.isDirectory(it) }.forEach { namespace ->
                for ((folderName, isAddition) in listOf("species" to false, "species_additions" to true)) {
                    val speciesDir = namespace.resolve(folderName)
                    if (!Files.exists(speciesDir) || !Files.isDirectory(speciesDir)) continue

                    Files.walk(speciesDir, 10).use { files ->
                        files.filter { it.toString().endsWith(".json") && Files.isRegularFile(it) }.forEach { file ->
                            try {
                                val obj = InputStreamReader(Files.newInputStream(file), Charsets.UTF_8).use { reader ->
                                    JsonParser.parseReader(reader).asJsonObject
                                }
                                processSpeciesJsonObject(obj, isAddition, scan, origin)
                            } catch (_: Exception) { counters.failCount++ }
                        }
                    }
                }
            }
        }
    }

    private fun processSpeciesJsonObject(obj: JsonObject, isAddition: Boolean, scan: SpeciesJsonScan, origin: String? = null) {
        val result = scan.evolutions
        val movesResult = scan.moves
        val formMovesResult = scan.formMoves
        val counters = scan.counters
        try {
            val rawName = if (isAddition) {
                obj.optString("target")?.substringAfter(':')?.lowercase()
            } else {
                obj.optString("name")?.lowercase()
            } ?: return
            // Species' own "name" field is a display name and can contain
            // spaces/punctuation (e.g. "Great Tusk", "Iron Treads", "Ting-Lu",
            // "Mime Jr.") - every other map in the pipeline is keyed by
            // SpeciesNameNormalizer.normalize()'d ids, so leaving this one
            // unnormalized meant movesResult["great tusk"] (with a space)
            // never matched SpeciesTraitMerger's lookup by the real
            // normalized key "greattusk", silently losing that species' TM/
            // tutor/egg move fallback entirely (confirmed via the exported
            // CobbleDex spreadsheet: Great Tusk showed only its 17 level-up
            // moves, none of its 53 TM + 25 tutor moves).
            val name = SpeciesNameNormalizer.normalize(rawName)
            counters.fileCount++

            // Only an outright "species/" declaration identifies who added this species - a
            // "species_additions" patch targets a species someone else already declared, so
            // recording its origin here would misattribute that base species to the patcher.
            // First declaration found wins; it shouldn't matter in practice since a species name
            // is normally declared exactly once across all loaded content.
            if (!isAddition && origin != null) {
                scan.provenance.putIfAbsent(name, origin)
            }

            // Parse moves
            val movesArray = obj.optArray("moves")
            if (movesArray != null) {
                parseMovesArray(movesArray)?.let { movesResult[name] = it }
            }

            // Breeding/dex traits Cobblemon's species sync leaves out entirely. species_additions
            // files patch an existing species, so their traits are merged over any already parsed
            // for that name rather than replacing them wholesale.
            parseTraits(obj)?.let { scan.traits[name] = scan.traits[name]?.overlaidWith(it) ?: it }

            // Base evolutions
            val evolutions = obj.optArray("evolutions")
            if (evolutions != null) {
                for (evoElem in evolutions) {
                    try {
                        val info = parseEvolutionFromJson(name, null, evoElem.asJsonObject)
                        if (info != null) {
                            result.getOrPut(name) { mutableListOf() }.add(info)
                            counters.baseEvoCount++
                        }
                    } catch (_: Exception) {}
                }
            }

            // Form evolutions + moves. Cobblemon's own client-side FormData
            // only reliably syncs a species_additions form's LEVEL-UP moves -
            // egg/tutor/tm entries nested inside "forms[].moves" routinely
            // come back empty at runtime (confirmed via /cobbledex evo:
            // Laser's Fakemon Pack's Fomantis Lunar form defines 102 moves in
            // its JSON, but Cobblemon's runtime form.moves only exposed the
            // 13 level-up ones, losing all 59 TM/20 tutor/10 egg moves).
            // Parsed here from the raw JSON as a fallback source, keyed
            // identically to the runtime form key so SpeciesTraitMerger can
            // fill the gap per-form instead of only for the bare base
            // species.
            val forms = obj.optArray("forms")
            if (forms != null) {
                for (formElem in forms) {
                    try {
                        val form = formElem.asJsonObject
                        val aspects = form.optStringArray("aspects").toSet()
                        val formKey = if (aspects.isEmpty()) name
                            else buildJsonFormEntryKey(name, form)

                        // Unlike the base species name above, a form entry is new content in
                        // whatever file declares it even when that file is a "species_additions"
                        // patch on someone else's base species - that's exactly how add-on/
                        // rebalance packs (e.g. a Mega evolution pack) normally ship a new form:
                        // patching the vanilla species with an extra forms[] entry rather than
                        // declaring a whole new species. So this form's provenance is recorded
                        // regardless of isAddition - but only when it is genuinely a distinct
                        // form. An aspect-less entry resolves formKey back to the base species,
                        // which a patch must never claim authorship of; that key is governed
                        // solely by the declaration-only rule above.
                        if (origin != null && formKey != name) {
                            scan.provenance.putIfAbsent(formKey, origin)
                        }

                        val formMovesArray = form.optArray("moves")
                        if (formMovesArray != null) {
                            parseMovesArray(formMovesArray)?.let { formMovesResult[formKey] = it }
                        }

                        parseTraits(form)?.let {
                            scan.formTraits[formKey] = scan.formTraits[formKey]?.overlaidWith(it) ?: it
                        }

                        val formEvos = form.optArray("evolutions")
                        if (formEvos != null && !formEvos.isEmpty) {
                            for (evoElem in formEvos) {
                                try {
                                    val info = parseEvolutionFromJson(name, aspects, evoElem.asJsonObject)
                                    if (info != null) {
                                        result.getOrPut(formKey) { mutableListOf() }.add(info)
                                        if (formKey != name) {
                                            result.getOrPut(name) { mutableListOf() }.add(info)
                                        }
                                        counters.formEvoCount++
                                    }
                                } catch (_: Exception) {}
                            }
                        }
                    } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) { counters.failCount++ }
    }

    /**
     * Reads the breeding/dex fields out of a species or form JSON object. Returns null when the
     * object declares none of them, so a form that only overrides (say) its typing doesn't shadow
     * its base species' traits with a row of nulls.
     */
    private fun parseTraits(obj: JsonObject): JarTraitData? {
        val evYield = obj.optObject("evYield")?.let { yields ->
            val parsed = mutableMapOf<String, Int>()
            for ((stat, value) in yields.entrySet()) {
                try {
                    val amount = value.asInt
                    if (amount != 0) parsed[stat.lowercase()] = amount
                } catch (_: Exception) {}
            }
            parsed.ifEmpty { null }
        }
        val labels = obj.optStringArray("labels").takeIf { it.isNotEmpty() }?.map { it.lowercase() }?.toSet()
        val data = JarTraitData(
            catchRate = obj.optInt("catchRate"),
            eggGroups = obj.optStringArray("eggGroups").takeIf { it.isNotEmpty() }?.map { it.lowercase() },
            eggCycles = obj.optInt("eggCycles"),
            baseFriendship = obj.optInt("baseFriendship"),
            baseExperienceYield = obj.optInt("baseExperienceYield"),
            evYield = evYield,
            labels = labels,
        )
        return if (data.isEmpty) null else data
    }

    /** Field-wise overlay: values present in [other] win, everything else is kept. */
    private fun JarTraitData.overlaidWith(other: JarTraitData): JarTraitData = JarTraitData(
        catchRate = other.catchRate ?: catchRate,
        eggGroups = other.eggGroups ?: eggGroups,
        eggCycles = other.eggCycles ?: eggCycles,
        baseFriendship = other.baseFriendship ?: baseFriendship,
        baseExperienceYield = other.baseExperienceYield ?: baseExperienceYield,
        evYield = other.evYield ?: evYield,
        labels = other.labels ?: labels,
    )

    private fun parseMovesArray(movesArray: JsonArray): JarMoveData? {
        val levelUp = mutableMapOf<Int, MutableList<String>>()
        val egg = mutableListOf<String>()
        val tutor = mutableListOf<String>()
        val tm = mutableListOf<String>()
        val legacy = mutableListOf<String>()
        for (elem in movesArray) {
            try {
                val str = elem.asString
                val colonIdx = str.indexOf(':')
                if (colonIdx < 1) continue
                val prefix = str.substring(0, colonIdx)
                val moveName = str.substring(colonIdx + 1)
                when (prefix) {
                    "egg" -> egg.add(moveName)
                    "tm" -> tm.add(moveName)
                    "tutor" -> tutor.add(moveName)
                    "legacy" -> legacy.add(moveName)
                    else -> prefix.toIntOrNull()?.let { level ->
                        levelUp.getOrPut(level) { mutableListOf() }.add(moveName)
                    }
                }
            } catch (_: Exception) {}
        }
        if (levelUp.isEmpty() && egg.isEmpty() && tutor.isEmpty() && tm.isEmpty() && legacy.isEmpty()) return null
        return JarMoveData(levelUp, egg, tutor, tm, legacy)
    }

    // Same key scheme as the live registry path, from one shared builder (see FormKeys), so a form's
    // evolutions and moves are filed under the identical key whichever source supplied them.
    private fun buildJsonFormEntryKey(name: String, form: JsonObject): String {
        if (form.optString("name").isNullOrBlank()) return name
        return FormKeys.build(name, form.optString("name"), form.optStringArray("labels"), form.optStringArray("aspects"))
    }

    private fun parseEvolutionFromJson(fromSpecies: String, fromAspects: Set<String>?, evo: JsonObject): EvolutionInfo? {
        val id = evo.optString("id") ?: return null
        val resultStr = evo.optString("result") ?: return null

        // Result can be "species", "species aspect1 aspect2", or use
        // Cobblemon's PokemonProperties key=value syntax for the aspect,
        // e.g. "boldore aspect=overgrown" (confirmed via /cobbledex evo:
        // Fanmade Form Funfair's Roggenrola->Boldore Overgrown evolution
        // uses this form) - naively treating "aspect=overgrown" as the
        // literal aspect string instead of extracting "overgrown" produced
        // a target key that matched no real form, silently falling back to
        // the base (non-Overgrown) Boldore.
        //
        // A boolean SPECIES FEATURE can also be toggled this way -
        // "flaaffy rlm=true" (confirmed via Cobblemon RLM's Mareep->Flaaffy
        // evolution, whose species_additions declares "features": ["rlm"])
        // sets the boolean feature "rlm" to true, which itself contributes
        // an aspect of the same name ("rlm") - unlike "aspect=X" the aspect
        // name here IS the key, not the value, so this needs its own case.
        val resultParts = resultStr.split(" ").filter { it.isNotBlank() }
        val toSpecies = resultParts.first().lowercase()
        val toAspects = resultParts.drop(1).mapNotNull { token ->
            val lower = token.lowercase()
            when {
                lower.startsWith("aspect=") -> lower.removePrefix("aspect=").ifBlank { null }
                "=" in lower -> {
                    val (key, value) = lower.split("=", limit = 2)
                    if (value == "true") key.ifBlank { null } else null
                }
                else -> lower
            }
        }.toSet()

        val variant = evo.optString("variant") ?: "level_up"
        val consumeHeldItem = evo.optBool("consumeHeldItem") ?: false

        // Parse required context (item for item_interact, properties for trade, block for block_click)
        val requiredContext = evo.optString("requiredContext")

        // Parse requirements array
        val requirements = mutableListOf<EvolutionRequirement>()
        val reqArray = evo.optArray("requirements")
        if (reqArray != null) {
            for (reqElem in reqArray) {
                try {
                    requirements.add(parseRequirementFromJson(reqElem.asJsonObject))
                } catch (_: Exception) {}
            }
        }

        return EvolutionInfo(
            id = id,
            fromSpecies = fromSpecies,
            fromAspects = fromAspects ?: emptySet(),
            toSpecies = toSpecies,
            toAspects = toAspects,
            variant = variant,
            requirements = requirements,
            requiredContext = requiredContext,
            consumeHeldItem = consumeHeldItem,
            learnableMoves = evo.optStringArray("learnableMoves").map { it.substringAfter(':').lowercase() }
        )
    }

    /**
     * Reads one evolution requirement out of species JSON.
     *
     * Table-driven off [EvolutionRequirementSpec] rather than a branch per variant: the variant
     * names and their field names live in exactly one place, shared with the runtime reader in
     * [EvolutionDataLoader], so the two cannot drift apart.
     */
    internal fun parseRequirementFromJson(req: JsonObject): EvolutionRequirement {
        val variant = req.optString("variant") ?: EvolutionRequirementSpec.UNKNOWN
        val spec = EvolutionRequirementSpec.forVariant(variant)

        // "any" is a wrapper: show the first possibility rather than the wrapper itself.
        if (spec?.variant == EvolutionRequirementSpec.ANY) {
            val possibilities = req.optArray("possibilities")
            if (possibilities != null && !possibilities.isEmpty) {
                try {
                    return parseRequirementFromJson(possibilities[0].asJsonObject)
                } catch (_: Exception) {}
            }
            return EvolutionRequirement(EvolutionRequirementSpec.ANY, emptyMap())
        }

        // "negate" flips the requirement nested in `inner`.
        if (spec?.variant == EvolutionRequirementSpec.NEGATE) {
            val inner = req.optObject("inner")?.let { runCatching { parseRequirementFromJson(it) }.getOrNull() }
            return EvolutionRequirement(EvolutionRequirementSpec.NEGATE, listOfNotNull(inner?.let { "inner" to it }).toMap())
        }

        if (spec == null) {
            // Unrecognised variant - keep whatever primitives it carries so the page can still say
            // something useful, rather than dropping the requirement entirely.
            val data = mutableMapOf<String, Any>()
            for ((key, value) in req.entrySet()) {
                if (key == "variant") continue
                val prim = value.takeIf { it.isJsonPrimitive }?.asJsonPrimitive ?: continue
                when {
                    prim.isNumber -> data[key] = prim.asNumber
                    prim.isBoolean -> data[key] = prim.asBoolean
                    prim.isString -> data[key] = prim.asString
                }
            }
            return EvolutionRequirement(variant, data)
        }

        val data = mutableMapOf<String, Any>()
        for (field in spec.fields) {
            val value: Any? = when (field.type) {
                EvolutionRequirementSpec.FieldType.STRING -> req.optString(field.key)
                EvolutionRequirementSpec.FieldType.INT -> req.optInt(field.key)
                EvolutionRequirementSpec.FieldType.BOOLEAN -> req.optBool(field.key)
            }
            if (value != null) data[field.key] = value
        }
        // Always report the canonical name, so an alias like "has_move" renders as "move_set".
        return EvolutionRequirement(spec.variant, data)
    }

    // ==================== Fossil Parsing ====================

    private fun parseFossilsFromJars(modRoots: List<Path>): Map<String, List<FossilCombo>> {
        // Keyed by file id like the game does, so a fossil reachable twice (mod jar plus a
        // datapack copy of it) is one entry and the later copy overrides.
        val byId = LinkedHashMap<String, FossilCombo>()

        fun processFossilJson(id: String, json: JsonObject) {
            val resultStr = json.optString("result") ?: return
            val fossilArr = json.optArray("fossils") ?: return
            val items = fossilArr.mapNotNull { if (it.isJsonPrimitive) it.asString else null }
            if (items.isEmpty()) return

            // "species form=X aspect=Y clone=true min_perfect_ivs=2". Every property is kept, since
            // add-ons pick their form with things like clone=true (Lost Lore) and FormRouter needs them.
            val parts = resultStr.trim().split(Regex("\\s+"))
            val species = parts.first().lowercase()
            val extraTags = parts.drop(1).joinToString(" ") { it.removePrefix("aspect=") }.takeIf { it.isNotBlank() }

            byId.remove(id)
            byId[id] = FossilCombo(species, items, extraTags)
        }

        fun scanFossilDataDir(dataDir: Path) {
            if (!Files.exists(dataDir) || !Files.isDirectory(dataDir)) return
            Files.list(dataDir).use { namespaces ->
                namespaces.filter { Files.isDirectory(it) }.forEach { namespace ->
                    val fossilDir = namespace.resolve("fossils")
                    if (!Files.exists(fossilDir) || !Files.isDirectory(fossilDir)) return@forEach
                    Files.walk(fossilDir, 5).use { files ->
                        files.filter { it.toString().endsWith(".json") && Files.isRegularFile(it) }.forEach { file ->
                            try {
                                val json = InputStreamReader(Files.newInputStream(file), Charsets.UTF_8).use { reader ->
                                    JsonParser.parseReader(reader).asJsonObject
                                }
                                val ns = namespace.fileName.toString().trimEnd('/')
                                processFossilJson("$ns:" + fossilDir.relativize(file).toString().replace('\\', '/'), json)
                            } catch (_: Exception) {}
                        }
                    }
                }
            }
        }

        // Scan mod JARs
        for (root in modRoots) {
            try {
                scanFossilDataDir(root.resolve("data"))
            } catch (_: Exception) {}
        }

        // modRoots only enumerates Fabric-registered mod jars, so fossils
        // shipped as a loose/zipped datapack or resourcepack were invisible -
        // Cobblemon Fossil Hybrids ships its fossils as a resourcepack zip
        // (its Pawleo/Anobuto/etc. work in game but never showed a combination
        // here). Same scan the evolution/species parser already does: both
        // folders, resourcepacks filtered to the set enabled in options.txt so
        // "do not enable" credit-only packs don't blend in.
        try {
            val gameDir = gameDir()
            val enabledResourcePackFiles = readEnabledResourcePackFileNames(gameDir)
            for (folderName in listOf("datapacks", "resourcepacks")) {
                val dir = gameDir.resolve(folderName)
                if (!Files.exists(dir) || !Files.isDirectory(dir)) continue
                val isResourcePacks = folderName == "resourcepacks"

                Files.list(dir).use { entries ->
                    entries.filter { Files.isDirectory(it) }
                        .filter { !isResourcePacks || it.fileName.toString() in enabledResourcePackFiles }
                        .forEach { pack -> scanFossilDataDir(pack.resolve("data")) }
                }

                val zipFilter: (Path) -> Boolean = { path ->
                    !isResourcePacks || path.fileName.toString() in enabledResourcePackFiles
                }
                scanZipDatapacks(dir, "fossils", zipFilter) { _, ns, entry, json ->
                    processFossilJson("$ns:" + entry.substringAfter("/fossils/"), json)
                }
            }
        } catch (_: Exception) {}

        val result = byId.values.groupBy { it.resultSpecies }
        DebugLog.info("JarDataCache: parsed ${byId.size} fossils for ${result.size} species")
        return result
    }

    // ==================== Mega Stone Parsing (Mega Showdown) ====================

    /**
     * Mega Showdown's own data-driven mega-stone registry - the "mega_showdown/mega" folder under
     * a namespace's data directory, one json file per stone, e.g. "charizardite_x.json":
     * ```
     * { "pokemons": ["Charizard"], "aspect_conditions": { "apply": { "aspects": ["mega_evolution=mega_x"] } } }
     * ```
     * This is the *only* place "which item lets this Pokémon Mega Evolve" exists at all: Mega
     * Showdown's mega forms carry no Cobblemon Evolution/item requirement of their own (confirmed -
     * `evolutions: []` and `battleOnly: true` on the form itself), which is exactly why
     * [RecipeBuilder]'s aspect-inferred mega/primal/gmax transform path has never had item data to
     * show. Not hardcoded to the "mega_showdown" mod id: this reads whatever data lives at that
     * path/namespace, so a compatible fork or reskin needs no code change here to work.
     *
     * The item's real id is always `<namespace>:<filename>` - confirmed against Mega Showdown's own
     * lang keys (`item.mega_showdown.charizardite_x`). The value after "=" in an "apply" aspect
     * (e.g. "mega_x" from "mega_evolution=mega_x") is what actually matches the target form's real
     * Cobblemon aspect; the part before "=" is Mega Showdown's own internal state-variable name, not
     * a Cobblemon aspect, and never matches anything CobbleDex reads elsewhere.
     */
    private fun parseMegaStonesFromJars(modRoots: List<Path>): Map<Pair<String, String>, String> {
        val result = mutableMapOf<Pair<String, String>, String>()
        val subPath = "mega_showdown/mega"
        var fileCount = 0

        for ((dir, _) in collectNamespaceDirs(modRoots, subPath)) {
            // subPath is exactly two segments ("mega_showdown/mega"), so the namespace is always
            // two levels above this directory - i.e. .../data/<namespace>/mega_showdown/mega.
            val namespace = try { dir.parent?.parent?.fileName?.toString() } catch (_: Exception) { null }
                ?: continue
            try {
                Files.walk(dir, 10).use { files ->
                    files.filter { it.toString().endsWith(".json") && Files.isRegularFile(it) }.forEach { file ->
                        try {
                            val obj = InputStreamReader(Files.newInputStream(file), Charsets.UTF_8).use { reader ->
                                JsonParser.parseReader(reader).asJsonObject
                            }
                            val itemId = "$namespace:${file.fileName.toString().removeSuffix(".json")}"
                            val pokemons = obj.optArray("pokemons")
                                ?.mapNotNull { if (it.isJsonPrimitive) SpeciesNameNormalizer.normalize(it.asString) else null }
                                .orEmpty()
                            val applyAspects = obj.optObject("aspect_conditions")?.optObject("apply")
                                ?.optArray("aspects")
                                ?.mapNotNull { if (it.isJsonPrimitive) it.asString else null }
                                .orEmpty()
                            val aspectValues = applyAspects.mapNotNull { it.substringAfter('=', "").ifBlank { null }?.lowercase() }
                            if (pokemons.isEmpty() || aspectValues.isEmpty()) return@forEach
                            fileCount++
                            for (species in pokemons) {
                                for (aspect in aspectValues) {
                                    result[species to aspect] = itemId
                                }
                            }
                        } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {}
        }

        if (fileCount > 0) DebugLog.info("JarDataCache: parsed $fileCount mega stone(s) from Mega Showdown-style data")
        return result
    }

    // ==================== ZIP Datapack Scanning ====================

    // options.txt's "resourcePacks" line is a JSON array where each active
    // resourcepack file is listed as "file/<name>.zip" (built-in packs like
    // "vanilla" or namespaced ones like "cobblemon:uniqueshinyforms" aren't
    // files on disk, so they're irrelevant here). Returns just the bare
    // filenames, matching Path.fileName.toString() for the resourcepacks/
    // folder.
    /** Where one file was found, and a hash of its text, for [rawFileInventory]. */
    internal data class InventoryEntry(val source: String, val hash: String)

    /**
     * Every file under `data/<ns>/[subPath]` ending in [extension] that *any* scan in this object can
     * currently reach, keyed `<namespace>:<file name>`.
     *
     * Deliberately the union of all of them - mod jars, loose and zipped datapacks, and the enabled
     * resourcepacks that only the species and fossil scans read - because its one purpose is to
     * answer whether [LocalDataSource] sees everything they do. Anything listed here and missing
     * from the resolved packs is either content the game didn't actually load, or a gap that has to
     * keep its folder scan; that question can't be settled by reading this code, only by running
     * both against a real modpack.
     */
    internal fun rawFileInventory(
        modRoots: List<Path>,
        subPath: String,
        extension: String,
    ): Map<String, InventoryEntry> {
        val out = mutableMapOf<String, InventoryEntry>()
        fun hashOf(text: String) = Integer.toHexString(text.hashCode())

        fun walkDataDir(dataDir: Path, source: String) {
            if (!Files.isDirectory(dataDir)) return
            Files.list(dataDir).use { namespaces ->
                namespaces.filter { Files.isDirectory(it) }.forEach { ns ->
                    val target = ns.resolve(subPath)
                    if (!Files.isDirectory(target)) return@forEach
                    Files.walk(target, 10).use { files ->
                        files.filter { it.toString().endsWith(extension) && Files.isRegularFile(it) }.forEach { file ->
                            try {
                                val text = Files.readString(file, Charsets.UTF_8)
                                out["${ns.fileName}:${file.fileName}"] = InventoryEntry(source, hashOf(text))
                            } catch (_: Exception) {}
                        }
                    }
                }
            }
        }

        for (root in modRoots) {
            try { walkDataDir(root.resolve("data"), "jar:${root.fileName}") } catch (_: Exception) {}
        }

        try {
            val gameDir = gameDir()
            val enabled = readEnabledResourcePackFileNames(gameDir)
            val zipPattern = Regex("^data/([^/]+)/${Regex.escape(subPath)}/.*${Regex.escape(extension)}$")

            for (folderName in listOf("datapacks", "resourcepacks")) {
                val dir = gameDir.resolve(folderName)
                if (!Files.isDirectory(dir)) continue
                val isResourcePacks = folderName == "resourcepacks"
                val allowed: (Path) -> Boolean = { !isResourcePacks || it.fileName.toString() in enabled }

                Files.list(dir).use { entries ->
                    entries.filter { Files.isDirectory(it) }.filter(allowed).forEach { pack ->
                        walkDataDir(pack.resolve("data"), "$folderName:${pack.fileName}")
                    }
                }

                forEachZipDatapack(dir, allowed) { zip, zipPath ->
                    for (entry in zip.entries()) {
                        if (entry.isDirectory) continue
                        val match = zipPattern.find(entry.name) ?: continue
                        try {
                            val text = zip.getInputStream(entry).use {
                                InputStreamReader(it, Charsets.UTF_8).readText()
                            }
                            val key = "${match.groupValues[1]}:${entry.name.substringAfterLast('/')}"
                            out[key] = InventoryEntry("$folderName-zip:${zipPath.fileName}", hashOf(text))
                        } catch (_: Exception) {}
                    }
                }
            }
        } catch (_: Exception) {}

        return out
    }

    private fun readEnabledResourcePackFileNames(gameDir: Path): Set<String> {
        return try {
            val optionsFile = gameDir.resolve("options.txt")
            if (!Files.exists(optionsFile)) return emptySet()
            val line = Files.readAllLines(optionsFile, Charsets.UTF_8)
                .firstOrNull { it.startsWith("resourcePacks:") } ?: return emptySet()
            val arrayJson = line.substringAfter("resourcePacks:")
            val array = JsonParser.parseString(arrayJson).asJsonArray
            array.mapNotNull { it.asString.takeIf { s -> s.startsWith("file/") }?.removePrefix("file/") }.toSet()
        } catch (e: Exception) {
            DebugLog.once("resourcepack-enabled-list") { "Failed to read enabled resourcepacks from options.txt: ${e.message}" }
            emptySet()
        }
    }

    private fun scanZipDatapacks(
        datapacksDir: Path,
        subDir: String,
        packFilter: (Path) -> Boolean = { true },
        handler: (packName: String, namespace: String, entryName: String, json: JsonObject) -> Unit
    ) {
        val pattern = Regex("^data/([^/]+)/${subDir}/.+\\.json\$")
        forEachZipDatapack(datapacksDir, packFilter) { zip, zipPath ->
            // Without the extension: this reaches the player as an attribution line
            // ("Added by ..."), where "Added by Fakemon Pack.zip" reads like a filename slipped
            // into the UI.
            val packName = zipPath.fileName.toString().removeSuffix(".zip")
            for (entry in zip.entries()) {
                if (entry.isDirectory) continue
                val match = pattern.matchEntire(entry.name) ?: continue
                val namespace = match.groupValues[1]
                try {
                    val json = zip.getInputStream(entry).use { stream ->
                        InputStreamReader(stream, Charsets.UTF_8).use { reader ->
                            JsonParser.parseReader(reader).asJsonObject
                        }
                    }
                    handler(packName, namespace, entry.name, json)
                } catch (_: Exception) {}
            }
        }
    }

    // ==================== JSON Helper Extensions ====================

    private fun JsonObject.optString(key: String): String? {
        val elem = get(key) ?: return null
        if (elem.isJsonPrimitive && elem.asJsonPrimitive.isString) return elem.asString
        if (elem.isJsonPrimitive) return elem.asString
        return null
    }

    private fun JsonObject.optInt(key: String): Int? {
        val elem = get(key) ?: return null
        if (!elem.isJsonPrimitive) return null
        // Packs sometimes quote their numbers, and Cobblemon's parser accepts that.
        return if (elem.asJsonPrimitive.isNumber) elem.asInt else elem.asString.toIntOrNull()
    }

    private fun JsonObject.optFloat(key: String): Float? {
        val elem = get(key) ?: return null
        if (!elem.isJsonPrimitive) return null
        return if (elem.asJsonPrimitive.isNumber) elem.asFloat else elem.asString.toFloatOrNull()
    }

    private fun JsonObject.optBool(key: String): Boolean? {
        val elem = get(key) ?: return null
        if (elem.isJsonPrimitive && elem.asJsonPrimitive.isBoolean) return elem.asBoolean
        return null
    }

    private fun JsonObject.optObject(key: String): JsonObject? {
        val elem = get(key) ?: return null
        return if (elem.isJsonObject) elem.asJsonObject else null
    }

    private fun JsonObject.optArray(key: String): JsonArray? {
        val elem = get(key) ?: return null
        return if (elem.isJsonArray) elem.asJsonArray else null
    }

    private fun JsonObject?.optStringArray(key: String): List<String> {
        if (this == null) return emptyList()
        val arr = optArray(key) ?: return emptyList()
        return arr.mapNotNull { elem ->
            if (elem.isJsonPrimitive) elem.asString else null
        }
    }
}
