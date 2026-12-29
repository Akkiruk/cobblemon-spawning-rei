package com.cobbledex

import com.google.common.collect.Interners

import kotlin.math.roundToInt

/**
 * Turns spawns into places a player can go look for, each filed under a region heading.
 *
 * Nothing here knows any pack. A biome id with a folder (`ns:region/place`) files under its region,
 * named by the `biome.<ns>.<region>` lang key; one without a folder files under the mod that adds it.
 * Biome tags are opened up through [Lookup] when every biome in them is that kind of foldered place,
 * otherwise they stay a biome type like "Forest".
 *
 * On a world split into regions ([SpawnWhere] set by [SpawnRules]) the regions' own places and levels
 * are used instead, since they say exactly where it can turn up.
 */
object SpawnPlaces {
    interface Lookup {
        /** Biome ids in a biome tag, or null when there is nothing to read them from yet. */
        fun tagMembers(tag: String): List<String>?
        fun modName(namespace: String): String?
        /** The world's day, for swarms. Null outside a world. */
        fun day(): Long? = null
    }

    /** [LAND] is a region's land outside its named places, or all of a region that names none. */
    enum class Kind { REGION, MOD, TYPE, STRUCTURE, DIMENSION, HABITAT, LAND, OTHER }

    data class Place(
        val key: String,
        val region: String,
        val name: String,
        val kind: Kind,
        /** The spawn's own token this place came from, before any tag was opened up. */
        val source: String,
        /** Concrete biomes behind it, when known. */
        val biomes: List<String> = emptyList(),
        /** The levels you meet it at in this place, when the region says. */
        val levels: String? = null,
        /** The region says it's much more common here. */
        val often: Boolean = false,
        /** What the region says about this place: hidden spots, deeper in only, its own weather. */
        val notes: List<String> = emptyList(),
        /** What the spawn's weight is multiplied by here. */
        val scale: Double = 1.0,
    )

    /** One way to meet the species at one place: a natural spawn or a special source. */
    data class Visit(
        val way: Int,
        val bucket: String?,
        val special: String?,
        val weight: Float,
        val levels: String?,
        val hints: List<String>,
    )

    /** [members] is set on a row that stands for many places, see [collapse]. */
    data class Row(val place: Place, val visits: List<Visit>, val best: Boolean = false, val members: List<Row> = emptyList()) {
        val ways: List<Int> get() = visits.map { it.way }.distinct().sorted()
        val levels: String? get() = mergeLevels(visits.mapNotNull { it.levels })
        val special: String? get() = visits.firstNotNullOfOrNull { it.special }
        val bucket: String? get() = visits.filter { it.bucket != null }.minByOrNull { SpawnWays.bucketSortOrder(it.bucket!!) }?.bucket

        /** Hints every visit here shares; anything that differs between them is left to the tooltip. */
        val hints: List<String>
            get() = visits.first().hints.filter { h -> visits.all { h in it.hints } }

        val rank: Double
            get() = if (special != null) -1.0
            else (bucket?.let { SpawnWays.bucketSortOrder(it) } ?: 99) - (visits.maxOf { it.weight } / 10_000.0)

        /** How many places it stands for. */
        val size: Int get() = members.size.coerceAtLeast(1)

        /**
         * What makes two places worth their own rows: what the player can see differs, the rarity, the
         * source or a condition. Two ways that read the same fold together, levels and place notes don't count.
         */
        val signature: List<Any?> get() = listOf(bucket, special, hints.filterNot { it in place.notes })
    }

    data class Section(val heading: String, val rows: List<Row>) {
        /** Only whole dimensions or land with no named places, which say less about where to go. */
        val vague: Boolean get() = rows.all { r -> (r.members.ifEmpty { listOf(r) }).all { it.place.kind == Kind.LAND || it.place.kind == Kind.DIMENSION } }
        val places: Int get() = rows.sumOf { it.size }
    }

