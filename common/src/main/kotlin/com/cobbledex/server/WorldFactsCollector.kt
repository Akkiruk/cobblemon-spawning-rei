package com.cobbledex.server

import com.cobbledex.platform.PlatformHelper
import com.cobbledex.sync.SourceFile
import com.cobbledex.sync.TerrainFiles
import com.cobbledex.sync.WorldFacts
import com.google.gson.JsonParser
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.packs.resources.ResourceManager
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Reads what CobbleRegions and CobbleTerrain do to spawns on this server. Neither is a dependency:
 * CobbleRegions is asked through its API by name, CobbleTerrain's data files are just read. With neither
 * installed there is nothing to collect and nothing extra is sent.
 */
object WorldFactsCollector {
    private val log = LoggerFactory.getLogger("cobbledex-sync")

    private val REGIONAL = listOf("alolan", "galarian", "hisuian", "paldean", "valencian")
    private val DEX = Regex("\"nationalPokedexNumber\"\\s*:\\s*(\\d+)")
    private val LABELS = Regex("\"labels\"\\s*:\\s*\\[([^\\]]*)]")
    val LEGEND = setOf("legendary", "mythical", "ultra_beast", "paradox")

    /** [climate] is CobbleTerrain's biomes' tags and temperature, for where starters fit. */
    class Worlds(
        val dims: Map<String, Set<String>>,
        levels: List<ServerLevel>,
        val climate: Map<String, Pair<Set<String>, Float>> = emptyMap(),
    ) {
        val levels: Map<String, ServerLevel> = levels.associateBy { it.dimension().location().toString() }

        /** Wild levels by biome as CobbleTerrain itself samples them, which takes a few seconds. */
        val wild: Map<String, IntRange> by lazy { levels.flatMap { sampled(it).entries }.associate { it.key to it.value } }
    }

    fun wanted(): Boolean = PlatformHelper.getLoadedMods().keys.let { "cobbleregions" in it || "cobbleterrain" in it }

    /** The part that has to be read on the server thread. Null when there's nothing to collect. */
    fun worlds(server: MinecraftServer): Worlds? {
        if (!wanted()) return null
        val levels = server.allLevels.toList()
        val climate = HashMap<String, Pair<Set<String>, Float>>()
        val dims = levels.associate { level ->
            level.dimension().location().toString() to level.chunkSource.generator.biomeSource.possibleBiomes().mapNotNullTo(HashSet()) { b ->
                val id = b.unwrapKey().map { key -> key.location().toString() }.orElse(null) ?: return@mapNotNullTo null
                if (id.startsWith(TerrainFiles.NAMESPACE + ":")) {
                    climate[id] = b.tags().map { it.location().toString() }.toList().toSet() to b.value().baseTemperature
                }
                id
            }
        }
        return Worlds(dims, levels, climate)
    }

    /** Species name to national dex number, from the species files themselves. */
    fun species(files: List<SourceFile>): Map<String, Int> = files.filter { it.category == "species" }.associate { f ->
        speciesKey(f.id.substringAfterLast('/').removeSuffix(".json")) to (DEX.find(f.text)?.groupValues?.get(1)?.toIntOrNull() ?: -1)
    }

    /** Species with one of the [LEGEND] labels, from their files. */
    fun legends(files: List<SourceFile>): Set<String> = files.filter { it.category == "species" }.mapNotNullTo(HashSet()) { f ->
        val labels = LABELS.find(f.text)?.groupValues?.get(1) ?: return@mapNotNullTo null
        speciesKey(f.id.substringAfterLast('/').removeSuffix(".json")).takeIf { LEGEND.any { "\"$it\"" in labels } }
    }

