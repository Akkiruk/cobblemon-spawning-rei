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
) {
    /** [roster] holds `species` and `species:alolan` keys; null lets everything spawn. */
    class Region(val id: String, val name: String, val dims: List<String>, val roster: Set<String>? = null)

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
    }

    companion object {
        /** Null for anything that doesn't look right. It came off the network, so it gets to be wrong. */
        fun fromJson(o: JsonObject): WorldFacts? = try {
            WorldFacts(
                regions = o.objects("regions").map { r ->
                    Region(r.text("id")!!, r.text("name")!!, r.texts("dims"), if (r.has("roster")) r.texts("roster").toSet() else null)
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
