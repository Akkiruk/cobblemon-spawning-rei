package com.cobbledex

import com.cobbledex.SpawnDisplayHelper.addSourceCaveat
import com.cobbledex.SpawnDisplayHelper.bucketColor
import com.cobbledex.SpawnDisplayHelper.bucketLabel
import com.cobbledex.SpawnDisplayHelper.clipToWidth
import com.cobbledex.SpawnDisplayHelper.computePanelWidth
import com.cobbledex.SpawnDisplayHelper.fishingLines
import com.cobbledex.SpawnDisplayHelper.formatDimension
import com.cobbledex.SpawnDisplayHelper.formatWeight
import com.cobbledex.SpawnDisplayHelper.placementLines
import com.cobbledex.SpawnDisplayHelper.resolveItemStack
import com.cobbledex.config.CobbleDexConfig
import com.cobbledex.platform.PlatformHelper
import net.minecraft.client.Minecraft
import net.minecraft.core.registries.Registries
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceLocation
import net.minecraft.tags.TagKey

/** Biome tags and mod names as this client sees them, for [SpawnPlaces]. */
object ClientPlaces : SpawnPlaces.Lookup {
    override fun day(): Long? = Minecraft.getInstance().level?.dayTime?.let { Math.floorDiv(it, 24000L) }

    // Search aliases ask about the same few tags for every species, so remember them per world.
    @Volatile private var cachedFor: Any? = null
    private val cache = java.util.concurrent.ConcurrentHashMap<String, List<String>>()

    override fun tagMembers(tag: String): List<String>? {
        val access = Minecraft.getInstance().connection?.registryAccess() ?: return null
        if (cachedFor !== access) {
            cache.clear()
            cachedFor = access
        }
        cache[tag]?.let { return it }
        val loc = ResourceLocation.tryParse(tag.removePrefix("#")) ?: return null
        val biomes = access.registry(Registries.BIOME).orElse(null) ?: return null
        val members = biomes.getTag(TagKey.create(Registries.BIOME, loc)).orElse(null)
            ?.mapNotNull { h -> h.unwrapKey().map { it.location().toString() }.orElse(null) }?.sorted()
            ?: emptyList()
        cache[tag] = members
        return members
    }

    override fun modName(namespace: String): String? = PlatformHelper.getModName(namespace)
}

/** The spawn category's pages: where to find it, one page per way, and special encounters. */
object SpawnLayout {
    data class SpawnLayoutResult(
        val layout: PanelLayout,
        val itemSlots: List<ItemSlotDef>,
        val categoryLinks: List<CategoryLinkDef> = emptyList(),
    )

    private const val PLACE_COLOR = 0xFFCCA066.toInt()
    private const val REGION_COLOR = 0xFF88CCFF.toInt()
    private const val SPECIAL_COLOR = 0xFF66DDCC.toInt()
    private const val HINT_COLOR = 0xFFAAAAAA.toInt()
    private const val LEVEL_COLOR = 0xFF0099FF.toInt()

    /** Lines per where-page, headings included; keeps a page under a screen. */
    const val WHERE_PAGE_LINES = 24

    /** The where-page is at least this wide, so line counts made with it never come up short. */
    private const val WHERE_WIDTH = 260

    /** A where-page row as wrapped lines: name, the starred places of a folded row, then its hints. */
    private class RowText(val right: List<Pair<String, Int>>, val name: List<String>, val best: List<String>, val hints: List<String>) {
        val lines: Int get() = name.size + best.size + hints.size
    }

    private fun rowText(row: SpawnPlaces.Row, shared: String?, right: Int): RowText {
        val font = Minecraft.getInstance().font
        val rowX = PanelLayout.INDENT_X
        val (label, labelColor) = rowLabel(row)
        val cols = listOfNotNull(
            label.takeIf { it.isNotEmpty() && (row.special != null || row.bucket != shared) }?.let { it to labelColor },
            row.levels?.let { levelText(it) to LEVEL_COLOR },
        )
        val colsW = cols.sumOf { font.width(it.first) + 6 }
        val name = (if (row.best && row.members.isEmpty()) "\u2605 " else "") + row.place.name
        val stars = row.members.filter { it.best }.map { it.place.name }
        val best = if (stars.isEmpty()) emptyList()
            else SpawnDisplayHelper.wrapToWidth(font, tr("cobbledex-rei-emi-jei.spawn.where.best", stars.take(4).joinToString(", ") { "\u2605 $it" }), right - rowX - 6)
        val hints = if (row.hints.isEmpty()) emptyList()
            else SpawnDisplayHelper.wrapText(font, row.hints.joinToString(" \u00B7 "), right - rowX - 6)
        return RowText(cols, SpawnDisplayHelper.wrapToWidth(font, name, right - rowX - colsW - 4), best, hints)
    }

