package com.cobbledex.server

import com.cobbledex.sync.SourceFile
import kotlin.test.Test
import kotlin.test.assertEquals

class WorldFactsCollectorTest {

    private fun species(name: String, labels: String) =
        SourceFile("species", "cobblemon:species/generation1/$name.json", "cobblemon", """{"name":"$name","labels":[$labels],"nationalPokedexNumber":1}""")

    @Test
    fun legendsComeFromTheLabels() {
        val files = listOf(
            species("Mewtwo", "\"legendary\", \"gen1\""),
            species("Nihilego", "\"ultra_beast\""),
            species("Pidgey", "\"gen1\""),
            species("Mr. Mime", ""),
            SourceFile("spawn_pool_world", "x:spawn_pool_world/legendary.json", "p", """{"labels":["legendary"]}"""),
        )
        assertEquals(setOf("mewtwo", "nihilego"), WorldFactsCollector.legends(files))
    }
}
