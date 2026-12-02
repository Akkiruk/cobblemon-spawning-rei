package com.cobbledex

/**
 * Collapses a species' raw spawn entries into the "ways" its spawn pages show.
 *
 * Two merge passes: [mergeVariantSpawns] folds form aspects together (Unown letters, Magikarp patterns),
 * then everything with the same [SpawnPageModel.displayGroupKey] becomes one page, so the where-page
 * and the detail pages always agree on how many ways there are.
 */
object SpawnWays {
    data class MergedSpawn(
        val spawn: SpawnInfo,
        val formVariants: List<String>,
        val sources: List<SpawnInfo> = listOf(spawn),
    )

    data class SortedSpawnEntry(
        /** Representative, with biomes/structures/multipliers unioned across the merged spawns. */
        val spawn: SpawnInfo,
        val formVariants: List<String>,
        val habitats: List<HabitatContext>,
        val overallIndex: Int,
        val overallTotal: Int,
        /** The raw spawns that went into this way, before any merging. */
        val sources: List<SpawnInfo> = listOf(spawn),
    )

    private val BUCKET_ORDER = listOf("common", "uncommon", "rare", "ultra-rare")

    fun bucketSortOrder(bucket: String): Int =
        BUCKET_ORDER.indexOf(bucket.lowercase()).let { if (it < 0) 99 else it }

    fun mergeVariantSpawns(spawns: List<SpawnInfo>): List<MergedSpawn> =
        spawns.groupBy { mergeKey(it) }.values.map { group ->
            val variants = group
                .filter { it.formAspects.isNotBlank() && !it.onOwnFormPage }
                .map { SpawnDisplayHelper.formatFormAspects(it.formAspects) }
                .distinct()
            MergedSpawn(group.first(), variants, group)
        }

    fun sorted(spawns: List<SpawnInfo>): List<SortedSpawnEntry> {
        val rawMerged = mergeVariantSpawns(spawns)
        // Every herd membership (one per herd, per biome variant, per bucket) collapses to a single
        // "in a herd" way; the real detail lives on the Herds tab.
        val (herdEntries, plainEntries) = rawMerged.partition { it.spawn.herd != null }
        val variantMerged = if (herdEntries.isEmpty()) plainEntries else {
            val where = herdEntries.mapNotNull { it.spawn.where }.reduceOrNull { a, b -> a + b }
            val first = herdEntries.first().spawn
            plainEntries + MergedSpawn(
                first.copy(
                    where = where, levelRange = where?.levels() ?: first.levelRange,
                    biomes = emptyList(), structures = emptyList(), dimensions = emptyList(),
                    neededNearbyBlocks = emptyList(), neededBaseBlocks = emptyList(),
                    anticondition = null, weightMultipliers = emptyList(), timeRange = null,
                    canSeeSky = null, minLight = null, maxLight = null, minSkyLight = null, maxSkyLight = null,
                    minY = null, maxY = null, moonPhase = null, isPokeSnack = null,
                    bucket = herdEntries.map { it.spawn.bucket }.minByOrNull { bucketSortOrder(it) } ?: "common",
                ),
                emptyList(),
                herdEntries.flatMap { it.sources },
            )
        }

        val merged = variantMerged.groupBy { SpawnPageModel.displayGroupKey(it.spawn) }.values.map { members ->
            val reps = members.map { it.spawn }
            val rep = reps.first().copy(
                biomes = reps.flatMap { it.biomes }.distinct(),
                structures = reps.flatMap { it.structures }.distinct(),
                neededNearbyBlocks = reps.flatMap { it.neededNearbyBlocks }.distinct(),
                neededBaseBlocks = reps.flatMap { it.neededBaseBlocks }.distinct(),
                weightMultipliers = reps.flatMap { it.weightMultipliers }.distinctBy { multipliersKey(listOf(it)) },
                minLureLevel = reps.mapNotNull { it.minLureLevel }.minOrNull(),
                weight = reps.maxOf { it.weight },
            ).let { rep ->
                val where = reps.mapNotNull { it.where }.reduceOrNull { a, b -> a + b } ?: return@let rep
                rep.copy(where = where, levelRange = where.levels() ?: rep.levelRange)
            }
            SortedSpawnEntry(
                rep,
                members.flatMap { it.formVariants }.distinct(),
                reps.mapNotNull { it.habitat }.distinctBy { it.habitatNameKey },
                0, 0,
                members.flatMap { it.sources },
            )
        }.sortedWith(
            compareBy<SortedSpawnEntry> { bucketSortOrder(it.spawn.bucket) }
                .thenBy { it.spawn.context }
                .thenByDescending { it.spawn.weight }
        )

        return merged.mapIndexed { i, e -> e.copy(overallIndex = i + 1, overallTotal = merged.size) }
    }

    private fun mergeKey(s: SpawnInfo): String =
        "${s.pokemon}|${s.bucket}|${s.weight}|${s.levelRange}|${s.context}|" +
            "${s.biomes.sorted()}|${s.timeRange}|${s.weather}|${s.dimensions.sorted()}|" +
            "${s.structures.sorted()}|${s.canSeeSky}|${s.minLight}|${s.maxLight}|" +
            "${s.minSkyLight}|${s.maxSkyLight}|${s.minY}|${s.maxY}|" +
            "${s.neededNearbyBlocks.sorted()}|${s.neededBaseBlocks.sorted()}|" +
            "${s.moonPhase}|${s.presets.sorted()}|${s.fluid}|${antiKey(s.anticondition)}|" +
            "${multipliersKey(s.weightMultipliers)}|${s.minLureLevel}|${s.conditionWarnings.sorted()}|" +
            "${s.isPokeSnack}|${s.isSlimeChunk}|${s.herd?.rosterKey()}|" +
            "${s.maxLureLevel}|${s.rodType}|${s.bait}|${s.minX}|${s.maxX}|${s.minZ}|${s.maxZ}|" +
            "${s.minHeight}|${s.maxHeight}|${s.spawnDrops.map { it.itemId }.sorted()}|" +
            "${s.habitat?.habitatNameKey}:${s.habitat?.phases}" + (s.where?.let { "|${it.hashCode()}" } ?: "")

    private fun antiKey(a: SpawnAntiCondition?): String {
        if (a == null || a.isEmpty) return ""
        return listOf(
            a.biomes.sorted().joinToString(","),
            a.structures.sorted().joinToString(","),
            a.neededBaseBlocks.sorted().joinToString(","),
            a.neededNearbyBlocks.sorted().joinToString(","),
            a.minY, a.maxY, a.timeRange,
            a.dimensions.sorted().joinToString(","),
            a.isRaining, a.isThundering, a.minLight, a.maxLight, a.moonPhase,
            a.minLureLevel, a.maxLureLevel, a.isSlimeChunk, a.isPokeSnack,
        ).joinToString("|") { it?.toString().orEmpty() }
    }

    private fun multipliersKey(multipliers: List<WeightMultiplier>): String =
        multipliers.joinToString(";") { m ->
            "${m.multiplier}:${m.conditionSummary}:" + m.conditionParts.joinToString(",") { p ->
                listOf(p.type, p.text.orEmpty(), p.number?.toString().orEmpty(), p.ids.sorted().joinToString("+")).joinToString("~")
            }
        }
}