    fun collect(
        manager: ResourceManager, worlds: Worlds, configDir: Path, species: Map<String, Int>, legends: Set<String> = emptySet(),
    ): WorldFacts? = try {
        val (terrain, starterMult) = terrain(manager, worlds, configDir) ?: (null to 0.25)
        // a world made before CobbleTerrain keeps its own biomes, its places aren't there then
        val real = worlds.dims.values.flatten().toSet()
        val places = terrain?.places().orEmpty().filterKeys { it in real }
        val (regions, mode, mix) = regions(species, worlds)
        if (places.isEmpty() && regions.isEmpty()) null
        else {
            val reachable = places.values.mapTo(HashSet()) { it.region }
            val tables = manager.listResources("loot_table/reward") { it.path.endsWith(".json") }
            val finds = terrain?.finds(
                exists = { id -> resource(manager, id, "worldgen/structure", "json") != null },
                structure = { id -> resource(manager, id, "structure", "nbt") },
                rewards = { id ->
                    val (namespace, path) = id.split(':', limit = 2)
                    val folder = "loot_table/reward/$path/"
                    tables.filterKeys { it.path.startsWith(folder) && it.namespace == namespace }.values.map { r -> r.openAsReader().use { it.readText() } }
                },
            ).orEmpty().filter { it.region in reachable }
            val starters = if (terrain == null) emptyMap() else starters()
            WorldFacts(
                regions, worlds.dims, places, finds, raids(manager), terrain?.listedOnly.orEmpty(), terrain?.swarms().orEmpty(),
                mode = mode,
                mix = mix,
                legends = legends,
                gate = if (terrain == null) emptyMap() else gate(),
                tiers = terrain?.tierSteps.orEmpty(),
                starters = starters,
                fits = if (starters.isEmpty()) emptyMap() else fits(worlds.climate),
                starterMult = starterMult,
            )
        }
    } catch (e: Exception) {
        log.warn("Could not work out the regions' spawns: {}", e.toString())
        null
    }

    private fun terrain(manager: ResourceManager, worlds: Worlds, configDir: Path): Pair<TerrainFiles, Double>? {
        val files = manager.listResources(TerrainFiles.ROOT) { it.namespace == TerrainFiles.NAMESPACE && it.path.endsWith(".json") }
            .map { (id, r) -> id.path to r.openAsReader().use { it.readText() } }.toMap()
        if (files.isEmpty()) return null
        val settings = runCatching {
            JsonParser.parseString(Files.readString(configDir.resolve("cobbleterrain-spawns.json"))).asJsonObject
        }.getOrNull()
        return TerrainFiles(
            files,
            speciesMult = settings?.get("species_mult")?.asDouble ?: 10.0,
            tierLevels = settings?.get("tier_levels")?.asBoolean ?: true,
            known = worlds.wild,
        ) to (settings?.get("starter_mult")?.asDouble ?: 0.25)
    }

    private fun terrainObject(name: String): Any? =
        runCatching { Class.forName("dev.cobbleterrain.spawn.$name").getField("INSTANCE").get(null) }.getOrNull()

    // CobbleTerrain works both out from the loaded species itself, older versions have neither
    @Suppress("UNCHECKED_CAST")
    private fun gate(): Map<String, Int> = terrainObject("Gate")?.let { g ->
        runCatching { HashMap(g.javaClass.getMethod("getLevels").invoke(g) as Map<String, Int>) }.getOrNull()
    }.orEmpty()

    @Suppress("UNCHECKED_CAST")
    private fun starters(): Map<String, String> = terrainObject("Starters")?.let { s ->
        runCatching { HashMap(s.javaClass.getMethod("getLines").invoke(s) as Map<String, String>) }.getOrNull()
    }.orEmpty()

    /** Which starter types each of CobbleTerrain's biomes suits on land, asked of its own check. */
    private fun fits(climate: Map<String, Pair<Set<String>, Float>>): Map<String, Set<String>> = runCatching {
        val starters = terrainObject("Starters")!!
        val fits = starters.javaClass.methods.first { it.name == "fits" }
        val land = Class.forName("dev.cobbleterrain.data.Context").enumConstants.first { (it as Enum<*>).name == "GROUNDED" }
        climate.mapValues { (_, c) ->
            listOf("grass", "fire", "water").filterTo(HashSet()) { fits.invoke(starters, it, c.first, c.second, land) == true }
        }
    }.getOrDefault(emptyMap())

    /** CobbleTerrain's own sampling of the world it made, if this version has it. */
    private fun sampled(level: ServerLevel): Map<String, IntRange> = runCatching {
        val type = Class.forName("dev.cobbleterrain.api.CobbleTerrainApi")
        val levels = type.methods.first { it.name == "wildLevels" }.invoke(type.getField("INSTANCE").get(null), level) as Map<*, *>
        levels.entries.associate { (biome, span) -> biome as String to (span as IntArray).let { it[0]..it[1] } }
    }.getOrDefault(emptyMap())

