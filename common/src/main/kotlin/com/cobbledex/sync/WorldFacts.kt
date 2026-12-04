package com.cobbledex.sync

import com.google.gson.JsonArray
import com.google.gson.JsonObject

/**
 * What a world with CobbleRegions and/or CobbleTerrain changes about spawning. Only the server knows most
 * of it, so a companion sends it along, and a hosted world collects it for itself.
 */
class WorldFacts(
    val regions: List<Region> = emptyList(),
    /** Dimension to the biomes that can generate in it; empty when nobody could say. */
    val dims: Map<String, Set<String>> = emptyMap(),
    /** Named places by biome id. */
    val places: Map<String, Place> = emptyMap(),
    val finds: List<Find> = emptyList(),
    val raids: Set<String> = emptySet(),
    /** Region to the species CobbleTerrain only lets spawn from the places listing them. */
    val only: Map<String, Set<String>> = emptyMap(),
    /** Region to its swarm groups, each with every species in it, sorted. */
    val swarms: Map<String, Map<String, List<String>>> = emptyMap(),
    /** CobbleRegions' spawn_mode, "open" or "regional". Null from a server too old to have one. */
    val mode: String? = null,
    /** Open mode: region, biome, bucket, to what another region's species get their weight multiplied by there. */
    val mix: Map<String, Map<String, Map<String, Double>>> = emptyMap(),
    /** Legendaries, mythicals, ultra beasts and paradox Pokémon. */
    val legends: Set<String> = emptySet(),
    /** CobbleTerrain's progress gate: species to the wild level it waits for. */
    val gate: Map<String, Int> = emptyMap(),
    val tiers: Map<String, List<Tier>> = emptyMap(),
    /** Starter lines to grass, fire or water, and which of those each place biome suits on land. */
    val starters: Map<String, String> = emptyMap(),
    val fits: Map<String, Set<String>> = emptyMap(),
    val starterMult: Double = 0.25,
) {
    /**
     * [roster] holds `species` and `species:alolan` keys; null lets everything spawn. [own] is the same for
     * the region's own species in open mode, when it has a list. [champion] false: no champion of its own.
     */
    class Region(
        val id: String,
        val name: String,
        val dims: List<String>,
        val roster: Set<String>? = null,
        val own: Set<String>? = null,
        val champion: Boolean = true,
    )

    /** [top] is the highest wild level in the tier. */
    class Tier(val tier: Int, val top: Int, val badges: Int)

    class Place(
        val name: String,
        val region: String,
        /** Wild levels here; null leaves a spawn's own range alone. */
        val levels: IntRange? = null,
        val tier: Int? = null,
        val sky: String? = null,
        val skyAlways: Boolean = false,
        val listed: List<Listed> = emptyList(),
    )

    /** A species its place makes more common. [species] is written like a spawn entry, "vulpix alolan". */
    class Listed(
        val species: String,
        val mult: Double,
        val context: String = "grounded",
        val weather: String? = null,
        val time: String? = null,
        val minTier: Int? = null,
        /** Only turns up on small hidden spots inside the place. */
        val spots: Boolean = false,
        /** Takes turns with the rest of its swarm group in the region. */
        val swarm: String? = null,
    )

    /** One Pokémon (or an item, a fossil say) waiting in a build. [kind] is puzzle, item or spot. */
    class Find(val kind: String, val what: String, val place: String, val region: String, val level: Int? = null)

    fun regionName(id: String): String =
        regions.firstOrNull { it.id == id }?.name ?: id.replaceFirstChar { it.uppercase() }

    fun toJson(): JsonObject = JsonObject().apply {
        add("regions", array(regions) { r ->
            JsonObject().apply {
                addProperty("id", r.id)
                addProperty("name", r.name)
                add("dims", strings(r.dims))
                r.roster?.let { add("roster", strings(it.sorted())) }
                r.own?.let { add("own", strings(it.sorted())) }
                if (!r.champion) addProperty("champion", false)
            }
        })
        add("dims", JsonObject().apply { dims.forEach { (dim, biomes) -> add(dim, strings(biomes.sorted())) } })
        add("places", JsonObject().apply {
            places.forEach { (biome, p) ->
                add(biome, JsonObject().apply {
                    addProperty("name", p.name)
                    addProperty("region", p.region)
                    p.levels?.let { add("levels", JsonArray().apply { add(it.first); add(it.last) }) }
                    p.tier?.let { addProperty("tier", it) }
                    p.sky?.let { addProperty("sky", it) }
                    if (p.skyAlways) addProperty("always", true)
                    if (p.listed.isNotEmpty()) add("listed", array(p.listed) { l ->
                        JsonObject().apply {
                            addProperty("species", l.species)
                            addProperty("mult", l.mult)
                            if (l.context != "grounded") addProperty("context", l.context)
                            l.weather?.let { addProperty("weather", it) }
                            l.time?.let { addProperty("time", it) }
                            l.minTier?.let { addProperty("tier", it) }
                            if (l.spots) addProperty("spots", true)
                            l.swarm?.let { addProperty("swarm", it) }
                        }
                    })
                })
            }
        })
        add("finds", array(finds) { f ->
            JsonObject().apply {
                addProperty("kind", f.kind)
                addProperty("what", f.what)
                addProperty("place", f.place)
                addProperty("region", f.region)
                f.level?.let { addProperty("level", it) }
            }
        })
        add("raids", strings(raids.sorted()))
        if (only.isNotEmpty()) add("only", JsonObject().apply { only.forEach { (region, s) -> add(region, strings(s.sorted())) } })
        if (swarms.isNotEmpty()) add("swarms", JsonObject().apply {
            swarms.forEach { (region, groups) -> add(region, JsonObject().apply { groups.forEach { (name, s) -> add(name, strings(s)) } }) }
        })
        mode?.let { addProperty("mode", it) }
        if (mix.isNotEmpty()) add("mix", JsonObject().apply {
            mix.forEach { (region, biomes) ->
                add(region, JsonObject().apply {
                    biomes.forEach { (biome, buckets) -> add(biome, JsonObject().apply { buckets.forEach { (b, x) -> addProperty(b, x) } }) }
                })
            }
        })
        if (legends.isNotEmpty()) add("legends", strings(legends.sorted()))
        if (gate.isNotEmpty()) add("gate", JsonObject().apply { gate.forEach { (s, level) -> addProperty(s, level) } })
        if (tiers.isNotEmpty()) add("tiers", JsonObject().apply {
            tiers.forEach { (region, list) ->
                add(region, JsonArray().apply { list.forEach { t -> add(JsonArray().apply { add(t.tier); add(t.top); add(t.badges) }) } })
            }
        })
        if (starters.isNotEmpty()) {
            add("starters", JsonObject().apply { starters.forEach { (s, e) -> addProperty(s, e) } })
            add("fits", JsonObject().apply { fits.forEach { (biome, e) -> add(biome, strings(e.sorted())) } })
            addProperty("starter_mult", starterMult)
        }
    }

    companion object {
        /** Null for anything that doesn't look right. It came off the network, so it gets to be wrong. */
        fun fromJson(o: JsonObject): WorldFacts? = try {
            WorldFacts(
                regions = o.objects("regions").map { r ->
                    Region(
                        r.text("id")!!, r.text("name")!!, r.texts("dims"),
                        if (r.has("roster")) r.texts("roster").toSet() else null,
                        if (r.has("own")) r.texts("own").toSet() else null,
                        r.get("champion")?.asBoolean ?: true,
                    )
                },
                dims = o.getAsJsonObject("dims")?.entrySet().orEmpty().associate { (k, v) -> k to v.asJsonArray.mapTo(HashSet()) { it.asString } },
                places = o.getAsJsonObject("places")?.entrySet().orEmpty().associate { (biome, v) -> biome to place(v.asJsonObject) },
                finds = o.objects("finds").map {
                    Find(it.text("kind")!!, it.text("what")!!, it.text("place")!!, it.text("region")!!, it.get("level")?.asInt)
                },
                raids = o.texts("raids").toSet(),
                // both missing from an older companion, which just means nothing is held back
                only = o.getAsJsonObject("only")?.entrySet().orEmpty().associate { (k, v) -> k to v.asJsonArray.mapTo(HashSet()) { it.asString } },
                swarms = o.getAsJsonObject("swarms")?.entrySet().orEmpty().associate { (region, v) ->
                    region to v.asJsonObject.entrySet().associate { (name, s) -> name to s.asJsonArray.map { it.asString } }
                },
                // the rest came with the spawn modes, an older server just leaves them out
                mode = o.text("mode"),
                mix = o.getAsJsonObject("mix")?.entrySet().orEmpty().associate { (region, v) ->
                    region to v.asJsonObject.entrySet().associate { (biome, b) ->
                        biome to b.asJsonObject.entrySet().associate { (bucket, x) -> bucket to x.asDouble }
                    }
                },
                legends = o.texts("legends").toSet(),
                gate = o.getAsJsonObject("gate")?.entrySet().orEmpty().associate { (s, v) -> s to v.asInt },
                tiers = o.getAsJsonObject("tiers")?.entrySet().orEmpty().associate { (region, v) ->
                    region to v.asJsonArray.map { it.asJsonArray.let { t -> Tier(t[0].asInt, t[1].asInt, t[2].asInt) } }
                },
                starters = o.getAsJsonObject("starters")?.entrySet().orEmpty().associate { (s, v) -> s to v.asString },
                fits = o.getAsJsonObject("fits")?.entrySet().orEmpty().associate { (biome, v) -> biome to v.asJsonArray.mapTo(HashSet()) { it.asString } },
                starterMult = o.get("starter_mult")?.asDouble ?: 0.25,
            )
        } catch (_: Exception) {
            null
        }

        private fun place(o: JsonObject) = Place(
            name = o.text("name")!!,
            region = o.text("region")!!,
            levels = o.getAsJsonArray("levels")?.let { it[0].asInt..it[1].asInt },
            tier = o.get("tier")?.asInt,
            sky = o.text("sky"),
            skyAlways = o.get("always")?.asBoolean ?: false,
            listed = o.objects("listed").map { l ->
                Listed(
                    l.text("species")!!, l.get("mult")?.asDouble ?: 1.0, l.text("context") ?: "grounded", l.text("weather"),
                    l.text("time"), l.get("tier")?.asInt, l.get("spots")?.asBoolean ?: false, l.text("swarm"),
                )
            },
        )

        private fun JsonObject.text(key: String): String? = get(key)?.asString
        private fun JsonObject.texts(key: String): List<String> = getAsJsonArray(key)?.map { it.asString }.orEmpty()
        private fun JsonObject.objects(key: String): List<JsonObject> = getAsJsonArray(key)?.map { it.asJsonObject }.orEmpty()

        private fun strings(values: Collection<String>) = JsonArray().apply { values.forEach { add(it) } }
        private fun <T> array(values: Collection<T>, write: (T) -> JsonObject) = JsonArray().apply { values.forEach { add(write(it)) } }
    }
}