    fun rowLines(row: SpawnPlaces.Row, shared: String?): Int = rowText(row, shared, WHERE_WIDTH - PanelLayout.PADDING).lines

    private fun bandLabel(layout: PanelLayout, key: String) {
        layout.text(PanelLayout.PADDING, tr(key), 0xFFE8E8E8.toInt())
        layout.line()
    }

    private fun bandRule(layout: PanelLayout) {
        layout.gap(2)
        layout.fill(PanelLayout.PADDING, layout.y, layout.right, layout.y + 1, DexColors.DIVIDER_FAINT)
        layout.gap(4)
    }

    /** Up to [visible] names, then `+N more` with the full list on hover. */
    private fun collapsedList(
        layout: PanelLayout, x: Int, maxWidth: Int, items: List<String>, color: Int,
        visible: Int = 5, perItemTooltip: ((Int) -> List<Component>)? = null,
    ) {
        if (items.isEmpty()) return
        val placements = layout.wrappedItemsWithPositions(x, items.take(visible), ", ", maxWidth, color)
        perItemTooltip?.let { tt ->
            placements.forEachIndexed { i, p -> layout.addTooltipZone(p.x, p.y, p.width, PanelLayout.LINE_HEIGHT, tt(i)) }
        }
        if (items.size > visible) {
            val moreText = tr("cobbledex-rei-emi-jei.spawn.more", items.size - visible)
            val moreY = layout.y
            layout.text(x, moreText, 0xFF9999AA.toInt())
            layout.line()
            layout.addTooltipZone(x, moreY, layout.font.width(moreText), PanelLayout.LINE_HEIGHT, listTooltip(items, "§7"))
        }
    }

    /** Text width of a list inside a tooltip, about what a tooltip shows comfortably. */
    private const val TOOLTIP_WIDTH = 320

    /**
     * A long list packed into a few comma-separated tooltip lines. A tooltip can't be hovered, so a list
     * too long even for that ends with a plain "and N more" instead of asking for another hover.
     */
    private fun listTooltip(entries: List<String>, base: String): List<Component> {
        val font = Minecraft.getInstance().font
        val (lines, left) = SpawnPlaces.packLines(entries, ", ", TOOLTIP_WIDTH, 26, font::width, base)
        return lines.map { Component.literal(base + it) } +
            listOfNotNull(if (left > 0) Component.literal("§8" + tr("cobbledex-rei-emi-jei.spawn.and_more", left)) else null)
    }

    private fun tagMembers(tagId: String): List<String> = ClientPlaces.tagMembers(tagId).orEmpty()

    private fun biomeIdName(id: String): String {
        val loc = ResourceLocation.tryParse(id) ?: return titleCase(id)
        val key = "biome.${loc.namespace}.${loc.path.replace('/', '.')}"
        return tr(key).takeIf { it != key } ?: titleCase(loc.path.substringAfterLast('/'))
    }