    // the same few hundred places turn up for every species
    private val shared = Interners.newWeakInterner<Place>()

    /** A region with more rows than this gets its alike places folded into one row. */
    private const val FEW_ROWS = 6

    /** Folders deeper than this many places in one region read better as "All of <region>". */
    private const val MAX_OPENED = 8

    fun placesFor(token: String, lookup: Lookup): List<Place> {
        val clean = token.removePrefix("#")
        return when (SpawnPageModel.classifyBiome(token)) {
            SpawnPageModel.BiomeClass.DIMENSION -> listOf(dimensionPlace(SpawnPageModel.dimensionLabelFor(token), token))
            SpawnPageModel.BiomeClass.CONCRETE -> listOf(biomePlace(clean, token, lookup))
            SpawnPageModel.BiomeClass.CLIMATE -> {
                val members = lookup.tagMembers(token).orEmpty().distinct()
                if (members.isEmpty() || !members.all { hasFolder(it) }) return listOf(typePlace(token))
                // A place's sub-areas (power_plant/lake under power_plant) are part of it, not places of their own.
                val tops = members.filter { m -> members.none { o -> o != m && m.startsWith("$o/") } }
                val regions = tops.map { regionOf(it, lookup) }.distinct()
                if (tops.size > MAX_OPENED) {
                    if (regions.size != 1) return listOf(typePlace(token))
                    return listOf(Place("r:${regions[0]}", regions[0], tr("cobbledex-rei-emi-jei.spawn.where.all_of", regions[0]), Kind.REGION, token, members))
                }
                tops.map { top ->
                    biomePlace(top, token, lookup).copy(biomes = members.filter { it == top || it.startsWith("$top/") })
                }
            }
        }
    }

    /** Where one spawn happens, as places. Never empty. */
    fun placesFor(spawn: SpawnInfo, lookup: Lookup): List<Place> {
        spawn.where?.let { where -> regionPlaces(where, lookup.day()).takeIf { it.isNotEmpty() }?.let { return it } }
        if (spawn.structures.isNotEmpty()) return spawn.structures.map { structurePlace(it, lookup) }.distinctBy { it.key }
        val split = SpawnPageModel.splitBiomes(spawn.biomes)
        if (split.climateOrConcrete.isNotEmpty()) {
            return split.climateOrConcrete.flatMap { placesFor(it, lookup) }.distinctBy { it.key }
        }
        if (split.dimensions.isNotEmpty()) return split.dimensions.map { dimensionPlace(it, it) }
        val dims = spawn.dimensions.filterNot { it.contains("overworld") }
        if (dims.isNotEmpty()) return dims.map { dimensionPlace(SpawnDisplayHelper.formatDimension(it), it) }
        spawn.habitat?.let { h ->
            return listOf(Place("h:${h.habitatNameKey}", tr("cobbledex-rei-emi-jei.spawn.where.habitats"), h.habitatName, Kind.HABITAT, h.habitatNameKey))
        }
        return listOf(dimensionPlace(null, "overworld"))
    }

    fun swarmNote(swarm: Swarm, day: Long?): String = tr(
        when {
            day == null -> "cobbledex-rei-emi-jei.spawn.where.swarm"
            swarm.outOn(day) -> "cobbledex-rei-emi-jei.spawn.where.swarm_today"
            else -> "cobbledex-rei-emi-jei.spawn.where.swarm_not_today"
        }
    )

    fun lateNote(badges: Int?): String =
        if (badges == null) tr("cobbledex-rei-emi-jei.spawn.where.late") else tr("cobbledex-rei-emi-jei.spawn.where.late_badges", badges)

    /** Open mode, a species from another region at [scale] times its weight. */
    fun foreignNote(scale: Double?): String {
        val x = (scale ?: 1.0).coerceAtLeast(0.001)
        return when {
            x <= 0.67 -> tr("cobbledex-rei-emi-jei.spawn.where.foreign_rarer", (1 / x).roundToInt())
            x >= 1.5 -> tr("cobbledex-rei-emi-jei.spawn.where.foreign_more", x.roundToInt())
            else -> tr("cobbledex-rei-emi-jei.spawn.where.foreign")
        }
    }

