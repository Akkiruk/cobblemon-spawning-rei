package com.cobbledex

import com.cobbledex.sync.WorldFacts
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.InputStreamReader
import java.nio.file.Files
import java.nio.file.Path

object ObtainmentDataLoader {

    private const val DATA_PATH = "special_obtainment"

    private val modLoadedCache = mutableMapOf<String, Boolean>()

    private fun isModLoaded(modId: String): Boolean {
        modLoadedCache[modId]?.let { return it }
        val loaded = checkModPresence(modId)
        modLoadedCache[modId] = loaded
        return loaded
    }

    private fun checkModPresence(modId: String): Boolean {
        try {
            val fabricLoader = Class.forName("net.fabricmc.loader.api.FabricLoader")
            val instance = fabricLoader.getMethod("getInstance").invoke(null)
            Reflect.call<Boolean>(instance, "isModLoaded", modId)?.let { return it }
        } catch (_: ClassNotFoundException) {}
        catch (_: Exception) {}

        try {
            val modList = Class.forName("net.neoforged.fml.ModList")
            val list = modList.getMethod("get").invoke(null)
            Reflect.call<Boolean>(list, "isLoaded", modId)?.let { return it }
        } catch (_: ClassNotFoundException) {}
        catch (_: Exception) {}

        return false
    }

