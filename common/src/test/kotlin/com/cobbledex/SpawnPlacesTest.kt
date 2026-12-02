package com.cobbledex

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `tr()` hands back the key in tests, so a lang lookup counts as missing and names fall back to title case. */
class SpawnPlacesTest {

    private class FakeLookup(
        private val tags: Map<String, List<String>> = emptyMap(),
        private val mods: Map<String, String> = mapOf("minecraft" to "Minecraft", "terralith" to "Terralith"),
    ) : SpawnPlaces.Lookup {
        override fun tagMembers(tag: String) = tags[tag]
        override fun modName(namespace: String) = mods[namespace]
    }

    private val ct = FakeLookup(
        tags = mapOf(
            "#ct:place/kanto/power_plant" to listOf("ct:kanto/power_plant", "ct:kanto/power_plant/lake"),
            "#ct:place/johto/ruins" to listOf("ct:johto/ruins"),
            "#ct:region/kanto" to (1..12).map { "ct:kanto/spot_$it" },
            "#ct:type/water" to (1..12).map { "ct:kanto/sea_$it" } + (1..3).map { "ct:johto/sea_$it" },
            "#cobblemon:is_forest" to listOf("minecraft:forest", "ct:kanto/viridian_forest"),
        ),
    )

    private fun spawn(
        biomes: List<String> = emptyList(), bucket: String = "common", weight: Float = 10f,
        level: String = "5-10", time: String? = null, id: String = "s",
    ) = SpawnInfo(
        id = id, pokemon = "pikachu", formAspects = "", bucket = bucket, weight = weight, levelRange = level,
        context = "grounded", biomes = biomes, timeRange = time, weather = SpawnWeather(),
        dimensions = emptyList(), structures = emptyList(), canSeeSky = null, minLight = null, maxLight = null,
        minSkyLight = null, maxSkyLight = null, minY = null, maxY = null, neededNearbyBlocks = emptyList(),
        neededBaseBlocks = emptyList(), moonPhase = null, presets = emptyList(), fluid = null,
        anticondition = null, weightMultipliers = emptyList(), minLureLevel = null,
    )

    @Test fun foldersBecomeRegions() {
        val p = SpawnPlaces.placesFor("ct:kanto/power_plant", ct).single()
        assertEquals("Kanto", p.region)
        assertEquals("Power Plant", p.name)
        assertEquals(SpawnPlaces.Kind.REGION, p.kind)
    }

    @Test fun plainBiomesGoUnderTheirMod() {
        assertEquals("Terralith", SpawnPlaces.placesFor("terralith:yellowstone", ct).single().region)
        assertEquals("Minecraft", SpawnPlaces.placesFor("minecraft:plains", ct).single().region)
        assertEquals("Someaddon", SpawnPlaces.placesFor("someaddon:bog", ct).single().region)
    }

    @Test fun placeTagsOpenUpAndFoldSubAreasIn() {
        val p = SpawnPlaces.placesFor("#ct:place/kanto/power_plant", ct).single()
        assertEquals("Kanto", p.region)
        assertEquals("Power Plant", p.name)
        assertEquals("#ct:place/kanto/power_plant", p.source)
        assertEquals(listOf("ct:kanto/power_plant", "ct:kanto/power_plant/lake"), p.biomes)
    }

    @Test fun climateTagsStayBiomeTypes() {
        // can't read the tag at all
        val unread = SpawnPlaces.placesFor("#cobblemon:is_jungle", ct).single()
        assertEquals(SpawnPlaces.Kind.TYPE, unread.kind)
        assertEquals("cobbledex-rei-emi-jei.spawn.where.biome_types", unread.region)
        // mixes plain and foldered biomes
        assertEquals(SpawnPlaces.Kind.TYPE, SpawnPlaces.placesFor("#cobblemon:is_forest", ct).single().kind)
        // many places across regions
        val water = SpawnPlaces.placesFor("#ct:type/water", ct).single()
        assertEquals(SpawnPlaces.Kind.TYPE, water.kind)
        assertEquals("Water", water.name)
    }

    @Test fun aWholeRegionTagIsOneRow() {
        val p = SpawnPlaces.placesFor("#ct:region/kanto", ct).single()
        assertEquals("Kanto", p.region)
        assertEquals("cobbledex-rei-emi-jei.spawn.where.all_of", p.name)
        assertEquals(12, p.biomes.size)
    }

    @Test fun dimensionsAndNothingGetTheirOwnHeading() {
        assertEquals(SpawnPlaces.Kind.DIMENSION, SpawnPlaces.placesFor(spawn(listOf("#minecraft:is_nether")), ct).single().kind)
        val anywhere = SpawnPlaces.placesFor(spawn(), ct).single()
        assertEquals(SpawnPlaces.Kind.DIMENSION, anywhere.kind)
        assertEquals("cobbledex-rei-emi-jei.spawn.anywhere", anywhere.name)
        // the overworld tag is just a filter once real places are listed
        val withPlace = SpawnPlaces.placesFor(spawn(listOf("#cobblemon:is_overworld", "ct:johto/ruins")), ct)
        assertEquals(listOf("Ruins"), withPlace.map { it.name })
    }