    fun starterNote(cut: Double): String? =
        if (cut > 0.67) null else tr("cobbledex-rei-emi-jei.spawn.where.starter", (1 / cut.coerceAtLeast(0.001)).roundToInt())

    fun beatNote(beat: String): String =
        if (beat.isEmpty()) tr("cobbledex-rei-emi-jei.spawn.where.champion_any") else tr("cobbledex-rei-emi-jei.spawn.where.champion", capital(beat))

    /** The region's named places, then the rest of its land where the spawn's biomes reach. */
    fun regionPlaces(where: SpawnWhere, day: Long? = null): List<Place> = where.regions.flatMap { r ->
        val beat = r.beat?.let(::beatNote)
        r.places.map { p ->
            val notes = listOfNotNull(
                tr("cobbledex-rei-emi-jei.spawn.where.spots").takeIf { p.spots },
                lateNote(p.badges).takeIf { p.late },
                p.sky?.let { tr("cobbledex-rei-emi-jei.spawn.where.sky_$it") },
                p.swarm?.let { swarmNote(it, day) },
                p.mix?.let(::foreignNote),
                p.cut?.let(::starterNote),
                beat,
            )
            Place(
                "p:${r.id}/${p.name}", capital(r.displayName), capital(p.name), Kind.REGION, "", levels = rangeText(p.levels),
                often = p.often, notes = notes, scale = (p.mix ?: 1.0) * (p.cut ?: 1.0),
            )
        } + listOfNotNull(
            if (!r.other) null else {
                val notes = listOfNotNull(foreignNote(r.otherMix).takeIf { r.foreign }, beat)
                val scale = r.otherMix ?: 1.0
                // a region with no places of its own reads best next to the other ones like it
                if (r.places.isEmpty()) Place(
                    "x:${r.id}", tr("cobbledex-rei-emi-jei.spawn.where.anywhere_in"), capital(r.displayName), Kind.LAND, "",
                    levels = rangeText(r.otherLevels), notes = notes, scale = scale,
                )
                else Place("x:${r.id}", capital(r.displayName), capital(r.otherName), Kind.LAND, "", levels = rangeText(r.otherLevels), notes = notes, scale = scale)
            }
        )
    }

    /** Where a special source happens, or a plain "other ways" place named after it when it doesn't say. */
    fun placesFor(source: ObtainmentInfo, lookup: Lookup): List<Place> {
        source.biome?.let { return placesFor(it, lookup) }
        source.structure?.let { return listOf(structurePlace(it, lookup)) }
        source.dimension?.let { return listOf(dimensionPlace(SpawnDisplayHelper.formatDimension(it), it)) }
        val name = source.displayDescription
        return listOf(Place("o:$name", tr("cobbledex-rei-emi-jei.spawn.where.other"), name, Kind.OTHER, ""))
    }

    private fun hasFolder(id: String) = '/' in id.substringAfter(':')

    private fun regionOf(id: String, lookup: Lookup): String {
        val ns = id.substringBefore(':', "minecraft")
        val path = id.substringAfter(':')
        if ('/' !in path) return lookup.modName(ns) ?: titleCase(ns)
        val region = path.substringBefore('/')
        return translated("biome.$ns.$region") ?: titleCase(region)
    }

    private fun biomePlace(id: String, source: String, lookup: Lookup) = Place(
        "b:$id", regionOf(id, lookup), formatBiomeName(id),
        if (hasFolder(id)) Kind.REGION else Kind.MOD, source, listOf(id),
    )

    private fun typePlace(tag: String) =
        Place("t:$tag", tr("cobbledex-rei-emi-jei.spawn.where.biome_types"), formatBiomeName(tag), Kind.TYPE, tag)