    fun loadFromAllSources(roots: List<SpawnDataLoader.ModRoot>): Map<String, List<ObtainmentInfo>> {
        val result = mutableMapOf<String, MutableList<ObtainmentInfo>>()
        var totalEntries = 0
        // With a companion server, its files replace this client's datapacks, same as spawn data.
        val fromServer = ServerDataView.mirrors(DATA_PATH)
        val modRoots = roots.filter { ServerDataView.modAllowed(it.id) }.map { it.path }

        for (root in modRoots) {
            try {
                val dataDir = root.resolve("data")
                if (!Files.exists(dataDir) || !Files.isDirectory(dataDir)) continue

                Files.list(dataDir).use { namespaces ->
                    namespaces.filter { Files.isDirectory(it) }.forEach { namespace ->
                        val obtainDir = namespace.resolve(DATA_PATH)
                        if (Files.exists(obtainDir) && Files.isDirectory(obtainDir)) {
                            Files.walk(obtainDir, 10).use { files ->
                                files.filter { it.toString().endsWith(".json") }.forEach { file ->
                                    totalEntries += parseObtainmentFile(file, result, "mod")
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                DebugLog.once("obtainment-root-$root") { "Obtainment scan failed: ${e.message}" }
            }
        }

        if (fromServer) {
            for (json in ServerDataView.files(DATA_PATH).values) totalEntries += parseJson(json, result, "server")
        } else {
            val datapacksDir = try {
                com.cobbledex.platform.PlatformHelper.getGameDir().resolve("datapacks")
            } catch (_: Exception) { null }

            if (datapacksDir != null && Files.exists(datapacksDir) && Files.isDirectory(datapacksDir)) {
                totalEntries += scanDatapacksDir(datapacksDir, result)
            }
        }

        // Merge bundled defaults only if LumyMon is actually installed
        if (isModLoaded("lumymon")) {
            val bundled = loadBundledDefaults()
            for ((species, infos) in bundled) {
                if (!result.containsKey(species)) {
                    result[species] = infos.toMutableList()
                    totalEntries += infos.size
                }
            }
        }

        if (totalEntries > 0) {
            DebugLog.info("Loaded $totalEntries special obtainment entries for ${result.size} species")
        }
        return result
    }

    /** What the world's own places hand out, see [WorldFacts.finds]. An item counts when it leads to a Pokémon. */
    fun fromPlaces(
        facts: WorldFacts,
        known: Map<String, List<ObtainmentInfo>>,
        fossils: Map<String, List<FossilCombo>>,
    ): Map<String, List<ObtainmentInfo>> {
        val out = mutableMapOf<String, MutableList<ObtainmentInfo>>()
        fun add(species: String, method: String, key: String, vararg args: String, items: List<String> = emptyList()) {
            out.getOrPut(species) { mutableListOf() }.add(
                ObtainmentInfo(
                    pokemon = species, method = method, description = "", descriptionKey = "cobbledex-rei-emi-jei.obtainment.$key",
                    descriptionArgs = args.toList(), items = items, source = "world",
                )
            )
        }
        for (find in facts.finds) {
            val region = facts.regionName(find.region)
            when (find.kind) {
                "puzzle" -> add(find.what, "puzzle", "find.puzzle", find.place, region, "${find.level ?: 1}")
                "spot" -> add(find.what, "spot", "find.spot", find.place, region)
                "item" -> {
                    val from = fossils.filterValues { combos -> combos.any { find.what in it.fossilItems } }.keys +
                        known.filterValues { infos -> infos.any { find.what in it.items } }.keys
                    for (species in from) add(species, "puzzle", "find.item", find.place, region, items = listOf(find.what))
                }
            }
        }
        return out
    }

    private fun scanDatapacksDir(datapacksDir: Path, result: MutableMap<String, MutableList<ObtainmentInfo>>): Int {
        var count = 0
        Files.list(datapacksDir).use { packs ->
            packs.filter { Files.isDirectory(it) }.forEach { pack ->
                val dataDir = pack.resolve("data")
                if (Files.exists(dataDir)) {
                    Files.list(dataDir).use { namespaces ->
                        namespaces.filter { Files.isDirectory(it) }.forEach { namespace ->
                            val obtainDir = namespace.resolve(DATA_PATH)
                            if (Files.exists(obtainDir) && Files.isDirectory(obtainDir)) {
                                Files.walk(obtainDir, 10).use { files ->
                                    files.filter { it.toString().endsWith(".json") }.forEach { file ->
                                        count += parseObtainmentFile(file, result, "datapack")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return count
    }

    private fun parseObtainmentFile(file: Path, result: MutableMap<String, MutableList<ObtainmentInfo>>, source: String): Int = try {
        val json = Files.newInputStream(file).use { stream ->
            InputStreamReader(stream).use { JsonParser.parseReader(it) }
        }
        parseJson(json, result, source)
    } catch (e: Exception) {
        DebugLog.once("obtainment-parse-${file.fileName}") { "Failed to parse obtainment file: ${e.message}" }
        0
    }

    /** A file is one entry, an array of entries, or an object with an `entries` array. */
    internal fun parseJson(json: JsonElement, result: MutableMap<String, MutableList<ObtainmentInfo>>, source: String): Int {
        val elements = when {
            json.isJsonArray -> json.asJsonArray.toList()
            json.isJsonObject && json.asJsonObject.has("entries") -> json.asJsonObject.getAsJsonArray("entries").toList()
            json.isJsonObject -> listOf(json)
            else -> emptyList()
        }
        var count = 0
        for (element in elements) {
            if (!element.isJsonObject) continue
            val info = parseEntry(element.asJsonObject, source) ?: continue
            result.getOrPut(info.pokemon) { mutableListOf() }.add(info)
            count++
        }
        return count
    }

    internal fun parseEntry(obj: JsonObject, source: String): ObtainmentInfo? {
        val pokemon = obj.get("pokemon")?.asString?.lowercase() ?: return null
        val kind = obj.get("kind")?.asString?.lowercase()?.takeIf { it in KINDS }
        // Entries with a kind may leave method out, it then reads the same as the kind.
        val method = obj.get("method")?.asString ?: kind ?: return null
        val level = obj.get("level")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.ifBlank { null }

        return ObtainmentInfo(
            pokemon = pokemon,
            formAspects = obj.get("form")?.asString ?: "",
            method = method,
            description = obj.get("description")?.asString ?: "",
            items = obj.getAsJsonArray("items")?.map { it.asString } ?: emptyList(),
            block = obj.get("block")?.asString,
            structure = obj.get("structure")?.asString,
            dimension = obj.get("dimension")?.asString,
            notes = obj.getAsJsonArray("notes")?.map { it.asString } ?: emptyList(),
            source = source,
            kind = kind,
            biome = obj.get("biome")?.asString,
            level = level,
        )
    }

    private val KINDS = setOf("gift", "trade", "event", "static")

    private fun loadBundledDefaults(): Map<String, List<ObtainmentInfo>> {
        val result = mutableMapOf<String, MutableList<ObtainmentInfo>>()
        for (entry in buildBundledObtainment()) {
            result.getOrPut(entry.pokemon) { mutableListOf() }.add(entry)
        }
        return result
    }

    @Suppress("LongMethod")
    private fun buildBundledObtainment(): List<ObtainmentInfo> = listOf(
            altar("articuno", "lumymon:glacier_feather", "lumymon:articuno_altar",
                "cobbledex-rei-emi-jei.bundled.articuno"),
            altar("zapdos", "lumymon:thunder_feather", "lumymon:zapdos_altar",
                "cobbledex-rei-emi-jei.bundled.zapdos"),
            altar("moltres", "lumymon:ember_feather", "lumymon:moltres_altar",
                "cobbledex-rei-emi-jei.bundled.moltres"),

            altar("lugia", "lumymon:silver_wing", "lumymon:lugia_altar",
                "cobbledex-rei-emi-jei.bundled.lugia"),
            altar("hooh", "lumymon:rainbow_wing", "lumymon:hooh_altar",
                "cobbledex-rei-emi-jei.bundled.hooh"),

            shrine("celebi", "lumymon:gs_ball", "lumymon:ilex_shrine",
                "cobbledex-rei-emi-jei.bundled.celebi"),
            shrine("mew", "lumymon:melodic_tape_vol_1", "lumymon:mew_shrine",
                "cobbledex-rei-emi-jei.bundled.mew"),
            shrine("jirachi", "lumymon:meteorite_crystal", "lumymon:jirachi_shrine",
                "cobbledex-rei-emi-jei.bundled.jirachi"),

            altar("regirock", "lumymon:pebble_relic", "lumymon:regirock_altar",
                "cobbledex-rei-emi-jei.bundled.regirock"),
            altar("regice", "lumymon:cryo_relic", "lumymon:regice_altar",
                "cobbledex-rei-emi-jei.bundled.regice"),
            altar("registeel", "lumymon:metal_relic", "lumymon:registeel_altar",
                "cobbledex-rei-emi-jei.bundled.registeel"),

            altar("regieleki", "lumymon:metal_relic", "lumymon:regieleki_altar",
                "cobbledex-rei-emi-jei.bundled.regieleki",
                noteKeys = listOf("cobbledex-rei-emi-jei.bundled.note.regi_nearby")),
            altar("regidrago", "lumymon:metal_relic", "lumymon:regidrago_altar",
                "cobbledex-rei-emi-jei.bundled.regidrago",
                noteKeys = listOf("cobbledex-rei-emi-jei.bundled.note.regi_nearby")),

            altar("latias", "lumymon:ruby_dew", "lumymon:latias_altar",
                "cobbledex-rei-emi-jei.bundled.latias"),
            altar("latios", "lumymon:sapphire_dew", "lumymon:latios_altar",
                "cobbledex-rei-emi-jei.bundled.latios"),

            altar("kyogre", "lumymon:ocean_core", "lumymon:kyogre_altar",
                "cobbledex-rei-emi-jei.bundled.kyogre"),
            altar("groudon", "lumymon:earth_core", "lumymon:groudon_altar",
                "cobbledex-rei-emi-jei.bundled.groudon"),
            altar("rayquaza", "lumymon:sky_core", "lumymon:rayquaza_altar",
                "cobbledex-rei-emi-jei.bundled.rayquaza"),

            shrine("deoxys", "lumymon:meteorite_crystal", "lumymon:deoxys_shrine",
                "cobbledex-rei-emi-jei.bundled.deoxys"),

            altar("calyrex", "lumymon:calyrex_crown", "lumymon:calyrex_statue",
                "cobbledex-rei-emi-jei.bundled.calyrex"),
            altar("glastrier", "lumymon:iceroot_carrot", "lumymon:summon_trigger",
                "cobbledex-rei-emi-jei.bundled.glastrier",
                noteKeys = listOf("cobbledex-rei-emi-jei.bundled.note.calyrex_nearby")),
            altar("spectrier", "lumymon:shaderoot_carrot", "lumymon:summon_trigger",
                "cobbledex-rei-emi-jei.bundled.spectrier",
                noteKeys = listOf("cobbledex-rei-emi-jei.bundled.note.calyrex_nearby")),

            resurrection("mewtwo", "lumymon:ancient_dna", "cobblemon:resurrection_machine",
                "cobbledex-rei-emi-jei.bundled.mewtwo"),
            resurrection("typenull", "lumymon:fossilized_helmet", "cobblemon:resurrection_machine",
                "cobbledex-rei-emi-jei.bundled.type_null"),

            transformation("lugia", "lumymon:shadow_soul_stone", null,
                "cobbledex-rei-emi-jei.bundled.lugia_shadow",
                form = "shadow",
                noteKeys = listOf("cobbledex-rei-emi-jei.bundled.note.shadow_transform"))
    )

    private fun altar(pokemon: String, item: String, block: String, descriptionKey: String,
                      noteKeys: List<String> = emptyList()) =
        ObtainmentInfo(
            pokemon = pokemon,
            method = "altar",
            description = "",
            descriptionKey = descriptionKey,
            items = listOf(item),
            block = block,
            noteKeys = noteKeys,
            source = "bundled"
        )

    private fun shrine(pokemon: String, item: String, block: String, descriptionKey: String,
                       noteKeys: List<String> = emptyList()) =
        ObtainmentInfo(
            pokemon = pokemon,
            method = "shrine",
            description = "",
            descriptionKey = descriptionKey,
            items = listOf(item),
            block = block,
            noteKeys = noteKeys,
            source = "bundled"
        )

    private fun resurrection(pokemon: String, item: String, block: String?, descriptionKey: String,
                             noteKeys: List<String> = emptyList()) =
        ObtainmentInfo(
            pokemon = pokemon,
            method = "resurrection",
            description = "",
            descriptionKey = descriptionKey,
            items = listOf(item),
            block = block,
            noteKeys = noteKeys,
            source = "bundled"
        )

    private fun transformation(pokemon: String, item: String, block: String?, descriptionKey: String,
                               form: String = "", noteKeys: List<String> = emptyList()) =
        ObtainmentInfo(
            pokemon = pokemon,
            formAspects = form,
            method = "transformation",
            description = "",
            descriptionKey = descriptionKey,
            items = listOf(item),
            block = block,
            noteKeys = noteKeys,
            source = "bundled"
        )
}
