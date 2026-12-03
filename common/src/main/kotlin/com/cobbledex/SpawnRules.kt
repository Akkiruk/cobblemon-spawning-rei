package com.cobbledex

import com.cobbledex.sync.WorldFacts
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.random.Random

/** Where a spawn can really happen, region by region. Only set on worlds that have [WorldFacts]. */
data class SpawnWhere(val regions: List<RegionWhere>) {

    val places: List<PlaceHit> get() = regions.flatMap { it.places }

    /** Every level it can have in any of them, "3-24". */
    fun levels(): String? {
        val all = regions.flatMap { r -> r.places.map { it.levels } + listOfNotNull(r.otherLevels.takeIf { r.other }) }
        return all.reduceOrNull(::join)?.let(::rangeText)
    }

    operator fun plus(o: SpawnWhere): SpawnWhere {
        val merged = LinkedHashMap<String, RegionWhere>()
        for (r in regions + o.regions) merged[r.id] = merged[r.id]?.plus(r) ?: r
        return SpawnWhere(merged.values.toList())
    }
}

/** [other] is land of the region with no named place, or all of it when it has none. */
data class RegionWhere(val id: String, val name: String?, val places: List<PlaceHit>, val other: Boolean, val otherLevels: IntRange) {

    val displayName: String get() = name ?: SpawnDisplayHelper.formatDimension(id)

    /** For land outside the named places, a region with both would read as all of it. */
    val otherName: String get() = if (places.isEmpty()) displayName else tr("cobbledex-rei-emi-jei.spawn.where.outer", displayName)

    operator fun plus(o: RegionWhere) = copy(
        places = PlaceHit.merge(places + o.places),
        other = other || o.other,
        otherLevels = if (!other) o.otherLevels else if (!o.other) otherLevels else join(otherLevels, o.otherLevels),
    )
}

/**
 * [often]: the place makes it much more common. [spots]: only on a few small spots in there. [late]: only
 * in the tougher parts of it. [sky] is weather the place has of its own that the spawn needs. [swarm]: only
 * there on the days its swarm is out.
 */
data class PlaceHit(
    val name: String,
    val levels: IntRange,
    val often: Boolean = false,
    val spots: Boolean = false,
    val late: Boolean = false,
    val sky: String? = null,
    val swarm: Swarm? = null,
) {
    /** Found all over its region, so it says less about where to go. */
    private val wide: Boolean get() = levels.last - levels.first > 30

    companion object {
        fun merge(hits: List<PlaceHit>): List<PlaceHit> = hits.groupBy { it.name }.values.map { same ->
            same.first().copy(
                levels = same.map { it.levels }.reduce(::join),
                often = same.any { it.often },
                spots = same.all { it.spots },
                late = same.all { it.late },
                sky = same.map { it.sky }.distinct().singleOrNull(),
                swarm = same.map { it.swarm }.distinct().singleOrNull(),
            )
        }.sortedWith(compareByDescending<PlaceHit> { it.often }.thenBy { it.wide }.thenBy { it.levels.first }.thenBy { it.name })
    }
}

/** One of a swarm [group] that takes turns. Same pick as CobbleTerrain's, a sixth of the group each world day. */
data class Swarm(val name: String, val group: List<String>, val species: String) {
    fun outOn(day: Long): Boolean = species in group.shuffled(Random(day * 31 + name.hashCode())).take((group.size + 5) / 6)
}

private fun join(a: IntRange, b: IntRange) = minOf(a.first, b.first)..maxOf(a.last, b.last)

internal fun rangeText(r: IntRange): String = if (r.first == r.last) "${r.first}" else "${r.first}-${r.last}"

/**
 * Narrows spawns down to what the regions allow: rosters first, then the places a spawn's biomes
 * come to, with the levels it gets there.
 *
 * @param biomesOf the biomes behind an id or a `#tag`
 * @param floor the level a species (and regional form) evolves at; below it you meet the stage before
 */
