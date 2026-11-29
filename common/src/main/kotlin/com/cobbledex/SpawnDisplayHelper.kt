package com.cobbledex

import com.cobbledex.config.CobbleDexConfig
import net.minecraft.ChatFormatting
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.core.registries.Registries
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceLocation
import net.minecraft.tags.TagKey
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.biome.Biome
import java.util.concurrent.ConcurrentHashMap

object SpawnDisplayHelper {
    private data class CachedPokemonTooltip(
        val dataVersion: Long,
        val displayName: String,
        val lines: List<Component>,
    )

    private val pokemonTooltipCache = ConcurrentHashMap<String, CachedPokemonTooltip>()

    data class MergedSpawn(val spawn: SpawnInfo, val formVariants: List<String>)

    data class ChainLayoutResult(
        val layout: PanelLayout,
        val pokemonSlots: List<PokemonSlotDef>,
        val itemSlots: List<ItemSlotDef>,
    )

    data class EvolutionLayoutResult(
        val layout: PanelLayout,
        val pokemonSlots: List<PokemonSlotDef>,
        val itemSlots: List<ItemSlotDef>,
    )

    val BUCKET_COLORS = mapOf(
        "common" to 0xFF4CAF50.toInt(),
        "uncommon" to 0xFFFFC107.toInt(),
        "rare" to 0xFFFF5722.toInt(),
        "ultra-rare" to 0xFFE040FB.toInt()
    )

    private val BUCKET_ORDER = listOf("common", "uncommon", "rare", "ultra-rare")

    fun bucketColor(bucket: String): Int =
        BUCKET_COLORS[bucket.lowercase()] ?: 0xFFAAAAAA.toInt()

    fun bucketLabel(bucket: String): String = when (bucket.lowercase()) {
        "common" -> tr("cobbledex-rei-emi-jei.bucket.common")
        "uncommon" -> tr("cobbledex-rei-emi-jei.bucket.uncommon")
        "rare" -> tr("cobbledex-rei-emi-jei.bucket.rare")
        "ultra-rare" -> tr("cobbledex-rei-emi-jei.bucket.ultra_rare")
        else -> titleCase(bucket)
    }

    fun bucketSortOrder(bucket: String): Int =
        BUCKET_ORDER.indexOf(bucket.lowercase()).let { if (it < 0) 99 else it }

    // --- Spawn merge ---

    fun mergeVariantSpawns(spawns: List<SpawnInfo>): List<MergedSpawn> {
        val groups = spawns.groupBy { spawnMergeKey(it) }
        return groups.map { (_, group) ->
            val primary = group.first()
            val variants = group
                .filter { it.formAspects.isNotBlank() && !it.onOwnFormPage }
                .map { formatFormAspects(it.formAspects) }
                .distinct()
            MergedSpawn(primary, variants)
        }
    }

    private fun spawnMergeKey(s: SpawnInfo): String {
        return "${s.pokemon}|${s.bucket}|${s.weight}|${s.levelRange}|${s.context}|" +
            "${s.biomes.sorted()}|${s.timeRange}|${s.weather}|${s.dimensions.sorted()}|" +
            "${s.structures.sorted()}|${s.canSeeSky}|${s.minLight}|${s.maxLight}|" +
            "${s.minSkyLight}|${s.maxSkyLight}|${s.minY}|${s.maxY}|" +
            "${s.neededNearbyBlocks.sorted()}|${s.neededBaseBlocks.sorted()}|" +
            "${s.moonPhase}|${s.presets.sorted()}|${s.fluid}|${serializeAntiCondition(s.anticondition)}|" +
            "${serializeWeightMultipliers(s.weightMultipliers)}|${s.minLureLevel}|${s.conditionWarnings.sorted()}|" +
            "${s.isPokeSnack}|${s.isSlimeChunk}|${s.herd?.rosterKey()}|" +
            "${s.maxLureLevel}|${s.rodType}|${s.bait}|${s.minX}|${s.maxX}|${s.minZ}|${s.maxZ}|" +
            "${s.minHeight}|${s.maxHeight}|${s.spawnDrops.map { it.itemId }.sorted()}|" +
            "${s.habitat?.habitatNameKey}:${s.habitat?.phases}" + (s.where?.let { "|${it.hashCode()}" } ?: "")
    }

    private fun serializeAntiCondition(anticondition: SpawnAntiCondition?): String {
        if (anticondition == null || anticondition.isEmpty) return ""
        return listOf(
            anticondition.biomes.sorted().joinToString(","),
            anticondition.structures.sorted().joinToString(","),
            anticondition.neededBaseBlocks.sorted().joinToString(","),
            anticondition.neededNearbyBlocks.sorted().joinToString(","),
            anticondition.minY?.toString().orEmpty(),
            anticondition.maxY?.toString().orEmpty(),
            anticondition.timeRange.orEmpty(),
            anticondition.dimensions.sorted().joinToString(","),
            anticondition.isRaining?.toString().orEmpty(),
            anticondition.isThundering?.toString().orEmpty(),
            anticondition.minLight?.toString().orEmpty(),
            anticondition.maxLight?.toString().orEmpty(),
            anticondition.moonPhase.orEmpty(),
            anticondition.minLureLevel?.toString().orEmpty(),
            anticondition.maxLureLevel?.toString().orEmpty(),
            anticondition.isSlimeChunk?.toString().orEmpty(),
            anticondition.isPokeSnack?.toString().orEmpty(),
        ).joinToString("|")
    }

    private fun serializeWeightMultipliers(multipliers: List<WeightMultiplier>): String =
        multipliers.joinToString(";") { multiplier ->
            buildString {
                append(multiplier.multiplier)
                append(":")
                append(multiplier.conditionSummary)
                append(":")
                append(multiplier.conditionParts.joinToString(",") { part ->
                    listOf(
                        part.type,
                        part.text.orEmpty(),
                        part.number?.toString().orEmpty(),
                        part.ids.sorted().joinToString("+")
                    ).joinToString("~")
                })
            }
        }

    // --- Condition / location / exclusion builders ---

    fun buildConditions(spawn: SpawnInfo): List<String> {
        val list = mutableListOf<String>()
        for (warning in spawn.conditionWarnings) {
            list.add("[!] $warning")
        }
        spawn.timeRange?.let {
            val icon = when {
                it.contains("day", true) -> "\u2600 "
                it.contains("night", true) -> "\u263D "
                it.contains("dusk", true) || it.contains("dawn", true) -> "\u263C "
                else -> "\u23F0 "
            }
            list.add("$icon${formatTimeRange(it)}")
        }
        val weatherData = spawn.weather
        val weatherText = weatherData.displayText
        if (weatherData.isRaining != null || weatherData.isThundering != null) {
            val icon = when {
                weatherData.isThundering == true -> "\u26A1 "
                weatherData.isRaining == true -> "\u2602 "
                weatherData.isRaining == false -> "\u2600 "
                else -> ""
            }
            list.add("$icon$weatherText")
        }
        if (spawn.canSeeSky == true) list.add(tr("cobbledex-rei-emi-jei.spawn.cond.open_sky"))
        if (spawn.canSeeSky == false) list.add(tr("cobbledex-rei-emi-jei.spawn.cond.underground"))
        if (spawn.minSkyLight != null || spawn.maxSkyLight != null) {
            val min = spawn.minSkyLight ?: 0
            val max = spawn.maxSkyLight ?: 15
            when {
                min == 0 && max <= 7 -> list.add(tr("cobbledex-rei-emi-jei.spawn.cond.dark", max))
                min >= 8 -> list.add(tr("cobbledex-rei-emi-jei.spawn.cond.bright", min))
                else -> list.add(tr("cobbledex-rei-emi-jei.spawn.cond.sky_light_range", min, max))
            }
        }
        if (spawn.minLight != null || spawn.maxLight != null) {
            val min = spawn.minLight ?: 0
            val max = spawn.maxLight ?: 15
            if (max == 0) list.add(tr("cobbledex-rei-emi-jei.spawn.cond.no_light")) else list.add(tr("cobbledex-rei-emi-jei.spawn.cond.light_range", min, max))
        }
        if (spawn.minY != null || spawn.maxY != null) {
            when {
                spawn.minY != null && spawn.maxY != null -> list.add(tr("cobbledex-rei-emi-jei.spawn.cond.y_range", spawn.minY!!, spawn.maxY!!))
                spawn.minY != null -> list.add(tr("cobbledex-rei-emi-jei.spawn.cond.y_min", spawn.minY!!))
                spawn.maxY != null -> list.add(tr("cobbledex-rei-emi-jei.spawn.cond.y_max", spawn.maxY!!))
            }
        }
        spawn.moonPhase?.let { list.add(tr("cobbledex-rei-emi-jei.spawn.cond.moon", formatMoonPhase(it))) }
        if (spawn.isFishing) list.addAll(fishingLines(spawn))
        list.addAll(placementLines(spawn))
        return list
    }

    /** The lure, rod and bait a fishing spawn needs. */
    fun fishingLines(spawn: SpawnInfo): List<String> = buildList {
        val min = spawn.minLureLevel?.takeIf { it > 0 }
        add(when {
            spawn.maxLureLevel != null -> tr(
                "cobbledex-rei-emi-jei.spawn.cond.fishing_lure_range",
                WeightConditionParts.rangeText(min, spawn.maxLureLevel).orEmpty(),
            )
            min != null -> tr("cobbledex-rei-emi-jei.spawn.cond.fishing_lure", min)
            else -> tr("cobbledex-rei-emi-jei.spawn.cond.fishing")
        })
        spawn.rodType?.let { add(tr("cobbledex-rei-emi-jei.spawn.cond.rod", formatItemId(it))) }
        spawn.bait?.let { add(tr("cobbledex-rei-emi-jei.spawn.cond.bait", formatItemId(it))) }
    }

    /** World-coordinate limits, the space a spawn needs, and any drops of its own. */
    fun placementLines(spawn: SpawnInfo): List<String> = buildList {
        WeightConditionParts.rangeText(spawn.minX, spawn.maxX)?.let { add(tr("cobbledex-rei-emi-jei.spawn.cond.coord", "X", it)) }
        WeightConditionParts.rangeText(spawn.minZ, spawn.maxZ)?.let { add(tr("cobbledex-rei-emi-jei.spawn.cond.coord", "Z", it)) }
        WeightConditionParts.rangeText(spawn.minHeight, spawn.maxHeight)?.let { add(tr("cobbledex-rei-emi-jei.spawn.cond.space", it)) }
        if (spawn.spawnDrops.isNotEmpty()) {
            add(tr("cobbledex-rei-emi-jei.spawn.drops_here", spawn.spawnDrops.joinToString(", ") { formatItemId(it.itemId) }))
        }
    }


    fun buildExclusionLines(anti: SpawnAntiCondition): List<String> {
        val lines = mutableListOf<String>()
        if (anti.biomes.isNotEmpty()) {
            lines.add(tr("cobbledex-rei-emi-jei.spawn.excluded.biomes", anti.biomes.map { formatBiomeName(it) }.joinToString(", ")))
        }
        if (anti.structures.isNotEmpty()) {
            lines.add(tr("cobbledex-rei-emi-jei.spawn.excluded.structures", anti.structures.map { formatStructureName(it) }.joinToString(", ")))
        }
        if (anti.minY != null || anti.maxY != null) {
            val r = listOfNotNull(anti.minY?.let { "Y \u2265 $it" }, anti.maxY?.let { "Y \u2264 $it" })
            lines.add(tr("cobbledex-rei-emi-jei.spawn.excluded.height", r.joinToString(", ")))
        }
        if (anti.timeRange != null) {
            lines.add(tr("cobbledex-rei-emi-jei.spawn.excluded.time", formatTimeRange(anti.timeRange)))
        }
        if (anti.dimensions.isNotEmpty()) {
            lines.add(tr("cobbledex-rei-emi-jei.spawn.excluded.dimensions", anti.dimensions.map { formatDimension(it) }.joinToString(", ")))
        }
        if (anti.isThundering == true) {
            lines.add(tr("cobbledex-rei-emi-jei.spawn.excluded.weather", tr("cobbledex-rei-emi-jei.weather.thunder")))
        } else if (anti.isRaining == true) {
            lines.add(tr("cobbledex-rei-emi-jei.spawn.excluded.weather", tr("cobbledex-rei-emi-jei.weather.rain")))
        } else if (anti.isRaining == false) {
            lines.add(tr("cobbledex-rei-emi-jei.spawn.excluded.weather", tr("cobbledex-rei-emi-jei.weather.clear")))
        }
        if (anti.minLight != null || anti.maxLight != null) {
            val r = listOfNotNull(anti.minLight?.let { "\u2265 $it" }, anti.maxLight?.let { "\u2264 $it" })
            lines.add(tr("cobbledex-rei-emi-jei.spawn.excluded.light", r.joinToString(", ")))
        }
        if (anti.moonPhase != null) {
            lines.add(tr("cobbledex-rei-emi-jei.spawn.excluded.moon", formatMoonPhase(anti.moonPhase)))
        }
        WeightConditionParts.rangeText(anti.minLureLevel, anti.maxLureLevel)?.let {
            lines.add(tr("cobbledex-rei-emi-jei.spawn.excluded.lure", it))
        }
        if (anti.isSlimeChunk == true) lines.add(tr("cobbledex-rei-emi-jei.spawn.excluded.slime_chunk"))
        if (anti.isPokeSnack == true) lines.add(tr("cobbledex-rei-emi-jei.spawn.excluded.poke_snack"))
        return lines
    }

    // --- Formatting ---

    fun formatWeight(weight: Float): String =
        if (weight == weight.toLong().toFloat()) weight.toLong().toString() else "%.1f".format(weight)

    fun formatDimension(dim: String): String = when (dim.lowercase()) {
        "minecraft:overworld" -> tr("cobbledex-rei-emi-jei.dimension.overworld")
        "minecraft:the_nether" -> tr("cobbledex-rei-emi-jei.dimension.nether")
        "minecraft:the_end" -> tr("cobbledex-rei-emi-jei.dimension.the_end")
        else -> formatId(dim)
    }

    fun formatFormAspects(aspects: String): String =
        aspects.split(" ").filter { it.isNotBlank() }.map { formatAspect(it) }.distinct().joinToString(", ")

    // --- Text layout ---

    fun clip(text: String, maxLen: Int): String =
        if (text.length > maxLen) text.take(maxLen - 1) + "\u2026" else text

    fun clipToWidth(font: net.minecraft.client.gui.Font, text: String, maxWidth: Int): String {
        if (maxWidth <= 0) return ""
        if (font.width(text) <= maxWidth) return text
        val ellipsis = "\u2026"
        val ellipsisW = font.width(ellipsis)
        if (maxWidth <= ellipsisW) return ellipsis
        var end = text.length
        while (end > 0) {
            val sub = text.substring(0, end)
            if (font.width(sub) + ellipsisW <= maxWidth) return sub + ellipsis
            end--
        }
        return ellipsis
    }

    fun wrapToWidth(font: net.minecraft.client.gui.Font, text: String, maxWidth: Int): List<String> {
        if (maxWidth <= 0) return listOf(clipToWidth(font, text, maxWidth.coerceAtLeast(1)))
        if (font.width(text) <= maxWidth) return listOf(text)
        val items = text.split(", ")
        val lines = mutableListOf<String>()
        var current = ""
        for (item in items) {
            // A single comma-segment wider than the panel (e.g. a herd/habitat sentence with no
            // commas) is word-wrapped rather than clipped, so prose never truncates mid-word.
            if (font.width(item) > maxWidth) {
                if (current.isNotEmpty()) { lines.add(current); current = "" }
                lines.addAll(wrapText(font, item, maxWidth))
                continue
            }
            val next = if (current.isEmpty()) item else "$current, $item"
            if (font.width(next) > maxWidth && current.isNotEmpty()) {
                lines.add(current)
                current = item
            } else {
                current = next
            }
        }
        if (current.isNotEmpty()) lines.add(current)
        return if (lines.isEmpty()) listOf(text) else lines
    }

    fun wrapText(font: net.minecraft.client.gui.Font, text: String, maxWidth: Int): List<String> {
        if (maxWidth <= 0) return listOf(clipToWidth(font, text, maxWidth.coerceAtLeast(1)))
        if (font.width(text) <= maxWidth) return listOf(text)
        val words = text.split(" ")
        val lines = mutableListOf<String>()
        var current = ""
        for (word in words) {
            val clipped = if (font.width(word) > maxWidth) clipToWidth(font, word, maxWidth) else word
            val next = if (current.isEmpty()) clipped else "$current $clipped"
            if (font.width(next) > maxWidth && current.isNotEmpty()) {
                lines.add(current)
                current = clipped
            } else {
                current = next
            }
        }
        if (current.isNotEmpty()) lines.add(current)
        return if (lines.isEmpty()) listOf(text) else lines
    }

    /** The one place panel width gets clamped: max of the candidates, held within the viewer bounds. */
    internal fun computePanelWidth(vararg candidates: Int): Int {
        return (candidates.maxOrNull() ?: PanelLayout.MIN_WIDTH)
            .coerceIn(PanelLayout.MIN_WIDTH, PanelLayout.MAX_WIDTH)
    }