    @Test fun sectionsGroupByRegionBestOddsFirst() {
        val ways = SpawnWays.sorted(listOf(
            spawn(listOf("#ct:place/kanto/power_plant", "#ct:place/johto/ruins"), bucket = "rare", weight = 1f, level = "30-40", id = "a"),
            spawn(listOf("#ct:place/johto/ruins"), bucket = "common", weight = 5f, level = "10-15", time = "night", id = "b"),
        ))
        val sections = SpawnPlaces.sections(ways, emptyList(), null, ct)
        assertEquals(listOf("Johto", "Kanto"), sections.map { it.heading })
        val ruins = sections[0].rows.single()
        assertEquals("common", ruins.bucket)
        assertEquals("10-40", ruins.levels)
        assertEquals(listOf(1, 2), ruins.ways)
        // only one of the two ways is at night, so the row doesn't claim it
        assertTrue(ruins.hints.isEmpty())
        val plant = sections[1].rows.single()
        assertEquals("rare", plant.bucket)
        assertEquals(listOf(2), plant.ways)
    }

    @Test fun hintsArePlainWords() {
        val hints = SpawnPlaces.hintsFor(spawn(time = "night").copy(weather = SpawnWeather(isRaining = true), context = "fishing"))
        assertEquals(listOf(
            "cobbledex-rei-emi-jei.spawn.hint.night",
            "cobbledex-rei-emi-jei.spawn.hint.rain",
            "cobbledex-rei-emi-jei.spawn.hint.fishing",
        ), hints)
    }

    @Test fun specialsWithAKindGetRows() {
        val gift = ObtainmentInfo(pokemon = "pikachu", method = "gift", description = "From a scientist", kind = "gift",
            biome = "ct:kanto/power_plant", level = "5")
        val plain = ObtainmentInfo(pokemon = "pikachu", method = "altar", description = "Altar")
        val ways = SpawnWays.sorted(listOf(spawn(listOf("#ct:place/johto/ruins"))))
        val sections = SpawnPlaces.sections(ways, listOf(gift, plain), specialWay = 2, lookup = ct)
        val rows = sections.flatMap { it.rows }
        assertEquals(2, rows.size)
        val giftRow = rows.single { it.special != null }
        assertEquals("gift", giftRow.special)
        assertEquals("Kanto", giftRow.place.region)
        assertEquals(listOf(2), giftRow.ways)
        assertEquals("5", giftRow.levels)
        // a sure thing sorts ahead of random spawns
        assertEquals("Kanto", sections.first().heading)
    }

    @Test fun specialWithoutAPlaceGoesUnderOtherWays() {
        val trade = ObtainmentInfo(pokemon = "pikachu", method = "trade", description = "Trade a Raichu", kind = "trade")
        val p = SpawnPlaces.placesFor(trade, ct).single()
        assertEquals("cobbledex-rei-emi-jei.spawn.where.other", p.region)
        assertEquals("Trade a Raichu", p.name)
    }

    @Test fun longListsPageWithTheHeadingRepeated() {
        val biomes = (1..30).map { "ct:kanto/spot_$it" }
        val sections = SpawnPlaces.sections(SpawnWays.sorted(listOf(spawn(biomes))), emptyList(), null, ct)
        val pages = SpawnPlaces.paginate(sections, maxLines = 12) { 1 }
        assertEquals(3, pages.size)
        assertTrue(pages.all { page -> page.first().heading == "Kanto" })
        assertEquals(30, pages.sumOf { page -> page.sumOf { it.rows.size } })
        assertTrue(pages.all { page -> page.sumOf { it.rows.size + 1 } <= 12 })
    }

    @Test fun levelsMerge() {
        assertEquals("5-20", SpawnPlaces.mergeLevels(listOf("5-10", "12-20")))
        assertEquals("7", SpawnPlaces.mergeLevels(listOf("7")))
        assertEquals("weird", SpawnPlaces.mergeLevels(listOf("weird", "1-2")))
        assertNull(SpawnPlaces.mergeLevels(emptyList()))
    }

    @Test fun searchTermsSkipModNamesAndAnywhere() {
        val ways = SpawnWays.sorted(listOf(
            spawn(listOf("#ct:place/kanto/power_plant", "minecraft:plains", "#cobblemon:is_jungle"), id = "a"),
            spawn(listOf("#minecraft:is_nether"), bucket = "rare", id = "b"),
        ))
        val terms = SpawnPlaces.searchTerms(SpawnPlaces.sections(ways, emptyList(), null, ct))
        assertTrue("Kanto" in terms)
        assertTrue("Power Plant" in terms)
        assertTrue("Plains" in terms)
        assertTrue("Jungle" in terms)
        assertTrue("Cobbledex-rei-emi-jei.spawn.dim.nether" in terms)
        assertTrue("Minecraft" !in terms)
        assertTrue("cobbledex-rei-emi-jei.spawn.anywhere" !in terms)
        assertTrue(terms.indexOf("Kanto") < terms.indexOf("Power Plant"))
    }

    @Test fun regionWorldsUseTheirOwnPlacesAndLevels() {
        val where = SpawnWhere(listOf(
            RegionWhere("r1", "Northland", listOf(PlaceHit("Old Mill", 12..18, often = true), PlaceHit("Deep Cave", 30..34, spots = true)), other = true, otherLevels = 20..25),
        ))
        val s = spawn(listOf("#ct:place/kanto/power_plant")).copy(where = where, levelRange = "12-34")
        val rows = SpawnPlaces.sections(SpawnWays.sorted(listOf(s)), emptyList(), null, ct).single().rows
        assertEquals(listOf("Old Mill", "Deep Cave", "cobbledex-rei-emi-jei.spawn.where.outer"), rows.map { it.place.name })
        assertTrue(rows.all { it.place.region == "Northland" })
        assertEquals("12-18", rows[0].levels)
        assertTrue(rows[0].best, "much more common there gets the star")
        assertTrue("cobbledex-rei-emi-jei.spawn.where.spots" in rows[1].hints)
        assertEquals("20-25", rows[2].levels)
    }
}
