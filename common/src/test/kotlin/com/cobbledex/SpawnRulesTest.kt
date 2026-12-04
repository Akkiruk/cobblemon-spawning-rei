package com.cobbledex

import com.cobbledex.sync.WorldFacts
import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpawnRulesTest {

    private fun spawn(species: String, biome: String, id: String = "$species-1", context: String = "grounded") = JarDataCache.parseSpawnEntry(
        JsonParser.parseString(
            """{"id":"$id","pokemon":"$species","bucket":"common","level":"5-10","weight":1,"context":"$context","condition":{"biomes":["$biome"]}}"""
        ).asJsonObject,
        emptyMap(),
    )!!

    private val spawns = mapOf(
        "pidgey" to listOf(spawn("pidgey", "minecraft:plains")),
        "ledyba" to listOf(spawn("ledyba", "minecraft:plains")),
        "mothim" to listOf(spawn("mothim", "othermod:meadow")),
    )

    private fun rules(facts: WorldFacts) = SpawnRules(facts, { if (it == "othermod:meadow") emptySet() else setOf(it) }, { _, _ -> 1 })

    private val kanto = WorldFacts(
        regions = listOf(WorldFacts.Region("kanto", "Kanto", listOf("minecraft:overworld"), setOf("pidgey", "mothim"))),
        dims = mapOf("minecraft:overworld" to setOf("minecraft:plains")),
    )

    @Test
    fun aServerThatSaysEverythingCanRuleSpeciesOut() {
        val r = rules(kanto).apply(spawns)
        assertEquals(setOf("ledyba", "mothim"), r.gone)
        assertEquals(setOf("pidgey"), r.spawns.keys)
    }

    @Test
    fun notSureMeansNothingIsCalledMissing() {
        val r = rules(kanto).apply(spawns, sure = false)
        assertTrue(r.gone.isEmpty())
        assertEquals(spawns.getValue("ledyba"), r.spawns["ledyba"])
    }

    @Test
    fun placesAloneNeverRuleSpeciesOut() {
        val r = rules(WorldFacts(places = mapOf("some:place" to WorldFacts.Place("Place", "kanto")))).apply(spawns)
        assertTrue(r.gone.isEmpty())
        assertEquals(spawns.keys, r.spawns.keys)
        assertNull(r.spawns.getValue("mothim").single().where)
    }

    @Test
    fun listedOnlyKeepsJustTerrainsOwnSpawnsInItsRegion() {
        val facts = WorldFacts(
            dims = mapOf("minecraft:overworld" to setOf("cobbleterrain:kanto/safari", "minecraft:plains")),
            places = mapOf("cobbleterrain:kanto/safari" to WorldFacts.Place("Safari Zone", "kanto")),
            only = mapOf("kanto" to setOf("scyther")),
        )
        val r = rules(facts).apply(mapOf(
            "scyther" to listOf(
                spawn("scyther", "cobbleterrain:kanto/safari"),
                spawn("scyther", "cobbleterrain:kanto/safari", "cobbleterrain/kanto/safari/scyther"),
                spawn("scyther", "cobbleterrain:kanto/safari", "ctbuilds/safari/scyther"),
                spawn("scyther", "minecraft:plains"),
            ),
        ))
        val kept = r.spawns.getValue("scyther")
        assertEquals(listOf("cobbleterrain/kanto/safari/scyther", "ctbuilds/safari/scyther", "scyther-1"), kept.map { it.id })
        // outside the places it still spawns like anywhere else
        assertTrue(kept.last().where!!.places.isEmpty())
    }

    @Test
    fun swarmsAreOutSomeDays() {
        val group = List(12) { "m$it" } + "yanma"
        fun facts(group: List<String>) = WorldFacts(
            dims = mapOf("minecraft:overworld" to setOf("cobbleterrain:johto/fields")),
            places = mapOf("cobbleterrain:johto/fields" to WorldFacts.Place(
                "Fields", "johto", listed = listOf(WorldFacts.Listed("yanma", 10.0, swarm = "swarm")),
            )),
            swarms = mapOf("johto" to mapOf("swarm" to group.sorted())),
        )
        val hit = rules(facts(group)).apply(mapOf("yanma" to listOf(spawn("yanma", "cobbleterrain:johto/fields"))))
            .spawns.getValue("yanma").single().where!!.places.single()
        val swarm = hit.swarm!!
        val days = (0L until 120L).filter { swarm.outOn(it) }
        assertTrue(days.isNotEmpty() && days.size < 120)
        // a sixth of the group, rounded up, every day
        for (d in 0L until 30L) assertEquals(3, group.count { Swarm("swarm", group.sorted(), it).outOn(d) })

        val alone = rules(facts(listOf("yanma"))).apply(mapOf("yanma" to listOf(spawn("yanma", "cobbleterrain:johto/fields"))))
        assertNull(alone.spawns.getValue("yanma").single().where!!.places.single().swarm)
    }

    private val route = "cobbleterrain:kanto/route"

    private fun open(mode: String = "open", champion: Boolean = true) = WorldFacts(
        regions = listOf(WorldFacts.Region("kanto", "kanto", listOf("cobbleregions:kanto"), own = setOf("pidgey"), champion = champion)),
        dims = mapOf("cobbleregions:kanto" to setOf("minecraft:plains", route), "minecraft:the_nether" to setOf("minecraft:plains")),
        places = mapOf(route to WorldFacts.Place("Route", "kanto")),
        mode = mode,
        mix = mapOf("kanto" to mapOf(route to mapOf("common" to 0.2), "minecraft:plains" to mapOf("common" to 0.5))),
        legends = setOf("mewtwo"),
    )

    private fun SpawnRules.Result.region(species: String, id: String) = spawns.getValue(species).single().where!!.regions.single { it.id == id }

    @Test
    fun openModeMarksOtherRegionsSpeciesWithTheirOdds() {
        fun both(species: String) = listOf(spawn(species, route).copy(biomes = listOf(route, "minecraft:plains")))
        val r = rules(open()).apply(mapOf("pidgey" to both("pidgey"), "ledyba" to both("ledyba")))

        val own = r.region("pidgey", "kanto")
        assertTrue(!own.foreign && own.otherMix == null && own.places.single().mix == null)

        val foreign = r.region("ledyba", "kanto")
        assertTrue(foreign.foreign)
        assertEquals(0.2, foreign.places.single().mix)
        assertEquals(0.5, foreign.otherMix)
        // the nether isn't a region, nothing to mix against there
        assertTrue(!r.region("ledyba", "minecraft:the_nether").foreign)
    }

    @Test
    fun openModeLegendariesWaitForTheChampion() {
        val spawns = mapOf("mewtwo" to listOf(spawn("mewtwo", route)), "ledyba" to listOf(spawn("ledyba", route)))
        val r = rules(open()).apply(spawns)
        assertEquals("kanto", r.region("mewtwo", "kanto").beat)
        assertNull(r.region("ledyba", "kanto").beat)
        assertEquals("", rules(open(champion = false)).apply(spawns).region("mewtwo", "kanto").beat)

        val regional = rules(open(mode = "regional")).apply(spawns).region("mewtwo", "kanto")
        assertTrue(regional.beat == null && !regional.foreign && regional.places.single().mix == null)
    }

    private fun gated(tier: Int?, listed: List<WorldFacts.Listed> = emptyList()) = WorldFacts(
        dims = mapOf("minecraft:overworld" to setOf(route)),
        places = mapOf(route to WorldFacts.Place("Route", "kanto", tier = tier, listed = listed)),
        gate = mapOf("dragonite" to 55, "mewtwo" to 55),
        legends = setOf("mewtwo"),
        tiers = mapOf("kanto" to listOf(
            WorldFacts.Tier(1, 10, 0), WorldFacts.Tier(7, 52, 6), WorldFacts.Tier(8, 60, 7), WorldFacts.Tier(9, 72, 8),
        )),
    )

    @Test
    fun strongSpeciesWaitForTheirTier() {
        fun hit(facts: WorldFacts, species: String = "dragonite") =
            rules(facts).apply(mapOf(species to listOf(spawn(species, route)))).spawns[species]?.single()?.where?.places?.singleOrNull()

        assertNull(hit(gated(7)))
        assertTrue(hit(gated(8))!!.let { !it.late && it.badges == null })
        val far = hit(gated(null))!!
        assertTrue(far.late)
        assertEquals(7, far.badges)

        // listed there without a min_tier the place wants it early, only the legendary sort still waits
        assertTrue(hit(gated(1, listOf(WorldFacts.Listed("dragonite", 1.0)))) != null)
        assertNull(hit(gated(1, listOf(WorldFacts.Listed("mewtwo", 1.0))), "mewtwo"))
        // a listed min_tier wins over the gate
        assertTrue(hit(gated(7, listOf(WorldFacts.Listed("dragonite", 1.0, minTier = 6)))) != null)
    }

    @Test
    fun startersOnlyWhereTheyFit() {
        val volcano = "cobbleterrain:kanto/volcano"
        val facts = WorldFacts(
            dims = mapOf("minecraft:overworld" to setOf(route, volcano)),
            places = mapOf(route to WorldFacts.Place("Route", "kanto"), volcano to WorldFacts.Place("Volcano", "kanto")),
            starters = mapOf("charmander" to "fire", "squirtle" to "water"),
            fits = mapOf(volcano to setOf("fire"), route to emptySet()),
            starterMult = 0.25,
        )
        val r = rules(facts).apply(mapOf(
            "charmander" to listOf(spawn("charmander", route).copy(biomes = listOf(route, volcano))),
            "squirtle" to listOf(spawn("squirtle", route), spawn("squirtle", route, context = "surface")),
            "bulbasaur" to listOf(spawn("bulbasaur", route)),
        ))
        val fire = r.spawns.getValue("charmander").single().where!!.places.single()
        assertEquals("Volcano", fire.name)
        assertEquals(0.25, fire.cut)
        // on land the route doesn't suit water, out on the water anything does
        assertEquals(listOf("surface"), r.spawns.getValue("squirtle").map { it.context })
        assertNull(r.spawns.getValue("bulbasaur").single().where!!.places.single().cut)

        val ours = rules(facts).apply(mapOf("charmander" to listOf(spawn("charmander", route, "cobbleterrain/kanto/route/charmander"))))
        assertNull(ours.spawns.getValue("charmander").single().where!!.places.single().cut)
    }

    @Test
    fun theNewFactsSurviveTheTripAndOldOnesStillRead() {
        val facts = WorldFacts(
            regions = listOf(WorldFacts.Region("kanto", "Kanto", listOf("a:b"), own = setOf("pidgey"), champion = false)),
            mode = "open",
            mix = mapOf("kanto" to mapOf(route to mapOf("ultra-rare" to 0.125))),
            legends = setOf("mewtwo"),
            gate = mapOf("dragonite" to 55),
            tiers = mapOf("kanto" to listOf(WorldFacts.Tier(2, 18, 1))),
            starters = mapOf("charmander" to "fire"),
            fits = mapOf(route to setOf("fire", "grass")),
            starterMult = 0.5,
        )
        val back = WorldFacts.fromJson(JsonParser.parseString(facts.toJson().toString()).asJsonObject)!!
        assertEquals(setOf("pidgey"), back.regions.single().own)
        assertEquals(false, back.regions.single().champion)
        assertEquals("open", back.mode)
        assertEquals(0.125, back.mix["kanto"]!![route]!!["ultra-rare"])
        assertEquals(setOf("mewtwo"), back.legends)
        assertEquals(mapOf("dragonite" to 55), back.gate)
        assertEquals(listOf(Triple(2, 18, 1)), back.tiers["kanto"]!!.map { Triple(it.tier, it.top, it.badges) })
        assertEquals(mapOf("charmander" to "fire"), back.starters)
        assertEquals(setOf("fire", "grass"), back.fits[route])
        assertEquals(0.5, back.starterMult)

        // what a 2.33.8 server sends
        val old = WorldFacts.fromJson(JsonParser.parseString("""{"regions":[{"id":"kanto","name":"Kanto","dims":["a:b"]}]}""").asJsonObject)!!
        assertNull(old.mode)
        assertNull(old.regions.single().own)
        assertTrue(old.regions.single().champion && old.gate.isEmpty() && old.starters.isEmpty())
    }
}
