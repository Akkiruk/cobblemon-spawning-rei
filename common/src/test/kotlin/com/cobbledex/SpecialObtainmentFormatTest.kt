package com.cobbledex

import com.cobbledex.sync.OverlayDecoder
import com.cobbledex.sync.PayloadWriter
import com.cobbledex.sync.ServerOverlay
import com.cobbledex.sync.SourceFile
import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpecialObtainmentFormatTest {

    private fun parse(text: String): Map<String, List<ObtainmentInfo>> {
        val out = mutableMapOf<String, MutableList<ObtainmentInfo>>()
        ObtainmentDataLoader.parseJson(JsonParser.parseString(text), out, "datapack")
        return out
    }

    @Test fun oldEntriesStayObtainmentOnly() {
        val e = parse("""{"pokemon":"Mew","method":"altar","description":"Use the altar","structure":"x:shrine"}""")["mew"]!!.single()
        assertNull(e.kind)
        assertEquals("altar", e.method)
        assertEquals("x:shrine", e.structure)
    }

    @Test fun kindNeedsNoMethod() {
        val e = parse("""{"pokemon":"eevee","kind":"gift","biome":"#ct:place/kanto/celadon","level":5,"form":"","description":"From Bill"}""")["eevee"]!!.single()
        assertEquals("gift", e.kind)
        assertEquals("gift", e.method)
        assertEquals("#ct:place/kanto/celadon", e.biome)
        assertEquals("5", e.level)
    }

    @Test fun levelCanBeARange() {
        assertEquals("30-40", parse("""{"pokemon":"lapras","kind":"static","level":"30-40"}""")["lapras"]!!.single().level)
    }

    @Test fun anUnknownKindIsIgnoredAndStillNeedsAMethod() {
        assertTrue(parse("""{"pokemon":"a","kind":"weird"}""").isEmpty())
        assertNull(parse("""{"pokemon":"a","kind":"weird","method":"npc"}""")["a"]!!.single().kind)
    }

    @Test fun arraysAndEntriesBothWork() {
        assertEquals(2, parse("""[{"pokemon":"a","kind":"trade"},{"pokemon":"b","kind":"event"}]""").size)
        assertEquals(2, parse("""{"entries":[{"pokemon":"a","kind":"trade"},{"pokemon":"b","kind":"event"}]}""").size)
    }

    @Test fun aBareArrayFileSurvivesTheServerSync() {
        val files = listOf(SourceFile("special_obtainment", "ct:special_obtainment/gifts.json", "file/x",
            """[{"pokemon":"eevee","kind":"gift"},{"pokemon":"lapras","kind":"static"}]"""))
        val p = PayloadWriter.write(files, skip = { false })
        assertEquals(0, p.invalid)
        val overlay = OverlayDecoder.decode(p.compressed, p.hash)!!
        val json = overlay.categories["special_obtainment"]!!.values.single()
        val out = mutableMapOf<String, MutableList<ObtainmentInfo>>()
        assertEquals(2, ObtainmentDataLoader.parseJson(json, out, "server"))
    }

    @Test fun anOlderServerLeavesTheClientsOwnCopyAlone() {
        // what a server from before special_obtainment was mirrored sends
        ServerDataView.set(ServerOverlay(1L, mapOf("species" to emptyMap(), "spawn_pool_world" to emptyMap())))
        try {
            assertTrue(ServerDataView.mirrors("species"))
            assertFalse(ServerDataView.mirrors("special_obtainment"))
        } finally {
            ServerDataView.set(null)
        }
    }

    @Test fun aNewerServersEntriesReplaceTheClientsDatapacks() {
        val gift = JsonParser.parseString("""{"pokemon":"eevee","kind":"gift","biome":"ct:kanto/celadon"}""").asJsonObject
        ServerDataView.set(ServerOverlay(1L, mapOf("special_obtainment" to mapOf("ct:special_obtainment/a.json" to gift))))
        try {
            val loaded = ObtainmentDataLoader.loadFromAllSources(emptyList())
            assertEquals("gift", loaded["eevee"]!!.single().kind)
            assertEquals("server", loaded["eevee"]!!.single().source)
        } finally {
            ServerDataView.set(null)
        }
    }
}