    private fun structurePlace(id: String, lookup: Lookup) =
        Place("s:$id", regionOf(id.removePrefix("#"), lookup), formatStructureName(id), Kind.STRUCTURE, id)

    private fun dimensionPlace(label: String?, source: String): Place {
        val dim = label ?: tr("cobbledex-rei-emi-jei.spawn.dim.overworld")
        return Place("d:$dim", dim.replaceFirstChar { it.uppercase() }, tr("cobbledex-rei-emi-jei.spawn.anywhere"), Kind.DIMENSION, source)
    }

    /** Names from data can come in lowercase ("outer Kanto"); a row or heading starts with a capital. */
    fun capital(text: String): String = text.replaceFirstChar { it.uppercase() }

    private fun translated(key: String): String? = tr(key).takeIf { it != key }

    /** Short plain-language notes for a where-page row: when, how, and what kind of spot. */
    fun hintsFor(s: SpawnInfo): List<String> = buildList {
        when (SpawnPageModel.normalizeTime(s.timeRange)) {
            SpawnPageModel.TimeLabel.DAY -> add(tr("cobbledex-rei-emi-jei.spawn.hint.day"))
            SpawnPageModel.TimeLabel.NIGHT -> add(tr("cobbledex-rei-emi-jei.spawn.hint.night"))
            SpawnPageModel.TimeLabel.DAWN -> add(tr("cobbledex-rei-emi-jei.spawn.hint.dawn"))
            SpawnPageModel.TimeLabel.DUSK -> add(tr("cobbledex-rei-emi-jei.spawn.hint.dusk"))
            SpawnPageModel.TimeLabel.ODD -> add(tr("cobbledex-rei-emi-jei.spawn.hint.some_times"))
            SpawnPageModel.TimeLabel.ANY -> {}
        }
        when {
            s.weather.isThundering == true -> add(tr("cobbledex-rei-emi-jei.spawn.hint.thunder"))
            s.weather.isRaining == true -> add(tr("cobbledex-rei-emi-jei.spawn.hint.rain"))
            s.weather.isRaining == false -> add(tr("cobbledex-rei-emi-jei.spawn.hint.clear"))
        }
        if (s.isFishing) add(tr("cobbledex-rei-emi-jei.spawn.hint.fishing"))
        when (s.context.lowercase()) {
            "submerged" -> add(tr("cobbledex-rei-emi-jei.spawn.hint.underwater"))
            "surface" -> add(tr("cobbledex-rei-emi-jei.spawn.hint.surface"))
            "seafloor" -> add(tr("cobbledex-rei-emi-jei.spawn.hint.seafloor"))
        }
        if (s.fluid?.contains("lava") == true) add(tr("cobbledex-rei-emi-jei.spawn.hint.lava"))
        s.herd?.let { add(tr("cobbledex-rei-emi-jei.spawn.hint.herd", it.maxHerdSize)) }
        // a habitat is its own thing to look for, so it goes in the hint, not just the detail page
        s.habitat?.let { h ->
            add(tr("cobbledex-rei-emi-jei.spawn.hint.habitat", h.habitatName))
            if (h.phaseCount in 1 until h.totalPhases) add(tr("cobbledex-rei-emi-jei.spawn.hint.habitat_days", h.phaseCount, h.totalPhases))
        }
        SpawnPageModel.blockChips(s.neededBaseBlocks, s.neededNearbyBlocks, s.structures.isNotEmpty()).take(2).forEach { add(capital(it.label)) }
        SpawnPageModel.lightPhrase(s.minSkyLight, s.maxSkyLight, s.minLight, s.maxLight, s.canSeeSky)?.let { add(it) }
        s.moonPhase?.let { add(tr("cobbledex-rei-emi-jei.spawn.cond.moon", formatMoonPhase(it))) }
        if (s.isPokeSnack == true) add(tr("cobbledex-rei-emi-jei.spawn.hint.snack"))
        if (s.isSlimeChunk == true) add(tr("cobbledex-rei-emi-jei.spawn.hint.slime"))
    }