    private fun measureHeaderWidth(
        font: Font,
        leftText: String,
        rightText: String,
        leftX: Int = PanelLayout.PADDING + 22,
        gap: Int = 8
    ): Int {
        return leftX + font.width(leftText) + gap + font.width(rightText) + PanelLayout.PADDING
    }

    private fun drawSplitRow(
        layout: PanelLayout,
        leftX: Int,
        leftText: String,
        rightText: String,
        leftColor: Int,
        rightColor: Int,
        yPos: Int = layout.y,
        gap: Int = 8,
        minLeftWidth: Int = 52,
        minRightWidth: Int = 28
    ) {
        val rightEdge = layout.right
        if (rightText.isBlank()) {
            layout.clippedAt(leftX, yPos, leftText, (rightEdge - leftX).coerceAtLeast(1), leftColor)
            return
        }

        val maxRightWidth = (rightEdge - leftX - gap - minLeftWidth).coerceAtLeast(minRightWidth)
        val clippedRight = clipToWidth(layout.font, rightText, maxRightWidth)
        val rightWidth = layout.font.width(clippedRight)
        val leftMaxWidth = (rightEdge - leftX - gap - rightWidth).coerceAtLeast(1)

        layout.clippedAt(leftX, yPos, leftText, leftMaxWidth, leftColor)
        layout.clippedRightAt(yPos, rightText, maxRightWidth, rightColor)
    }

    /**
     * Marks a panel whose data came only from this client's files while connected to a server that
     * may not share them.
     *
     * Attached as a hover zone over the panel header rather than a printed line: tooltip zones cost
     * no vertical space, so this cannot desynchronise a page's built height from its measured
     * height - the failure mode that produces panels overflowing their frame. [headerHeight]
     * should match the header block's own height so the zone doesn't reach into the first content
     * row and shadow a more specific tooltip there - [PanelLayout.addBackgroundTooltipZone] still
     * lets a later, more specific zone win either way; this just keeps the zone honest.
     */
    internal fun addSourceCaveat(layout: PanelLayout, tier: DataSourceTier, width: Int, headerHeight: Int = 36) {
        val caveat = DataAvailability.caveatFor(tier) ?: return
        layout.addBackgroundTooltipZone(
            0, 0, width, headerHeight,
            listOf(Component.literal("§e▲ §7$caveat")),
        )
    }

    private fun drawHeader(
        layout: PanelLayout,
        leftText: String,
        rightText: String,
        rightColor: Int,
        dividerY: Int,
        leftX: Int = PanelLayout.PADDING + 22,
        yPos: Int = 6,
        leftColor: Int = 0xFFFFFF,
        gap: Int = 8
    ) {
        drawSplitRow(
            layout = layout,
            leftX = leftX,
            leftText = leftText,
            rightText = rightText,
            leftColor = leftColor,
            rightColor = rightColor,
            yPos = yPos,
            gap = gap,
            minLeftWidth = 56,
            minRightWidth = 36
        )
        layout.fill(PanelLayout.PADDING, dividerY, layout.right, dividerY + 1, DexColors.DIVIDER)
    }

    // --- Display spawn builder (shared across REI/JEI/EMI) ---
    //
    // Two merge passes: mergeVariantSpawns collapses form aspects (Unown letters, Magikarp patterns);
    // then everything with the same SpawnPageModel.displayGroupKey is unioned into one page, so the
    // index's "N ways to spawn" count matches the number of detail pages exactly.

    data class SortedSpawnEntry(
        val spawn: SpawnInfo,               // representative, with biomes/structures/mults unioned
        val formVariants: List<String>,
        val habitats: List<HabitatContext>,
        val overallIndex: Int,
        val overallTotal: Int,
    )

