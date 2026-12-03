package com.cobbledex

import com.cobbledex.sync.WorldFacts
import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpawnRulesTest {

    private fun spawn(species: String, biome: String, id: String = "$species-1") = JarDataCache.parseSpawnEntry(
        JsonParser.parseString(
            """{"id":"$id","pokemon":"$species","bucket":"common","level":"5-10","weight":1,"condition":{"biomes":["$biome"]}}"""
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
}