    fun specialLabel(kind: String): String {
        val key = "cobbledex-rei-emi-jei.spawn.special.${kind.lowercase()}"
        return translated(key) ?: titleCase(kind)
    }

    /**
     * The where-page for a species: one row per place, grouped by region, best odds first.
     * [specialWay] is the page number of the special-sources page, if there is one.
     */
    @Suppress("UNCHECKED_CAST")
    fun sections(
        ways: List<SpawnWays.SortedSpawnEntry>,
        specials: List<ObtainmentInfo>,
        specialWay: Int?,
        lookup: Lookup,
        bestToken: String? = null,
    ): List<Section> {
        val visits = LinkedHashMap<String, Pair<Place, MutableList<Visit>>>()
        fun add(place: Place, visit: Visit) {
            visits.getOrPut(place.key) { place to mutableListOf() }.second.add(visit)
        }
        // most of a region's places get the same visits, and with nine regions that's a million of them
        val same = HashMap<Any, Any>()
        for (way in ways) {
            for (s in way.sources.ifEmpty { listOf(way.spawn) }) {
                val hints = hintsFor(s)
                val habitatHint = s.habitat?.let { tr("cobbledex-rei-emi-jei.spawn.hint.habitat", it.habitatName) }
                for (place in placesFor(s, lookup)) {
                    // a habitat row is already named after the habitat
                    val own = if (place.kind == Kind.HABITAT) hints - habitatHint else hints
                    val visit = Visit(way.overallIndex, s.bucket, null, s.weight * place.scale.toFloat(), place.levels ?: s.levelRange.ifBlank { null }, own.filterNotNull() + place.notes)
                    add(place, same.getOrPut(visit) { visit } as Visit)
                }
            }
        }
        if (specialWay != null) {
            for (o in specials) {
                val kind = o.kind ?: continue
                val visit = Visit(specialWay, null, kind, 0f, o.level, emptyList())
                for (place in placesFor(o, lookup)) add(place, visit)
            }
        }

        val rows = visits.values.map { (place, list) ->
            val met = list.distinct()
            Row(shared.intern(place), same.getOrPut(met) { met } as List<Visit>, best = place.often || (bestToken != null && place.source == bestToken))
        }
        // starred places first, then the regions with the most places, whole dimensions last
        return rows.groupBy { it.place.region }
            .map { (heading, inRegion) -> Section(heading, collapse(heading, inRegion).sortedWith(rowOrder)) }
            .sortedWith(
                compareBy<Section> { it.vague }
                    .thenByDescending { s -> s.rows.any { it.best } }
                    .thenBy { s -> s.rows.minOf { it.rank }.toInt() }
                    .thenByDescending { it.places }
                    .thenBy { it.heading }
            )
    }

    private val rowOrder = compareByDescending<Row> { it.best }.thenBy { it.rank }.thenBy { it.place.kind == Kind.LAND }.thenBy { it.place.name }

    /**
     * A region with only a few rows keeps them. Otherwise places that only differ in their levels or
     * notes fold into one "N places" row, with the starred ones named and the rest in its hover.
     */
    fun collapse(heading: String, rows: List<Row>): List<Row> {
        if (rows.size <= FEW_ROWS) return rows
        return rows.groupBy { it.signature }.values.flatMap { alike ->
            if (alike.size < 3) return@flatMap alike
            val sorted = alike.sortedWith(rowOrder)
            val land = sorted.all { it.place.kind == Kind.LAND || it.place.kind == Kind.DIMENSION }
            val name = if (land) sorted.joinToString(", ") { it.place.name }
                else tr("cobbledex-rei-emi-jei.spawn.where.places_in", sorted.size, heading)
            val place = Place("g:$heading:${sorted.first().place.key}", heading, name, if (land) Kind.LAND else Kind.REGION, "")
            listOf(Row(place, sorted.flatMap { it.visits }.distinct(), sorted.any { it.best }, sorted))
        }
    }

