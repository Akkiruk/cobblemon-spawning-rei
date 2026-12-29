package com.cobbledex

import com.cobbledex.platform.PlatformHelper
import com.cobbledex.server.WorldFactsCollector
import com.cobbledex.sync.WorldFacts
import com.cobblemon.mod.common.api.pokemon.PokemonSpecies
import net.minecraft.client.Minecraft
import net.minecraft.core.Registry
import net.minecraft.core.registries.Registries
import net.minecraft.resources.ResourceLocation
import net.minecraft.tags.TagKey
import net.minecraft.world.level.biome.Biome
import java.util.function.Supplier

/** Which [WorldFacts] hold in the world this client is in, if any. */
object WorldView {
    @Volatile
    private var hosted: WorldFacts? = null

    @Volatile
    private var changed = false

    /** The server's word first. Without one, this client's own CobbleTerrain, if the world has its biomes. */
    fun facts(): WorldFacts? = ServerDataView.world() ?: hosted ?: JarDataCache.localTerrain()?.takeIf { terrain ->
        biomeRegistry()?.keySet().orEmpty().any { it.toString() in terrain.places }
    }

    fun rules(facts: WorldFacts, evolutions: Map<String, List<EvolutionInfo>>): SpawnRules? {
        val registry = biomeRegistry() ?: return null
        val tags = HashMap<String, Set<String>>()
        fun biomes(id: String) = if (id.startsWith("#")) tags.getOrPut(id) { tagged(registry, id) } else setOf(id)
        return SpawnRules(facts, ::biomes, SpawnRules.floors(evolutions))
    }

    private fun biomeRegistry(): Registry<Biome>? =
        Minecraft.getInstance().connection?.registryAccess()?.registry(Registries.BIOME)?.orElse(null)

    private fun tagged(registry: Registry<Biome>, id: String): Set<String> {
        val at = ResourceLocation.tryParse(id.removePrefix("#")) ?: return emptySet()
        val tag = registry.getTag(TagKey.create(Registries.BIOME, at)).orElse(null) ?: return emptySet()
        return tag.mapNotNullTo(HashSet()) { it.unwrapKey().map { key -> key.location().toString() }.orElse(null) }
    }

    fun consumeChange(): Boolean = changed.also { if (it) changed = false }

    /**
     * Hosting the world means nobody sends these, so ask our own server. Sampling the levels takes a few seconds.
     * Runs again after a `/reload` there.
     */
    fun onJoin() {
        val server = LocalDataSource.localServer() ?: return
        if (!WorldFactsCollector.wanted()) return
        Thread({
            try {
                val worlds = server.submit(Supplier { WorldFactsCollector.worlds(server) }).get() ?: return@Thread
                worlds.wild
                if (LocalDataSource.localServer() !== server) return@Thread
                // not on the server thread, it goes through every build and that's seconds
                val all = PokemonSpecies.implemented
                val species = all.associate { it.resourceIdentifier.path to it.nationalPokedexNumber }
                val legends = all.filter { s -> s.labels.any { it in WorldFactsCollector.LEGEND } }.mapTo(HashSet()) { it.resourceIdentifier.path }
                val facts = WorldFactsCollector.collect(server.resourceManager, worlds, PlatformHelper.getConfigDir(), species, legends)
                if (LocalDataSource.localServer() !== server) return@Thread
                hosted = facts
                changed = facts != null
            } catch (e: Exception) {
                DebugLog.warn("Could not read the regions' spawn rules: ${e.message}")
            }
        }, "CobbleDex-WorldFacts").apply { isDaemon = true; priority = Thread.NORM_PRIORITY }.start()
    }

    fun onLeave() {
        hosted = null
        changed = false
    }
}
