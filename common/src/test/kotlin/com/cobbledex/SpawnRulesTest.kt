package com.cobbledex

import com.cobbledex.sync.WorldFacts
import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpawnRulesTest {

    private fun spawn(species: String, biome: String) = JarDataCache.parseSpawnEntry(
        JsonParser.parseString(
            """{"id":"$species-1","pokemon":"$species","bucket":"common","level":"5-10","weight":1,"condition":{"biomes":["$biome"]}}"""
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
}