    /** Splits sections into pages of at most [maxLines] lines, repeating a heading on the page it continues on. */
    fun paginate(sections: List<Section>, maxLines: Int, linesFor: (Row) -> Int): List<List<Section>> {
        val pages = mutableListOf<List<Section>>()
        var page = mutableListOf<Section>()
        var used = 0
        for (section in sections) {
            var chunk = mutableListOf<Row>()
            for (row in section.rows) {
                if (used > 0 && used + linesFor(row) + (if (chunk.isEmpty()) 1 else 0) > maxLines) {
                    if (chunk.isNotEmpty()) page.add(Section(section.heading, chunk))
                    pages.add(page)
                    page = mutableListOf()
                    chunk = mutableListOf()
                    used = 0
                }
                used += linesFor(row) + if (chunk.isEmpty()) 1 else 0
                chunk.add(row)
            }
            if (chunk.isNotEmpty()) page.add(Section(section.heading, chunk))
        }
        if (page.isNotEmpty()) pages.add(page)
        return pages
    }

    /**
     * Words a player might search to find the species: region names first, then the places themselves.
     * Mod names and "Anywhere" would match nearly everything, so they're left out.
     */
    fun searchTerms(sections: List<Section>): List<String> {
        val places = sections.flatMap { it.rows }.flatMap { r -> r.members.ifEmpty { listOf(r) } }.map { it.place }
        val anywhere = tr("cobbledex-rei-emi-jei.spawn.where.anywhere_in")
        val regions = places.filter { it.kind == Kind.REGION || it.kind == Kind.DIMENSION || it.kind == Kind.LAND }
            .map { it.region }.filter { it != anywhere }
        val names = places.filter { it.kind != Kind.DIMENSION && it.kind != Kind.OTHER && (it.kind != Kind.LAND || it.region == anywhere) }
            .map { it.name }
        return (regions + names).filter { it.isNotBlank() }.distinctBy { it.lowercase() }
    }

    /** The rarity of every natural row when they all agree, else null so each row says its own. */
    fun sharedBucket(sections: List<Section>): String? {
        val rows = sections.flatMap { it.rows }
        if (rows.any { it.special != null }) return null
        return rows.map { it.bucket }.distinct().singleOrNull()
    }

    /**
     * Packs [entries] into at most [maxLines] lines no wider than [maxWidth], joined by [sep] (with [color]
     * put back in front of it, since an entry may change colour). Returns the lines and how many didn't fit.
     */
    fun packLines(entries: List<String>, sep: String, maxWidth: Int, maxLines: Int, width: (String) -> Int, color: String = ""): Pair<List<String>, Int> {
        val lines = mutableListOf<String>()
        var cur = ""
        for ((i, e) in entries.withIndex()) {
            val next = if (cur.isEmpty()) e else "$cur$color$sep$e"
            if (cur.isEmpty() || width(next) <= maxWidth) {
                cur = next
                continue
            }
            lines += cur
            cur = e
            if (lines.size == maxLines) return lines to entries.size - i
        }
        if (cur.isNotEmpty()) lines += cur
        return lines to 0
    }

    /** "5-20" from "5-10", "12-20"; anything that isn't a number range is kept as written. */
    fun mergeLevels(ranges: List<String>): String? {
        if (ranges.isEmpty()) return null
        val ends = ranges.map { r -> r.split("-").map { it.trim().toIntOrNull() } }
        if (ends.any { e -> e.isEmpty() || e.size > 2 || e.any { it == null } }) return ranges.first()
        val lo = ends.minOf { it.first()!! }
        val hi = ends.maxOf { it.last()!! }
        return if (lo == hi) "$lo" else "$lo-$hi"
    }
}
