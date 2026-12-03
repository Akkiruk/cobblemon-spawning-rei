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

/**
 * Reads what CobbleRegions and CobbleTerrain do to spawns on this server. Neither is a dependency:
 * CobbleRegions is asked through its API by name, CobbleTerrain's data files are just read. With neither
 * installed there is nothing to collect and nothing extra is sent.
 */
object WorldFactsCollector {
    private val log = LoggerFactory.getLogger("cobbledex-sync")

    private val REGIONAL = listOf("alolan", "galarian", "hisuian", "paldean", "valencian")
    private val DEX = Regex("\"nationalPokedexNumber\"\\s*:\\s*(\\d+)")

    class Worlds(val dims: Map<String, Set<String>>, levels: List<ServerLevel>) {
        /** Wild levels by biome as CobbleTerrain itself samples them, which takes a few seconds. */
        val wild: Map<String, IntRange> by lazy { levels.flatMap { sampled(it).entries }.associate { it.key to it.value } }
    }

    fun wanted(): Boolean = PlatformHelper.getLoadedMods().keys.let { "cobbleregions" in it || "cobbleterrain" in it }

    /** The part that has to be read on the server thread. Null when there's nothing to collect. */
    fun worlds(server: MinecraftServer): Worlds? {
        if (!wanted()) return null
        val levels = server.allLevels.toList()
        val dims = levels.associate { level ->
            level.dimension().location().toString() to level.chunkSource.generator.biomeSource.possibleBiomes()
                .mapNotNullTo(HashSet()) { it.unwrapKey().map { key -> key.location().toString() }.orElse(null) }
        }
        return Worlds(dims, levels)
    }

    /** Species name to national dex number, from the species files themselves. */
    fun species(files: List<SourceFile>): Map<String, Int> = files.filter { it.category == "species" }.associate { f ->
        speciesKey(f.id.substringAfterLast('/').removeSuffix(".json")) to (DEX.find(f.text)?.groupValues?.get(1)?.toIntOrNull() ?: -1)
    }

    fun collect(manager: ResourceManager, worlds: Worlds, configDir: Path, species: Map<String, Int>): WorldFacts? = try {
        val terrain = terrain(manager, worlds, configDir)
        // a world made before CobbleTerrain keeps its own biomes, its places aren't there then
        val real = worlds.dims.values.flatten().toSet()
        val places = terrain?.places().orEmpty().filterKeys { it in real }
        val regions = regions(species)
        if (places.isEmpty() && regions.isEmpty()) null
        else {
            val reachable = places.values.mapTo(HashSet()) { it.region }
            val finds = terrain?.finds(
                exists = { id -> resource(manager, id, "worldgen/structure", "json") != null },
                structure = { id -> resource(manager, id, "structure", "nbt") },
                rewards = { id ->
                    manager.listResources("loot_table/reward/${id.substringAfter(':')}") { it.namespace == id.substringBefore(':') }
                        .values.map { r -> r.openAsReader().use { it.readText() } }
                },
            ).orEmpty().filter { it.region in reachable }
            WorldFacts(regions, worlds.dims, places, finds, raids(manager), terrain?.listedOnly.orEmpty(), terrain?.swarms().orEmpty())
        }
    } catch (e: Exception) {
        log.warn("Could not work out the regions' spawns: {}", e.toString())
        null
    }

    private fun terrain(manager: ResourceManager, worlds: Worlds, configDir: Path): TerrainFiles? {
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
        )
    }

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

    private fun regions(species: Map<String, Int>): List<WorldFacts.Region> {
        val type = try {
            Class.forName("dev.cobbleregions.api.CobbleRegionsApi")
        } catch (_: ClassNotFoundException) {
            return emptyList()
        }
        val api = type.getField("INSTANCE").get(null)
        val ask = type.getMethod("spawnRegionsForSpecies", String::class.java, Int::class.javaPrimitiveType)
        fun get(of: Any, name: String): Any? = of.javaClass.getMethod(name).invoke(of)

        val rosters = HashMap<String, MutableSet<String>>()
        for ((name, dex) in species) for (key in listOf(name) + REGIONAL.map { "$name:$it" }) {
            for (region in ask.invoke(api, key, dex) as Iterable<*>) rosters.getOrPut(get(region!!, "getId") as String) { HashSet() }.add(key)
        }
        return (type.getMethod("regions").invoke(api) as Iterable<*>).map { it!! }.map { region ->
            val id = get(region, "getId") as String
            // asked about a region that isn't filtering it never names it, and Endgame takes everything
            val roster = rosters[id]?.takeUnless { r -> species.keys.all { it in r } }
            WorldFacts.Region(id, get(region, "getDisplayName") as String, (get(region, "getDimensions") as Iterable<*>).map { it.toString() }, roster)
        }
    }

    private fun resource(manager: ResourceManager, id: String, folder: String, ext: String): ByteArray? {
        val at = ResourceLocation.tryParse(id)?.withPath { "$folder/$it.$ext" } ?: return null
        return manager.getResource(at).orElse(null)?.open()?.use { it.readBytes() }
    }

    /** Cobblemon's own key for a species name, "Mr. Mime" is mrmime. */
    private fun speciesKey(name: String): String = name.lowercase().substringAfter(':').filter { it.isLetterOrDigit() }
}