    fun buildSortedSpawns(spawns: List<SpawnInfo>): List<SortedSpawnEntry> {
        val rawMerged = mergeVariantSpawns(spawns)
        // Every herd-membership entry (one per herd, per biome variant, per bucket) collapses to a
        // single "in a herd" row on the spawn page; the real detail lives on the Herds tab.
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
            )
        }
        val groups = variantMerged.groupBy { SpawnPageModel.displayGroupKey(it.spawn) }

        val merged = groups.values.map { members ->
            val reps = members.map { it.spawn }
            val rep = reps.first().copy(
                biomes = reps.flatMap { it.biomes }.distinct(),
                structures = reps.flatMap { it.structures }.distinct(),
                neededNearbyBlocks = reps.flatMap { it.neededNearbyBlocks }.distinct(),
                neededBaseBlocks = reps.flatMap { it.neededBaseBlocks }.distinct(),
                weightMultipliers = reps.flatMap { it.weightMultipliers }.distinctBy { serializeWeightMultipliers(listOf(it)) },
                minLureLevel = reps.mapNotNull { it.minLureLevel }.minOrNull(),
                weight = reps.maxOf { it.weight },
            ).let { rep ->
                val where = reps.mapNotNull { it.where }.reduceOrNull { a, b -> a + b } ?: return@let rep
                rep.copy(where = where, levelRange = where.levels() ?: rep.levelRange)
            }
            Triple(rep, members.flatMap { it.formVariants }.distinct(), reps.mapNotNull { it.habitat }.distinctBy { it.habitatNameKey })
        }.sortedWith(
            compareBy<Triple<SpawnInfo, List<String>, List<HabitatContext>>> { bucketSortOrder(it.first.bucket) }
                .thenBy { it.first.context }
                .thenByDescending { it.first.weight }
        )

        return merged.mapIndexed { i, (rep, forms, habitats) ->
            SortedSpawnEntry(rep, forms, habitats, i + 1, merged.size)
        }
    }

    // --- Biome tooltip builder ---

    private fun resolveBiomeTag(tagId: String): List<String> {
        val clean = tagId.removePrefix("#")
        val loc = ResourceLocation.tryParse(clean) ?: return emptyList()
        val tagKey = TagKey.create(Registries.BIOME, loc)
        val registry = Minecraft.getInstance().connection?.registryAccess()
            ?.registryOrThrow(Registries.BIOME) ?: return emptyList()
        val tag = registry.getTag(tagKey)
        if (tag.isEmpty) return emptyList()
        return tag.get().map { holder ->
            holder.unwrapKey().map { it.location().toString() }.orElse("")
        }.filter { it.isNotEmpty() }.sorted()
    }

    private fun translateBiomeId(id: String): String {
        val loc = ResourceLocation.tryParse(id) ?: return titleCase(id)
        val key = "biome.${loc.namespace}.${loc.path}"
        val translated = tr(key)
        return if (translated != key) translated else titleCase(loc.path.replace("_", " "))
    }

    private fun buildSingleBiomeTooltip(biomeId: String): List<Component> {
        val lines = mutableListOf<Component>()
        val pretty = formatBiomeName(biomeId)

        if (biomeId.startsWith("#")) {
            lines.add(Component.literal("§e§l$pretty"))
            val resolved = resolveBiomeTag(biomeId)
            if (resolved.isNotEmpty()) {
                for (id in resolved) {
                    lines.add(Component.literal("  §7${translateBiomeId(id)}"))
                }
            } else {
                lines.add(Component.literal("  §8${biomeId.removePrefix("#")}"))
            }
        } else {
            lines.add(Component.literal("§f${translateBiomeId(biomeId)}"))
            lines.add(Component.literal("§8$biomeId"))
        }

        return lines
    }

    // --- Ability / Move tooltip builders ---

    private fun abilityDescKey(name: String): String =
        "cobblemon.ability.${name.lowercase().replace(" ", "").replace("-", "").replace("_", "")}.desc"

    private fun buildAbilityTooltip(ability: String, hidden: Boolean = false): List<Component> {
        val lines = mutableListOf<Component>()
        val displayName = formatAbilityName(ability)
        // info.hidden_ability ("(HA)") already carries its own parens for the compact ability-list
        // tag - wrapping it in another pair here is what produced "((HA))" on hover. The tooltip
        // has room to spell it out, so it uses its own unparenthesized string instead of reusing
        // that key.
        val label = if (hidden) "$displayName §7(${tr("cobbledex-rei-emi-jei.info.hidden_ability_full")})" else displayName
        lines.add(Component.literal("§b§l$label"))
        val descKey = abilityDescKey(ability)
        val desc = tr(descKey)
        if (desc != descKey) lines.add(Component.literal("§7$desc"))
        return lines
    }

    private fun buildMoveTooltip(move: MoveDetail, entry: MoveEntry? = null): List<Component> {
        val lines = mutableListOf<Component>()
        val moveKey = "cobblemon.move.${move.name}"
        val displayName = tr(moveKey).let { if (it == moveKey) titleCase(move.name) else it }
        lines.add(Component.literal("§f§l$displayName"))
        lines.add(Component.literal("§e${titleCase(move.type)} §7\u2022 §e${titleCase(move.category)}"))
        val pow = if (move.power > 0) "${move.power}" else "-"
        val acc = if (move.accuracy > 0) "${move.accuracy}" else "-"
        lines.add(Component.literal("§7Power: §f$pow §7| Acc: §f$acc §7| PP: §f${move.pp}"))
        if (entry != null) {
            if (entry.isLevelUp) lines.add(Component.literal("§a✦ §7" + tr("cobbledex-rei-emi-jei.moves.tt_level", moveLevelText(entry.levelUpLevels))))
            if (entry.egg) lines.add(Component.literal("§a✦ §7" + tr("cobbledex-rei-emi-jei.moves.tt_egg")))
            if (entry.tutor) lines.add(Component.literal("§a✦ §7" + tr("cobbledex-rei-emi-jei.moves.tt_tutor")))
            if (entry.tm) lines.add(Component.literal("§a✦ §7" + tr("cobbledex-rei-emi-jei.moves.tt_tm")))
            if (entry.legacy) lines.add(Component.literal("§a✦ §7" + tr("cobbledex-rei-emi-jei.moves.tt_legacy")))
        }
        val descKey = "cobblemon.move.${move.name}.desc"
        val desc = tr(descKey)
        if (desc != descKey) {
            lines.add(Component.literal(""))
            // Wrap long move descriptions into multiple tooltip lines (~40 chars each)
            val words = desc.split(" ")
            var current = ""
            for (word in words) {
                val next = if (current.isEmpty()) word else "$current $word"
                if (next.length > 40 && current.isNotEmpty()) {
                    lines.add(Component.literal("§7$current"))
                    current = word
                } else current = next
            }
            if (current.isNotEmpty()) lines.add(Component.literal("§7$current"))
        }
        return lines
    }

    // --- Tooltip builder (shared across REI/JEI) ---

    fun buildPokemonTooltipLines(speciesName: String, displayName: String): List<Component> {
        val normalized = SpeciesNameNormalizer.normalize(speciesName)
        val version = SpawnDataIndex.dataVersion
        pokemonTooltipCache[normalized]?.let { cached ->
            if (cached.dataVersion == version && cached.displayName == displayName) return cached.lines
        }

        val lines = mutableListOf<Component>()
        lines.add(tooltipLine(displayName, ChatFormatting.WHITE))
        val queries = SpawnDataIndex.currentQueries()
        val species = PokemonItemCache.resolveSpecies(normalized)
        if (species != null) {
            lines.add(tooltipLine(tr("cobbledex-rei-emi-jei.tooltip.pokedex_number", species.nationalPokedexNumber), ChatFormatting.GRAY))
        }
        val info = queries.getSpeciesInfo(normalized)
        if (info != null) {
            // Show base species for forms
            if (info.isForm && info.baseSpeciesName != null) {
                lines.add(tooltipLine(tr("cobbledex-rei-emi-jei.tooltip.form_of", formatSpeciesName(info.baseSpeciesName)), ChatFormatting.DARK_GRAY))
            }

            val typeLine = tooltipLine(formatTypeName(info.primaryType), ChatFormatting.YELLOW)
            info.secondaryType?.let {
                typeLine.append(tooltipLine(" / ", ChatFormatting.GRAY))
                typeLine.append(tooltipLine(formatTypeName(it), ChatFormatting.YELLOW))
            }
            lines.add(typeLine)

            val labelBadges = info.labels?.filter { it in RARITY_LABELS }
            if (!labelBadges.isNullOrEmpty()) {
                val badge = labelBadges.joinToString(", ") {
                    tr("cobbledex-rei-emi-jei.label.${it}")
                }
                lines.add(tooltipLine(badge, ChatFormatting.LIGHT_PURPLE))
            }
        }

        val counts = mutableListOf<Component>()
        val spawns = queries.getSpawnsFor(normalized)
        if (spawns.isNotEmpty()) counts.add(tooltipLine(tr("cobbledex-rei-emi-jei.tooltip.spawns", buildSortedSpawns(spawns).size), ChatFormatting.GREEN))
        val evosFrom = queries.getEvolutionsFrom(normalized)
        val evosTo = queries.getEvolutionsTo(normalized)
        val evoCount = evosFrom.size + evosTo.size
        if (evoCount > 0) counts.add(tooltipLine(tr("cobbledex-rei-emi-jei.tooltip.evos", evoCount), ChatFormatting.GOLD))
        val dropCount = info?.drops?.size ?: 0
        if (dropCount > 0) counts.add(tooltipLine(tr("cobbledex-rei-emi-jei.tooltip.drops", dropCount), ChatFormatting.AQUA))
        val obtainments = queries.getObtainmentFor(normalized)
        if (obtainments.isNotEmpty()) counts.add(tooltipLine(tr("cobbledex-rei-emi-jei.tooltip.obtainment", obtainments.size), ChatFormatting.LIGHT_PURPLE))
        if (counts.isNotEmpty()) {
            val countLine = Component.empty()
            counts.forEachIndexed { index, count ->
                if (index > 0) countLine.append(tooltipLine(" | ", ChatFormatting.GRAY))
                countLine.append(count)
            }
            lines.add(countLine)
        }

        pokemonTooltipCache[normalized] = CachedPokemonTooltip(version, displayName, lines)
        return lines
    }

    private fun tooltipLine(text: String, color: ChatFormatting) =
        Component.literal(text).withStyle(color)

    // --- Spawn layout builder (single source of truth for measure + render) ---

    data class SpawnLayoutResult(
        val layout: PanelLayout,
        val itemSlots: List<ItemSlotDef>,
        val categoryLinks: List<CategoryLinkDef> = emptyList(),
    )

    private fun bandLabel(layout: PanelLayout, key: String, color: Int = 0xFFE8E8E8.toInt()) {
        layout.text(PanelLayout.PADDING, tr(key), color)
        layout.line()
    }

    private fun bandRule(layout: PanelLayout) {
        layout.gap(2)
        layout.fill(PanelLayout.PADDING, layout.y, layout.right, layout.y + 1, DexColors.DIVIDER_FAINT)
        layout.gap(4)
    }

    /** Up to [visible] friendly names, then `\u2026 +N more \u25BE` with the full list on hover. */
    private fun collapsedList(
        layout: PanelLayout, x: Int, maxWidth: Int, items: List<String>, color: Int,
        visible: Int = 5, perItemTooltip: ((Int) -> List<Component>)? = null,
    ) {
        if (items.isEmpty()) return
        val shown = items.take(visible)
        val placements = layout.wrappedItemsWithPositions(x, shown, ", ", maxWidth, color)
        perItemTooltip?.let { tt ->
            placements.forEachIndexed { i, p ->
                layout.addTooltipZone(p.x, p.y, p.width, PanelLayout.LINE_HEIGHT, tt(i))
            }
        }
        if (items.size > visible) {
            val moreText = tr("cobbledex-rei-emi-jei.spawn.more", items.size - visible)
            val moreY = layout.y
            layout.text(x, moreText, 0xFF9999AA.toInt())
            layout.line()
            val full = items.indices.map { i ->
                perItemTooltip?.invoke(i)?.firstOrNull()
                    ?: Component.literal(items[i]).withStyle { it.withColor(color) }
            }
            layout.addTooltipZone(x, moreY, layout.font.width(moreText), PanelLayout.LINE_HEIGHT, full)
        }
    }

    /** The places region by region, then whatever land has none under the biomes it needs. */
    private fun whereLines(layout: PanelLayout, where: SpawnWhere, spawn: SpawnInfo, x: Int) {
        val width = layout.right - x
        for (region in where.regions.filter { it.places.isNotEmpty() }) {
            layout.text(x, region.displayName, 0xFF88CCFF.toInt())
            layout.line()
            collapsedList(
                layout, x + 6, width - 6,
                region.places.map { (if (it.often) "\u2605 " else "") + "${it.name} (${rangeText(it.levels)})" },
                0xFFCCA066.toInt(), visible = 4,
                perItemTooltip = { i -> placeTooltip(region, region.places[i]) },
            )
        }
        if (where.places.any { it.often }) {
            layout.wrapped(x, tr("cobbledex-rei-emi-jei.spawn.where.often"), width, 0xFF9999AA.toInt())
        }
        if (where.places.isNotEmpty() && where.places.all { it.spots }) {
            layout.wrapped(x, tr("cobbledex-rei-emi-jei.spawn.where.spots"), width, 0xFFCC9999.toInt())
        }
        val other = where.regions.filter { it.other }
        if (other.isEmpty()) return
        val levels = other.map { it.otherLevels }
        layout.wrapped(x, other.joinToString(", ") { it.otherName } + "  " + levelText(rangeText(levels.minOf { it.first }..levels.maxOf { it.last })),
            width, 0xFF88CCFF.toInt())
        // the places' own tags say nothing out there
        val biomes = SpawnPageModel.splitBiomes(spawn.biomes).climateOrConcrete.filterNot { it.removePrefix("#").startsWith("cobbleterrain:") }
        collapsedList(
            layout, x + 6, width - 6, biomes.map { formatBiomeName(it) }, 0xFFAAAAAA.toInt(), visible = 3,
            perItemTooltip = { i -> buildSingleBiomeTooltip(biomes[i]) },
        )
    }

    private fun placeTooltip(region: RegionWhere, place: PlaceHit): List<Component> = buildList {
        add(Component.literal("§f" + tr("cobbledex-rei-emi-jei.spawn.where.place", place.name, region.displayName)))
        add(Component.literal("§7" + levelText(rangeText(place.levels))))
        if (place.often) add(Component.literal("§6" + tr("cobbledex-rei-emi-jei.spawn.where.often")))
        if (place.spots) add(Component.literal("§7" + tr("cobbledex-rei-emi-jei.spawn.where.spots")))
        if (place.late) add(Component.literal("§7" + tr("cobbledex-rei-emi-jei.spawn.where.late")))
        place.sky?.let { add(Component.literal("§7" + tr("cobbledex-rei-emi-jei.spawn.where.sky_$it"))) }
    }

    private fun timeLine(t: SpawnPageModel.TimeLabel): String? = when (t) {
        SpawnPageModel.TimeLabel.DAY -> tr("cobbledex-rei-emi-jei.spawn.time.day")
        SpawnPageModel.TimeLabel.NIGHT -> tr("cobbledex-rei-emi-jei.spawn.time.night")
        SpawnPageModel.TimeLabel.DAWN -> tr("cobbledex-rei-emi-jei.spawn.time.dawn")
        SpawnPageModel.TimeLabel.DUSK -> tr("cobbledex-rei-emi-jei.spawn.time.dusk")
        SpawnPageModel.TimeLabel.ANY, SpawnPageModel.TimeLabel.ODD -> null
    }

    private fun weatherLine(spawn: SpawnInfo): String? = when {
        spawn.weather.isThundering == true -> tr("cobbledex-rei-emi-jei.weather.thunder")
        spawn.weather.isRaining == true -> tr("cobbledex-rei-emi-jei.weather.rain")
        spawn.weather.isRaining == false -> tr("cobbledex-rei-emi-jei.weather.clear")
        else -> null
    }

    private fun multiplierLine(wm: WeightMultiplier): Pair<String, Boolean> {
        val arrow = if (wm.multiplier < 1f) "\u25BC" else if (wm.multiplier > 1f) "\u25B2" else "\u25CF"
        SpawnPageModel.phraseMultiplier(wm)?.let { return "$arrow ${it.text}" to it.spatial }
        return "$arrow ${formatWeight(wm.multiplier)}x ${wm.displayConditionSummary()}" to false
    }

    fun buildSpawnLayout(
        speciesName: String,
        spawn: SpawnInfo,
        mergedFormVariants: List<String>,
        habitats: List<HabitatContext>,
        spawnIndex: Int,
        spawnTotal: Int,
    ): SpawnLayoutResult {
        val font = Minecraft.getInstance().font
        val padding = PanelLayout.PADDING
        val nameX = PanelLayout.TEXT_START_X + 6
        val name = formatSpeciesName(speciesName)
        val lvText = levelText(spawn.levelRange)
        val bucketText = bucketLabel(spawn.bucket).uppercase()
        val bColor = bucketColor(spawn.bucket)

        val formTag: String? = when {
            mergedFormVariants.isEmpty() -> null
            mergedFormVariants.size > 3 -> tr("cobbledex-rei-emi-jei.spawn.forms_n", mergedFormVariants.size)
            else -> mergedFormVariants.joinToString(", ")
        }

        val split = SpawnPageModel.splitBiomes(spawn.biomes)
        val antiSplit = SpawnPageModel.interpretAnti(spawn.anticondition)
        val categoryLinks = mutableListOf<CategoryLinkDef>()
        val hasStructure = spawn.structures.isNotEmpty()
        val chips = SpawnPageModel.blockChips(spawn.neededBaseBlocks, spawn.neededNearbyBlocks, hasStructure)
        val mults = if (CobbleDexConfig.get().showSpawnWeights)
            spawn.weightMultipliers.map { multiplierLine(it) } else emptyList()

        val width = computePanelWidth(
            nameX + font.width(name) + (formTag?.let { font.width(" \u2039$it\u203A") } ?: 0) + padding,
            padding + font.width(name) + 8 + font.width(lvText) + padding,
            216,
        )
        val layout = PanelLayout(width)
        val right = layout.right
        val contentW = right - padding
        val itemSlots = mutableListOf<ItemSlotDef>()

        // ---------- header ----------
        var hx = nameX
        layout.textAt(hx, 6, name, 0xFFFFFFFF.toInt())
        hx += font.width(name)
        if (formTag != null) {
            val tagStr = " \u2039$formTag\u203A"
            val tagClipped = clipToWidth(font, tagStr, (right - hx - font.width(lvText) - 6).coerceAtLeast(8))
            layout.textAt(hx, 6, tagClipped, 0xFF9999AA.toInt())
            if (mergedFormVariants.size > 3) {
                layout.addTooltipZone(hx, 6, font.width(tagClipped), PanelLayout.LINE_HEIGHT,
                    listOf(Component.literal(mergedFormVariants.joinToString(", ")).withStyle { it.withColor(0xDDDDDD) }))
            }
        }
        layout.textRightAt(6, lvText, 0xFF0099FF.toInt())
        layout.textAt(nameX, 18, bucketText, bColor)
        layout.fill(padding, 30, right, 31, DexColors.DIVIDER)
        addSourceCaveat(layout, SpawnDataIndex.spawnSourceTier, width, headerHeight = 30)
        layout.skipTo(35)

        val indentX = PanelLayout.INDENT_X

        // ---------- WHERE ----------
        val where = spawn.where
        val biomeIds = if (where == null) split.climateOrConcrete else emptyList()
        val extraDims = spawn.dimensions.filter { !it.contains("overworld") }
        val posLine = if (spawn.context != "grounded" && spawn.context != "fishing") spawn.displayContext else null
        val spatialMults = mults.filter { it.second }
        val placement = placementLines(spawn)
        val altLine = when {
            spawn.minY != null && spawn.maxY != null -> tr("cobbledex-rei-emi-jei.spawn.cond.y_range", spawn.minY!!, spawn.maxY!!)
            spawn.minY != null -> tr("cobbledex-rei-emi-jei.spawn.cond.y_min", spawn.minY!!)
            spawn.maxY != null -> tr("cobbledex-rei-emi-jei.spawn.cond.y_max", spawn.maxY!!)
            else -> null
        }
        val lavaLine = if (spawn.fluid?.contains("lava") == true && spawn.context != "submerged")
            tr("cobbledex-rei-emi-jei.spawn.special.in_fluid", tr("cobbledex-rei-emi-jei.fluid.lava")) else null
        val habitatList = habitats.ifEmpty { listOfNotNull(spawn.habitat) }
        val noBiomeOrStructure = where == null && biomeIds.isEmpty() && spawn.structures.isEmpty()
        // Whole-dimension tags: "Overworld" only earns a line when it's the only "where" there is.
        val pureOverworld = split.hasOverworld && noBiomeOrStructure && split.dimensions.isEmpty()
        val dimLabels = when {
            pureOverworld -> listOf(tr("cobbledex-rei-emi-jei.spawn.anywhere_overworld"))
            split.hasOverworld && noBiomeOrStructure && split.dimensions.isNotEmpty() ->
                listOf(tr("cobbledex-rei-emi-jei.spawn.dim.overworld")) + split.dimensions
            where != null -> emptyList()
            else -> split.dimensions
        }
        val whereHas = biomeIds.isNotEmpty() || spawn.structures.isNotEmpty() || dimLabels.isNotEmpty() ||
            extraDims.isNotEmpty() || posLine != null || altLine != null || lavaLine != null ||
            habitatList.isNotEmpty() || antiSplit.positiveWhere.isNotEmpty() ||
            where != null || spawn.isPokeSnack == true || spawn.herd != null || spatialMults.isNotEmpty() ||
            placement.isNotEmpty()
        if (whereHas) {
            bandLabel(layout, "cobbledex-rei-emi-jei.spawn.band.where")
            for (h in habitatList) {
                h.displayLines().forEachIndexed { i, line ->
                    layout.wrapped(indentX, line, contentW, if (i == 0) 0xFFCCA066.toInt() else 0xFFAAAAAA.toInt())
                }
            }
            where?.let { whereLines(layout, it, spawn, indentX) }
            if (biomeIds.isNotEmpty()) {
                // The biome with clearly better odds is pulled to the front and marked with a star;
                // its tooltip explains why. Every biome is still listed - nothing is dropped.
                val best = if (CobbleDexConfig.get().showBestBiome)
                    SpawnDataIndex.bestSpawnBiomeForWay(spawn) else null
                val orderedBiomes = if (best != null)
                    listOf(best) + biomeIds.filterNot { it == best } else biomeIds
                val labels = orderedBiomes.map { token ->
                    val name = formatBiomeName(token)
                    if (token == best) "★ $name" else name
                }
                collapsedList(
                    layout, indentX, right - indentX,
                    labels, 0xFFCCA066.toInt(), visible = 5,
                    perItemTooltip = { i ->
                        val token = orderedBiomes[i]
                        if (token == best)
                            buildSingleBiomeTooltip(token) + listOf(
                                Component.literal(""),
                                Component.literal("§6★ §f" + tr("cobbledex-rei-emi-jei.spawn.biome_best.title")),
                                Component.literal("§7" + tr("cobbledex-rei-emi-jei.spawn.biome_best.tooltip")),
                            )
                        else buildSingleBiomeTooltip(token)
                    },
                )
            }
            if (spawn.structures.isNotEmpty()) {
                collapsedList(
                    layout, indentX, right - indentX,
                    spawn.structures.map { formatStructureName(it) }, 0xFFCCB080.toInt(), visible = 4,
                )
            }
            val dimColor = if (noBiomeOrStructure) 0xFFCCA066.toInt() else 0xFFAAAAAA.toInt()
            dimLabels.forEach { d ->
                val text = if (noBiomeOrStructure) d else tr("cobbledex-rei-emi-jei.spawn.in_dim", d)
                layout.wrapped(indentX, text, contentW, dimColor)
            }
            extraDims.forEach {
                layout.wrapped(indentX, tr("cobbledex-rei-emi-jei.spawn.in_dim", formatDimension(it)), contentW, 0xFFAAAAAA.toInt())
            }
            posLine?.let { layout.wrapped(indentX, it, contentW, 0xFFAAAAAA.toInt()) }
            lavaLine?.let { layout.wrapped(indentX, it, contentW, 0xFFCC8866.toInt()) }
            altLine?.let { layout.wrapped(indentX, it, contentW, 0xFFAAAAAA.toInt()) }
            antiSplit.positiveWhere.forEach { layout.wrapped(indentX, it, contentW, 0xFFAAAAAA.toInt()) }
            if (spawn.isPokeSnack == true) {
                layout.wrapped(indentX, "\u25C6 " + tr("cobbledex-rei-emi-jei.spawn.poke_snack"), contentW, 0xFFDDAA55.toInt())
            }
            if (spawn.herd != null) {
                val hy = layout.y
                val text = tr("cobbledex-rei-emi-jei.spawn.herd.pointer")
                layout.wrapped(indentX, text, contentW, 0xFFFFCC66.toInt())
                categoryLinks.add(CategoryLinkDef(HerdsDex.id, speciesName, indentX, hy, contentW - indentX, layout.y - hy))
            }
            placement.forEach { layout.wrapped(indentX, it, contentW, 0xFFAAAAAA.toInt()) }
            spatialMults.forEach { layout.wrapped(indentX, it.first, contentW, 0xFFCC9999.toInt()) }
            bandRule(layout)
        }

        // ---------- WHEN ----------
        val timeStr = timeLine(SpawnPageModel.normalizeTime(spawn.timeRange))
        val weatherStr = weatherLine(spawn)
        val lightStr = SpawnPageModel.lightPhrase(spawn.minSkyLight, spawn.maxSkyLight, spawn.minLight, spawn.maxLight, spawn.canSeeSky)
        val tempMults = mults.filter { !it.second }
        val whenHas = timeStr != null || weatherStr != null || lightStr != null || spawn.moonPhase != null ||
            spawn.isSlimeChunk == true || spawn.isFishing || tempMults.isNotEmpty()
        if (whenHas) {
            bandLabel(layout, "cobbledex-rei-emi-jei.spawn.band.when")
            val tw = listOfNotNull(timeStr, weatherStr)
            if (tw.isNotEmpty()) { layout.text(indentX, tw.joinToString("    "), 0xFFDDDDDD.toInt()); layout.line() }
            lightStr?.let { layout.wrapped(indentX, it, contentW, 0xFFBBBBBB.toInt()) }
            spawn.moonPhase?.let { layout.wrapped(indentX, tr("cobbledex-rei-emi-jei.spawn.cond.moon", formatMoonPhase(it)), contentW, 0xFFBBBBBB.toInt()) }
            if (spawn.isSlimeChunk == true) layout.wrapped(indentX, tr("cobbledex-rei-emi-jei.spawn.slime_chunk"), contentW, 0xFFBBBBBB.toInt())
            if (spawn.isFishing) fishingLines(spawn).forEach { layout.wrapped(indentX, it, contentW, 0xFFBBBBBB.toInt()) }
            tempMults.forEach { layout.wrapped(indentX, it.first, contentW, 0xFFCC9999.toInt()) }
            bandRule(layout)
        }

        // ---------- NEEDS ----------
        if (chips.isNotEmpty()) {
            bandLabel(layout, "cobbledex-rei-emi-jei.spawn.band.needs")
            for (chip in chips) {
                val cy = layout.y
                val stack = chip.itemId?.let { resolveItemStack(it) }
                if (stack != null && !stack.isEmpty) {
                    itemSlots.add(ItemSlotDef(chip.itemId!!, PanelLayout.INDENT_X, cy - 3, SlotRole.DISPLAY, size = 16))
                    layout.textAt(PanelLayout.INDENT_X + 18, cy, clipToWidth(font, chip.label, contentW - 18 - PanelLayout.INDENT_X), 0xFFCCCCCC.toInt())
                } else {
                    layout.textAt(PanelLayout.INDENT_X, cy, clipToWidth(font, chip.label, contentW - PanelLayout.INDENT_X), 0xFFCCCCCC.toInt())
                }
                layout.skipTo(cy + 18)
            }
            bandRule(layout)
        }

        // ---------- exclusions ----------
        val exLines = buildExclusionLines(antiSplit.remaining)
        if (exLines.isNotEmpty()) {
            val full = "\u2716 " + exLines.joinToString(" \u00B7 ")
            val exY = layout.y
            layout.text(padding, clipToWidth(font, full, contentW), 0xFFAA7777.toInt())
            layout.line()
            if (font.width(full) > contentW) {
                layout.addTooltipZone(padding, exY, contentW, PanelLayout.LINE_HEIGHT,
                    exLines.map { Component.literal(it).withStyle { s -> s.withColor(0xEE8888) } })
            }
            bandRule(layout)
        }

        // ---------- footer ----------
        if (spawnTotal > 1) {
            layout.gap(1)
            layout.textCentered(tr("cobbledex-rei-emi-jei.spawn.of_n", spawnIndex, spawnTotal), 0xFF888888.toInt())
            layout.line()
        }
        layout.gap(padding)
        return SpawnLayoutResult(layout, itemSlots, categoryLinks)
    }

    fun buildSpawnIndexLayout(data: SpawnIndexRecipeData): PanelLayout {
        val font = Minecraft.getInstance().font
        val padding = PanelLayout.PADDING
        val titleX = PanelLayout.TEXT_START_X + 6   // clear of the sprite slot at (8, 3)
        val total = data.rows.size + data.hiddenCount
        val title = tr("cobbledex-rei-emi-jei.spawn.index.title", formatSpeciesName(data.speciesName), total)
        val bucketColW = (data.rows.maxOfOrNull { font.width(bucketLabel(it.bucket).uppercase()) } ?: 40) + 8

        val bestBiomeText = data.bestBiome
            ?.takeIf { CobbleDexConfig.get().showBestBiome }
            ?.let { tr("cobbledex-rei-emi-jei.spawn.index.best_biome", it) }

        val width = computePanelWidth(
            titleX + font.width(title) + padding,
            padding + bucketColW + 160,
            bestBiomeText?.let { padding + font.width(it) + padding } ?: 0,
        )
        val layout = PanelLayout(width)
        val right = layout.right
        val rowH = PanelLayout.LINE_HEIGHT + 1

        layout.textAt(titleX, 6, title, 0xFFFFFFFF.toInt())
        layout.fill(padding, 20, right, 21, DexColors.DIVIDER)
        addSourceCaveat(layout, SpawnDataIndex.spawnSourceTier, width, headerHeight = 20)
        layout.skipTo(25)

        if (bestBiomeText != null) {
            val by = layout.y
            layout.text(padding, bestBiomeText, 0xFFCCA066.toInt())
            layout.addTooltipZone(
                padding, by, font.width(bestBiomeText), PanelLayout.LINE_HEIGHT,
                listOf(
                    Component.literal("§6★ §f" + tr("cobbledex-rei-emi-jei.spawn.biome_best.title")),
                    Component.literal("§7" + tr("cobbledex-rei-emi-jei.spawn.biome_best.tooltip")),
                ),
            )
            layout.gap(PanelLayout.LINE_HEIGHT + 2)
        }

        for (row in data.rows) {
            val y = layout.y
            layout.textAt(padding, y, bucketLabel(row.bucket).uppercase(), bucketColor(row.bucket))
            val marks = timeLine(row.time) ?: ""
            val marksW = if (marks.isEmpty()) 0 else font.width(marks) + 4
            val locX = padding + bucketColW
            val loc = buildString {
                append(row.locator)
                row.formNote?.let { append("  ("); append(it); append(")") }
                if (row.pokeSnack) append("  · Poké Snack")
            }
            layout.clippedAt(locX, y, loc, (right - locX - marksW).coerceAtLeast(20), 0xFFDDDDDD.toInt())
            if (marks.isNotEmpty()) layout.textRightAt(y, marks, 0xFFAAAAAA.toInt())
            layout.skipTo(y + rowH)
        }
        if (data.hiddenCount > 0) {
            layout.text(padding, tr("cobbledex-rei-emi-jei.spawn.more", data.hiddenCount), 0xFF9999AA.toInt())
            layout.line()
        }
        layout.gap(padding)
        return layout
    }

    // --- Item resolution ---

    fun resolveItemStack(itemId: String): ItemStack {
        val rl = ResourceLocation.tryParse(itemId) ?: return ItemStack.EMPTY
        return BuiltInRegistries.ITEM.getOptional(rl)
            .map { ItemStack(it) }
            .orElse(ItemStack.EMPTY)
    }

    fun resolveItemName(itemId: String): String {
        val stack = resolveItemStack(itemId)
        return if (!stack.isEmpty) stack.hoverName.string else formatItemIdFallback(itemId)
    }

    private fun formatItemIdFallback(itemId: String): String {
        val name = if (itemId.contains(":")) itemId.substringAfter(":") else itemId
        return name.replace("_", " ").split(" ")
            .joinToString(" ") { it.replaceFirstChar { c -> c.uppercase() } }
    }

    // --- Drop layout builder ---

    /** Item name for a drop row, with an "(on evolution)" suffix for evolution drops. */
    private fun dropItemLabel(drop: DropEntryInfo): String {
        val name = resolveItemName(drop.itemId)
        return if (drop.isEvolutionDrop) "$name ${tr("cobbledex-rei-emi-jei.drops.on_evolution")}" else name
    }

    /** Header tag for a drop page, shared by the width calculation and the layout. */
    private fun dropHeaderTag(data: DropRecipeData): String {
        val headerBase = tr("category.cobbledex-rei-emi-jei.drops")
        return if (data.pageTotal > 1) "$headerBase (${data.pageIndex}/${data.pageTotal})" else headerBase
    }

    /** Panel width for a drop page; [buildDropLayout] is the only caller. */
    private fun dropPanelWidth(data: DropRecipeData): Int {
        val font = Minecraft.getInstance().font
        val padding = PanelLayout.PADDING
        val nameWidth = PanelLayout.TEXT_START_X + font.width(formatSpeciesName(data.speciesName)) + padding
        val headerWidth = nameWidth + 6 + font.width(dropHeaderTag(data)) + padding
        val maxItemRowWidth = data.drops.maxOfOrNull { drop ->
            val itemName = dropItemLabel(drop)
            val rightText = "${drop.displayPercentage} \u00D7${drop.displayQuantity}"
            padding + 22 + font.width(itemName) + 8 + font.width(rightText) + padding
        } ?: 0
        return computePanelWidth(headerWidth, maxItemRowWidth)
    }

    fun buildDropLayout(data: DropRecipeData): PanelLayout {
        val font = Minecraft.getInstance().font
        val padding = PanelLayout.PADDING
        val speciesName = data.speciesName
        val drops = data.drops
        val headerTag = dropHeaderTag(data)

        val width = dropPanelWidth(data)
        val layout = PanelLayout(width)
        val right = layout.right

        drawHeader(layout, formatSpeciesName(speciesName), headerTag, 0xDDCC99, dividerY = 20)

        val labelHeader = tr("cobbledex-rei-emi-jei.drops.header")
        layout.textAt(padding, 26, labelHeader, 0xEEEEEE)
        layout.skipTo(38)

        for (drop in drops) {
            val itemName = dropItemLabel(drop)
            val qtyText = "\u00D7${drop.displayQuantity}"
            val pctText = drop.displayPercentage
            val nameX = padding + 22
            val rightInfo = "$pctText $qtyText"
            val rightInfoWidth = font.width(rightInfo)
            val nameMaxWidth = right - nameX - rightInfoWidth - 4

            layout.clipped(nameX, itemName, nameMaxWidth, 0xFFFFFF)
            layout.textRightAt(layout.y, rightInfo, 0xBBBBBB)
            layout.gap(20)
        }

        layout.gap(2)
        layout.separator(DexColors.DIVIDER_SUBTLE)
        layout.gap(4)
        val countText = tr("cobbledex-rei-emi-jei.drops.count", data.totalDrops)
        layout.text(padding, countText, 0x888888)
        layout.gap(font.lineHeight + padding)

        return layout
    }

    // --- Evolution chain layout builder ---

    fun buildEvolutionChainLayout(chain: EvolutionChainBuilder.ChainNode): ChainLayoutResult {
        val font = Minecraft.getInstance().font
        val padding = PanelLayout.PADDING
        val headerTag = tr("category.cobbledex-rei-emi-jei.evolution")
        val chainIndent = EvolutionChainBuilder.CHAIN_INDENT
        val rows = EvolutionChainBuilder.flattenChain(chain)
        val pokemonSlots = mutableListOf<PokemonSlotDef>()
        val itemSlots = mutableListOf<ItemSlotDef>()
        val iconSize = 20
        val afterIcon = iconSize + 2

        var maxRowWidth = PanelLayout.MIN_WIDTH
        for (row in rows) {
            val indent = when (row) {
                is EvolutionChainBuilder.ChainRow.Pokemon -> row.indent * chainIndent
                is EvolutionChainBuilder.ChainRow.Arrow -> row.indent * chainIndent
                is EvolutionChainBuilder.ChainRow.Branch -> row.indent * chainIndent
            }
            val rowW = when (row) {
                is EvolutionChainBuilder.ChainRow.Pokemon ->
                    padding + 4 + indent + iconSize + 2 + font.width(row.displayName) + padding
                is EvolutionChainBuilder.ChainRow.Arrow -> {
                    val itemExtra = if (row.items.isNotEmpty()) 20 else 0
                    padding + 4 + indent + font.width("\u2193 ${row.requirement}") + itemExtra + padding
                }
                is EvolutionChainBuilder.ChainRow.Branch -> {
                    val prefixW = font.width("\u251C ")
                    val reqPart = if (row.requirement.isNotBlank()) " - ${row.requirement}"else ""
                    val itemExtra = if (row.items.isNotEmpty()) 20 else 0
                    padding + 4 + indent + prefixW + iconSize + 2 + font.width(row.displayName + reqPart) + itemExtra + padding
                }
            }
            if (rowW > maxRowWidth) maxRowWidth = rowW
        }

        val nameWidth = padding + 22 + font.width(formatSpeciesName(chain.species)) + 8 + font.width(headerTag) + padding
        val width = maxOf(maxRowWidth, nameWidth).coerceAtMost(PanelLayout.MAX_WIDTH)
        val layout = PanelLayout(width)
        val right = layout.right
        val indentX = padding + 4

        // Header
        val speciesDisplay = formatSpeciesName(chain.species)
        val tagWidth = font.width(headerTag)
        val maxNameW = width - padding - 22 - tagWidth - 8
        val clippedName = if (font.width(speciesDisplay) > maxNameW && maxNameW > 20) {
            var s = speciesDisplay
            while (font.width("$s\u2026") > maxNameW && s.length > 1) s = s.dropLast(1)
            if (s.length < speciesDisplay.length) "$s\u2026" else s
        } else speciesDisplay
        pokemonSlots.add(PokemonSlotDef(chain.species, chain.aspects, padding, 2, SlotRole.INPUT))
        layout.textAt(padding + 22, 6, clippedName, 0xFFFFFF)
        layout.textRightAt(6, headerTag, 0xDDCC99)
        layout.fill(padding, 24, right, 25, DexColors.DIVIDER)
        layout.skipTo(30)

        layout.text(padding, tr("cobbledex-rei-emi-jei.evo.section.chain"), 0xEEEEEE)
        layout.line()
        layout.gap(2)

        val maxRows = PanelLayout.MAX_VISIBLE_CHAIN_ROWS
        val visibleRows = if (rows.size > maxRows) rows.take(maxRows) else rows

        for (row in visibleRows) {
            when (row) {
                is EvolutionChainBuilder.ChainRow.Pokemon -> {
                    val x = indentX + row.indent * chainIndent
                    pokemonSlots.add(PokemonSlotDef(row.species, row.aspects, x, layout.y, SlotRole.INPUT,
                        disableBackground = false, disableHighlight = false))
                    layout.textAt(x + afterIcon, layout.y + 5, row.displayName, 0xFFFFFF)
                    layout.gap(22)
                }
                is EvolutionChainBuilder.ChainRow.Arrow -> {
                    val x = indentX + row.indent * chainIndent + 4
                    val hasItems = row.items.isNotEmpty()
                    val itemSpace = if (hasItems) 20 else 0
                    val reqText = if (row.requirement.isNotBlank()) "\u2193 ${row.requirement}" else "\u2193"
                    layout.clipped(x, reqText, right - x - itemSpace, 0xFFDD88)
                    if (hasItems) {
                        for ((i, item) in row.items.withIndex()) {
                            itemSlots.add(ItemSlotDef(item.itemId, right - 18 * (row.items.size - i), layout.y, SlotRole.INPUT))
                        }
                    }
                    layout.gap(if (hasItems) 20 else 14)
                }
                is EvolutionChainBuilder.ChainRow.Branch -> {
                    val x = indentX + row.indent * chainIndent
                    val prefixW = font.width("\u251C ")
                    layout.textAt(x, layout.y + 5, "\u251C", 0x888888)
                    val slotX = x + prefixW
                    pokemonSlots.add(PokemonSlotDef(row.species, row.aspects, slotX, layout.y, SlotRole.INPUT,
                        disableBackground = false, disableHighlight = false))
                    val hasItems = row.items.isNotEmpty()
                    val itemSpace = if (hasItems) 20 else 0
                    if (row.requirement.isNotBlank()) {
                        val reqX = slotX + afterIcon + font.width(row.displayName) + 4
                        val maxReqW = right - reqX - itemSpace
                        if (maxReqW > 10) {
                            layout.clipped(reqX, "- ${row.requirement}", maxReqW, 0xFFDD88)
                        }
                    }
                    layout.textAt(slotX + afterIcon, layout.y + 5, row.displayName, 0xFFFFFF)
                    if (hasItems) {
                        for ((i, item) in row.items.withIndex()) {
                            itemSlots.add(ItemSlotDef(item.itemId, right - 18 * (row.items.size - i), layout.y + 1, SlotRole.INPUT))
                        }
                    }
                    layout.gap(22)
                }
            }
        }

        if (rows.size > maxRows) {
            val overflow = rows.size - maxRows
            val overflowSpecies = rows.drop(maxRows).mapNotNull { row ->
                when (row) {
                    is EvolutionChainBuilder.ChainRow.Pokemon -> row.displayName
                    is EvolutionChainBuilder.ChainRow.Branch -> row.displayName
                    else -> null
                }
            }.distinct()
            val moreText = "+$overflow more rows (${ overflowSpecies.size } Pokémon)..."
            val moreY = layout.y
            layout.text(indentX, moreText, 0xFF999999.toInt())
            layout.line()
            val overflowTooltip = overflowSpecies.map { name ->
                Component.literal(name).withStyle { s -> s.withColor(0xFFFFFF) }
            }
            layout.addTooltipZone(indentX, moreY, font.width(moreText), PanelLayout.LINE_HEIGHT, overflowTooltip)
        }

        val allSpecies = EvolutionChainBuilder.collectAllSpecies(chain)
        layout.gap(1)
        layout.separator(DexColors.DIVIDER_SUBTLE)
        layout.gap(4)
        layout.text(padding, tr("cobbledex-rei-emi-jei.evo.chain_count", allSpecies.size), 0x888888)
        layout.gap(font.lineHeight + padding)

        return ChainLayoutResult(layout, pokemonSlots, itemSlots)
    }

    fun buildEvolutionLayout(data: EvolutionRecipeData): EvolutionLayoutResult {
        val font = Minecraft.getInstance().font
        val padding = PanelLayout.PADDING
        val headerBase = tr("category.cobbledex-rei-emi-jei.evolution")
        val headerTag = if (data.pageTotal > 1) "$headerBase (${data.pageIndex}/${data.pageTotal})" else headerBase
        val sourceDisplay = formatSpeciesName(data.sourceSpeciesName)
        val targetDisplay = data.targetSpeciesName?.let(::formatSpeciesName)
        val width = computePanelWidth(
            measureHeaderWidth(font, sourceDisplay, headerTag),
            targetDisplay?.let { padding + 22 + font.width(it) + padding } ?: PanelLayout.MIN_WIDTH,
            220,
        )
        val layout = PanelLayout(width)
        val right = layout.right
        val labelX = padding + 4
        val detailX = padding + 10
        val detailWidth = right - detailX
        val pokemonSlots = mutableListOf<PokemonSlotDef>()
        val itemSlots = mutableListOf<ItemSlotDef>()

        pokemonSlots.add(PokemonSlotDef(data.sourceSpeciesName, data.sourceAspects, padding, 2, SlotRole.INPUT))
        drawHeader(layout, sourceDisplay, headerTag, 0xDDCC99, dividerY = 24)
        addSourceCaveat(layout, SpawnDataIndex.evolutionSourceTier, width, headerHeight = 30)
        layout.skipTo(30)

        if (data.isTerminal) {
            layout.text(labelX, "No further evolution", 0xFFDD88)
            layout.line()
            layout.wrapped(detailX, "This entry has no additional evolution or transformation route in the current data snapshot.", detailWidth, 0xBBBBBB)
        } else {
            val targetSpeciesName = data.targetSpeciesName!!
            val targetSlotY = layout.y
            pokemonSlots.add(PokemonSlotDef(targetSpeciesName, data.targetAspects, padding + 2, targetSlotY, SlotRole.OUTPUT,
                disableBackground = false, disableHighlight = false))
            layout.textAt(padding + 24, targetSlotY + 5, targetDisplay ?: formatSpeciesName(targetSpeciesName), 0xFFFFFF)
            layout.gap(22)

            layout.text(labelX, if (data.methods.size > 1) "Ways to reach this outcome" else "Requirement", 0xEEEEEE)
            layout.line()
            layout.gap(2)

            data.methods.forEachIndexed { index, method ->
                val rowTop = layout.y
                val prefix = if (data.methods.size > 1) "${index + 1}." else "✦"
                layout.text(labelX, prefix, 0xFFDD88)
                val itemCount = method.itemRequirements.size.coerceAtMost(4)
                val itemSpace = if (itemCount > 0) (itemCount * 18) + 4 else 0
                val lineWidth = (detailWidth - itemSpace).coerceAtLeast(60)
                layout.wrapped(detailX, method.requirementText, lineWidth, 0xDDDDDD)
                if (method.itemRequirements.isNotEmpty()) {
                    method.itemRequirements.take(4).forEachIndexed { itemIndex, item ->
                        itemSlots.add(ItemSlotDef(item.itemId, right - 18 * (method.itemRequirements.take(4).size - itemIndex), rowTop, SlotRole.INPUT))
                    }
                }
                layout.gap(3)
            }
        }

        layout.gap(1)
        layout.separator(DexColors.DIVIDER_SUBTLE)
        layout.gap(4)
        val summary = when {
            data.isTerminal -> "No next-stage outcomes"
            data.totalOutcomes == 1 -> "1 next-stage outcome"
            else -> "${data.totalOutcomes} next-stage outcomes"
        }
        layout.text(padding, summary, 0x888888)
        layout.gap(font.lineHeight + padding)

        return EvolutionLayoutResult(layout, pokemonSlots, itemSlots)
    }

    // --- Stats detail rendering (shared between REI/JEI/EMI) ---

    private val STAT_NAMES = listOf("hp", "atk", "def", "spa", "spd", "spe")
    private val STAT_LABEL_KEYS = mapOf(
        "hp" to "cobbledex-rei-emi-jei.stat.hp",
        "atk" to "cobbledex-rei-emi-jei.stat.atk",
        "def" to "cobbledex-rei-emi-jei.stat.def",
        "spa" to "cobbledex-rei-emi-jei.stat.spa",
        "spd" to "cobbledex-rei-emi-jei.stat.spd",
        "spe" to "cobbledex-rei-emi-jei.stat.spe"
    )
    private fun statLabel(statId: String): String {
        val key = STAT_LABEL_KEYS[statId] ?: return statId.uppercase()
        return tr(key)
    }
    private val STAT_COLORS = mapOf(
        "hp" to 0xFFFF5555.toInt(),
        "atk" to 0xFFFF8844.toInt(),
        "def" to 0xFFFFCC33.toInt(),
        "spa" to 0xFF6699FF.toInt(),
        "spd" to 0xFF77CC55.toInt(),
        "spe" to 0xFFFF66AA.toInt()
    )

    private val TYPE_COLORS = mapOf(
        "normal" to 0xFFA8A878.toInt(), "fire" to 0xFFF08030.toInt(),
        "water" to 0xFF6890F0.toInt(), "electric" to 0xFFF8D030.toInt(),
        "grass" to 0xFF78C850.toInt(), "ice" to 0xFF98D8D8.toInt(),
        "fighting" to 0xFFC03028.toInt(), "poison" to 0xFFA040A0.toInt(),
        "ground" to 0xFFE0C068.toInt(), "flying" to 0xFFA890F0.toInt(),
        "psychic" to 0xFFF85888.toInt(), "bug" to 0xFFA8B820.toInt(),
        "rock" to 0xFFB8A038.toInt(), "ghost" to 0xFF705898.toInt(),
        "dragon" to 0xFF7038F8.toInt(), "dark" to 0xFF705848.toInt(),
        "steel" to 0xFFB8B8D0.toInt(), "fairy" to 0xFFEE99AC.toInt()
    )

    // --- Stats layout builder ---

    fun buildStatsLayout(
        speciesName: String,
        baseStats: Map<String, Int>,
        bst: Int,
        primaryType: String,
        secondaryType: String?,
        evYield: Map<String, Int>? = null
    ): PanelLayout {
        val speciesDisplay = formatSpeciesName(speciesName)
        val headerText = tr("category.cobbledex-rei-emi-jei.stats")
        val bstText = tr("cobbledex-rei-emi-jei.stats.bst", bst)
        val width = computePanelWidth(
            measureHeaderWidth(Minecraft.getInstance().font, speciesDisplay, headerText),
            210
        )
        val layout = PanelLayout(width)
        val font = layout.font
        val padding = PanelLayout.PADDING
        val right = layout.right
        val lineHeight = 13

        drawHeader(layout, speciesDisplay, headerText, 0xDDCC99, dividerY = 20)

        val typeStr = buildString {
            append(formatTypeName(primaryType))
            secondaryType?.let { append(" / ${formatTypeName(it)}") }
        }

        val bstColor = when {
            bst >= 600 -> 0xFFFF5555.toInt()
            bst >= 500 -> 0xFFFFCC33.toInt()
            bst >= 400 -> 0xFF77CC55.toInt()
            else -> 0xFFBBBBBB.toInt()
        }
        drawSplitRow(layout, padding, typeStr, bstText, typeColor(primaryType), bstColor, yPos = 25)

        layout.skipTo(40)
        val maxLabelWidth = STAT_NAMES.maxOf { font.width(statLabel(it)) }
        val barX = padding + maxLabelWidth + 4
        val valueSpace = 22
        val barMaxWidth = right - barX - valueSpace
        val maxStat = 255

        for (statId in STAT_NAMES) {
            val value = baseStats[statId] ?: 0
            val label = statLabel(statId)
            val color = STAT_COLORS[statId] ?: 0xFFAAAAAA.toInt()

            layout.text(padding, label, 0xBBBBBB)

            val barWidth = ((value.toFloat() / maxStat) * barMaxWidth).toInt().coerceAtLeast(1)
            layout.fill(barX, layout.y + 1, barX + barMaxWidth, layout.y + 9, DexColors.DIVIDER_FAINT)
            layout.fill(barX, layout.y + 1, barX + barWidth, layout.y + 9, color)

            layout.textRight(value.toString(), 0xFFFFFF)
            layout.gap(lineHeight)
        }

        if (evYield != null && evYield.isNotEmpty()) {
            layout.gap(2)
            val evParts = evYield.entries.map { "${it.value} ${statLabel(it.key)}" }
            val evText = tr("cobbledex-rei-emi-jei.stats.ev_yield", evParts.joinToString(", "))
            layout.wrapped(padding, evText, right - padding, 0xFF88CCFF.toInt())
        }

        return layout
    }

    private fun typeColor(type: String): Int = TYPE_COLORS[type.lowercase()] ?: 0xFFBBBBBB.toInt()

    // --- Pokédex Info layout builder ---

    fun buildPokedexInfoLayout(data: PokedexInfoRecipeData): PanelLayout {
        val speciesDisplay = formatSpeciesName(data.speciesName)
        val headerText = tr("category.cobbledex-rei-emi-jei.pokedex_info")
        val width = computePanelWidth(
            measureHeaderWidth(Minecraft.getInstance().font, speciesDisplay, headerText),
            220
        )
        val layout = PanelLayout(width)
        val padding = PanelLayout.PADDING
        val right = layout.right
        val lineHeight = PanelLayout.LINE_HEIGHT
        val indentX = padding + 4
        val indentWidth = right - indentX

        drawHeader(layout, speciesDisplay, headerText, 0xDDCC99, dividerY = 20)
        layout.skipTo(26)

        if (data.abilities.isNotEmpty() || data.hiddenAbility != null) {
            layout.text(padding, tr("cobbledex-rei-emi-jei.info.abilities"), 0xEEEEEE)
            layout.line()
            for (ability in data.abilities) {
                val abilityY = layout.y
                val abilityText = "\u2022 ${formatAbilityName(ability)}"
                val lineCount = layout.wrapped(indentX, abilityText, indentWidth, 0xFF88CCFF.toInt())
                val tooltip = buildAbilityTooltip(ability)
                if (tooltip.isNotEmpty()) {
                    layout.addTooltipZone(indentX, abilityY, right - indentX, lineHeight * lineCount, tooltip)
                }
            }
            data.hiddenAbility?.let { ha ->
                val haY = layout.y
                val haText = "\u2022 ${formatAbilityName(ha)} ${tr("cobbledex-rei-emi-jei.info.hidden_ability")}"
                val lineCount = layout.wrapped(indentX, haText, indentWidth, 0xFF66AADD.toInt())
                val tooltip = buildAbilityTooltip(ha, hidden = true)
                if (tooltip.isNotEmpty()) {
                    layout.addTooltipZone(indentX, haY, right - indentX, lineHeight * lineCount, tooltip)
                }
            }
            layout.gap(3)
        }

        if (data.eggGroups.isNotEmpty()) {
            layout.text(padding, tr("cobbledex-rei-emi-jei.info.egg_groups"), 0xEEEEEE)
            layout.line()
            val groupText = data.eggGroups.joinToString(", ") { formatEggGroupName(it) }
            layout.wrapped(indentX, groupText, indentWidth, 0xFFDDDD88.toInt())
            layout.gap(3)
        }

        layout.text(padding, tr("cobbledex-rei-emi-jei.info.physical"), 0xEEEEEE)
        layout.line()
        val heightText = "%.1fm".format(data.height / 10f)
        val weightText = "%.1fkg".format(data.weight / 10f)
        layout.wrapped(indentX, tr("cobbledex-rei-emi-jei.info.height_weight", heightText, weightText), indentWidth, 0xBBBBBB)

        layout.wrapped(indentX, tr("cobbledex-rei-emi-jei.info.catch_rate", data.catchRate), indentWidth, 0xBBBBBB)

        data.maleRatio?.let { ratio ->
            val genderText = when {
                ratio < 0 -> tr("cobbledex-rei-emi-jei.info.genderless")
                ratio == 1f -> tr("cobbledex-rei-emi-jei.info.male_only")
                ratio == 0f -> tr("cobbledex-rei-emi-jei.info.female_only")
                else -> tr("cobbledex-rei-emi-jei.info.gender_ratio", "%.0f".format(ratio * 100), "%.0f".format((1 - ratio) * 100))
            }
            layout.wrapped(indentX, genderText, indentWidth, 0xBBBBBB)
        }

        if (data.shoulderMountable) {
            layout.wrapped(indentX, tr("cobbledex-rei-emi-jei.info.shoulder"), indentWidth, 0xFF88DDAA.toInt())
        }
        layout.gap(3)

        data.source?.let { ns ->
            if (ns != "cobblemon") {
                layout.wrapped(padding, tr("cobbledex-rei-emi-jei.info.added_by", titleCase(ns)), right - padding, 0xFF888888.toInt(), shadow = false)
                layout.gap(3)
            }
        }

        data.eggCycles?.let { cycles ->
            layout.text(padding, tr("cobbledex-rei-emi-jei.info.breeding"), 0xEEEEEE)
            layout.line()
            layout.wrapped(indentX, tr("cobbledex-rei-emi-jei.info.egg_cycles", cycles, cycles * 257), indentWidth, 0xBBBBBB)
        }

        if (data.experienceGroup != null || data.baseExperienceYield != null || data.baseFriendship != null) {
            layout.gap(1)
            layout.text(padding, tr("cobbledex-rei-emi-jei.info.training"), 0xEEEEEE)
            layout.line()
            data.experienceGroup?.let { group ->
                layout.wrapped(indentX, tr("cobbledex-rei-emi-jei.info.exp_group", formatExpGroup(group)), indentWidth, 0xBBBBBB)
            }
            data.baseExperienceYield?.let { exp ->
                layout.wrapped(indentX, tr("cobbledex-rei-emi-jei.info.base_exp", exp), indentWidth, 0xBBBBBB)
            }
            data.baseFriendship?.let { friendship ->
                layout.wrapped(indentX, tr("cobbledex-rei-emi-jei.info.base_friendship", friendship), indentWidth, 0xBBBBBB)
            }
        }

        layout.gap(padding)
        return layout
    }

    // --- Moves layout builder ---

    private val CATEGORY_ICONS = mapOf(
        "physical" to Pair("\u2694", 0xFFCC6644.toInt()),
        "special" to Pair("\u25C6", 0xFF6699FF.toInt()),
        "status" to Pair("\u2726", 0xFFAAAADD.toInt())
    )

    private fun formatMoveSuffix(move: MoveDetail): String {
        val icon = CATEGORY_ICONS[move.category]?.first ?: "\u2022"
        val pow = if (move.power > 0) "${move.power}" else "-"
        val acc = if (move.accuracy > 0) "${move.accuracy}" else "-"
        return "$icon $pow | $acc"
    }

    // Fixed column geometry for the unified move list. Columns are anchored from the right edge so
    // a given method always sits at the same x ✦ reading "every TM move" is then a straight
    // vertical scan of one column, with no duplicated rows.
    //
    // MOVES_PANEL_WIDTH carries one MOVE_GLYPH_COL_W more than the four glyph columns strictly need,
    // reserved for the legacy column added below - so that column comes out of new panel width, not
    // out of the move-name column every other row already has to fit in.
    private const val MOVES_PANEL_WIDTH = 267
    private const val MOVE_SUFFIX_RESERVE = 62
    private const val MOVE_GLYPH_COL_W = 11
    private const val MOVE_LEVEL_COL_W = 24
    private const val MOVE_COL_GAP = 3

    data class MovesLayoutResult(
        val layout: PanelLayout,
        /** Clickable move-name regions ✦ each opens that move's learner grid (viewer-dependent). */
        val moveLinks: List<MoveLinkDef>,
    )

    // Same four glyphs the grouped section headers already use (moves.egg/tutor/tm/legacy) - the
    // compact key row and per-row marks used to share one glyph for all four methods on the theory
    // that column position alone carries the meaning, but that only holds if you already know
    // which column is which; reusing the section-header icons here means a player only has to
    // learn one glyph vocabulary for the whole Moves page instead of two.
    private val METHOD_GLYPHS = mapOf(
        "egg" to "◇",
        "tutor" to "★",
        "tm" to "■",
        "legacy" to "☆",
    )
    private const val METHOD_GLYPH_COLOR = 0xFFCCCCCC.toInt()
    private const val MOVE_LEVEL_COLOR = 0xFF88CCFF.toInt()

    private data class MoveColumns(
        val nameX: Int, val nameMax: Int, val levelX: Int,
        val eggX: Int, val tutorX: Int, val tmX: Int, val legacyX: Int,
    )

    private fun moveColumns(layout: PanelLayout): MoveColumns {
        val right = layout.right
        // Measured, not fixed. The four method glyphs are different characters with different
        // widths (and a resource pack's font can change any of them), so a column narrower than
        // its glyph would let that glyph bleed into its neighbour. MOVE_GLYPH_COL_W stays the
        // floor, so this can only ever widen the columns from what they were, never shrink them.
        val glyphW = maxOf(
            MOVE_GLYPH_COL_W,
            (METHOD_GLYPHS.values.maxOfOrNull { layout.font.width(it) } ?: 0) + 2,
        )
        // Rightmost of the four: reads as "the three current methods, then the historical one."
        val legacyX = right - MOVE_SUFFIX_RESERVE - MOVE_COL_GAP - glyphW
        val tmX = legacyX - glyphW
        val tutorX = tmX - glyphW
        val eggX = tutorX - glyphW
        val levelX = eggX - MOVE_COL_GAP - MOVE_LEVEL_COL_W
        val nameX = PanelLayout.PADDING + 4
        return MoveColumns(nameX, (levelX - nameX - 4).coerceAtLeast(1), levelX, eggX, tutorX, tmX, legacyX)
    }

    private fun moveLevelText(levels: List<Int>): String =
        levels.joinToString(", ") { if (it <= 0) tr("cobbledex-rei-emi-jei.moves.evo") else it.toString() }

    private fun moveLevelBadge(entry: MoveEntry): String {
        if (!entry.isLevelUp) return ""
        val min = entry.levelUpLevels.min()
        val base = if (min <= 0) tr("cobbledex-rei-emi-jei.moves.evo") else min.toString()
        return if (entry.levelUpLevels.size > 1) tr("cobbledex-rei-emi-jei.moves.multi_level", base) else base
    }

    private fun moveRow(
        layout: PanelLayout,
        entry: MoveEntry,
        cols: MoveColumns,
        moveLinks: MutableList<MoveLinkDef>,
    ) {
        val padding = PanelLayout.PADDING
        val right = layout.right
        val font = layout.font
        val rowY = layout.y
        val move = entry.move

        val moveKey = "cobblemon.move.${move.name}"
        val displayName = tr(moveKey).let { if (it == moveKey) titleCase(move.name) else it }
        val clippedName = clipToWidth(font, displayName, cols.nameMax)
        layout.textAt(cols.nameX, rowY, clippedName, typeColor(move.type))

        val levelBadge = moveLevelBadge(entry)
        if (levelBadge.isNotEmpty()) {
            layout.textAt(
                cols.levelX, rowY,
                clipToWidth(font, levelBadge, MOVE_LEVEL_COL_W + MOVE_COL_GAP),
                MOVE_LEVEL_COLOR,
            )
        }

        fun glyph(x: Int, method: String, present: Boolean) {
            if (present) layout.textAt(x, rowY, METHOD_GLYPHS.getValue(method), METHOD_GLYPH_COLOR)
        }
        glyph(cols.eggX, "egg", entry.egg)
        glyph(cols.tutorX, "tutor", entry.tutor)
        glyph(cols.tmX, "tm", entry.tm)
        glyph(cols.legacyX, "legacy", entry.legacy)

        val suffix = formatMoveSuffix(move)
        val suffixColor = CATEGORY_ICONS[move.category]?.second ?: 0xFFBBBBBB.toInt()
        layout.textRightAt(rowY, suffix, suffixColor)

        // The move name is a link: clicking it opens the grid of every Pokémon that can learn the
        // move. Needs no external mod ✦ the viewer plugin turns this region into a clickable label.
        val nameW = font.width(clippedName)
        moveLinks.add(MoveLinkDef(move.name, cols.nameX, rowY, nameW.coerceAtLeast(8), PanelLayout.LINE_HEIGHT))
        layout.addTooltipZone(
            cols.nameX, rowY, nameW.coerceAtLeast(8), PanelLayout.LINE_HEIGHT,
            buildMoveTooltip(move, entry) +
                Component.literal("§8" + tr("cobbledex-rei-emi-jei.moves.learners_hint")),
        )
        // Rest of the row keeps the plain move detail tooltip.
        layout.addTooltipZone(
            cols.nameX + nameW + 2, rowY, right - (cols.nameX + nameW + 2), PanelLayout.LINE_HEIGHT,
            buildMoveTooltip(move, entry),
        )

        layout.line()
    }

    /**
     * Exact panel geometry for a species' Moves page, derived without building the layout - mirrors
     * [moveLearnersPanelSize] for the same reason: a [RecipeHandle] with no explicit size falls back
     * to building its full layout just to be measured, and unlike the move-learner grid, this page
     * used to have no cheap alternative - every one of ~1400 species' Moves pages was fully laid out
     * (every row's text measured and clipped, every tooltip built) purely so CategorySizer could read
     * its width/height. Confirmed via CategorySizer's own diagnostic timing: on a 1400-species pack,
     * measuring the "moves" category this way cost ~990ms of its ~1.7s total, almost entirely this.
     */
    fun movesPanelSize(data: MovesRecipeData): CategorySizer.PanelSize {
        val headerText = if (data.pageTotal > 1)
            tr("category.cobbledex-rei-emi-jei.moves") + " (" + tr("cobbledex-rei-emi-jei.moves.page", data.pageIndex, data.pageTotal) + ")"
        else
            tr("category.cobbledex-rei-emi-jei.moves")
        val width = computePanelWidth(
            measureHeaderWidth(Minecraft.getInstance().font, formatSpeciesName(data.speciesName), headerText),
            MOVES_PANEL_WIDTH
        )

        // Mirrors buildMovesLayout exactly: skipTo(35) after the header + column-key row, one
        // LINE_HEIGHT per move row (grouped or not), plus - only in grouped mode - one extra
        // LINE_HEIGHT per method-section header and one SECTION_GAP between sections (not before the
        // first), then the final gap(PADDING).
        var height = 35
        if (data.grouped) {
            var groups = 0
            var prevMethod: String? = null
            for (entry in data.moves) {
                val method = entry.primaryMethod()
                if (method != prevMethod) {
                    groups++
                    prevMethod = method
                }
            }
            height += groups * PanelLayout.LINE_HEIGHT
            if (groups > 1) height += (groups - 1) * PanelLayout.SECTION_GAP
        }
        height += data.moves.size * PanelLayout.LINE_HEIGHT
        height += PanelLayout.PADDING

        return CategorySizer.PanelSize(width, height)
    }

    fun buildMovesLayout(data: MovesRecipeData): MovesLayoutResult {
        val headerText = if (data.pageTotal > 1)
            tr("category.cobbledex-rei-emi-jei.moves") + " (" + tr("cobbledex-rei-emi-jei.moves.page", data.pageIndex, data.pageTotal) + ")"
        else
            tr("category.cobbledex-rei-emi-jei.moves")
        val width = computePanelWidth(
            measureHeaderWidth(Minecraft.getInstance().font, formatSpeciesName(data.speciesName), headerText),
            MOVES_PANEL_WIDTH
        )
        val layout = PanelLayout(width)
        val padding = PanelLayout.PADDING
        val right = layout.right
        val cols = moveColumns(layout)

        drawHeader(layout, formatSpeciesName(data.speciesName), headerText, 0xDDCC99, dividerY = 20)

        // Column-key row, sitting below the header divider and directly above each data column.
        val keyColor = 0xFF888888.toInt()
        val keyY = 23
        layout.textAt(cols.levelX, keyY, tr("cobbledex-rei-emi-jei.moves.col_level"), keyColor)
        layout.textAt(cols.eggX, keyY, METHOD_GLYPHS.getValue("egg"), keyColor)
        layout.textAt(cols.tutorX, keyY, METHOD_GLYPHS.getValue("tutor"), keyColor)
        layout.textAt(cols.tmX, keyY, METHOD_GLYPHS.getValue("tm"), keyColor)
        layout.textAt(cols.legacyX, keyY, METHOD_GLYPHS.getValue("legacy"), keyColor)
        layout.clippedRightAt(keyY, tr("cobbledex-rei-emi-jei.moves.pow_acc"), MOVE_SUFFIX_RESERVE + 6, keyColor)
        layout.addTooltipZone(
            padding, keyY, right - padding, PanelLayout.LINE_HEIGHT,
            listOf(Component.literal("§7" + tr("cobbledex-rei-emi-jei.moves.legend_hint"))),
        )
        layout.skipTo(35)

        val moveLinks = mutableListOf<MoveLinkDef>()
        if (data.grouped) {
            var prevMethod: String? = null
            for (entry in data.moves) {
                val method = entry.primaryMethod()
                if (method != prevMethod) {
                    if (prevMethod != null) layout.gap(3)
                    layout.text(padding, tr("cobbledex-rei-emi-jei.moves.$method"), 0xEEEEEE)
                    layout.line()
                    prevMethod = method
                }
                moveRow(layout, entry, cols, moveLinks)
            }
        } else {
            for (entry in data.moves) moveRow(layout, entry, cols, moveLinks)
        }

        layout.gap(padding)
        return MovesLayoutResult(layout, moveLinks)
    }

    // --- Fossil layout builder ---

    fun buildFossilLayout(data: FossilRecipeData): PanelLayout {
        val padding = PanelLayout.PADDING
        val headerText = tr("category.cobbledex-rei-emi-jei.fossils")
        val width = computePanelWidth(
            measureHeaderWidth(Minecraft.getInstance().font, formatSpeciesName(data.speciesName), headerText),
            200
        )
        val layout = PanelLayout(width)
        val right = layout.right
        val lineHeight = PanelLayout.LINE_HEIGHT

        drawHeader(layout, formatSpeciesName(data.speciesName), headerText, 0xDDCC99, dividerY = 20)
        addSourceCaveat(layout, SpawnDataIndex.fossilSourceTier, width, headerHeight = 26)
        layout.skipTo(26)

        layout.text(padding, tr("cobbledex-rei-emi-jei.fossils.required"), 0xEEEEEE)
        layout.gap(lineHeight + 2)

        for (itemId in data.fossilItems) {
            val itemName = resolveItemName(itemId)
            val nameX = padding + 22
            layout.textAt(padding + 4, layout.y + 4, "\u2022", 0xFF88CCFF.toInt())
            layout.clipped(nameX, itemName, right - nameX, 0xFFFFFF)
            layout.gap(20)
        }

        data.extraTags?.let { tags ->
            layout.gap(4)
            layout.separator(DexColors.DIVIDER_SUBTLE)
            layout.gap(4)
            val tagParts = tags.split(" ")
            for (part in tagParts) {
                val tagText = part.removeSuffix("=true").replace("_", " ")
                layout.text(padding + 4, tagText, 0xFF999999.toInt())
                layout.gap(lineHeight)
            }
        }

        layout.gap(padding)
        return layout
    }

    // --- Type chart layout builder ---

    fun buildTypeChartLayout(data: TypeChartRecipeData): PanelLayout {
        val headerText = tr("category.cobbledex-rei-emi-jei.type_chart")
        val width = computePanelWidth(
            measureHeaderWidth(Minecraft.getInstance().font, formatSpeciesName(data.speciesName), headerText),
            200
        )
        val layout = PanelLayout(width)
        val padding = PanelLayout.PADDING
        val right = layout.right

        drawHeader(layout, formatSpeciesName(data.speciesName), headerText, 0xDDCC99, dividerY = 20)

        val typeStr = buildString {
            append(formatTypeName(data.primaryType))
            data.secondaryType?.let { append(" / ${formatTypeName(it)}") }
        }
        layout.clippedAt(padding, 25, typeStr, right - padding, typeColor(data.primaryType))
        layout.skipTo(40)

        if (data.weaknesses.isNotEmpty()) {
            layout.text(padding, tr("cobbledex-rei-emi-jei.typechart.weak"), 0xFFFF6666.toInt())
            layout.line()
            for ((type, mult) in data.weaknesses) {
                val multText = if (mult == 4f) "\u00D74" else "\u00D72"
                val color = if (mult == 4f) 0xFFFF4444.toInt() else 0xFFFF8866.toInt()
                drawSplitRow(layout, padding + 4, "\u2022 ${formatTypeName(type)}", multText, typeColor(type), color)
                layout.line()
            }
            layout.gap(PanelLayout.SECTION_GAP)
        }

        if (data.resistances.isNotEmpty()) {
            layout.text(padding, tr("cobbledex-rei-emi-jei.typechart.resist"), 0xFF66CC66.toInt())
            layout.line()
            for ((type, mult) in data.resistances) {
                val multText = if (mult == 0.25f) "\u00D7\u00BC" else "\u00D7\u00BD"
                val color = if (mult == 0.25f) 0xFF44AA44.toInt() else 0xFF88CC88.toInt()
                drawSplitRow(layout, padding + 4, "\u2022 ${formatTypeName(type)}", multText, typeColor(type), color)
                layout.line()
            }
            layout.gap(PanelLayout.SECTION_GAP)
        }

        if (data.immunities.isNotEmpty()) {
            layout.text(padding, tr("cobbledex-rei-emi-jei.typechart.immune"), 0xFF9999FF.toInt())
            layout.line()
            for (type in data.immunities) {
                drawSplitRow(layout, padding + 4, "\u2022 ${formatTypeName(type)}", "\u00D70", typeColor(type), 0xFF9999FF.toInt())
                layout.line()
            }
        }

        layout.gap(padding)
        return layout
    }

    // --- Native TM recipe layout builder ---

    data class TmLayoutResult(
        val layout: PanelLayout,
        val itemSlots: List<ItemSlotDef>,
        val moveLinks: List<MoveLinkDef>,
    )

    fun buildTmRecipeLayout(data: TmRecipeData): TmLayoutResult {
        val tm = data.tm
        val padding = PanelLayout.PADDING
        val moveDisplay = formatMoveDisplayName(tm.moveName)
        val headerRight = tr("category.cobbledex-rei-emi-jei.tm_recipes")
        val width = computePanelWidth(
            measureHeaderWidth(Minecraft.getInstance().font, moveDisplay, headerRight),
            220
        )
        val layout = PanelLayout(width)
        val right = layout.right
        val itemSlots = mutableListOf<ItemSlotDef>()
        val moveLinks = mutableListOf<MoveLinkDef>()

        val typeColor = tm.elementalType?.let { typeColor(it) } ?: 0xFFCCCCCC.toInt()
        drawHeader(layout, moveDisplay, headerRight, typeColor, dividerY = 20)
        addSourceCaveat(layout, if (tm.source == "cobblemon") DataSourceTier.COBBLEMON else DataSourceTier.LOCAL_FILES, width, headerHeight = 26)
        layout.skipTo(26)

        tm.elementalType?.let {
            layout.text(padding, tr("cobbledex-rei-emi-jei.tm.type", formatTypeName(it)), typeColor)
            layout.gap(PanelLayout.LINE_HEIGHT + 2)
        }

        if (tm.ingredients.isNotEmpty()) {
            layout.text(padding, tr("cobbledex-rei-emi-jei.tm.craft"), 0xFFDDAA44.toInt())
            layout.gap(PanelLayout.LINE_HEIGHT)
            for (ing in tm.ingredients) {
                val rowY = layout.y
                val itemId = ing.displayItemId
                if (itemId != null) {
                    itemSlots.add(ItemSlotDef(itemId, padding, rowY, SlotRole.DISPLAY))
                }
                val label = ing.tagId?.let { "#${stripNamespace(it)}" } ?: itemId?.let { resolveItemName(it) } ?: "?"
                layout.textAt(padding + 22, rowY + 5, "×${ing.count}  $label", 0xFFDDDDDD.toInt())
                layout.gap(20)
            }
        } else {
            layout.text(padding, tr("cobbledex-rei-emi-jei.tm.no_recipe"), 0xFF999999.toInt())
            layout.gap(PanelLayout.LINE_HEIGHT)
        }

        layout.gap(2)
        layout.separator(DexColors.DIVIDER_FAINT)
        layout.gap(4)

        val unlockKey = if (tm.passivelyObtained) "cobbledex-rei-emi-jei.tm.unlock.passive"
            else "cobbledex-rei-emi-jei.tm.unlock.conditional"
        layout.wrapped(padding, tr(unlockKey), right - padding, 0xFFBBBBBB.toInt())
        layout.gap(4)

        if (data.learnerCount > 0) {
            val linkY = layout.y
            val linkText = tr("cobbledex-rei-emi-jei.tm.learners", data.learnerCount)
            val maxW = right - padding
            val lineCount = layout.wrapped(padding, linkText, maxW, 0xFF88CCFF.toInt()).coerceAtLeast(1)
            val blockW = Minecraft.getInstance().font.width(linkText).coerceIn(8, maxW)
            moveLinks.add(MoveLinkDef(tm.moveName, padding, linkY, blockW, PanelLayout.LINE_HEIGHT * lineCount))
        }

        layout.gap(padding)
        return TmLayoutResult(layout, itemSlots, moveLinks)
    }

    private fun formatMoveDisplayName(moveId: String): String {
        val key = "cobblemon.move.${moveId.lowercase()}"
        val translated = tr(key)
        return if (translated != key) translated else titleCase(moveId.replace("_", " "))
    }

    // --- Marks reference layout builder ---

    fun buildMarkLayout(data: MarkRecipeData): PanelLayout {
        val padding = PanelLayout.PADDING
        val header = tr("category.cobbledex-rei-emi-jei.marks").let {
            if (data.pageTotal > 1) "$it (${data.pageIndex + 1}/${data.pageTotal})" else it
        }
        val width = computePanelWidth(
            measureHeaderWidth(Minecraft.getInstance().font, tr("cobbledex-rei-emi-jei.marks.title"), header),
            240,
        )
        val layout = PanelLayout(width)
        val right = layout.right

        drawHeader(layout, tr("cobbledex-rei-emi-jei.marks.title"), header, 0xFFB0C4DE.toInt(), dividerY = 20)
        layout.skipTo(26)

        for (mark in data.marks) {
            val color = mark.titleColor
                ?.let { runCatching { 0xFF000000.toInt() or it.trim().toInt(16) }.getOrNull() }
                ?: 0xFFFFFFFF.toInt()
            val name = tr(mark.nameKey).let {
                if (it == mark.nameKey) titleCase(mark.nameKey.substringAfterLast('.').removePrefix("mark_").replace('_', ' ')) else it
            }
            val rarity = mark.rarityPercent
                ?.let { tr("cobbledex-rei-emi-jei.marks.rarity", "%.1f".format(it)) }
                ?: tr("cobbledex-rei-emi-jei.marks.special")
            drawSplitRow(layout, padding, name, rarity, color, 0xFF9999AA.toInt())
            layout.line()
            val desc = tr(mark.descriptionKey)
            if (desc != mark.descriptionKey && desc.isNotBlank()) {
                layout.wrapped(padding + 6, desc, right - padding - 6, 0xFFAAAAAA.toInt())
            }
            layout.gap(4)
        }

        layout.gap(padding)
        return layout
    }

    // --- Herd layout builder ---

    data class HerdLayoutResult(
        val layout: PanelLayout,
        val pokemonSlots: List<PokemonSlotDef>,
    )

    private fun herdSpriteAspects(formAspects: String): Set<String> =
        formAspects.split(" ").filter { it.isNotBlank() && "=" !in it }.toSet()

    fun buildHerdLayout(data: HerdRecipeData): HerdLayoutResult {
        val herd = data.herd
        val font = Minecraft.getInstance().font
        val padding = PanelLayout.PADDING
        val nameX = PanelLayout.TEXT_START_X
        val title = herd.displayName()
        val tag = tr("category.cobbledex-rei-emi-jei.herds")

        val width = computePanelWidth(
            measureHeaderWidth(font, title, tag),
            220,
        )
        val layout = PanelLayout(width)
        val right = layout.right
        val slots = mutableListOf<PokemonSlotDef>()

        // Header - leader sprite + name + "Herds" tag
        slots.add(PokemonSlotDef(herd.leader.species, herdSpriteAspects(herd.leader.formAspects), padding, 2, SlotRole.INPUT, disableBackground = true, disableHighlight = false))
        drawHeader(layout, title, tag, 0xFFB0C4DE.toInt(), dividerY = 20, leftX = nameX, yPos = 6)
        layout.skipTo(24)

        if (herd.hasAlpha) {
            val by = layout.y
            layout.fill(padding, by, right, by + 12, 0x55CE3A49)
            layout.textCentered(tr("cobbledex-rei-emi-jei.herd.alpha_banner"), 0xFFFFCDD2.toInt())
            layout.skipTo(by + 15)
        }

        if (herd.hasDesignatedLeader) {
            val ly = layout.y
            slots.add(PokemonSlotDef(herd.leader.species, herdSpriteAspects(herd.leader.formAspects), padding, ly, SlotRole.INPUT, disableBackground = true, disableHighlight = false))
            val prefix = if (herd.leader.isAlpha) "★ " else ""
            val nameColor = if (herd.leader.isAlpha) 0xFFFFD54F.toInt() else 0xFFFFFFFF.toInt()
            layout.clippedAt(nameX, ly, prefix + formatSpeciesName(herd.leader.species), right - nameX, nameColor)
            val sub = buildString {
                if (herd.leader.isAlpha) append(tr("cobbledex-rei-emi-jei.herd.alpha_label"))
                herd.leader.heldItemId?.let {
                    if (isNotEmpty()) append("  ·  ")
                    append(tr("cobbledex-rei-emi-jei.herd.holds", resolveItemName(it)))
                }
                if (isEmpty()) append(tr("cobbledex-rei-emi-jei.herd.leads"))
            }
            layout.clippedAt(nameX, ly + 10, sub, right - nameX, 0xFF9E9E9E.toInt())
            layout.addTooltipZone(
                padding, ly, 20, 20,
                listOf(
                    Component.literal("§f§l" + formatSpeciesName(herd.leader.species)),
                    Component.literal("§7" + tr("cobbledex-rei-emi-jei.herd.leads")),
                ),
            )
            layout.skipTo(ly + 23)
        }

        val followers = herd.followers
        if (followers.isNotEmpty()) {
            layout.text(padding, tr("cobbledex-rei-emi-jei.herd.members"), 0xFFEEEEEE.toInt())
            layout.line()
            for (m in followers) {
                val my = layout.y
                slots.add(PokemonSlotDef(m.species, herdSpriteAspects(m.formAspects), padding, my, SlotRole.INPUT, disableBackground = true, disableHighlight = false))
                val here = data.fromSpecies?.let { m.species.equals(it, ignoreCase = true) } == true
                val name = formatSpeciesName(m.species) + (if (here) "  ◄" else "")
                drawSplitRow(layout, nameX, name, tr("cobbledex-rei-emi-jei.herd.up_to", m.maxCount), 0xFFFFFFFF.toInt(), 0xFF9E9E9E.toInt(), yPos = my)
                m.levelRange?.let { layout.clippedAt(nameX, my + 10, levelText(it), right - nameX, 0xFF7EA9C7.toInt()) }
                layout.addTooltipZone(padding, my, 20, 20, listOf(Component.literal("§f§l" + formatSpeciesName(m.species))))
                layout.skipTo(my + 23)
            }
        }

        // Facts
        layout.fill(padding, layout.y, right, layout.y + 1, DexColors.DIVIDER)
        layout.gap(4)
        val bucketText = if (herd.bucket.equals("boss", ignoreCase = true))
            tr("cobbledex-rei-emi-jei.herd.boss") else bucketLabel(herd.bucket)
        layout.wrapped(padding, tr("cobbledex-rei-emi-jei.herd.size_line", herd.maxHerdSize, bucketText), right - padding, 0xFFDDDDDD.toInt())

        val biomeNames = herd.conditions.biomes.map { formatBiomeName(it) }.distinct()
        val where = herd.conditions.where
        if (where != null) {
            whereLines(layout, where, herd.conditions, padding)
        } else if (biomeNames.isNotEmpty()) {
            layout.wrappedCommas(padding, "" + biomeNames.joinToString(", "), right - padding, 0xFFCCA066.toInt())
        }
        for (c in buildConditions(herd.conditions).take(PanelLayout.MAX_VISIBLE_CONDITIONS)) {
            layout.wrapped(padding, c, right - padding, 0xFFBBBBBB.toInt())
        }
        if (herd.conditions.context != "grounded") {
            layout.wrapped(padding, herd.conditions.displayContext, right - padding, 0xFFBBBBBB.toInt())
        }
        herd.conditions.anticondition?.structures?.takeIf { it.isNotEmpty() }?.let { ex ->
            layout.wrappedCommas(padding, tr("cobbledex-rei-emi-jei.herd.never_near", ex.joinToString(", ") { formatStructureName(it) }), right - padding, 0xFFCC8888.toInt())
        }
        for (wm in herd.conditions.weightMultipliers.take(2)) {
            val arrow = if (wm.multiplier < 1f) "▼" else if (wm.multiplier > 1f) "▲" else "●"
            layout.wrapped(padding, "$arrow ${formatWeight(wm.multiplier)}x ${wm.displayConditionSummary()}", right - padding, 0xFFCC9999.toInt())
        }

        if (herd.hasAlpha) {
            layout.gap(3)
            layout.wrapped(padding, tr("cobbledex-rei-emi-jei.herd.alpha_note"), right - padding, 0xFF8A8A8A.toInt())
        }

        layout.gap(padding)
        return HerdLayoutResult(layout, slots)
    }

    // --- Nature layout builder ---

    fun buildNatureLayout(data: NatureRecipeData): PanelLayout {
        val font = Minecraft.getInstance().font
        val padding = PanelLayout.PADDING
        val lineHeight = 10

        val nameColHeader = tr("cobbledex-rei-emi-jei.natures.name_col")
        val upColHeader = tr("cobbledex-rei-emi-jei.natures.up_col")
        val downColHeader = tr("cobbledex-rei-emi-jei.natures.down_col")
        val nameColWidth = maxOf(font.width(nameColHeader), NatureData.NATURES.maxOf { font.width(NatureData.natureName(it.name)) }) + 6
        val statMaxWidth = maxOf(
            font.width(upColHeader),
            font.width(downColHeader),
            NatureData.NATURES.mapNotNull { it.increasedStat?.let { s -> font.width(NatureData.statName(s)) } }.maxOrNull() ?: 0,
            NatureData.NATURES.mapNotNull { it.decreasedStat?.let { s -> font.width(NatureData.statName(s)) } }.maxOrNull() ?: 0
        ) + 6
        val tableWidth = (padding + 2) + nameColWidth + statMaxWidth * 2 + padding
        val panelWidth = computePanelWidth(tableWidth)

        val layout = PanelLayout(panelWidth)
        val right = layout.right

        val headerText = tr("category.cobbledex-rei-emi-jei.natures")
        layout.textCentered(headerText, 0xDDCC99)
        layout.skipTo(18)
        layout.separator()
        layout.skipTo(23)

        val nameCol = padding + 2
        val upCol = nameCol + nameColWidth
        val downCol = upCol + statMaxWidth
        layout.textAt(nameCol, layout.y, nameColHeader, 0xEEEEEE)
        layout.textAt(upCol, layout.y, upColHeader, 0xFF88FF88.toInt())
        layout.textAt(downCol, layout.y, downColHeader, 0xFFFF8888.toInt())
        layout.gap(lineHeight + 2)

        layout.fill(padding, layout.y - 1, right, layout.y, DexColors.DIVIDER_FAINT)

        for (nature in data.natures) {
            val nameColor = if (nature.isNeutral) 0xFFAAAAAA.toInt() else 0xFFFFFFFF.toInt()
            layout.text(nameCol, NatureData.natureName(nature.name), nameColor)

            if (nature.isNeutral) {
                layout.textAt(upCol, layout.y, "-", 0xFF777777.toInt())
                layout.textAt(downCol, layout.y, "-", 0xFF777777.toInt())
            } else {
                val upName = nature.increasedStat?.let { NatureData.statName(it) } ?: ""
                val downName = nature.decreasedStat?.let { NatureData.statName(it) } ?: ""
                layout.textAt(upCol, layout.y, upName, 0xFF88FF88.toInt())
                layout.textAt(downCol, layout.y, downName, 0xFFFF8888.toInt())
            }
            layout.gap(lineHeight)
        }

        layout.gap(padding)
        return layout
    }

    // --- Pokemon description layout builder ---

    fun buildPokemonDescriptionLayout(data: PokemonDescriptionRecipeData): PanelLayout {
        val headerText = tr("category.cobbledex-rei-emi-jei.pokemon_description")
        val width = computePanelWidth(
            measureHeaderWidth(Minecraft.getInstance().font, formatSpeciesName(data.speciesName), headerText),
            200
        )
        val layout = PanelLayout(width)
        val padding = PanelLayout.PADDING
        val right = layout.right

        drawHeader(layout, formatSpeciesName(data.speciesName), headerText, 0xDDCC99, dividerY = 20)
        layout.skipTo(26)

        val descText = tr(data.description)
        if (descText != data.description && descText.isNotBlank()) {
            val maxLines = PanelLayout.MAX_DESCRIPTION_LINES
            val allLines = wrapText(layout.font, descText, right - padding * 2 - 4)
            val visibleLines = if (allLines.size > maxLines) allLines.take(maxLines) else allLines
            for (line in visibleLines) {
                layout.text(padding + 4, line, 0xFFDDDDDD.toInt())
                layout.line()
            }
            if (allLines.size > maxLines) {
                val moreText = "..."
                val moreY = layout.y
                layout.text(padding + 4, moreText, 0xFF999999.toInt())
                layout.line()
                val overflowTooltip = allLines.drop(maxLines).map {
                    Component.literal(it).withStyle { s -> s.withColor(0xDDDDDD) }
                }
                layout.addTooltipZone(padding + 4, moreY, layout.font.width(moreText), PanelLayout.LINE_HEIGHT, overflowTooltip)
            }
        }

        layout.gap(padding + 4)
        return layout
    }

    // --- Cobbleworkers Jobs layout builder ---

    private val JOB_ICON_COLORS = mapOf(
        "apricorn_harvester" to 0xFFFF9933.toInt(),
        "amethyst_harvester" to 0xFFCC88FF.toInt(),
        "berry_harvester" to 0xFFFF6688.toInt(),
        "crop_harvester" to 0xFF88CC44.toInt(),
        "mint_harvester" to 0xFF66DDAA.toInt(),
        "netherwart_harvester" to 0xFFCC3333.toInt(),
        "tumblestone_harvester" to 0xFF88AACC.toInt(),
        "crop_irrigator" to 0xFF44AAFF.toInt(),
        "lava_generator" to 0xFFFF6600.toInt(),
        "water_generator" to 0xFF3399FF.toInt(),
        "snow_generator" to 0xFFAADDFF.toInt(),
        "fuel_generator" to 0xFFFF8833.toInt(),
        "brewing_stand_fuel_generator" to 0xFFDD66FF.toInt(),
        "fishing_loot_generator" to 0xFF3388CC.toInt(),
        "pickup_looter" to 0xFFDDAA33.toInt(),
        "dive_looter" to 0xFF2277BB.toInt(),
        "ground_item_gatherer" to 0xFFBB88CC.toInt(),
        "fire_extinguisher" to 0xFF44CCFF.toInt(),
        "honey_collector" to 0xFFFFCC00.toInt(),
        "archeologist" to 0xFFCC9966.toInt(),
        "healer" to 0xFFFF88AA.toInt(),
        "scout" to 0xFF66BBFF.toInt(),
    )

    private val PRIORITY_SYMBOLS = mapOf(
        "COMBO" to "\u2726",
        "MOVE" to "\u2694",
        "SPECIES" to "\u2605",
        "TYPE" to "\u25C6",
    )

    fun buildJobLayout(speciesName: String, match: JobMatch): PanelLayout {
        val speciesDisplay = formatSpeciesName(speciesName)
        val width = computePanelWidth(
            measureHeaderWidth(Minecraft.getInstance().font, speciesDisplay, match.rule.displayName),
            220
        )
        val layout = PanelLayout(width)
        val padding = PanelLayout.PADDING
        val right = layout.right
        val rule = match.rule
        val jobColor = JOB_ICON_COLORS[rule.id] ?: 0xFFAAAAFF.toInt()
        val contentWidth = right - (padding + 8)

        drawHeader(layout, speciesDisplay, rule.displayName, jobColor, dividerY = 20)
        layout.skipTo(26)

        // Job description
        layout.wrapped(padding + 4, rule.description, right - padding - 4, 0xFFCCCCCC.toInt())
        layout.gap(6)
        layout.separator(DexColors.DIVIDER_FAINT)
        layout.gap(4)

        // Requirements
        layout.text(padding, "Requirements", 0xFFDDAA44.toInt())
        layout.line()
        layout.gap(2)

        var hasReqs = false

        if (rule.requiredType != null && rule.requiredType != "NONE") {
            layout.wrapped(padding + 8, "\u2022 ${rule.requiredType.lowercase().replaceFirstChar { it.uppercase() }} type", contentWidth, 0xFFBBBBBB.toInt())
            hasReqs = true
        }

        if (rule.requiredMoves.isNotEmpty()) {
            val isCombo = rule.priority.equals("COMBO", ignoreCase = true)
            val label = if (isCombo) "Must know all moves:" else "Must know move:"
            layout.wrapped(padding + 8, "\u2022 $label", contentWidth, 0xFFBBBBBB.toInt())
            for (move in rule.requiredMoves) {
                layout.wrapped(padding + 16, "- ${move.replaceFirstChar { it.uppercase() }}", right - (padding + 16), 0xFFAAAA88.toInt())
            }
            hasReqs = true
        }

        if (rule.requiredAbility != null) {
            layout.wrapped(padding + 8, "\u2022 Ability: ${rule.requiredAbility.replaceFirstChar { it.uppercase() }}", contentWidth, 0xFFBBBBBB.toInt())
            hasReqs = true
        }

        if (rule.designatedSpecies.isNotEmpty()) {
            layout.wrapped(padding + 8, "\u2022 Designated species list", contentWidth, 0xFFBBBBBB.toInt())
            hasReqs = true
        }

        if (rule.hardcodedSpeciesEnabled && rule.hardcodedSpecies.isNotEmpty()) {
            val names = rule.hardcodedSpecies.joinToString(", ") { it.replaceFirstChar { c -> c.uppercase() } }
            layout.wrapped(padding + 8, "\u2022 Special: $names", contentWidth, 0xFFBBBBBB.toInt())
            hasReqs = true
        }

        if (!hasReqs) {
            layout.wrapped(padding + 8, "\u2022 No specific requirements", contentWidth, 0xFF999999.toInt())
        }

        layout.gap(4)
        layout.separator(DexColors.DIVIDER_FAINT)
        layout.gap(4)

        // Qualifications
        layout.wrapped(padding, "Why ${formatSpeciesName(speciesName)} Qualifies", right - padding, 0xFF77BB77.toInt())
        layout.gap(2)

        for (reason in match.reasons) {
            layout.wrapped(padding + 8, "\u2713 $reason", contentWidth, 0xFF88DD88.toInt())
        }

        layout.gap(padding)
        return layout
    }

    // --- Move learner grid layout builder ---
    //
    // Shown when a move's disc is looked up, or its Moves-page row is clicked. Instead of one page
    // per learner, every Pok\u00e9mon that can learn the move by any method (level-up / egg / tutor /
    // TM) is rendered as a grid of clickable icons; hovering a cell names the Pok\u00e9mon and the
    // method(s) by which it learns the move.

    // Grid column count is deliberately conservative. REI does NOT size the recipe panel to our
    // getDisplayWidth ✦ it sizes it to a blend (mode/median) of every visible category's max display
    // width (DefaultDisplayViewingScreen#bestWidthDisplay), so when an item/move lookup also matches
    // vanilla recipes the panel collapses toward ~190px and anything wider than that spills out both
    // sides of the frame. 9 cols * 20px + 12px padding = 192px, right at REI's minimum panel width.
    // JEI/EMI size exactly to the panel, so they just get a slightly narrower grid.
    // 9 cols x 7 rows. Kept short enough that a full page's panel (~195px) fits EMI's recipe
    // viewport and REI/JEI's frame at common GUI scales without the grid spilling past the panel.
    const val MOVE_LEARNERS_PER_PAGE = 63
    private const val MOVE_LEARNERS_COLS = 9
    private const val MOVE_LEARNERS_CELL = 20
    /** Hard cap for grid panels ✦ see the column-count note above. */
    private const val GRID_PANEL_MAX_WIDTH = 192

    data class MoveLearnersLayoutResult(
        val layout: PanelLayout,
        val pokemonSlots: List<PokemonSlotDef>,
    )

    private fun moveLearnersPanelWidth(): Int =
        (PanelLayout.PADDING * 2 + MOVE_LEARNERS_COLS * MOVE_LEARNERS_CELL)
            .coerceIn(PanelLayout.MIN_WIDTH, GRID_PANEL_MAX_WIDTH)

    /**
     * Exact panel geometry for the move-learner grid, derived without building the layout so
     * CategorySizer/RecipeHandle can size the frame cheaply (and identically to the rendered panel).
     */
    fun moveLearnersPanelSize(data: MoveLearnersRecipeData): CategorySizer.PanelSize {
        val width = moveLearnersPanelWidth()
        var gridTop = 24 + 2 // skipTo(24) + gap(2)
        if (data.moveDetail != null) gridTop += PanelLayout.LINE_HEIGHT // split row + line()
        gridTop += PanelLayout.LINE_HEIGHT + 1 // section text + line() + gap(1)
        val rows = (data.learners.size + MOVE_LEARNERS_COLS - 1) / MOVE_LEARNERS_COLS
        val height = gridTop + rows * MOVE_LEARNERS_CELL + PanelLayout.PADDING
        return CategorySizer.PanelSize(width, height)
    }

    private fun buildMoveLearnerCellTooltip(learner: MoveLearner): List<Component> {
        val lines = mutableListOf<Component>()
        lines.add(Component.literal("\u00a7f\u00a7l" + formatSpeciesName(learner.speciesName)))
        val methods = learner.learnMethods.ifEmpty { listOf(LearnMethod("Can learn", null)) }
        for (method in methods) {
            val label = if (method.detail != null) method.label + " (" + method.detail + ")" else method.label
            lines.add(Component.literal("\u00a7a\u2726 \u00a77" + label))
        }
        return lines
    }

    fun buildMoveLearnersLayout(data: MoveLearnersRecipeData): MoveLearnersLayoutResult {
        val padding = PanelLayout.PADDING
        val layout = PanelLayout(moveLearnersPanelWidth())
        val right = layout.right

        val moveKey = "cobblemon.move." + data.moveName
        val displayName = tr(moveKey).let { if (it == moveKey) titleCase(data.moveName) else it }
        val pageText = if (data.pageTotal > 1) data.pageIndex.toString() + "/" + data.pageTotal else ""

        drawHeader(layout, displayName, pageText, 0xFF888888.toInt(), dividerY = 20, leftX = padding)
        layout.skipTo(24)

        val detail = data.moveDetail
        if (detail != null) {
            val suffix = formatMoveSuffix(detail)
            val suffixColor = CATEGORY_ICONS[detail.category]?.second ?: 0xFFBBBBBB.toInt()
            val rowY = layout.y
            drawSplitRow(layout, padding, titleCase(detail.type), suffix, typeColor(detail.type), suffixColor)
            layout.addTooltipZone(padding, rowY, right - padding, PanelLayout.LINE_HEIGHT, buildMoveTooltip(detail))
            layout.line()
        }

        layout.gap(2)
        val sectionY = layout.y
        layout.text(padding, tr("cobbledex-rei-emi-jei.moves.move_learners"), 0xFFEEEEEE.toInt())
        layout.line()
        layout.gap(1)

        val gridTop = layout.y
        val slots = ArrayList<PokemonSlotDef>(data.learners.size)
        data.learners.forEachIndexed { i, learner ->
            val cx = padding + (i % MOVE_LEARNERS_COLS) * MOVE_LEARNERS_CELL
            val cy = gridTop + (i / MOVE_LEARNERS_COLS) * MOVE_LEARNERS_CELL
            val cellTooltip = buildMoveLearnerCellTooltip(learner)
            layout.addTooltipZone(cx, cy, MOVE_LEARNERS_CELL, MOVE_LEARNERS_CELL, cellTooltip)
            slots.add(
                PokemonSlotDef(
                    learner.speciesName, emptySet(), cx, cy, SlotRole.INPUT,
                    disableBackground = false, disableHighlight = false,
                    cellTooltip = cellTooltip,
                )
            )
        }
        val rows = (data.learners.size + MOVE_LEARNERS_COLS - 1) / MOVE_LEARNERS_COLS
        layout.addTooltipZone(
            padding, sectionY, right - padding, PanelLayout.LINE_HEIGHT,
            listOf(Component.literal("\u00a77" + tr("cobbledex-rei-emi-jei.moves.move_learners_hint"))),
        )
        layout.skipTo(gridTop + rows * MOVE_LEARNERS_CELL + padding)
        return MoveLearnersLayoutResult(layout, slots)
    }

    // --- Item-dropper grid layout builder ---
    //
    // Shown when an item is looked up. Instead of one page per dropping Pokémon, every Pokémon that
    // drops the item is rendered as a grid of clickable icons; hovering a cell names the Pokémon and
    // its drop chance / quantity for that item.

    const val ITEM_DROPPERS_PER_PAGE = 63 // 9 cols x 7 rows - see the height note above MOVE_LEARNERS_PER_PAGE
    private const val ITEM_DROPPERS_COLS = 9 // see the grid column-count note above MOVE_LEARNERS_COLS
    private const val ITEM_DROPPERS_CELL = 20

    data class ItemDroppersLayoutResult(
        val layout: PanelLayout,
        val pokemonSlots: List<PokemonSlotDef>,
    )

    /**
     * Exact panel geometry for the dropper grid, derived without building the layout so
     * CategorySizer/RecipeHandle can size the frame cheaply (and identically to the rendered panel).
     * Width tracks the actual column count so a 3-dropper grid gets a small panel, not a full-width one.
     */
    fun itemDroppersPanelSize(data: ItemDroppersRecipeData): CategorySizer.PanelSize {
        val padding = PanelLayout.PADDING
        val cols = data.droppers.size.coerceIn(1, ITEM_DROPPERS_COLS)
        val gridWidth = padding * 2 + cols * ITEM_DROPPERS_CELL
        val font = Minecraft.getInstance().font
        val pageText = if (data.pageTotal > 1) "${data.pageIndex}/${data.pageTotal}" else ""
        val headerWidth = padding + 22 + font.width(resolveItemName(data.itemId)) + 8 + font.width(pageText) + padding
        val sectionWidth = padding + font.width(tr("cobbledex-rei-emi-jei.drops.droppers")) + padding
        // Clamp to GRID_PANEL_MAX_WIDTH, not MAX_WIDTH: a long item name in the header must clip
        // (drawSplitRow already does) rather than widen the panel past what REI's frame will be.
        val width = maxOf(gridWidth, headerWidth, sectionWidth, PanelLayout.MIN_WIDTH)
            .coerceAtMost(GRID_PANEL_MAX_WIDTH)
        val rows = (data.droppers.size + ITEM_DROPPERS_COLS - 1) / ITEM_DROPPERS_COLS
        val height = 44 + rows * ITEM_DROPPERS_CELL
        return CategorySizer.PanelSize(width, height)
    }

    private fun buildItemDropperCellTooltip(dropper: ItemDropper): List<Component> {
        val lines = mutableListOf<Component>()
        lines.add(Component.literal("§f§l" + formatSpeciesName(dropper.speciesName)))
        for (entry in dropper.entries) {
            lines.add(Component.literal("§e✦ §7" + entry.displayPercentage + " ×" + entry.displayQuantity))
        }
        return lines
    }

    fun buildItemDroppersLayout(data: ItemDroppersRecipeData): ItemDroppersLayoutResult {
        val padding = PanelLayout.PADDING
        val layout = PanelLayout(itemDroppersPanelSize(data).width)
        val right = layout.right

        val itemName = resolveItemName(data.itemId)
        val pageText = if (data.pageTotal > 1) data.pageIndex.toString() + "/" + data.pageTotal else ""
        drawHeader(layout, itemName, pageText, 0xFF888888.toInt(), dividerY = 20)
        layout.skipTo(24)

        layout.gap(2)
        val sectionY = layout.y
        layout.text(padding, tr("cobbledex-rei-emi-jei.drops.droppers"), 0xFFEEEEEE.toInt())
        layout.line()
        layout.gap(1)

        val gridTop = layout.y
        val slots = ArrayList<PokemonSlotDef>(data.droppers.size)
        data.droppers.forEachIndexed { i, dropper ->
            val cx = padding + (i % ITEM_DROPPERS_COLS) * ITEM_DROPPERS_CELL
            val cy = gridTop + (i / ITEM_DROPPERS_COLS) * ITEM_DROPPERS_CELL
            val cellTooltip = buildItemDropperCellTooltip(dropper)
            layout.addTooltipZone(cx, cy, ITEM_DROPPERS_CELL, ITEM_DROPPERS_CELL, cellTooltip)
            slots.add(
                PokemonSlotDef(
                    dropper.speciesName, emptySet(), cx, cy, SlotRole.INPUT,
                    disableBackground = false, disableHighlight = false,
                    cellTooltip = cellTooltip,
                )
            )
        }
        val rows = (data.droppers.size + ITEM_DROPPERS_COLS - 1) / ITEM_DROPPERS_COLS
        layout.addTooltipZone(
            padding, sectionY, right - padding, PanelLayout.LINE_HEIGHT,
            listOf(Component.literal("§7" + tr("cobbledex-rei-emi-jei.drops.droppers_hint"))),
        )
        layout.skipTo(gridTop + rows * ITEM_DROPPERS_CELL + padding)
        return ItemDroppersLayoutResult(layout, slots)
    }

    // --- Alternate Forms layout ---

    data class FormLayoutResult(
        val layout: PanelLayout,
        val pokemonSlots: List<PokemonSlotDef>
    )

    private fun formHeaderTag(data: FormRecipeData): String {
        val headerBase = tr("category.cobbledex-rei-emi-jei.forms")
        return if (data.pageTotal > 1) "$headerBase (${data.pageIndex}/${data.pageTotal})" else headerBase
    }

    /** Panel width for an alternate-form page. [buildFormLayout] is the only caller. */
    private fun formPanelWidth(data: FormRecipeData): Int = computePanelWidth(
        measureHeaderWidth(Minecraft.getInstance().font, data.form.formDisplayName, formHeaderTag(data)),
        220,
    )

    fun buildFormLayout(data: FormRecipeData): FormLayoutResult {
        val font = Minecraft.getInstance().font
        val padding = PanelLayout.PADDING
        val form = data.form
        val headerTag = formHeaderTag(data)
        val width = formPanelWidth(data)
        val layout = PanelLayout(width)
        val right = layout.right
        val pokemonSlots = mutableListOf<PokemonSlotDef>()
        val labelWidth = 68
        val valueX = padding + labelWidth
        val valueWidth = right - valueX

        fun drawDetailRow(
            label: String,
            value: String,
            color: Int = 0xDDDDDD,
            tooltip: List<Component> = emptyList(),
        ) {
            if (value.isBlank()) return
            val rowTop = layout.y
            layout.clippedAt(padding + 4, rowTop, label, labelWidth - 6, 0x999999)
            layout.wrapped(valueX, value, valueWidth, color)
            val rowHeight = (layout.y - rowTop).coerceAtLeast(PanelLayout.LINE_HEIGHT)
            if (tooltip.isNotEmpty()) {
                layout.addTooltipZone(valueX, rowTop, valueWidth, rowHeight, tooltip)
            }
        }

        pokemonSlots.add(PokemonSlotDef(form.formKey, form.formAspects, padding, 2, SlotRole.INPUT))
        drawHeader(layout, form.formDisplayName, headerTag, 0xDDCC99, dividerY = 24)
        layout.skipTo(30)

        drawDetailRow("Base", formatSpeciesName(data.baseSpeciesName))
        drawDetailRow(
            "Typing",
            buildString {
                append(formatTypeName(form.primaryType))
                form.secondaryType?.let { append(" / ${formatTypeName(it)}") }
            },
            color = typeColor(form.primaryType),
        )

        if (form.abilities.isNotEmpty()) {
            val tooltipLines = form.abilities.flatMap(::buildAbilityTooltip)
            drawDetailRow(
                "Abilities",
                form.abilities.joinToString(", ") { ability -> formatAbilityName(ability) },
                color = 0xFF88CCFF.toInt(),
                tooltip = tooltipLines,
            )
        }

        form.hiddenAbility?.let { hiddenAbility ->
            drawDetailRow(
                "Hidden",
                formatAbilityName(hiddenAbility),
                color = 0xFF88CCFF.toInt(),
                tooltip = buildAbilityTooltip(hiddenAbility, hidden = true),
            )
        }

        form.baseStatTotal?.let { bst ->
            val bstColor = when {
                bst >= 600 -> 0xFFFF5555.toInt()
                bst >= 500 -> 0xFFFFCC33.toInt()
                bst >= 400 -> 0xFF77CC55.toInt()
                else -> 0xFFBBBBBB.toInt()
            }
            val delta = data.baseInfo?.baseStatTotal?.let { baseBst ->
                val change = bst - baseBst
                when {
                    change > 0 -> " (+$change vs base)"
                    change < 0 -> " ($change vs base)"
                    else -> " (same as base)"
                }
            }.orEmpty()
            drawDetailRow("BST", tr("cobbledex-rei-emi-jei.stats.bst", bst) + delta, bstColor)
        }

        layout.gap(1)
        layout.separator(DexColors.DIVIDER_SUBTLE)
        layout.gap(4)
        val formCount = tr("cobbledex-rei-emi-jei.forms.count", data.totalForms)
        layout.text(padding, formCount, 0x888888)

        // text() places at the current y without advancing it (see its own doc), so the trailing
        // gap must include the line's own height or the panel's computed height - and the dark
        // background sized from it - ends mid-glyph on this row instead of below it. Same fix as
        // the sibling "count" footers elsewhere in this file (Drops, Evolution chain, Moves).
        layout.gap(font.lineHeight + padding)
        return FormLayoutResult(layout, pokemonSlots)
    }

    // --- Riding layout builder ---

    private val MOUNT_TYPE_COLORS = mapOf(
        "LAND" to 0xFF8B6914.toInt(),
        "AIR" to 0xFF5599DD.toInt(),
        "LIQUID" to 0xFF3388AA.toInt(),
    )

    private val RIDING_STAT_COLORS = mapOf(
        "SPEED" to 0xFFFF6655.toInt(),
        "ACCEL" to 0xFFFFAA33.toInt(),
        // Cobblemon's own name for this stat ("Skill") gave players no idea what it affects, and
        // its one confirmed concrete effect in Cobblemon's own riding code (Boat/Liquid turning
        // responsiveness) is a maneuverability effect - "MANEUVER" reads clearly and matches this
        // row's other labels' length (SPEED/ACCEL/STAMINA), unlike the unabbreviated word.
        "MANEUVER" to 0xFF55CC55.toInt(),
        "JUMP" to 0xFF5599FF.toInt(),
        "STAMINA" to 0xFFCC66DD.toInt(),
    )

    fun buildRidingLayout(speciesName: String, data: RidingRecipeData): PanelLayout {
        val speciesDisplay = formatSpeciesName(speciesName)
        val headerText = tr("category.cobbledex-rei-emi-jei.riding")
        val width = computePanelWidth(
            measureHeaderWidth(Minecraft.getInstance().font, speciesDisplay, headerText),
            220
        )
        val layout = PanelLayout(width)
        val font = layout.font
        val padding = PanelLayout.PADDING
        val right = layout.right
        val mount = data.mount

        drawHeader(layout, speciesDisplay, headerText, 0xDDCC99, dividerY = 20)

        // Mount types + seats summary
        layout.skipTo(26)
        val typesStr = data.allMountTypes.joinToString(" / ")
        val seatsText = if (data.seats == 1) tr("cobbledex-rei-emi-jei.riding.seats.one") else tr("cobbledex-rei-emi-jei.riding.seats.many", data.seats)
        drawSplitRow(layout, padding, typesStr, seatsText, 0xFFAAAA88.toInt(), 0xFFBBBBBB.toInt())
        layout.line()
        if (data.conditionalSeats.isNotEmpty()) {
            val note = data.conditionalSeats.groupingBy { it }.eachCount().entries.joinToString(", ") { (cond, n) ->
                if (n > 1) "$n× $cond" else cond
            }
            layout.wrapped(padding + 4, tr("cobbledex-rei-emi-jei.riding.seats.conditional", note), right - padding - 4, 0xFF99BBDD.toInt())
        }
        layout.gap(4)

        // Page indicator
        if (data.mountTotal > 1) {
            val pageText = "Mount ${data.mountIndex + 1} / ${data.mountTotal}"
            layout.text(padding, pageText, 0xFFBBBBBB.toInt())
            layout.line()
            layout.gap(4)
        }

        // Single mount entry
        val typeColor = MOUNT_TYPE_COLORS[mount.mountType.uppercase()] ?: 0xFFBBBBBB.toInt()
        val styleStr = mount.ridingStyle.replaceFirstChar { it.uppercase() }
        layout.wrapped(padding, "${mount.mountType} - $styleStr", right - padding, typeColor)
        layout.gap(4)

        val stats = listOf(
            "SPEED" to (mount.speedMin to mount.speedMax),
            "ACCEL" to (mount.accelMin to mount.accelMax),
            "MANEUVER" to (mount.skillMin to mount.skillMax),
            "JUMP" to (mount.jumpMin to mount.jumpMax),
            "STAMINA" to (mount.staminaMin to mount.staminaMax),
        )

        val maxLabelWidth = stats.maxOf { font.width(it.first) }
        val barX = padding + maxLabelWidth + 4
        val valueSpace = 42
        val barMaxWidth = right - barX - valueSpace
        val maxStatValue = 220

        for ((statName, range) in stats) {
            val (min, max) = range
            val color = RIDING_STAT_COLORS[statName] ?: 0xFFAAAAAA.toInt()

            layout.text(padding, statName, 0xBBBBBB)

            // Background bar
            layout.fill(barX, layout.y + 1, barX + barMaxWidth, layout.y + 9, DexColors.DIVIDER_FAINT)
            // Min bar (darker)
            val minBarW = ((min.toFloat() / maxStatValue) * barMaxWidth).toInt().coerceAtLeast(0)
            layout.fill(barX, layout.y + 1, barX + minBarW, layout.y + 9, color)
            // Max bar (lighter overlay)
            val maxBarW = ((max.toFloat() / maxStatValue) * barMaxWidth).toInt().coerceAtLeast(0)
            val lighterColor = (color and 0x00FFFFFF) or 0x60000000
            layout.fill(barX + minBarW, layout.y + 1, barX + maxBarW, layout.y + 9, lighterColor)

            layout.textRight("$min-$max", 0xFFFFFF)
            layout.gap(13)
        }

        layout.gap(padding)
        return layout
    }

}