    private fun biomeTooltip(place: SpawnPlaces.Place, best: Boolean): List<Component> {
        val lines = mutableListOf<Component>(Component.literal("§e§l${place.name}"))
        if (place.region.isNotBlank()) lines.add(Component.literal("§7${place.region}"))
        val token = place.source
        if (token.startsWith("#") && place.kind == SpawnPlaces.Kind.TYPE) {
            val members = tagMembers(token)
            if (members.isEmpty()) lines.add(Component.literal("  §8${token.removePrefix("#")}"))
            else lines += listTooltip(members.map { biomeIdName(it) }, "§7")
        } else {
            lines += listTooltip(place.biomes.drop(1).map { biomeIdName(it) }, "§7")
            place.biomes.firstOrNull()?.let { lines.add(Component.literal("§8$it")) }
        }
        if (best) {
            lines += Component.literal("")
            lines += Component.literal("§6★ §f" + tr("cobbledex-rei-emi-jei.spawn.biome_best.title"))
            lines += Component.literal("§7" + tr("cobbledex-rei-emi-jei.spawn.biome_best.tooltip"))
        }
        return lines
    }

    private fun timeLine(spawn: SpawnInfo): String? = when (SpawnPageModel.normalizeTime(spawn.timeRange)) {
        SpawnPageModel.TimeLabel.DAY -> tr("cobbledex-rei-emi-jei.spawn.hint.day")
        SpawnPageModel.TimeLabel.NIGHT -> tr("cobbledex-rei-emi-jei.spawn.hint.night")
        SpawnPageModel.TimeLabel.DAWN -> tr("cobbledex-rei-emi-jei.spawn.hint.dawn")
        SpawnPageModel.TimeLabel.DUSK -> tr("cobbledex-rei-emi-jei.spawn.hint.dusk")
        SpawnPageModel.TimeLabel.ODD -> tr("cobbledex-rei-emi-jei.spawn.when.between", formatSpawnTime(spawn.timeRange!!))
        SpawnPageModel.TimeLabel.ANY -> null
    }

    private fun weatherLine(spawn: SpawnInfo): String? = when {
        spawn.weather.isThundering == true -> tr("cobbledex-rei-emi-jei.spawn.hint.thunder")
        spawn.weather.isRaining == true -> tr("cobbledex-rei-emi-jei.spawn.hint.rain")
        spawn.weather.isRaining == false -> tr("cobbledex-rei-emi-jei.spawn.hint.clear")
        else -> null
    }

    private fun multiplierLine(wm: WeightMultiplier): Pair<String, Boolean> {
        val arrow = if (wm.multiplier < 1f) "▼" else if (wm.multiplier > 1f) "▲" else "●"
        SpawnPageModel.phraseMultiplier(wm)?.let { return "$arrow ${it.text}" to it.spatial }
        return "$arrow ${formatWeight(wm.multiplier)}x ${wm.displayConditionSummary()}" to false
    }

    fun exclusionLines(anti: SpawnAntiCondition): List<String> {
        val lines = mutableListOf<String>()
        if (anti.biomes.isNotEmpty()) {
            lines.add(tr("cobbledex-rei-emi-jei.spawn.excluded.biomes", anti.biomes.joinToString(", ") { formatBiomeName(it) }))
        }
        if (anti.structures.isNotEmpty()) {
            lines.add(tr("cobbledex-rei-emi-jei.spawn.excluded.structures", anti.structures.joinToString(", ") { formatStructureName(it) }))
        }
        if (anti.minY != null || anti.maxY != null) {
            val r = listOfNotNull(anti.minY?.let { "Y ≥ $it" }, anti.maxY?.let { "Y ≤ $it" })
            lines.add(tr("cobbledex-rei-emi-jei.spawn.excluded.height", r.joinToString(", ")))
        }
        if (anti.timeRange != null) {
            lines.add(tr("cobbledex-rei-emi-jei.spawn.excluded.time", formatSpawnTime(anti.timeRange)))
        }
        if (anti.dimensions.isNotEmpty()) {
            lines.add(tr("cobbledex-rei-emi-jei.spawn.excluded.dimensions", anti.dimensions.joinToString(", ") { formatDimension(it) }))
        }
        when {
            anti.isThundering == true -> lines.add(tr("cobbledex-rei-emi-jei.spawn.excluded.weather", tr("cobbledex-rei-emi-jei.weather.thunder")))
            anti.isRaining == true -> lines.add(tr("cobbledex-rei-emi-jei.spawn.excluded.weather", tr("cobbledex-rei-emi-jei.weather.rain")))
            anti.isRaining == false -> lines.add(tr("cobbledex-rei-emi-jei.spawn.excluded.weather", tr("cobbledex-rei-emi-jei.weather.clear")))
        }
        if (anti.minLight != null || anti.maxLight != null) {
            val r = listOfNotNull(anti.minLight?.let { "≥ $it" }, anti.maxLight?.let { "≤ $it" })
            lines.add(tr("cobbledex-rei-emi-jei.spawn.excluded.light", r.joinToString(", ")))
        }
        anti.moonPhase?.let { lines.add(tr("cobbledex-rei-emi-jei.spawn.excluded.moon", formatMoonPhase(it))) }
        WeightConditionParts.rangeText(anti.minLureLevel, anti.maxLureLevel)?.let {
            lines.add(tr("cobbledex-rei-emi-jei.spawn.excluded.lure", it))
        }
        if (anti.isSlimeChunk == true) lines.add(tr("cobbledex-rei-emi-jei.spawn.excluded.slime_chunk"))
        if (anti.isPokeSnack == true) lines.add(tr("cobbledex-rei-emi-jei.spawn.excluded.poke_snack"))
        return lines
    }

    /**
     * The spawn's biomes, grouped under their region headings. The best-odds place goes first with a
     * star. Long lists fold into "+N more" per region so the page stays readable; the hover has them all.
     */
    private fun placeList(layout: PanelLayout, spawn: SpawnInfo, x: Int) {
        val places = SpawnPlaces.placesFor(spawn.copy(structures = emptyList()), ClientPlaces)
        val best = if (CobbleDexConfig.get().showBestBiome) SpawnDataIndex.bestSpawnBiomeForWay(spawn) else null
        val groups = places.groupBy { it.region }.entries
            .sortedByDescending { (_, list) -> list.any { it.source == best } }
        val total = places.size
        // Room for about this many names in all before lists start folding.
        val visible = if (total <= 16) total else maxOf(3, 16 / groups.size)
        val nameX = x + 6
        for ((region, list) in groups) {
            val ordered = list.sortedByDescending { it.source == best }
            layout.clipped(x, region, layout.right - x, REGION_COLOR)
            layout.line()
            collapsedList(
                layout, nameX, layout.right - nameX,
                ordered.map { if (it.source == best) "★ ${it.name}" else it.name }, PLACE_COLOR,
                visible = visible,
                perItemTooltip = { i -> biomeTooltip(ordered[i], ordered[i].source == best) },
            )
        }
    }

    /** A region world's places region by region, then whatever land has none, under the biomes it needs. */
    fun regionLines(layout: PanelLayout, where: SpawnWhere, spawn: SpawnInfo, x: Int) {
        val width = layout.right - x
        for (region in where.regions.filter { it.places.isNotEmpty() }) {
            layout.text(x, region.displayName, REGION_COLOR)
            layout.line()
            collapsedList(
                layout, x + 6, width - 6,
                region.places.map { (if (it.often) "★ " else "") + "${it.name} (${rangeText(it.levels)})" },
                PLACE_COLOR, visible = 4,
                perItemTooltip = { i -> placeTooltip(region, region.places[i]) },
            )
        }
        if (where.places.any { it.often }) {
            layout.wrapped(x, tr("cobbledex-rei-emi-jei.spawn.where.often"), width, 0xFF9999AA.toInt())
        }
        if (where.places.isNotEmpty() && where.places.all { it.spots }) {
            layout.wrapped(x, tr("cobbledex-rei-emi-jei.spawn.where.spots"), width, 0xFFCC9999.toInt())
        }
        for (beat in where.regions.mapNotNull { it.beat }.distinct()) layout.wrapped(x, SpawnPlaces.beatNote(beat), width, 0xFFCC9999.toInt())
        val other = where.regions.filter { it.other }
        if (other.isEmpty()) return
        val levels = other.map { it.otherLevels }
        layout.wrapped(x, tr("cobbledex-rei-emi-jei.spawn.where.also_in"), width, REGION_COLOR)
        layout.wrappedCommas(x + 6, other.joinToString(", ") { SpawnPlaces.capital(it.otherName) }, width - 6, PLACE_COLOR)
        layout.wrapped(x + 6, levelText(rangeText(levels.minOf { it.first }..levels.maxOf { it.last })), width - 6, LEVEL_COLOR)
        // tags that are just the named places say nothing about the land out there
        val biomes = SpawnPageModel.splitBiomes(spawn.biomes).climateOrConcrete.flatMap { SpawnPlaces.placesFor(it, ClientPlaces) }
            .filter { it.kind != SpawnPlaces.Kind.REGION }
        collapsedList(
            layout, x + 6, width - 6, biomes.map { it.name }, HINT_COLOR, visible = 3,
            perItemTooltip = { i -> biomeTooltip(biomes[i], false) },
        )
    }

    private fun placeTooltip(region: RegionWhere, place: PlaceHit): List<Component> = buildList {
        add(Component.literal("§f" + tr("cobbledex-rei-emi-jei.spawn.where.place", place.name, region.displayName)))
        add(Component.literal("§7" + levelText(rangeText(place.levels))))
        if (place.often) add(Component.literal("§6" + tr("cobbledex-rei-emi-jei.spawn.where.often")))
        if (place.spots) add(Component.literal("§7" + tr("cobbledex-rei-emi-jei.spawn.where.spots")))
        if (place.late) add(Component.literal("§7" + SpawnPlaces.lateNote(place.badges)))
        place.sky?.let { add(Component.literal("§7" + tr("cobbledex-rei-emi-jei.spawn.where.sky_$it"))) }
        place.swarm?.let { add(Component.literal("§e" + SpawnPlaces.swarmNote(it, ClientPlaces.day()))) }
        place.mix?.let { add(Component.literal("§7" + SpawnPlaces.foreignNote(it))) }
        place.cut?.let(SpawnPlaces::starterNote)?.let { add(Component.literal("§7" + it)) }
    }

    fun buildSpawnLayout(data: SpawnRecipeData): SpawnLayoutResult {
        val spawn = data.spawn
        val speciesName = data.speciesName
        val mergedFormVariants = data.mergedFormVariants
        val font = Minecraft.getInstance().font
        val padding = PanelLayout.PADDING
        val nameX = PanelLayout.TEXT_START_X + 6
        val name = formatSpeciesName(speciesName)
        val lvText = levelText(spawn.levelRange)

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
        val mults = if (CobbleDexConfig.get().showSpawnWeights) spawn.weightMultipliers.map { multiplierLine(it) } else emptyList()

        val width = computePanelWidth(
            nameX + font.width(name) + (formTag?.let { font.width(" ‹$it›") } ?: 0) + padding,
            padding + font.width(name) + 8 + font.width(lvText) + padding,
            216,
        )
        val layout = PanelLayout(width)
        val right = layout.right
        val contentW = right - padding
        val itemSlots = mutableListOf<ItemSlotDef>()

        var hx = nameX
        layout.textAt(hx, 6, name, 0xFFFFFFFF.toInt())
        hx += font.width(name)
        if (formTag != null) {
            val tagStr = " ‹$formTag›"
            val tagClipped = clipToWidth(font, tagStr, (right - hx - font.width(lvText) - 6).coerceAtLeast(8))
            layout.textAt(hx, 6, tagClipped, 0xFF9999AA.toInt())
            if (mergedFormVariants.size > 3) {
                layout.addTooltipZone(hx, 6, font.width(tagClipped), PanelLayout.LINE_HEIGHT,
                    listOf(Component.literal(mergedFormVariants.joinToString(", ")).withStyle { it.withColor(0xDDDDDD) }))
            }
        }
        layout.textRightAt(6, lvText, 0xFF0099FF.toInt())
        layout.textAt(nameX, 18, bucketLabel(spawn.bucket), bucketColor(spawn.bucket))
        layout.fill(padding, 30, right, 31, DexColors.DIVIDER)
        addSourceCaveat(layout, SpawnDataIndex.spawnSourceTier, width, headerHeight = 30)
        layout.skipTo(35)

        val indentX = PanelLayout.INDENT_X

        val extraDims = spawn.dimensions.filter { !it.contains("overworld") }
        val posLine = if (spawn.context != "grounded" && spawn.context != "fishing") spawn.displayContext else null
        val spatialMults = mults.filter { it.second }
        val placement = placementLines(spawn)
        val altLine = when {
            spawn.minY != null && spawn.maxY != null -> tr("cobbledex-rei-emi-jei.spawn.cond.y_range", spawn.minY, spawn.maxY)
            spawn.minY != null -> tr("cobbledex-rei-emi-jei.spawn.cond.y_min", spawn.minY)
            spawn.maxY != null -> tr("cobbledex-rei-emi-jei.spawn.cond.y_max", spawn.maxY)
            else -> null
        }
        val lavaLine = if (spawn.fluid?.contains("lava") == true && spawn.context != "submerged")
            tr("cobbledex-rei-emi-jei.spawn.special.in_fluid", tr("cobbledex-rei-emi-jei.fluid.lava")) else null
        val habitatList = data.habitats.ifEmpty { listOfNotNull(spawn.habitat) }
        val where = spawn.where
        // a region world lists its own places instead of the raw biomes
        val hasBiomes = where == null && split.climateOrConcrete.isNotEmpty()
        val noBiomeOrStructure = where == null && !hasBiomes && !hasStructure
        // Whole-dimension tags: "Overworld" only earns a line when it's the only "where" there is.
        val dimLabels = when {
            split.hasOverworld && noBiomeOrStructure && split.dimensions.isEmpty() -> listOf(tr("cobbledex-rei-emi-jei.spawn.anywhere_overworld"))
            split.hasOverworld && noBiomeOrStructure -> listOf(tr("cobbledex-rei-emi-jei.spawn.dim.overworld")) + split.dimensions
            where != null -> emptyList()
            else -> split.dimensions
        }
        val whereHas = hasBiomes || hasStructure || dimLabels.isNotEmpty() ||
            extraDims.isNotEmpty() || posLine != null || altLine != null || lavaLine != null ||
            habitatList.isNotEmpty() || antiSplit.positiveWhere.isNotEmpty() ||
            where != null || spawn.isPokeSnack == true || spawn.herd != null || spatialMults.isNotEmpty() ||
            placement.isNotEmpty()
        if (whereHas) {
            bandLabel(layout, "cobbledex-rei-emi-jei.spawn.band.where")
            for (h in habitatList) {
                h.displayLines().forEachIndexed { i, line ->
                    layout.wrapped(indentX, line, contentW, if (i == 0) PLACE_COLOR else HINT_COLOR)
                }
            }
            where?.let { regionLines(layout, it, spawn, indentX) }
            if (hasBiomes) placeList(layout, spawn, indentX)
            if (hasStructure) {
                collapsedList(layout, indentX, right - indentX, spawn.structures.map { formatStructureName(it) }, 0xFFCCB080.toInt(), visible = 4)
            }
            val dimColor = if (noBiomeOrStructure) PLACE_COLOR else HINT_COLOR
            dimLabels.forEach { d ->
                layout.wrapped(indentX, if (noBiomeOrStructure) d else tr("cobbledex-rei-emi-jei.spawn.in_dim", d), contentW, dimColor)
            }
            extraDims.forEach {
                layout.wrapped(indentX, tr("cobbledex-rei-emi-jei.spawn.in_dim", formatDimension(it)), contentW, HINT_COLOR)
            }
            posLine?.let { layout.wrapped(indentX, it, contentW, HINT_COLOR) }
            lavaLine?.let { layout.wrapped(indentX, it, contentW, 0xFFCC8866.toInt()) }
            altLine?.let { layout.wrapped(indentX, it, contentW, HINT_COLOR) }
            antiSplit.positiveWhere.forEach { layout.wrapped(indentX, it, contentW, HINT_COLOR) }
            if (spawn.isPokeSnack == true) {
                layout.wrapped(indentX, "◆ " + tr("cobbledex-rei-emi-jei.spawn.poke_snack"), contentW, 0xFFDDAA55.toInt())
            }
            if (spawn.herd != null) {
                val hy = layout.y
                layout.wrapped(indentX, tr("cobbledex-rei-emi-jei.spawn.herd.pointer"), contentW, 0xFFFFCC66.toInt())
                categoryLinks.add(CategoryLinkDef(HerdsDex.id, speciesName, indentX, hy, contentW - indentX, layout.y - hy))
            }
            placement.forEach { layout.wrapped(indentX, it, contentW, HINT_COLOR) }
            spatialMults.forEach { layout.wrapped(indentX, it.first, contentW, 0xFFCC9999.toInt()) }
            bandRule(layout)
        }

        val timeStr = timeLine(spawn)
        val weatherStr = weatherLine(spawn)
        val lightStr = SpawnPageModel.lightPhrase(spawn.minSkyLight, spawn.maxSkyLight, spawn.minLight, spawn.maxLight, spawn.canSeeSky)
        val tempMults = mults.filter { !it.second }
        val whenHas = timeStr != null || weatherStr != null || lightStr != null || spawn.moonPhase != null ||
            spawn.isSlimeChunk == true || spawn.isFishing || tempMults.isNotEmpty()
        if (whenHas) {
            bandLabel(layout, "cobbledex-rei-emi-jei.spawn.band.when")
            val tw = listOfNotNull(timeStr, weatherStr)
            if (tw.isNotEmpty()) layout.wrapped(indentX, tw.joinToString(", "), contentW, 0xFFDDDDDD.toInt())
            lightStr?.let { layout.wrapped(indentX, it, contentW, DexColors.SUBTLE) }
            spawn.moonPhase?.let { layout.wrapped(indentX, tr("cobbledex-rei-emi-jei.spawn.cond.moon", formatMoonPhase(it)), contentW, DexColors.SUBTLE) }
            if (spawn.isSlimeChunk == true) layout.wrapped(indentX, tr("cobbledex-rei-emi-jei.spawn.slime_chunk"), contentW, DexColors.SUBTLE)
            if (spawn.isFishing) fishingLines(spawn).forEach { layout.wrapped(indentX, it, contentW, DexColors.SUBTLE) }
            tempMults.forEach { layout.wrapped(indentX, it.first, contentW, 0xFFCC9999.toInt()) }
            bandRule(layout)
        }

        if (chips.isNotEmpty()) {
            bandLabel(layout, "cobbledex-rei-emi-jei.spawn.band.needs")
            for (chip in chips) {
                val cy = layout.y
                val stack = chip.itemId?.let { resolveItemStack(it) }
                if (stack != null && !stack.isEmpty) {
                    itemSlots.add(ItemSlotDef(chip.itemId, indentX, cy - 3, SlotRole.DISPLAY, size = 16))
                    layout.textAt(indentX + 18, cy, clipToWidth(font, chip.label, contentW - 18 - indentX), 0xFFCCCCCC.toInt())
                } else {
                    layout.textAt(indentX, cy, clipToWidth(font, chip.label, contentW - indentX), 0xFFCCCCCC.toInt())
                }
                layout.skipTo(cy + 18)
            }
            bandRule(layout)
        }

        val exLines = exclusionLines(antiSplit.remaining)
        if (exLines.isNotEmpty()) {
            val full = "✖ " + exLines.joinToString(" · ")
            val exY = layout.y
            layout.text(padding, clipToWidth(font, full, contentW), DexColors.DANGER)
            layout.line()
            if (font.width(full) > contentW) {
                layout.addTooltipZone(padding, exY, contentW, PanelLayout.LINE_HEIGHT,
                    exLines.map { Component.literal(it).withStyle { s -> s.withColor(0xEE8888) } })
            }
            bandRule(layout)
        }

        if (data.spawnTotal > 1) {
            layout.gap(1)
            layout.textCentered(tr("cobbledex-rei-emi-jei.spawn.of_n", data.spawnIndex, data.spawnTotal), DexColors.MUTED)
            layout.line()
        }
        layout.gap(padding)
        return SpawnLayoutResult(layout, itemSlots, categoryLinks)
    }

    private fun rowLabel(row: SpawnPlaces.Row): Pair<String, Int> = row.special?.let { SpawnPlaces.specialLabel(it) to SPECIAL_COLOR }
        ?: (row.bucket?.let { bucketLabel(it) to bucketColor(it) } ?: ("" to HINT_COLOR))

    private fun rowTooltip(row: SpawnPlaces.Row, specials: List<ObtainmentInfo>): List<Component> {
        val lines = mutableListOf<Component>()
        lines += Component.literal("§f§l${row.place.name}")
        if (row.place.region.isNotBlank()) lines += Component.literal("§7${row.place.region}")
        if (row.members.isNotEmpty()) {
            lines += listTooltip(row.members.map { m ->
                (if (m.best) "§6\u2605 §7" else "") + m.place.name + (m.levels?.let { " §8" + levelText(it) + "§7" } ?: "")
            }, "§7")
        } else if (row.place.kind == SpawnPlaces.Kind.TYPE) {
            lines += listTooltip(tagMembers(row.place.source).map { biomeIdName(it) }, "§8")
        } else if (row.place.biomes.size > 1) {
            lines += listTooltip(row.place.biomes.drop(1).map { biomeIdName(it) }, "§8")
        }
        // one line per way, however many places it covers
        for ((way, vs) in row.visits.groupBy { it.way }.toSortedMap()) {
            val v = vs.first()
            val what = v.special?.let { SpawnPlaces.specialLabel(it) } ?: v.bucket?.let { bucketLabel(it) }.orEmpty()
            val hints = v.hints.filter { h -> vs.all { h in it.hints } }
            val parts = listOfNotNull(what.ifBlank { null }, SpawnPlaces.mergeLevels(vs.mapNotNull { it.levels })?.let { levelText(it) }) + hints
            lines += Component.literal("§e" + tr("cobbledex-rei-emi-jei.spawn.where.way", way) + " §7" + parts.joinToString(", "))
        }
        if (row.special != null) {
            specials.filter { it.kind == row.special }.map { it.displayDescription }.distinct().forEach {
                lines += Component.literal("§7$it")
            }
        }
        if (row.best && row.members.isEmpty()) {
            lines += Component.literal("§6\u2605 §f" + tr("cobbledex-rei-emi-jei.spawn.biome_best.title"))
        }
        return lines
    }

    fun buildWhereLayout(data: SpawnWhereRecipeData): PanelLayout {
        val font = Minecraft.getInstance().font
        val padding = PanelLayout.PADDING
        val titleX = PanelLayout.TEXT_START_X + 6
        val species = formatSpeciesName(data.speciesName)
        val title = if (data.pageCount > 1) tr("cobbledex-rei-emi-jei.spawn.where.title_page", species, data.page + 1, data.pageCount)
            else tr("cobbledex-rei-emi-jei.spawn.where.title", species)
        val bestText = data.bestBiome?.let { tr("cobbledex-rei-emi-jei.spawn.index.best_biome", it) }

        val width = computePanelWidth(titleX + font.width(title) + padding, WHERE_WIDTH, bestText?.let { padding * 2 + font.width(it) } ?: 0)
        val layout = PanelLayout(width)
        val right = layout.right

        layout.textAt(titleX, 6, title, 0xFFFFFFFF.toInt())
        layout.fill(padding, 20, right, 21, DexColors.DIVIDER)
        addSourceCaveat(layout, SpawnDataIndex.spawnSourceTier, width, headerHeight = 20)
        layout.skipTo(25)

        if (data.page == 0) {
            data.sharedBucket?.let {
                layout.wrapped(padding, tr("cobbledex-rei-emi-jei.spawn.where.all_rarity", bucketLabel(it)), right - padding, bucketColor(it))
            }
            layout.wrapped(padding, tr("cobbledex-rei-emi-jei.spawn.where.help"), right - padding, DexColors.MUTED)
            layout.gap(2)
        }
        if (bestText != null) {
            val by = layout.y
            layout.clipped(padding, bestText, right - padding, PLACE_COLOR)
            layout.addTooltipZone(padding, by, font.width(bestText), PanelLayout.LINE_HEIGHT, listOf(
                Component.literal("§6\u2605 §f" + tr("cobbledex-rei-emi-jei.spawn.biome_best.title")),
                Component.literal("§7" + tr("cobbledex-rei-emi-jei.spawn.biome_best.tooltip")),
            ))
            layout.gap(PanelLayout.LINE_HEIGHT + 2)
        }

        val rowX = PanelLayout.INDENT_X
        for (section in data.sections) {
            layout.wrapped(padding, section.heading, right - padding, REGION_COLOR)
            for (row in section.rows) {
                val top = layout.y
                val text = rowText(row, data.sharedBucket, right)
                var x = right
                for ((t, color) in text.right.asReversed()) {
                    x -= font.width(t)
                    layout.textAt(x, top, t, color)
                    x -= 6
                }
                for (line in text.name) {
                    layout.text(rowX, line, PLACE_COLOR)
                    layout.line()
                }
                for (line in text.best) {
                    layout.text(rowX + 6, line, 0xFFDDBB66.toInt())
                    layout.line()
                }
                for (line in text.hints) {
                    layout.text(rowX + 6, line, HINT_COLOR)
                    layout.line()
                }
                layout.addTooltipZone(rowX, top, right - rowX, layout.y - top, rowTooltip(row, data.specials))
            }
            layout.gap(2)
        }
        layout.gap(padding)
        return layout
    }

    fun buildSpecialLayout(data: SpawnSpecialRecipeData): SpawnLayoutResult {
        val font = Minecraft.getInstance().font
        val padding = PanelLayout.PADDING
        val nameX = PanelLayout.TEXT_START_X + 6
        val name = formatSpeciesName(data.speciesName)
        val heading = tr("cobbledex-rei-emi-jei.spawn.special.title")
        val width = computePanelWidth(nameX + font.width(name) + 8 + font.width(heading) + padding, 216)
        val layout = PanelLayout(width)
        val right = layout.right
        val indentX = PanelLayout.INDENT_X
        val contentW = right - indentX
        val itemSlots = mutableListOf<ItemSlotDef>()

        layout.textAt(nameX, 6, name, 0xFFFFFFFF.toInt())
        layout.textRightAt(6, heading, SPECIAL_COLOR)
        layout.fill(padding, 20, right, 21, DexColors.DIVIDER)
        addSourceCaveat(layout, SpawnDataIndex.obtainmentSourceTier, width, headerHeight = 20)
        layout.skipTo(25)

        data.sources.forEachIndexed { i, o ->
            if (i > 0) bandRule(layout)
            val top = layout.y
            val label = SpawnPlaces.specialLabel(o.kind ?: o.method)
            layout.textAt(padding, top, label, SPECIAL_COLOR)
            o.level?.let { layout.textRightAt(top, levelText(it), 0xFF0099FF.toInt()) }
            layout.line()
            val places = SpawnPlaces.placesFor(o, ClientPlaces).filter { it.kind != SpawnPlaces.Kind.OTHER }
            for (p in places) {
                val text = if (p.region.isBlank() || p.region == p.name) p.name else "${p.region} › ${p.name}"
                layout.wrapped(indentX, text, contentW, PLACE_COLOR)
            }
            if (o.formAspects.isNotBlank()) {
                layout.wrapped(indentX, SpawnDisplayHelper.formatFormAspects(o.formAspects), contentW, 0xFF9999AA.toInt())
            }
            layout.wrapped(indentX, o.displayDescription, contentW, 0xFFDDDDDD.toInt())
            o.displayNotes.forEach { layout.wrapped(indentX, it, contentW, DexColors.SUBTLE) }
            for (item in (o.items + listOfNotNull(o.block)).distinct()) {
                val cy = layout.y
                val stack = resolveItemStack(item)
                if (!stack.isEmpty) itemSlots.add(ItemSlotDef(item, indentX, cy - 3, SlotRole.DISPLAY, size = 16))
                layout.textAt(indentX + 18, cy, clipToWidth(font, SpawnDisplayHelper.resolveItemName(item), contentW - 18), 0xFFCCCCCC.toInt())
                layout.skipTo(cy + 18)
            }
        }

        if (data.wayTotal > 1) {
            layout.gap(4)
            layout.textCentered(tr("cobbledex-rei-emi-jei.spawn.of_n", data.way, data.wayTotal), DexColors.MUTED)
            layout.line()
        }
        layout.gap(padding)
        return SpawnLayoutResult(layout, itemSlots)
    }
}