    private fun raids(manager: ResourceManager): Set<String> =
        manager.listResources("raid/boss") { it.path.endsWith(".json") }.values.mapNotNullTo(HashSet()) { r ->
            runCatching {
                val boss = r.openAsReader().use { JsonParser.parseReader(it) }.asJsonObject.getAsJsonObject("pokemon")
                // megas and gmax raids give the plain Pokémon, regional ones their own form
                val form = boss.getAsJsonArray("aspects")?.map { it.asString }?.firstOrNull { it in REGIONAL }
                    ?: boss.get("form")?.asString?.lowercase()?.takeIf { it in REGIONAL }
                speciesKey(boss.get("species").asString) + (form?.let { ":$it" } ?: "")
            }.getOrNull()
        }

    private data class Regions(
        val list: List<WorldFacts.Region> = emptyList(),
        val mode: String? = null,
        val mix: Map<String, Map<String, Map<String, Double>>> = emptyMap(),
    )

    private fun regions(species: Map<String, Int>, worlds: Worlds): Regions {
        val type = try {
            Class.forName("dev.cobbleregions.api.CobbleRegionsApi")
        } catch (_: ClassNotFoundException) {
            return Regions()
        }
        val api = type.getField("INSTANCE").get(null)
        val ask = type.getMethod("spawnRegionsForSpecies", String::class.java, Int::class.javaPrimitiveType)
        fun get(of: Any, name: String): Any? = of.javaClass.getMethod(name).invoke(of)
        // an older CobbleRegions has no modes, only its rosters
        val mode = type.methods.firstOrNull { it.name == "spawnMode" }?.invoke(api) as String?
        val isOwn = type.methods.firstOrNull { it.name == "isOwnSpecies" }.takeIf { mode == "open" }

        val regions = (type.getMethod("regions").invoke(api) as Iterable<*>).map { it!! }
        val ids = regions.map { get(it, "getId") as String }
        val rosters = HashMap<String, MutableSet<String>>()
        val own = HashMap<String, MutableSet<String>>()
        for ((name, dex) in species) for (key in listOf(name) + REGIONAL.map { "$name:$it" }) {
            for (region in ask.invoke(api, key, dex) as Iterable<*>) rosters.getOrPut(get(region!!, "getId") as String) { HashSet() }.add(key)
            if (isOwn != null) for (id in ids) if (isOwn.invoke(api, id, key, dex) == true) own.getOrPut(id) { HashSet() }.add(key)
        }
        val list = regions.map { region ->
            val id = get(region, "getId") as String
            // asked about a region that isn't filtering it never names it, and Endgame takes everything
            val roster = rosters[id]?.takeUnless { r -> species.keys.all { it in r } }
            WorldFacts.Region(
                id, get(region, "getDisplayName") as String, (get(region, "getDimensions") as Iterable<*>).map { it.toString() }, roster,
                // a region kept regional in open mode is just its roster
                own = own[id]?.takeIf { roster == null },
                champion = champion(id),
            )
        }
        val spawnMix = type.methods.firstOrNull { it.name == "spawnMix" }
        val mix = if (spawnMix == null) emptyMap() else list.filter { it.own != null }.associate { r ->
            r.id to r.dims.flatMap { dim ->
                val level = worlds.levels[dim] ?: return@flatMap emptyList()
                worlds.dims[dim].orEmpty().mapNotNull { biome ->
                    val scales = (spawnMix.invoke(api, level, biome) as Map<*, *>).entries.mapNotNull { (bucket, share) ->
                        val x = (get(share!!, "getScale") as Number).toDouble()
                        if (abs(x - 1) < 0.005) null else bucket as String to (x * 1000).roundToInt() / 1000.0
                    }.toMap()
                    if (scales.isEmpty()) null else biome to scales
                }
            }.toMap()
        }.filterValues { it.isNotEmpty() }
        return Regions(list, mode, mix)
    }

    // RegionInfo doesn't say. Endgame has no champion of its own, so its legendaries go by any champion
    private fun champion(id: String): Boolean = runCatching {
        val manager = Class.forName("dev.cobbleregions.RegionManager")
        val def = manager.getMethod("byId", String::class.java).invoke(manager.getField("INSTANCE").get(null), id)!!
        def.javaClass.getMethod("getChampionAdvancement").invoke(def) != null
    }.getOrDefault(true)

    private fun resource(manager: ResourceManager, id: String, folder: String, ext: String): ByteArray? {
        val at = ResourceLocation.tryParse(id)?.withPath { "$folder/$it.$ext" } ?: return null
        return manager.getResource(at).orElse(null)?.open()?.use { it.readBytes() }
    }

    /** Cobblemon's own key for a species name, "Mr. Mime" is mrmime. */
    private fun speciesKey(name: String): String = name.lowercase().substringAfter(':').filter { it.isLetterOrDigit() }
}
