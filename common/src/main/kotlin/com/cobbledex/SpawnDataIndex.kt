package com.cobbledex

import com.cobblemon.mod.common.api.pokemon.PokemonSpecies
import com.cobbledex.config.CobbleDexConfig
import com.cobbledex.platform.PlatformHelper
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

@Suppress("ObjectPropertyName")
object SpawnDataIndex {

    enum class LoadState { NOT_LOADED, PARTIAL, FULLY_LOADED }

    private val dataLock = ReentrantLock()

    @Volatile
    private var published: CobbleDexDataSnapshot = CobbleDexDataSnapshot()

    /** The load in progress. Only the thread doing it sees it, everyone else keeps the last finished one. */
    private var draft: CobbleDexDataSnapshot? = null

    private var snapshot: CobbleDexDataSnapshot
        get() = if (dataLock.isHeldByCurrentThread) draft ?: published else published
        set(value) {
            if (dataLock.isHeldByCurrentThread && draft != null) draft = value else published = value
        }

    @Volatile
    private var cachedQueriesSnapshot: CobbleDexDataSnapshot? = null

    @Volatile
    private var cachedQueries: CobbleDexDataQueries? = null

    var loadState: LoadState
        get() = snapshot.loadState
        private set(value) { snapshot = snapshot.copy(loadState = value) }

    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CobbleDex-DataLoad").apply { isDaemon = true }
    }
    private var loadFuture: Future<*>? = null
    private val loadAgain = AtomicBoolean()

    var spawnsBySpecies: Map<String, List<SpawnInfo>>
        get() = snapshot.spawnsBySpecies
        private set(value) { snapshot = snapshot.copy(spawnsBySpecies = value) }

    var evolutionsBySpecies: Map<String, List<EvolutionInfo>>
        get() = snapshot.evolutionsBySpecies
        private set(value) { snapshot = snapshot.copy(evolutionsBySpecies = value) }

    var evolutionsToSpecies: Map<String, List<EvolutionInfo>>
        get() = snapshot.evolutionsToSpecies
        private set(value) { snapshot = snapshot.copy(evolutionsToSpecies = value) }

    var speciesInfo: Map<String, EvolutionDataLoader.SpeciesBasicInfo>
        get() = snapshot.speciesInfo
        private set(value) { snapshot = snapshot.copy(speciesInfo = value) }

    var obtainmentBySpecies: Map<String, List<ObtainmentInfo>>
        get() = snapshot.obtainmentBySpecies
        private set(value) { snapshot = snapshot.copy(obtainmentBySpecies = value) }

    var fossilsBySpecies: Map<String, List<FossilCombo>>
        get() = snapshot.fossilsBySpecies
        private set(value) { snapshot = snapshot.copy(fossilsBySpecies = value) }

    var dropsByItem: Map<String, List<String>>
        get() = snapshot.dropsByItem
        private set(value) { snapshot = snapshot.copy(dropsByItem = value) }

    var speciesByMove: Map<String, List<String>>
        get() = snapshot.speciesByMove
        private set(value) { snapshot = snapshot.copy(speciesByMove = value) }

    var jobRules: List<JobRule>
        get() = snapshot.jobRules
        private set(value) { snapshot = snapshot.copy(jobRules = value) }

    var ridingBySpecies: Map<String, RidingInfo>
        get() = snapshot.ridingBySpecies
        private set(value) { snapshot = snapshot.copy(ridingBySpecies = value) }

    var tmInfoByMove: Map<String, TmInfo>
        get() = snapshot.tmInfoByMove
        private set(value) { snapshot = snapshot.copy(tmInfoByMove = value) }

    var marks: List<MarkInfo>
        get() = snapshot.marks
        private set(value) { snapshot = snapshot.copy(marks = value) }

    var herdsBySpecies: Map<String, List<HerdInfo>>
        get() = snapshot.herdsBySpecies
        private set(value) { snapshot = snapshot.copy(herdsBySpecies = value) }

    var allHerds: List<HerdInfo>
        get() = snapshot.allHerds
        private set(value) { snapshot = snapshot.copy(allHerds = value) }

    var allSpeciesNames: List<String>
        get() = snapshot.allSpeciesNames
        private set(value) { snapshot = snapshot.copy(allSpeciesNames = value) }

    var spawnSourceTier: DataSourceTier
        get() = snapshot.spawnSourceTier
        private set(value) { snapshot = snapshot.copy(spawnSourceTier = value) }

    var evolutionSourceTier: DataSourceTier
        get() = snapshot.evolutionSourceTier
        private set(value) { snapshot = snapshot.copy(evolutionSourceTier = value) }

    var speciesInfoSourceTier: DataSourceTier
        get() = snapshot.speciesInfoSourceTier
        private set(value) { snapshot = snapshot.copy(speciesInfoSourceTier = value) }

    var obtainmentSourceTier: DataSourceTier
        get() = snapshot.obtainmentSourceTier
        private set(value) { snapshot = snapshot.copy(obtainmentSourceTier = value) }

    var fossilSourceTier: DataSourceTier
        get() = snapshot.fossilSourceTier
        private set(value) { snapshot = snapshot.copy(fossilSourceTier = value) }

    var ridingSourceTier: DataSourceTier
        get() = snapshot.ridingSourceTier
        private set(value) { snapshot = snapshot.copy(ridingSourceTier = value) }

    var dataVersion: Long
        get() = snapshot.dataVersion
        private set(value) { snapshot = snapshot.copy(dataVersion = value) }

    fun isFullyLoaded(): Boolean = loadState == LoadState.FULLY_LOADED

    fun hasData(): Boolean = allSpeciesNames.isNotEmpty()

    fun currentSnapshot(): CobbleDexDataSnapshot = snapshot

    fun currentQueries(): CobbleDexDataQueries {
        val current = snapshot
        val cachedSnapshot = cachedQueriesSnapshot
        val cached = cachedQueries
        if (cachedSnapshot === current && cached != null) return cached

        val queries = CobbleDexDataQueries(current)
        cachedQueriesSnapshot = current
        cachedQueries = queries
        return queries
    }

    /** Load now on the calling thread if nothing has been loaded yet. */
    fun ensureLoaded() {
        if (loadState == LoadState.NOT_LOADED) loadAll()
    }

    /**
     * Rebuild off the current Cobblemon data, on the background loader thread.
     *
     * Called by [CobbleDexMod.tickClient] when [CobblemonDataSignal] reports Cobblemon's registries
     * actually changed - which is both the initial `species_sync` landing and any later reload.
     * There is no retry loop: if nothing changed there is nothing to rebuild.
     */
    fun rebuildAsync() {
        loadAllAsync()
    }

    fun loadAll() {
        if (!dataLock.tryLock(10, java.util.concurrent.TimeUnit.SECONDS)) {
            DebugLog.warn("Data load skipped: lock held by another thread for >10s")
            return
        }
        try {
            cancelPendingLoad()
            doLoad()
        } catch (e: Exception) {
            DebugLog.warn("Data load failed: ${e.message}")
        } finally {
            dataLock.unlock()
        }
    }

    private fun loadAllAsync() {
        val prev = loadFuture
        if (prev != null && !prev.isDone) {
            // whatever asked for this came too late for the load that's running
            loadAgain.set(true)
            return
        }
        loadFuture = executor.submit {
            dataLock.lock()
            try {
                doLoad()
            } catch (e: Exception) {
                DebugLog.warn("Async data load failed: ${e.message}")
            } finally {
                dataLock.unlock()
            }
            if (loadAgain.getAndSet(false)) executor.submit { loadAll() }
        }
    }

    private fun cancelPendingLoad() {
        loadAgain.set(false)
        loadFuture?.cancel(true)
        loadFuture = null
    }

    /**
     * Rebuild the whole index from the sources available on this client.
     *
     * CobbleDex sends no packets of its own. There is exactly one load path, and it merges
     * **per field** from three sources, best first:
     *
     *  1. [DataSourceTier.COBBLEMON] - Cobblemon's own client registries. On a server these are
     *     what Cobblemon's `species_sync` delivered, so they already reflect the server's
     *     datapacks. This covers base stats, types, abilities, learnsets, drops, forms, riding,
     *     dex numbers and dex-entry keys.
     *  2. [DataSourceTier.LOCAL_FILES] - this client's mod JARs, `datapacks/` and resource packs
     *     ([JarDataCache]). Consulted **only** for what Cobblemon does not put on the wire:
     *     evolutions, pre-evolutions, egg groups/cycles, catch rate, base friendship, EV yield,
     *     base experience yield, spawn pools, and fossil item predicates. (Verified against
     *     Cobblemon 1.7's `Species.encode`/`FormData.encode`: none of those fields are encoded.)
     *  3. [DataSourceTier.BUILT_IN] - tables compiled into CobbleDex (type chart, natures), which
     *     never need a source at all.
     *
     * Fields are never taken from a lower tier when a higher one supplied them, and a lower tier
     * is never rejected wholesale just because a higher one returned something - each gap is
     * filled on its own.
     */
    private fun doLoad() {
        draft = published
        try {
            load()
        } finally {
            draft = null
        }
    }

    private fun load() {
        DebugLog.reset()
        PokemonItemCache.reset()

        // The local-file layer is read once at launch on a background thread; give it a moment if
        // a very early rebuild beat it.
        JarDataCache.awaitReady(5_000)

        val speciesCount = try { PokemonSpecies.implemented.count() } catch (_: Exception) { 0 }

        loadTypeChartOverrides()
        loadSpawns()
        loadSpeciesInfo(speciesCount)
        loadEvolutions(speciesCount)
        loadFossils()
        loadObtainment()
        loadRiding()
        loadTms()
        loadMarks()
        routeFormData()
        applyWorldRules()
        deriveHerds()

        rebuildDerivedData()

        // Cobblemon populates its species registry in one shot, so any species at all means the
        // sync (or the singleplayer datapack load) has completed. No retry bookkeeping: if more
        // data arrives later, CobblemonDataSignal notices and calls us again.
        loadState = if (speciesCount > 0 || allSpeciesNames.isNotEmpty()) {
            LoadState.FULLY_LOADED
        } else {
            LoadState.PARTIAL
        }
        dataVersion++
        draft?.let { published = it }

        // This load's data is current as of right now - tell CobblemonDataSignal so its very next
        // per-second sample compares against *this*, not against NO_SAMPLE. Without this, the first
        // sample after any load (including the very first one, moments after JEI's own initial
        // registration) unconditionally reported "changed" - not because anything had, but because
        // nothing had been sampled yet in this process - and forced an immediate, redundant second
        // reload on every fresh launch (issue #43, still reproducing after 2.25.1/2.25.2 - the
        // forced reset on join was gone, but this gap meant the very first sample recreated the
        // same symptom by itself).
        CobblemonDataSignal.markCurrent()

        // REI reads live data through its dynamic generator, but JEI and EMI register their
        // recipes statically - they must be told the index changed or they keep showing the
        // previous version (or nothing, on the first load).
        RecipeViewerReloader.scheduleReload()

        DebugLog.info(
            "Load complete (${loadState.name}): ${allSpeciesNames.size} species " +
            "(${speciesInfo.count { it.value.nationalDexNumber > 0 }} with dex, " +
            "${spawnsBySpecies.size} with spawns [${spawnSourceTier.displayName}], " +
            "${evolutionsBySpecies.size} with evolutions [${evolutionSourceTier.displayName}], " +
            "${obtainmentBySpecies.size} with obtainment)"
        )
    }

    /**
     * Type effectiveness overrides from mega_showdown-based rebalance packs (e.g. Project Lazuli).
     * Those datapack files only take effect in battle when mega_showdown itself is loaded, so the
     * override is cleared rather than applied when it isn't - otherwise a leftover pack from a
     * previous modpack could misrepresent matchups nothing in the current battle engine honors.
     * Also cleared when [CobbleDexConfig.applyTypeChartOverrides] is off, so a bad parse can be
     * worked around without uninstalling the pack that triggered it.
     */
    private fun loadTypeChartOverrides() {
        val overrides = if (typeChartOverridesActive()) {
            JarDataCache.getCachedTypeChartOverrides()
        } else {
            emptyMap()
        }
        TypeChart.applyOverrides(overrides)
    }

    /**
     * Whether those overrides can affect anything at all right now - see [loadTypeChartOverrides]
     * for why each half matters.
     *
     * Shared with [CobbleDexMod]'s world-join re-read so that re-reading a chart which would only be
     * thrown away again never triggers a rebuild, and so the two can't drift apart.
     */
    internal fun typeChartOverridesActive(): Boolean =
        CobbleDexConfig.get().applyTypeChartOverrides && PlatformHelper.isModLoaded("mega_showdown")

    /**
     * Spawns. Cobblemon never syncs `WORLD_SPAWN_POOL` to clients (it has no packet at all), so
     * the runtime read only succeeds in singleplayer/LAN. On a dedicated server this falls to the
     * local files, which are right whenever the client carries the same spawn packs as the server.
     */
    private fun loadSpawns() {
        SpawnDataLoader.invalidateCache()
        ModFilter.refresh()

        // Habitat pools (1.8.0+) are never synced by Cobblemon - same as the world spawn pool - so
        // they always come from this client's jars/datapacks. They are additive: a species can spawn
        // both in the world and inside a habitat structure.
        val habitat = if (JarDataCache.hasCachedHabitatSpawns()) {
            normalizeMapKeys(JarDataCache.getCachedHabitatSpawns())
        } else emptyMap()

        val runtime = normalizeMapKeys(SpawnDataLoader.loadFromRuntime())
        when {
            runtime.isNotEmpty() -> {
                spawnsBySpecies = dropMissingModSpawns(mergeSpawnMaps(runtime, habitat))
                spawnSourceTier = DataSourceTier.COBBLEMON
            }
            JarDataCache.hasCachedSpawns() -> {
                val local = normalizeMapKeys(JarDataCache.getCachedSpawns())
                DebugLog.info("Spawns from ${fileDataTier().displayName} (${local.size} species) - Cobblemon syncs no spawn pool")
                spawnsBySpecies = dropMissingModSpawns(mergeSpawnMaps(local, habitat))
                spawnSourceTier = fileDataTier()
            }
            habitat.isNotEmpty() -> {
                spawnsBySpecies = habitat
                spawnSourceTier = fileDataTier()
            }
            else -> {
                spawnsBySpecies = emptyMap()
                spawnSourceTier = DataSourceTier.UNAVAILABLE
            }
        }
    }

    private fun dropMissingModSpawns(map: Map<String, List<SpawnInfo>>): Map<String, List<SpawnInfo>> {
        var removed = 0
        val out = map.mapValues { (_, list) ->
            list.mapNotNull { spawn -> ModFilter.withoutMissingMods(spawn).also { if (it == null) removed++ } }
        }.filterValues { it.isNotEmpty() }
        if (removed > 0) DebugLog.info("Hid $removed spawn entries needing a mod that isn't installed")
        return out
    }

    /** Everything loaded under a base species that really belongs to one of its forms. See [FormRouter]. */
    private fun routeFormData() {
        val forms = FormRouter.formsByBase(speciesInfo)
        spawnsBySpecies = FormRouter.route(spawnsBySpecies, forms) { it.formAspects }
            .mapValues { (key, spawns) ->
                spawns.map { if (SpeciesNameNormalizer.normalize(it.pokemon) == key) it else it.copy(onOwnFormPage = true) }
            }
        obtainmentBySpecies = FormRouter.route(obtainmentBySpecies, forms) { it.formAspects }
        fossilsBySpecies = FormRouter.route(fossilsBySpecies, forms) { it.extraTags }
    }

    /** Cuts the spawns down to what the world's regions really allow. Does nothing in a world without any. */
    private fun applyWorldRules() {
        val facts = WorldView.facts()
        val result = facts?.let { WorldView.rules(it, evolutionsBySpecies) }?.apply(spawnsBySpecies)
        snapshot = snapshot.copy(notWild = result?.gone.orEmpty(), raidSpecies = facts?.raids.orEmpty())
        if (facts == null || result == null) return
        spawnsBySpecies = result.spawns
        DebugLog.info(
            "Region spawn rules: ${facts.regions.size} regions (${facts.regions.count { it.roster != null }} filtered), " +
                "${facts.places.size} place biomes, ${result.gone.size} species not wild here"
        )
    }

    /**
     * Groups the per-member herd [SpawnInfo]s (1.8.0+) back into one [HerdInfo] per roster, merging
     * the biome-variant copies. Empty on pre-1.8.0 Cobblemon.
     */
    private fun deriveHerds() {
        val byRoster = LinkedHashMap<String, MutableList<SpawnInfo>>()
        for (infos in spawnsBySpecies.values) {
            for (info in infos) {
                val ctx = info.herd ?: continue
                byRoster.getOrPut(ctx.rosterKey()) { mutableListOf() }.add(info)
            }
        }
        if (byRoster.isEmpty()) {
            allHerds = emptyList()
            herdsBySpecies = emptyMap()
            return
        }

        val herds = byRoster.values.mapNotNull { HerdInfo.from(it) }
            .sortedWith(compareByDescending<HerdInfo> { it.hasAlpha }.thenBy { it.leader.species })

        val forms = FormRouter.formsByBase(speciesInfo)
        val bySpecies = HashMap<String, MutableList<HerdInfo>>()
        for (herd in herds) {
            // A member species can appear twice in one roster (e.g. Farigiraf as leader and follower);
            // list the herd once per species.
            val keys = herd.members.map { FormRouter.keyFor(SpeciesNameNormalizer.normalize(it.species), it.formAspects, forms) }
            for (species in keys.distinct()) {
                bySpecies.getOrPut(species) { mutableListOf() }.add(herd)
            }
        }
        allHerds = herds
        herdsBySpecies = bySpecies
        DebugLog.info("Derived ${herds.size} herds covering ${bySpecies.size} species")
    }

    private fun mergeSpawnMaps(
        base: Map<String, List<SpawnInfo>>,
        extra: Map<String, List<SpawnInfo>>,
    ): Map<String, List<SpawnInfo>> {
        if (extra.isEmpty()) return base
        val merged = base.mapValues { it.value.toMutableList() }.toMutableMap()
        for ((species, infos) in extra) {
            merged.getOrPut(species) { mutableListOf() }.addAll(infos)
        }
        return merged
    }

    /**
     * Species facts. The bulk comes straight from Cobblemon; [SpeciesTraitMerger] then fills the
     * individual fields Cobblemon's `Species.encode` leaves out, per species, from local files.
     */
    private fun loadSpeciesInfo(speciesCount: Int) {
        if (speciesCount <= 0) {
            DebugLog.info("Cobblemon has no species yet - species info deferred")
            speciesInfo = emptyMap()
            speciesInfoSourceTier = DataSourceTier.UNAVAILABLE
            return
        }

        val runtime = try {
            normalizeMapKeys(EvolutionDataLoader.loadSpeciesBasicInfoFromRuntime())
        } catch (e: Exception) {
            DebugLog.warn("Cobblemon species info read failed: ${e.message}")
            emptyMap()
        }

        if (runtime.isEmpty()) {
            speciesInfo = emptyMap()
            speciesInfoSourceTier = DataSourceTier.UNAVAILABLE
            return
        }

        val merged = SpeciesTraitMerger.fillGaps(runtime)
        speciesInfo = merged.speciesInfo
        speciesInfoSourceTier = DataSourceTier.COBBLEMON
        if (merged.filledFieldCount > 0) {
            DebugLog.info(
                "Filled ${merged.filledFieldCount} species fields from local files across " +
                "${merged.filledSpeciesCount} species (not carried by Cobblemon's species sync)"
            )
        }
    }

    /**
     * Evolutions. `Species.encode` carries no `evolutions`/`preEvolution`, so on a dedicated
     * server Cobblemon's client registry has none and local files are the only source. In
     * singleplayer the runtime has them, but even then a form's own nested evolutions are
     * routinely missing from `FormData`, so local edges are merged in on top rather than skipped.
     */
    private fun loadEvolutions(speciesCount: Int) {
        val runtime = if (speciesCount > 0) {
            try {
                normalizeMapKeys(EvolutionDataLoader.loadFromRuntime())
            } catch (e: Exception) {
                DebugLog.warn("Cobblemon evolution read failed: ${e.message}")
                emptyMap()
            }
        } else emptyMap()

        val local = if (JarDataCache.hasCachedEvolutions()) {
            normalizeMapKeys(JarDataCache.getCachedEvolutions())
        } else emptyMap()

        // Cobblemon 1.8.2+ also syncs a display-only edge list that covers server-only species and
        // forms - the weakest source (tooltip text, no structure), so it only fills what is missing.
        val synced = if (speciesCount > 0) normalizeMapKeys(EvolutionDataLoader.loadFromSyncedDisplays()) else emptyMap()

        if (runtime.isEmpty() && local.isEmpty() && synced.isEmpty()) {
            evolutionsBySpecies = emptyMap()
            evolutionSourceTier = DataSourceTier.UNAVAILABLE
            return
        }

        // Runtime data is kept as-is and local files add any edge it is missing. Cobblemon's
        // client-side FormData for a species_additions-nested form routinely exposes no evolutions
        // even when the JSON defines a real one (confirmed via /cobbledex evo: Form Funfair's
        // Roggenrola/Boldore "Overgrown" forms define level_up/trade evolutions that never reached
        // the runtime API). With no runtime data (a dedicated server) the local files stand alone.
        val merged = (if (runtime.isNotEmpty()) runtime else local)
            .mapValues { it.value.toMutableList() }.toMutableMap()
        val fromLocal = if (runtime.isNotEmpty()) mergeMissingEdges(merged, local) else 0
        val fromSynced = mergeMissingEdges(merged, synced, anySourceForm = true)

        evolutionsBySpecies = EvolutionEdges.withoutCosmeticCopies(merged)
        evolutionSourceTier = if (runtime.isNotEmpty() || local.isEmpty()) DataSourceTier.COBBLEMON
            else fileDataTier()
        if (runtime.isEmpty() && local.isNotEmpty()) {
            DebugLog.info("Evolutions from local files (${local.size} species) - Cobblemon's species sync omits them")
        }
        if (fromLocal > 0) {
            DebugLog.info("Merged $fromLocal evolution edges from local files that Cobblemon's runtime didn't expose")
        }
        if (fromSynced > 0) {
            DebugLog.info("Added $fromSynced evolution edges from Cobblemon's evolution display sync")
        }
    }

    /** What the file-based layer is called: the server's own files when a companion supplied them, else this client's. */
    private fun fileDataTier(): DataSourceTier =
        if (ServerDataView.isActive()) DataSourceTier.SERVER_DATA else DataSourceTier.LOCAL_FILES

    /** Adds each edge of [extra] that [into] doesn't already have (same source aspects and target). */
    private fun mergeMissingEdges(
        into: MutableMap<String, MutableList<EvolutionInfo>>,
        extra: Map<String, List<EvolutionInfo>>,
        anySourceForm: Boolean = false,
    ): Int {
        // Cobblemon's display sync names the source form differently and files it elsewhere, so for
        // that source an edge counts as known when any form of the species already reaches the target.
        val known = if (anySourceForm) into.values.flatten().mapTo(HashSet(), EvolutionEdges::destination) else emptySet()
        var added = 0
        for ((key, edges) in extra) {
            val existing = into[key].orEmpty()
            for (edge in edges) {
                val alreadyPresent = EvolutionEdges.destination(edge) in known || existing.any {
                    it.fromAspects == edge.fromAspects &&
                        SpeciesNameNormalizer.normalize(it.toSpecies) == SpeciesNameNormalizer.normalize(edge.toSpecies)
                }
                if (!alreadyPresent) {
                    into.getOrPut(key) { mutableListOf() }.add(edge)
                    added++
                }
            }
        }
        return added
    }

    /** Special obtainment methods, defined by addon mods and datapacks - never a Cobblemon concept. */
    private fun loadObtainment() {
        try {
            val own = ObtainmentDataLoader.loadFromAllSources(SpawnDataLoader.getModRootPaths())
            val found = WorldView.facts()?.let { ObtainmentDataLoader.fromPlaces(it, own, fossilsBySpecies) }.orEmpty()
            obtainmentBySpecies = normalizeMapKeys(own.mapValues { (species, infos) -> infos + found[species].orEmpty() } + (found - own.keys))
            obtainmentSourceTier = if (obtainmentBySpecies.isEmpty()) DataSourceTier.UNAVAILABLE
                else DataSourcePolicy.preferredSource(obtainmentBySpecies.values.flatten().map { it.source })
        } catch (e: Exception) {
            DebugLog.warn("Obtainment data load failed: ${e.message}")
            obtainmentBySpecies = emptyMap()
            obtainmentSourceTier = DataSourceTier.UNAVAILABLE
        }
    }

    /**
     * Fossils. Cobblemon does sync its fossil registry, but `FossilRegistrySyncPacket.decodeEntry`
     * drops the `ItemPredicate`s, so the client's copy has empty ingredient lists and the local
     * files are the only place the material requirements survive.
     */
    private fun loadFossils() {
        if (JarDataCache.hasCachedFossils()) {
            fossilsBySpecies = normalizeMapKeys(JarDataCache.getCachedFossils())
            fossilSourceTier = DataSourceTier.LOCAL_FILES
        } else {
            fossilsBySpecies = emptyMap()
            fossilSourceTier = DataSourceTier.UNAVAILABLE
        }
    }

    /** Riding properties - fully carried by Cobblemon's species sync. */
    private fun loadRiding() {
        try {
            ridingBySpecies = RidingDataLoader.loadFromRuntime()
            ridingSourceTier = if (ridingBySpecies.isNotEmpty()) DataSourceTier.COBBLEMON
                else DataSourceTier.UNAVAILABLE
        } catch (e: Exception) {
            DebugLog.warn("Riding data load failed: ${e.message}")
            ridingBySpecies = emptyMap()
            ridingSourceTier = DataSourceTier.UNAVAILABLE
        }
    }

    /**
     * Native TMs (Cobblemon 1.8.0+). The registry is client-synced with full recipes, so the runtime
     * read is player-truth; the Cobblemon jar is the fallback. Empty on older Cobblemon - the TM
     * Recipes page then simply has nothing to show, and third-party TM handling is unaffected.
     */
    private fun loadTms() {
        try {
            // Merge rather than either/or: Cobblemon's TM registry (`JsonDataRegistry`) can still be
            // mid-populate on the first rebuild - taking a partial runtime map wholesale left the TM
            // Recipes page showing only the handful of TMs that had loaded by then. The jar cache is
            // the complete file-truth base (~335); runtime entries overlay it as player-truth so
            // datapack edits still win, and a missing sync no longer truncates the list.
            val jar = if (JarDataCache.hasCachedTms()) JarDataCache.getCachedTms() else emptyMap()
            val runtime = NativeTmDataLoader.loadFromRuntime()
            tmInfoByMove = when {
                jar.isEmpty() -> runtime
                runtime.isEmpty() -> jar
                else -> jar + runtime
            }
            if (runtime.isNotEmpty() && jar.isNotEmpty() && runtime.size < jar.size) {
                DebugLog.info("TM registry runtime read was partial (${runtime.size}/${jar.size}); merged with jar cache")
            }
        } catch (e: Exception) {
            DebugLog.warn("TM data load failed: ${e.message}")
            tmInfoByMove = emptyMap()
        }
    }

    /** Pokémon Marks (Cobblemon 1.8.0+). Client-synced; Cobblemon jar is the fallback. */
    private fun loadMarks() {
        try {
            val runtime = MarkDataLoader.loadFromRuntime()
            marks = when {
                runtime.isNotEmpty() -> runtime
                JarDataCache.hasCachedMarks() -> JarDataCache.getCachedMarks()
                else -> emptyList()
            }
        } catch (e: Exception) {
            DebugLog.warn("Mark data load failed: ${e.message}")
            marks = emptyList()
        }
    }

    /**
     * Mark data stale on disconnect. The local-file layer is preserved (it is per-client and
     * doesn't change with the session); everything read out of Cobblemon's registries is dropped,
     * because the next world may have entirely different datapacks.
     */
    fun onDisconnect() {
        cancelPendingLoad()
        PokemonItemCache.reset()
        RecipeViewerReloader.reset()

        dataLock.withLock {
            jobRules = emptyList()
            loadState = LoadState.NOT_LOADED
        }
        DebugLog.info("Marked data stale on disconnect (${allSpeciesNames.size} species cached)")
    }
    /** Accept job rules from Cobbleworkers' own network packet (independent of CobbleDex server sync) */
    fun applyJobRules(rules: List<JobRule>) {
        dataLock.withLock {
            jobRules = rules
            dataVersion++
        }
        DebugLog.info("Applied ${rules.size} job rules from Cobbleworkers packet")
        RecipeViewerReloader.scheduleReload()
    }

    private fun rebuildDerivedData() {
        val result = DerivedDataBuilder.rebuild(snapshot)
        snapshot = result.snapshot
        if (result.backfilledSpeciesInfoCount > 0) {
            DebugLog.info("Backfilled ${result.backfilledSpeciesInfoCount} orphan evolution keys into speciesInfo")
        }
        result.speciesEnumerationError?.let { message ->
            DebugLog.warn("Species enumeration interrupted: $message")
        }
    }


    private fun <T> normalizeMapKeys(map: Map<String, T>): Map<String, T> {
        val result = mutableMapOf<String, T>()
        for ((key, value) in map) {
            val normalized = SpeciesNameNormalizer.normalize(key)
            // If there's a collision, merge lists if applicable
            val existing = result[normalized]
            if (existing != null && existing is List<*> && value is List<*>) {
                @Suppress("UNCHECKED_CAST")
                result[normalized] = (existing + value) as T
            } else {
                result[normalized] = value
            }
        }
        return result
    }

    fun getSpawnsFor(species: String): List<SpawnInfo> = currentQueries().getSpawnsFor(species)

    fun bestSpawnBiomeForWay(spawn: SpawnInfo): String? = currentQueries().bestSpawnBiomeForWay(spawn)

    fun headlineSpawnBiome(spawns: List<SpawnInfo>): String? = currentQueries().headlineSpawnBiome(spawns)

    fun getEvolutionsFrom(species: String): List<EvolutionInfo> = currentQueries().getEvolutionsFrom(species)

    fun getEvolutionsTo(species: String): List<EvolutionInfo> = currentQueries().getEvolutionsTo(species)

    fun getSpeciesInfo(species: String): EvolutionDataLoader.SpeciesBasicInfo? = currentQueries().getSpeciesInfo(species)

    fun getObtainmentFor(species: String): List<ObtainmentInfo> = currentQueries().getObtainmentFor(species)

    fun getFossilsFor(species: String): List<FossilCombo> = currentQueries().getFossilsFor(species)

    fun getHerdsFor(species: String): List<HerdInfo> = currentQueries().getHerdsFor(species)
    fun allHerdsList(): List<HerdInfo> = currentQueries().allHerds()

    fun getSpeciesDroppingItem(itemId: String): List<String> = currentQueries().getSpeciesDroppingItem(itemId)

    fun getJobsFor(species: String): List<JobMatch> = currentQueries().getJobsFor(species)

    fun hasJobRules(): Boolean = currentQueries().hasJobRules()

    fun isForm(species: String): Boolean = currentQueries().isForm(species)

    fun materialFormDecision(species: String): MaterialFormPolicy.Decision? = currentQueries().materialFormDecision(species)

    fun shouldSurfaceSpecies(species: String): Boolean = currentQueries().shouldSurfaceSpecies(species)

    fun getFormsOf(baseSpecies: String): List<EvolutionDataLoader.SpeciesBasicInfo> = currentQueries().getFormsOf(baseSpecies)

    fun getBaseOf(formSpecies: String): String? = currentQueries().getBaseOf(formSpecies)

    fun getSpeciesWithMove(moveName: String): List<String> = currentQueries().getSpeciesWithMove(moveName)

    fun getRidingFor(species: String): RidingInfo? = currentQueries().getRidingFor(species)

    fun allTms(): List<TmInfo> = currentQueries().allTms()
    fun getTmForMove(moveName: String): TmInfo? = currentQueries().getTmForMove(moveName)
    fun getTmsForType(type: String): List<TmInfo> = currentQueries().getTmsForType(type)
    fun getTmsUsingItem(itemId: String): List<TmInfo> = currentQueries().getTmsUsingItem(itemId)
    fun hasTms(): Boolean = currentQueries().hasTms()
    fun allMarks(): List<MarkInfo> = snapshot.marks
}
