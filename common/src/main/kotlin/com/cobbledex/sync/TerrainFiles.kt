package com.cobbledex.sync

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * CobbleTerrain's data files read into places with their names, wild levels and listed species. Levels
 * follow its own smooth climb between the plan's stops.
 *
 * @param files path below the namespace, "cobbleterrain/place/kanto/fields.json", to the file's text
 * @param known levels the mod itself worked out, used where the files can't place a biome
 */
class TerrainFiles(
    files: Map<String, String>,
    private val speciesMult: Double = 10.0,
    private val tierLevels: Boolean = true,
    private val known: Map<String, IntRange> = emptyMap(),
) {
    private class Anchor(val id: String, val place: String, val x: Double, val z: Double, val reach: Double, val json: JsonObject)

    private class Stop(val x: Double, val z: Double, val reach: Double, val levels: IntRange)

    private class Plan(val radius: Double, val anchors: Map<String, Anchor>)

    private val json: Map<String, JsonObject> = files.mapNotNull { (path, text) ->
        runCatching { path.removePrefix("$ROOT/").removeSuffix(".json") to JsonParser.parseString(text).asJsonObject }.getOrNull()
    }.toMap()

    private val placeJson = kind("place")
    private val tiers = kind("tiers").values.associateBy { it.text("region").orEmpty() }
    private val plans = kind("plan").values.groupBy { it.text("region").orEmpty() }.mapValues { (_, parts) -> plan(parts) }
    private val stops = tiers.mapValues { (region, t) -> stops(region, t, "stops") }
    private val hubs = tiers.mapValues { (region, t) -> stops(region, t, "hubs") }
    private val spreads = HashMap<String, IntRange>()

    val regions: Set<String> get() = plans.keys

    /** Where each structure is pinned: its id to the spot's label and region. */
    private val pins: Map<String, List<Pair<String, String>>> = run {
        val out = LinkedHashMap<String, MutableList<Pair<String, String>>>()
        for (file in kind("structures").values) {
            val region = file.text("region") ?: continue
            for ((structure, bind) in file.getAsJsonObject("bind")?.entrySet().orEmpty()) {
                // one binding, or a list when it stands in several spots
                for (b in if (bind.isJsonArray) bind.asJsonArray.map { it.asJsonObject } else listOf(bind.asJsonObject)) {
                    val anchor = plans[region]?.anchors?.get(b.text("pin") ?: continue) ?: continue
                    val label = anchor.json.text("label") ?: placeJson[anchor.place]?.text("name") ?: continue
                    out.getOrPut(structure) { mutableListOf() }.add(label to region)
                }
            }
        }
        out
    }

    /** Every place biome, rings included, by biome id. */
    fun places(): Map<String, WorldFacts.Place> {
        val out = LinkedHashMap<String, WorldFacts.Place>()
        for ((path, p) in placeJson) {
            val rings = p.objects("rings")
            out["$NAMESPACE:$path"] = place(path, p, rings.firstOrNull(::isSelf))
            for (r in rings) if (!isSelf(r)) out["$NAMESPACE:$path/${r.text("id") ?: continue}"] = place(path, p, r)
        }
        return out
    }

    /** Per region, the species that only spawn from the places listing them. */
    val listedOnly: Map<String, Set<String>>
        get() = tiers.mapValues { (_, t) -> t.getAsJsonArray("listed_only")?.mapTo(HashSet()) { it.asString }.orEmpty() }
            .filter { (region, l) -> region.isNotEmpty() && l.isNotEmpty() }

    val tierSteps: Map<String, List<WorldFacts.Tier>>
        get() = tiers.mapValues { (_, t) ->
            t.objects("tiers").mapNotNull { o ->
                val tier = o.get("tier")?.int() ?: return@mapNotNull null
                val levels = o.getAsJsonArray("levels") ?: return@mapNotNull null
                WorldFacts.Tier(tier, levels[1].asInt, o.get("badges")?.int() ?: 0)
            }.sortedBy { it.tier }
        }.filter { (region, l) -> region.isNotEmpty() && l.isNotEmpty() }

    /**
     * Per region, every species in each swarm group. Gathered and keyed the way CobbleTerrain does it,
     * otherwise the day's pick comes out different.
     */
    fun swarms(): Map<String, Map<String, List<String>>> {
        val out = HashMap<String, HashMap<String, java.util.TreeSet<String>>>()
        for ((path, p) in placeJson) {
            val lists = listOfNotNull(p.getAsJsonObject("species")) + p.objects("rings").mapNotNull { it.getAsJsonObject("species") }
            for (e in lists.flatMap { it.objects("list") }) {
                val group = e.text("swarm") ?: continue
                val species = e.text("species") ?: continue
                out.getOrPut(path.substringBefore('/'), ::HashMap).getOrPut(group, ::sortedSetOf) +=
                    species.trim().substringBefore(' ').substringAfter(':').lowercase()
            }
        }
        return out.mapValues { (_, groups) -> groups.mapValues { it.value.toList() } }
    }

    // the ring marked self is the place's own biome
    private fun isSelf(ring: JsonObject) = ring.get("self")?.asBoolean == true

    private fun place(path: String, p: JsonObject, ring: JsonObject?): WorldFacts.Place {
        val inner = ring?.takeUnless(::isSelf)
        val biome = "$NAMESPACE:$path" + (inner?.let { "/" + it.text("id") } ?: "")
        val species = ring?.getAsJsonObject("species") ?: p.getAsJsonObject("species")
        val mult = species?.get("mult")?.asDouble ?: p.getAsJsonObject("species")?.get("mult")?.asDouble ?: speciesMult
        val weather = ring?.getAsJsonObject("weather") ?: p.getAsJsonObject("weather")
        val dry = weather?.get("rain")?.asBoolean == false
        return WorldFacts.Place(
            name = inner?.text("name") ?: p.text("name") ?: path.substringAfter('/'),
            region = path.substringBefore('/'),
            levels = if (tierLevels) levels(biome, path, p, ring) else null,
            tier = ring?.get("tier")?.int() ?: p.get("tier")?.int(),
            sky = weather?.text("spawn_as")?.takeIf { it != "normal" } ?: if (dry) "clear" else null,
            skyAlways = dry || weather?.get("always")?.asBoolean == true,
            listed = species?.objects("list").orEmpty().mapNotNull { e ->
                WorldFacts.Listed(
                    species = e.text("species") ?: return@mapNotNull null,
                    mult = e.get("mult")?.asDouble ?: mult,
                    context = e.text("context") ?: "grounded",
                    weather = e.text("weather"),
                    time = e.text("time"),
                    minTier = e.get("min_tier")?.int(),
                    spots = e.has("only_at"),
                    swarm = e.text("swarm"),
                )
            },
        )
    }

    private fun levels(biome: String, path: String, p: JsonObject, ring: JsonObject?): IntRange? {
        val region = path.substringBefore('/')
        ring?.get("tier")?.int()?.let { return tierSpan(region, it) }
        val tier = p.get("tier")?.int()
        val plan = plans[region]
        val stopIds = tiers[region]?.getAsJsonObject("stops")?.keySet().orEmpty()
        val through = plan != null && stopIds.any { plan.anchors[it]?.place == path }
        if (plan == null || stops[region].isNullOrEmpty() || (tier != null && tier >= STORY_END && !through)) {
            return tier?.let { tierSpan(region, it) }
        }

        val sites = plan.anchors.values.filter { it.place == path }
        val own = ring?.let { r -> sites.filter { it.json.text("ring") == r.text("id") || (r.has("spot") && it.id == r.text("spot")) } }.orEmpty()
        // a shared place turns up all over the region, its towns alone would say too little
        val spots = own.ifEmpty {
            if (p.text("kind") in SHARED) emptyList() else sites.filter { it.json.get("lore")?.asBoolean != true }.ifEmpty { sites }
        }
        if (spots.isEmpty()) known[biome]?.let { return it }
        val bands = spots.map { climb(region, it.x, it.z) }.ifEmpty { listOf(spread(region, plan)) }
        // the deep caves are a bit tougher than what's over them
        val deep = if (p.get("min_tier")?.int() != null && !through) DEEP else 0
        return bands.minOf { it.first } + deep..bands.maxOf { it.last } + deep
    }

    private fun tierSpan(region: String, tier: Int): IntRange? =
        tiers[region]?.objects("tiers")?.firstOrNull { it.get("tier")?.int() == tier }
            ?.getAsJsonArray("levels")?.let { it[0].asInt..it[1].asInt }

    /** Same maths as CobbleTerrain's RegionModel.levels. */
    private fun climb(region: String, x: Double, z: Double): IntRange {
        var sum = 0.0
        var lo = 0.0
        var hi = 0.0
        for (s in stops.getValue(region)) {
            val d = max(1.0, hypot(x - s.x, z - s.z) - s.reach)
            val w = 1 / (d * d * d)
            sum += w
            lo += w * s.levels.first
            hi += w * s.levels.last
        }
        lo /= sum
        hi /= sum
        for (h in hubs[region].orEmpty()) {
            val t = ((HUB + HUB_EDGE - hypot(x - h.x, z - h.z)) / HUB_EDGE).coerceIn(0.0, 1.0)
            lo += (h.levels.first - lo) * t
            hi += (h.levels.last - hi) * t
        }
        return lo.roundToInt()..hi.roundToInt()
    }

    private fun spread(region: String, plan: Plan): IntRange = spreads.getOrPut(region) {
        val r = plan.radius.toInt()
        val bands = (-r..r step 400).flatMap { x -> (-r..r step 400).map { z -> x.toDouble() to z.toDouble() } }
            .filter { (x, z) -> hypot(x, z) <= r }
            .map { (x, z) -> climb(region, x, z) }
        bands.minOf { it.first }..bands.maxOf { it.last }
    }

    private fun plan(parts: List<JsonObject>): Plan {
        val raw = parts.flatMap { it.objects("anchors") }.filter { it.get("enabled")?.asBoolean != false }
        val dropped = raw.mapNotNull { it.text("replaces") }.toSet()
        val live = raw.filter { it.text("id") !in dropped }.associateBy { it.text("id").orEmpty() }

        fun where(a: JsonObject, depth: Int): DoubleArray? {
            val parent = a.text("of")
            val o = if (parent == null) doubleArrayOf(0.0, 0.0)
                else live[parent]?.takeIf { depth < 8 }?.let { where(it, depth + 1) } ?: return null
            val at = a.getAsJsonArray("at")
            val line = a.getAsJsonArray("line")?.map { it.asJsonArray }.orEmpty()
            fun coord(i: Int) = (at?.get(i)?.asDouble ?: 0.0) + if (line.isEmpty()) 0.0 else line.sumOf { it[i].asDouble } / line.size
            return doubleArrayOf(o[0] + coord(0), o[1] + coord(1))
        }

        val anchors = live.mapNotNull { (id, a) ->
            val at = where(a, 0) ?: return@mapNotNull null
            id to Anchor(id, a.text("place").orEmpty(), at[0], at[1], min(reach(a), 150.0), a)
        }.toMap()
        return Plan(parts.firstNotNullOfOrNull { it.get("radius")?.asDouble } ?: 7000.0, anchors)
    }

    private fun reach(a: JsonObject): Double {
        val sizes = listOf(
            a.get("radius"),
            a.getAsJsonObject("set")?.get("radius"),
            a.text("preset")?.let { json["preset/$it"] }?.get("radius"),
            a.getAsJsonObject("area")?.get("radius"),
        )
        return sizes.firstNotNullOfOrNull { r ->
            when {
                r == null -> null
                r.isJsonPrimitive -> r.asDouble
                r.isJsonArray && r.asJsonArray.size() > 0 -> r.asJsonArray[0].asDouble
                else -> null
            }
        } ?: 0.0
    }

    private fun stops(region: String, tiers: JsonObject, key: String): List<Stop> =
        tiers.getAsJsonObject(key)?.entrySet().orEmpty().mapNotNull { (id, l) ->
            val a = plans[region]?.anchors?.get(id) ?: return@mapNotNull null
            Stop(a.x, a.z, a.reach, l.asJsonArray[0].asInt..l.asJsonArray[1].asInt)
        }

    private fun kind(name: String): Map<String, JsonObject> =
        json.filterKeys { it.startsWith("$name/") }.mapKeys { it.key.removePrefix("$name/") }

    /**
     * What's waiting in the builds those pins put down: Pokémon their command blocks spawn, the items in
     * their reward tables, and the legendaries with a structure of their own.
     */
    fun finds(exists: (String) -> Boolean, structure: (String) -> ByteArray?, rewards: (String) -> List<String>): List<WorldFacts.Find> {
        val out = mutableListOf<WorldFacts.Find>()
        for ((id, spots) in pins) {
            if (!exists(id)) continue
            val path = id.substringAfter(':')
            val spawned = structure(id)?.let(::spawned).orEmpty()
            val items = rewards(id).flatMap { table -> ITEM_ENTRY.findAll(table).map { it.groupValues[1] } }.distinct()
            val legend = path.substringAfterLast('/').takeIf { path.startsWith("legendary/") || path.startsWith("mythical/") }
            for ((label, region) in spots) {
                spawned.mapTo(out) { (species, level) -> WorldFacts.Find("puzzle", species, label, region, level) }
                items.mapTo(out) { WorldFacts.Find("item", it, label, region) }
                if (legend != null) out += WorldFacts.Find("spot", legend, label, region)
            }
        }
        return out
    }

    // Unpacked they're gigabytes together, so this goes through each with a small window and only makes
    // text of what's behind a command. The end of the window comes by again with the next read
    private fun spawned(nbt: ByteArray): List<Pair<String, Int>> {
        val zipped = nbt.size > 2 && nbt[0] == 0x1f.toByte() && nbt[1] == 0x8b.toByte()
        val stream = if (zipped) GZIPInputStream(ByteArrayInputStream(nbt), 1 shl 14) else ByteArrayInputStream(nbt)
        val levels = LinkedHashMap<String, Int>()
        val window = ByteArray(1 shl 16)
        var held = 0
        while (true) {
            val read = stream.read(window, held, window.size - held)
            val end = held + read.coerceAtLeast(0)
            val last = if (read < 0) end else end - LONGEST
            for (at in 0 until last) {
                if (window[at] != COMMAND[0] || !COMMAND.indices.all { at + it < end && window[at + it] == COMMAND[it] }) continue
                val (species, level) = SPAWN_COMMAND.matchAt(String(window, at, minOf(LONGEST, end - at), Charsets.ISO_8859_1), 0)?.destructured ?: continue
                levels.merge(species, level.toInt(), ::maxOf)
            }
            if (read < 0) return levels.toList()
            held = end - last.coerceAtLeast(0)
            System.arraycopy(window, end - held, window, 0, held)
        }
    }

    companion object {
        const val ROOT = "cobbleterrain"
        const val NAMESPACE = "cobbleterrain"

        private const val STORY_END = 9
        private const val DEEP = 5
        private const val HUB = 200.0
        private const val HUB_EDGE = 200.0
        private val SHARED = setOf("shared", "cave")
        private val COMMAND = "pokespawnat ".toByteArray()
        private const val LONGEST = 200
        private val SPAWN_COMMAND = Regex("pokespawnat \\S+ \\S+ \\S+ ([a-z0-9_]+) level=(\\d+)")
        private val ITEM_ENTRY = Regex("\"name\"\\s*:\\s*\"([a-z0-9_.-]+:[a-z0-9_/.-]+)\"")

        private fun JsonObject.text(key: String): String? = get(key)?.takeIf { it.isJsonPrimitive }?.asString
        private fun JsonObject.objects(key: String): List<JsonObject> = getAsJsonArray(key)?.map { it.asJsonObject }.orEmpty()

        /** Tiers can be the word "distance". */
        private fun JsonElement.int(): Int? = takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt
    }
}
