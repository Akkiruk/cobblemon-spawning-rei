package com.cobbledex

import com.cobbledex.sync.OverlayDecoder
import com.cobbledex.sync.PayloadWriter
import com.cobbledex.sync.SourceFile
import com.cobbledex.sync.SyncProtocol
import com.cobbledex.sync.TerrainFiles
import com.cobbledex.sync.WorldFacts
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.TestInstance
import java.io.File
import java.nio.file.FileSystem
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The region rules against a real pack: the mods and datapacks of an installed profile, only ever read.
 * Skipped where there is none. `-Dcobbledex.profile` and `-Dcobbledex.terrain` point it elsewhere.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RegionSpawnsTest {

    private val profile = File(
        System.getProperty("cobbledex.profile") ?: "${System.getenv("APPDATA")}/ModrinthApp/profiles/COBBLEVERSE 1.8.1 (1)"
    )
    private val terrainJar = File(
        System.getProperty("cobbledex.terrain") ?: "../../cobbleterrain/build/libs/cobbleterrain-0.1.0-alpha.76.jar"
    )
    private val open = ArrayList<FileSystem>()
    private lateinit var packs: List<Path>
    private lateinit var roots: List<SpawnDataLoader.ModRoot>

    private fun zip(file: File): Path = FileSystems.newFileSystem(file.toPath()).also { open += it }.getPath("/")

    private fun json(p: Path): JsonObject = JsonParser.parseString(Files.readString(p)).asJsonObject

    private fun walk(p: Path): List<Path> = if (!Files.exists(p)) emptyList() else Files.walk(p).use { it.toList() }.filter { it.toString().endsWith(".json") }

    @BeforeTest
    fun setUp() {
        assumeTrue(profile.isDirectory && terrainJar.isFile, "no profile to read")
        val jars = File(profile, "mods").listFiles()!!.filter { it.extension == "jar" && !it.name.startsWith("cobbleterrain-") } + terrainJar
        roots = jars.mapNotNull { jar ->
            val root = zip(jar)
            val meta = root.resolve("fabric.mod.json")
            if (!Files.exists(meta)) return@mapNotNull null
            SpawnDataLoader.ModRoot(Regex("\"id\"\\s*:\\s*\"([^\"]+)\"").find(Files.readString(meta))!!.groupValues[1], root)
        }
        packs = roots.map { it.path } + File(profile, "datapacks").listFiles()!!.filter { it.extension == "zip" }.map(::zip)
        ServerDataView.set(null)
        JarDataCache.gameDirProvider = { profile.toPath() }
        JarDataCache.rebuildWith(roots)
    }

    @AfterTest
    fun tearDown() {
        JarDataCache.gameDirProvider = { error("no game dir in tests") }
        JarDataCache.rebuildWith(emptyList())
        open.forEach { it.close() }
        open.clear()
    }

    private val tags = HashMap<String, Set<String>>()

    private fun biomes(id: String): Set<String> {
        if (!id.startsWith("#")) return setOf(id)
        return tags.getOrPut(id) {
            tags[id] = emptySet()
            val (ns, path) = id.drop(1).split(':')
            packs.map { it.resolve("data/$ns/tags/worldgen/biome/$path.json") }.filter { Files.exists(it) }.flatMap { file ->
                json(file).getAsJsonArray("values").map { if (it.isJsonObject) it.asJsonObject.get("id").asString else it.asString }
            }.flatMapTo(HashSet()) { biomes(it) }
        }
    }

    /** What the server would collect, with its roster rules done by hand. */
    private fun facts(filter: Boolean = true): WorldFacts {
        val terrain = assertNotNull(JarDataCache.localTerrain())
        val lists = json(roots.first { it.id == "cobbleregions" }.path.resolve("cobbleregions/region_species_lists.json")).getAsJsonObject("regions")
        val outer = setOf("minecraft:plains", "minecraft:forest", "minecraft:river", "terralith:moonlight_grove")
        val regions = packs.flatMap { walk(it.resolve("data/cobbleverse/cobbleregions/region")) }.map(::json).map { m ->
            val id = m.get("region_id").asString
            val list = m.getAsJsonObject("pokemon")?.get("species_list")?.asString
            val roster = list?.takeIf { filter }?.let { key ->
                lists.getAsJsonObject(key).getAsJsonArray("species_ids").mapTo(HashSet()) { it.asString.lowercase().replace("-", "") }
            }
            WorldFacts.Region(id, m.get("display_name").asString, listOf(m.get("dimension")?.asString ?: "cobbleregions:$id"), roster)
        }
        val dims = regions.associate { r ->
            r.dims.single() to (terrain.places.filterValues { it.region == r.id }.keys + outer)
        } + ("minecraft:the_nether" to setOf("minecraft:crimson_forest"))
        return WorldFacts(regions, dims, terrain.places, terrain.finds)
    }

    private fun shown(facts: WorldFacts): SpawnRules.Result =
        SpawnRules(facts, ::biomes, SpawnRules.floors(JarDataCache.getCachedEvolutions())).apply(JarDataCache.getCachedSpawns())

    private fun SpawnRules.Result.regions(species: String): Set<String> =
        spawns[species].orEmpty().flatMap { it.where!!.regions }.mapTo(HashSet()) { it.id }

    private fun SpawnRules.Result.hits(species: String, region: String): Map<String, PlaceHit> =
        PlaceHit.merge(spawns[species].orEmpty().filter { it.formAspects.isBlank() }.flatMap { it.where!!.regions }.filter { it.id == region }.flatMap { it.places })
            .associateBy { it.name }

    @Test
    fun rostersDecideTheRegions() {
        val r = shown(facts())
        val ledyba = r.regions("ledyba")
        assertTrue("kanto" !in ledyba && "johto" in ledyba && "endgame" in ledyba, "ledyba: $ledyba")
        assertTrue("kanto" in r.regions("pidgey"))

        val alolan = r.spawns["vulpix"].orEmpty().filter { "alolan" in it.formAspects }
        assertTrue(alolan.isNotEmpty())
        assertTrue(alolan.none { s -> s.where!!.regions.any { it.id == "kanto" } }, "alolan vulpix isn't a Kanto spawn")
    }

    @Test
    fun placesAndTheirLevels() {
        val r = shown(facts())
        assertEquals(10..14, r.hits("caterpie", "kanto").getValue("Viridian Forest").levels)
        assertTrue(r.hits("caterpie", "kanto").getValue("Viridian Forest").often)
        assertTrue("Mt. Moon" in r.hits("clefairy", "kanto"), "${r.hits("clefairy", "kanto").keys}")
        assertEquals(15..19, facts().places.getValue("cobbleterrain:kanto/pewter").levels)
        // Pidgey evolves at 18
        assertTrue(r.hits("pidgeotto", "kanto").values.all { it.levels.first >= 18 })
        assertNull(r.hits("pidgeotto", "kanto")["Viridian Forest"])
        assertTrue(r.hits("feebas", "hoenn").getValue("Route 119").spots)
    }

    @Test
    fun herdsOnlyKeepWhatTheRegionHas() {
        val f = facts()
        val kanto = assertNotNull(f.regions.first { it.id == "kanto" }.roster)
        val herds = shown(f).spawns.values.flatten().filter { s -> s.herd != null && s.where!!.regions.any { it.id == "kanto" } }
        assertTrue(herds.isNotEmpty())
        val strangers = herds.flatMap { it.herd!!.members }.filter { SpawnRules.flat(it.species) !in kanto && SpawnRules.regionalForm(it.formAspects) == null }
        assertTrue(strangers.isEmpty(), "${strangers.map { it.species }.distinct()}")
    }

    @Test
    fun withTheFilterOffEverythingSpawnsEverywhere() {
        val r = shown(facts(filter = false))
        assertTrue("kanto" in r.regions("ledyba"))
    }

    @Test
    fun aDatapackReplacesTheModsFile() {
        val ids = JarDataCache.getCachedSpawns().getValue("bulbasaur").filter { it.herd == null }.map { it.id }
        assertEquals(ids.distinct(), ids, "the pack's own file and the one it replaces are both listed")
    }

    @Test
    fun theBuildsHandOutTheirPokemon() {
        val finds = facts().finds
        fun find(what: String) = finds.first { it.what == what }
        assertEquals("Dragon's Den" to 15, find("dratini").let { it.place to it.level })
        assertEquals("Route 16", find("snorlax").place)
        assertEquals("sinnoh", find("magby").region)
        val routes = ObtainmentDataLoader.fromPlaces(facts(), emptyMap(), JarDataCache.getCachedFossils())
        assertTrue(routes.getValue("kabuto").any { it.descriptionArgs.first().startsWith("Ruins of Alph") })
    }

    @Test
    fun itAllSurvivesTheTrip() {
        val f = facts()
        val built = PayloadWriter.write(emptyList(), skip = { false }, world = f.toJson())
        val back = assertNotNull(OverlayDecoder.decode(built.compressed, built.hash)?.world)
        assertEquals(f.toJson(), back.toJson())
        assertTrue(built.compressed.size < SyncProtocol.DEFAULT_CHUNK_BYTES, "${built.compressed.size} bytes")
        println("world facts: ${built.rawBytes} raw, ${built.compressed.size} compressed")
        for (species in listOf("clefairy", "pikachu", "dratini", "feebas", "ledyba", "pidgeotto", "zubat", "geodude")) {
            val list = shown(f).spawns[species].orEmpty()
            println("$species: " + list.mapNotNull { it.where }.reduceOrNull { a, b -> a + b }?.regions?.joinToString { r ->
                r.displayName + r.places.take(6).map { (if (it.often) "*" else "") + it.name + " " + rangeText(it.levels) } + if (r.other) "+other" else ""
            })
        }
        println("not wild: ${shown(f).gone.size} ${shown(f).gone.take(30)}")
    }

    @Test
    fun nothingExtraIsSentWithoutFacts() {
        val file = SourceFile("species", "a:species/a.json", "a", "{}")
        val old = PayloadWriter.write(listOf(file), skip = { false })
        assertNull(OverlayDecoder.decode(old.compressed, old.hash)!!.world)
    }
}