class SpawnRules(
    private val facts: WorldFacts,
    private val biomesOf: (String) -> Set<String>,
    private val floor: (String, String?) -> Int,
) {
    class Result(val spawns: Map<String, List<SpawnInfo>>, /** Had spawns, has none left. */ val gone: Set<String>)

    /** [biomes] is null when nobody could say what generates there. */
    private class Zone(val id: String, val name: String?, val dims: List<String>, val roster: Set<String>?, val biomes: Set<String>?)

    private val zones: List<Zone> = run {
        val owned = facts.regions.flatMap { it.dims }.toSet()
        val regions = facts.regions.map { r ->
            Zone(r.id, r.name, r.dims, r.roster, if (facts.dims.isEmpty()) null else r.dims.flatMap { facts.dims[it].orEmpty() }.toSet())
        }
        val rest = facts.dims.filterKeys { it !in owned }.map { (dim, biomes) ->
            // CobbleTerrain without CobbleRegions: the overworld can still be a region
            val region = biomes.mapNotNull { facts.places[it]?.region }.distinct().singleOrNull()
            Zone(dim, region?.let(facts::regionName), listOf(dim), null, biomes)
        }
        // nobody to ask about dimensions, so the places themselves say which regions there are
        val guessed = if (facts.dims.isNotEmpty()) emptyList()
            else facts.places.entries.groupBy({ it.value.region }, { it.key }).map { (region, biomes) ->
                Zone(region, facts.regionName(region), emptyList(), null, biomes.toSet())
            } + Zone(ELSEWHERE, null, emptyList(), null, null)
        (regions + rest + guessed).sortedBy { if (OVERWORLD in it.dims) 0 else 1 }
    }

    private val resolved = HashMap<Pair<List<String>, List<String>>, Set<String>?>()
    private val named = HashMap<Pair<WorldFacts.Place, String>, List<WorldFacts.Listed>>()

    /** Unless [sure], a species that would lose every spawn keeps them all as they were. */
    fun apply(spawns: Map<String, List<SpawnInfo>>, sure: Boolean = facts.dims.isNotEmpty()): Result {
        val out = LinkedHashMap<String, List<SpawnInfo>>()
        val gone = HashSet<String>()
        for ((key, list) in spawns) {
            val kept = list.flatMap { if (it.herd != null) herd(it, it.herd) else listOfNotNull(single(it)) }
            when {
                kept.isNotEmpty() -> out[key] = kept
                !sure -> out[key] = list
                list.isNotEmpty() -> gone += key
            }
        }
        return Result(out, gone)
    }

    private fun single(s: SpawnInfo): SpawnInfo? {
        val where = SpawnWhere(zones.mapNotNull { z -> if (permits(z, s.pokemon, s.formAspects)) region(s, z) else null })
        if (where.regions.isEmpty()) return null
        return s.copy(where = where, levelRange = where.levels() ?: s.levelRange)
    }

    /** A herd's members are picked over too, so it can be a different herd in each region. */
    private fun herd(s: SpawnInfo, herd: HerdContext): List<SpawnInfo> {
        val byMembers = zones.groupBy { z -> herd.members.filter { permits(z, it.species, it.formAspects) } }
        return byMembers.mapNotNull { (members, where) ->
            val self = members.firstOrNull { it.species == s.pokemon && it.formAspects == s.formAspects } ?: return@mapNotNull null
            fun at(m: HerdMemberRef) = SpawnWhere(
                where.mapNotNull { region(s.copy(pokemon = m.species, formAspects = m.formAspects, levelRange = m.levelRange ?: s.levelRange), it) }
            )
            val mine = at(self)
            if (mine.regions.isEmpty()) return@mapNotNull null
            val shown = members.mapNotNull { m ->
                at(m).takeIf { it.regions.isNotEmpty() }?.let { m.copy(levelRange = it.levels() ?: m.levelRange) }
            }
            s.copy(where = mine, levelRange = mine.levels() ?: s.levelRange, herd = herd.copy(members = shown))
        }
    }

    private fun permits(z: Zone, species: String, aspects: String): Boolean {
        val roster = z.roster ?: return true
        val form = regionalForm(aspects)
        return (if (form == null) flat(species) else "${flat(species)}:$form") in roster
    }

    private fun region(s: SpawnInfo, z: Zone): RegionWhere? {
        if (s.dimensions.isNotEmpty() && z.dims.isNotEmpty() && s.dimensions.none { it in z.dims }) return null
        val own = range(s.levelRange)
        // habitats have their own spawner, which none of the place rules touch
        if (s.habitat != null && s.biomes.isEmpty()) return RegionWhere(z.id, z.name, emptyList(), true, own)

        val wanted = biomes(s)
        val here = when {
            z.biomes == null -> if (z.id == ELSEWHERE) wanted?.filterTo(HashSet()) { it !in facts.places } else wanted
            wanted == null -> z.biomes
            else -> wanted.filterTo(HashSet()) { it in z.biomes }
        }
        var other = here == null
        val hits = ArrayList<PlaceHit>()
        for (biome in here.orEmpty()) {
            val place = facts.places[biome]
            if (place == null) other = true else hit(s, place, own)?.let { hits += it }
        }
        if (hits.isEmpty() && !other) return null
        return RegionWhere(z.id, z.name, PlaceHit.merge(hits), other, own)
    }

    private fun biomes(s: SpawnInfo): Set<String>? {
        if (s.biomes.isEmpty()) return null
        // an exclusion with a time or weather on it only rules a biome out some of the time
        val anti = s.anticondition?.takeIf {
            it.timeRange == null && it.isRaining == null && it.isThundering == null && it.minY == null && it.maxY == null &&
                it.minLight == null && it.maxLight == null && it.moonPhase == null
        }?.biomes.orEmpty()
        return resolved.getOrPut(s.biomes to anti) {
            s.biomes.flatMapTo(HashSet()) { biomesOf(it) }.apply { anti.forEach { removeAll(biomesOf(it)) } }
        }
    }

    private fun hit(s: SpawnInfo, place: WorldFacts.Place, own: IntRange): PlaceHit? {
        val wet = place.sky in WET
        if (place.sky != null && place.skyAlways) {
            if (s.weather.isRaining != null && s.weather.isRaining != wet) return null
            if (s.weather.isThundering == true && place.sky != "thunder") return null
        }
        // herds don't get the place's help
        val entry = if (s.herd != null) null else listed(place, s)
        val ours = s.id.startsWith(OURS)
        // the region's rare ones only come from CobbleTerrain's and ctbuilds' own entries here
        if (!ours && !s.id.startsWith(BUILDS) && flat(s.pokemon) in facts.only[place.region].orEmpty()) return null
        if (ours && entry?.minTier != null && place.tier != null && place.tier < entry.minTier) return null

        val levels = if (place.levels == null) own else levels(s, own, place.levels) ?: return null
        return PlaceHit(
            place.name, levels,
            often = entry != null && entry.mult > 1.0,
            spots = entry?.spots == true,
            late = ours && entry?.minTier != null && place.tier == null,
            sky = place.sky?.takeIf { wet && s.weather.isRaining == true },
            // a group of one is out every day
            swarm = entry?.swarm?.let { name ->
                val group = facts.swarms[place.region]?.get(name).orEmpty()
                Swarm(name, group, entry.species.trim().substringBefore(' ').substringAfter(':').lowercase()).takeIf { group.size > 1 }
            },
        )
    }

    private fun listed(place: WorldFacts.Place, s: SpawnInfo): WorldFacts.Listed? {
        val key = flat(s.pokemon)
        val entries = named.getOrPut(place to key) { place.listed.filter { flat(it.species.trim().substringBefore(' ')) == key } }
        if (entries.isEmpty()) return null
        val aspects = s.formAspects.lowercase().split(' ')
        val context = if (s.context == "grounded" && s.canSeeSky == false) "cave" else s.context
        return entries.firstOrNull { e ->
            (e.context == context || (e.context == "grounded" && context == "cave") || (e.context == "cave" && context == "grounded" && s.canSeeSky == null)) &&
                e.species.trim().split(' ').drop(1).all { it.lowercase() in aspects }
        }
    }

    /** Keeps where the level sat in the entry's own range. A fixed level stays put. */
    private fun levels(s: SpawnInfo, own: IntRange, band: IntRange): IntRange? {
        val from = s.herd?.levels?.let(::range) ?: own
        fun move(level: Int): Int {
            if (from.first >= from.last) return level
            val f = ((level - from.first).toDouble() / (from.last - from.first)).coerceIn(0.0, 1.0)
            return (band.first + f * (band.last - band.first)).roundToInt()
        }
        val min = floor(flat(s.pokemon), regionalForm(s.formAspects))
        val top = move(own.last)
        return if (top < min) null else max(move(own.first), min)..top
    }

    companion object {
        /** Spawn entries CobbleTerrain writes itself. */
        private const val OURS = "cobbleterrain/"
        private const val BUILDS = "ctbuilds/"
        private const val ELSEWHERE = "elsewhere"
        private const val OVERWORLD = "minecraft:overworld"
        private val WET = setOf("rain", "snow", "thunder")

        private val REGIONAL = mapOf(
            "alola" to "alolan", "galar" to "galarian", "hisui" to "hisuian", "paldea" to "paldean", "valencia" to "valencian",
        )

        fun flat(species: String): String = species.lowercase().substringAfter(':').filter { it.isLetterOrDigit() }

        /** "alolan" when a property string or a form's name makes it the Alolan one. */
        fun regionalForm(aspects: String): String? = aspects.lowercase().split(' ').firstNotNullOfOrNull { token ->
            if ('=' in token && !token.startsWith("form=")) return@firstNotNullOfOrNull null
            val word = token.substringAfter("form=").substringBefore('-')
            if (word in REGIONAL.values) word else REGIONAL[word]
        }

        fun range(text: String): IntRange {
            val ends = text.split('-').mapNotNull { it.trim().toIntOrNull() }
            return when (ends.size) {
                0 -> 1..100
                1 -> ends[0]..ends[0]
                else -> ends[0]..ends[1]
            }
        }

        /**
         * The lowest level a species can be wild at, through its whole line: a level-up evolution needs its
         * level, a stone or a trade only what the stage before needed.
         */
        fun floors(evolutions: Map<String, List<EvolutionInfo>>): (String, String?) -> Int {
            val into = evolutions.values.flatten().filter { it.variant != "form_change" }.groupBy { flat(it.toSpecies) }
            val known = HashMap<Pair<String, String?>, Int>()
            fun floor(species: String, form: String?, seen: Set<String>): Int {
                known[species to form]?.let { return it }
                val edges = into[species].orEmpty().filter { flat(it.fromSpecies) !in seen && flat(it.fromSpecies) != species }
                val same = edges.filter { regionalForm(it.toAspects.joinToString(" ")) == form }.ifEmpty { edges }
                val level = same.minOfOrNull { e ->
                    val own = e.requirements.filter { it.variant == "level" }.mapNotNull { (it.data["minLevel"] as? Number)?.toInt() }.maxOrNull() ?: 1
                    max(own, floor(flat(e.fromSpecies), regionalForm(e.fromAspects.joinToString(" ")), seen + species))
                } ?: 1
                known[species to form] = level
                return level
            }
            return { species, form -> floor(species, form, emptySet()) }
        }
    }
}
