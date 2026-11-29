package com.cobbledex

import net.minecraft.world.item.ItemStack
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

/**
 * Exports all CobbleDex data as a single .xlsx workbook with:
 * - Human-readable names (no raw IDs)
 * - 32x32 Pokémon/item icons embedded in every applicable sheet
 * - Styled blue headers, 13pt font, auto-fit column widths
 * - Frozen panes, auto-filter, per-sheet icon drawings
 * Import into Google Sheets (File → Import) and all tabs + icons are preserved.
 */
object SpreadsheetExporter {

    data class ExportResult(val filePath: Path, val sheetNames: List<String>, val speciesCount: Int)

    private data class PreparedExport(
        val filePath: Path,
        val sheets: List<SheetData>,
        val speciesCount: Int,
        val iconKeys: List<String>
    )

    private data class ActiveExport(
        val sender: DiagnosticService.MessageSender,
        val filePath: Path,
        val sheets: List<SheetData>,
        val speciesCount: Int,
        val iconKeys: List<String>,
        val pngByKey: MutableMap<String, ByteArray> = linkedMapOf(),
        val mediaIndex: MutableMap<String, Int> = linkedMapOf(),
        var currentIconIndex: Int = 0,
        var nextMediaIndex: Int = 1,
        var failures: Int = 0,
        var writingStarted: Boolean = false,
        @Volatile var writeResult: ExportResult? = null,
        @Volatile var writeFailure: Throwable? = null
    )

    private const val ICONS_PER_TICK = 1
    private const val ICON_PROGRESS_INTERVAL = 25

    private val speciesNameCache = mutableMapOf<String, String>()
    private val itemNameCache = mutableMapOf<String, String>()

    @Volatile
    private var activeExport: ActiveExport? = null

    private fun pokemon(raw: String): String =
        speciesNameCache.getOrPut(raw) { formatSpeciesName(raw) }

    private fun item(raw: String): String =
        itemNameCache.getOrPut(raw) { SpawnDisplayHelper.resolveItemName(raw) }

    private fun pct(value: Float): String {
        val formatted = if (value == value.toLong().toFloat()) value.toLong().toString() else "%.1f".format(value)
        return "$formatted%"
    }

    /** National dex number of a species key for sorting; species without one go last. */
    private fun dexOf(key: String): Int =
        SpawnDataIndex.speciesInfo[key]?.nationalDexNumber?.takeIf { it > 0 } ?: Int.MAX_VALUE

    private fun dexCell(key: String): String =
        dexOf(key).takeIf { it != Int.MAX_VALUE }?.toString() ?: ""

    /** Cobblemon's own move name when the language file has it ("Will-O-Wisp"), else the id title-cased. */
    private fun moveName(id: String): String {
        val key = "cobblemon.move.${id.lowercase()}"
        val translated = tr(key)
        return if (translated != key) translated else titleCase(id.replace("_", " "))
    }

    private fun <T> Map<String, T>.byDex(): List<Map.Entry<String, T>> =
        entries.sortedWith(compareBy({ dexOf(it.key) }, { it.key }))

    fun export(sender: DiagnosticService.MessageSender): Int {
        if (activeExport != null) {
            sender.send("§eCobbleDex export is already running.")
            return 0
        }

        val index = SpawnDataIndex

        if (!index.hasData()) {
            sender.send(tr("cobbledex-rei-emi-jei.cmd.no_data_short"))
            return 0
        }

        try {
            sender.send(tr("cobbledex-rei-emi-jei.cmd.export_start"))
            sender.send("§7Preparing workbook data...")

            val prepared = prepareExport(index)
            val export = ActiveExport(
                sender = sender,
                filePath = prepared.filePath,
                sheets = prepared.sheets,
                speciesCount = prepared.speciesCount,
                iconKeys = prepared.iconKeys
            )

            activeExport = export

            if (export.iconKeys.isEmpty()) {
                sender.send("§7No icons needed. Writing workbook in background...")
                startBackgroundWrite(export)
            } else {
                sender.send("§7Rendering icons gradually to reduce lag...")
                sender.send("§7Icons: 0/${export.iconKeys.size}")
                IconCapture.init(CAPTURE_OWNER)
            }
        } catch (e: Exception) {
            sender.send(tr("cobbledex-rei-emi-jei.cmd.export_failed", e.message ?: "unknown"))
            DebugLog.warn("Spreadsheet export failed: ${e.message}")
            e.printStackTrace()
            activeExport = null
            return 0
        }

        return 1
    }

    fun tick() {
        val export = activeExport ?: return

        export.writeFailure?.let {
            finishFailure(export, it)
            return
        }

        export.writeResult?.let {
            finishSuccess(export, it)
            return
        }

        if (export.writingStarted) {
            return
        }

        try {
            repeat(ICONS_PER_TICK) {
                if (export.currentIconIndex >= export.iconKeys.size) {
                    startBackgroundWrite(export)
                    return@repeat
                }

                val key = export.iconKeys[export.currentIconIndex]
                val png = captureIcon(key)
                if (png != null) {
                    export.pngByKey[key] = png
                    export.mediaIndex[key] = export.nextMediaIndex++
                } else {
                    export.failures++
                }
                export.currentIconIndex++

                val completed = export.currentIconIndex
                if (completed == export.iconKeys.size || completed % ICON_PROGRESS_INTERVAL == 0) {
                    export.sender.send("§7Icons: $completed/${export.iconKeys.size}")
                }

                if (export.currentIconIndex >= export.iconKeys.size) {
                    startBackgroundWrite(export)
                    return@repeat
                }
            }
        } catch (e: Exception) {
            finishFailure(export, e)
        }
    }

    private fun prepareExport(index: SpawnDataIndex): PreparedExport {
        speciesNameCache.clear()
        itemNameCache.clear()

        val gameDir = try {
            com.cobbledex.platform.PlatformHelper.getGameDir()
        } catch (_: Exception) { java.nio.file.Paths.get(".") }

        val exportDir = gameDir.resolve("cobbledex-export")
        Files.createDirectories(exportDir)

        val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
        val filePath = exportDir.resolve("CobbleDex_Data_$timestamp.xlsx")

        val sheets = mutableListOf<SheetData>()
        buildSpeciesOverview(index)?.let { sheets.add(it) }
        buildSpawnData(index)?.let { sheets.add(it) }
        buildHerds(index)?.let { sheets.add(it) }
        buildEvolutionData(index)?.let { sheets.add(it) }
        buildItemDrops(index)?.let { sheets.add(it) }
        buildMovesets(index)?.let { sheets.add(it) }
        buildMoveReference(index)?.let { sheets.add(it) }
        buildAbilityReference(index)?.let { sheets.add(it) }
        buildTmRecipes(index)?.let { sheets.add(it) }
        buildObtainmentData(index)?.let { sheets.add(it) }
        buildFossilData(index)?.let { sheets.add(it) }
        buildRidingData(index)?.let { sheets.add(it) }
        sheets.add(buildNatures())
        buildMarks(index)?.let { sheets.add(it) }
        buildTypeChart()?.let { sheets.add(it) }
        sheets.add(0, buildAbout(index, sheets.map { it.name } + "About"))

        val iconKeys = sheets
            .asSequence()
            .flatMap { sheet -> sheet.icons.asSequence().map { icon -> icon.cacheKey } }
            .distinct()
            .sorted()
            .toList()

        return PreparedExport(filePath, sheets, index.allSpeciesNames.size, iconKeys)
    }

    private fun startBackgroundWrite(export: ActiveExport) {
        if (export.writingStarted) return

        export.writingStarted = true
        IconCapture.cleanup(CAPTURE_OWNER)
        export.sender.send("§7Writing workbook in background...")

        val iconRegistry = IconRegistry(
            pngByKey = export.pngByKey.toMap(),
            mediaIndex = export.mediaIndex.toMap()
        )

        thread(name = "CobbleDex Spreadsheet Export", isDaemon = true) {
            try {
                writeXlsx(export.filePath, export.sheets, iconRegistry)
                writeJson(jsonPathFor(export.filePath), export.sheets)
                DebugLog.info(
                    "Icon capture complete: ${iconRegistry.pngByKey.size} succeeded, " +
                        "${export.failures} failed out of ${export.iconKeys.size} unique keys"
                )
                export.writeResult = ExportResult(export.filePath, export.sheets.map { it.name }, export.speciesCount)
            } catch (t: Throwable) {
                export.writeFailure = t
            }
        }
    }

    private fun finishSuccess(export: ActiveExport, result: ExportResult) {
        activeExport = null
        IconCapture.cleanup(CAPTURE_OWNER)
        export.sender.send(tr("cobbledex-rei-emi-jei.cmd.export_done", result.sheetNames.size, result.speciesCount))
        export.sender.send("§7${result.filePath.toAbsolutePath()}")
        export.sender.send("§7${jsonPathFor(result.filePath).toAbsolutePath()}")
        for (name in result.sheetNames) export.sender.send("§7  • $name")
    }

    private fun finishFailure(export: ActiveExport, error: Throwable) {
        activeExport = null
        IconCapture.cleanup(CAPTURE_OWNER)
        export.sender.send(tr("cobbledex-rei-emi-jei.cmd.export_failed", error.message ?: "unknown"))
        DebugLog.warn("Spreadsheet export failed: ${error.message}")
        error.printStackTrace()
    }

    // ══════════════════════════════════════════════════════════════════
    //  Icon registry - deduplicated icon capture
    // ══════════════════════════════════════════════════════════════════

    /** Maps a cache key → PNG bytes. Built once, shared across all sheets. */
    private data class IconRegistry(
        val pngByKey: Map<String, ByteArray>,
        val mediaIndex: Map<String, Int> // key → media file index (1-based)
    )

    private fun captureIcon(cacheKey: String): ByteArray? {
        if (cacheKey.startsWith("item:")) {
            val itemId = cacheKey.removePrefix("item:")
            val stack = SpawnDisplayHelper.resolveItemStack(itemId)
            if (stack.isEmpty) {
                DebugLog.warn("Icon resolve failed - no ItemStack for key: $cacheKey")
                return null
            }
            return IconCapture.captureItemToPng(stack)
        }
        // Resolve form info from index so alternate forms get correct model + aspects
        val info = SpawnDataIndex.speciesInfo[cacheKey]
        val speciesId = info?.baseSpeciesName ?: cacheKey
        val aspects = info?.formAspects ?: emptySet()
        return IconCapture.captureSpeciesToPng(speciesId, aspects)
    }

    // ══════════════════════════════════════════════════════════════════
    //  Sheet data model
    // ══════════════════════════════════════════════════════════════════

    private data class CellIcon(val cacheKey: String, val row: Int, val col: Int)

    private data class SheetData(
        val name: String,
        val rows: List<List<String>>,
        val icons: List<CellIcon> = emptyList(),
        val hasIcons: Boolean = icons.isNotEmpty(),
        val iconColumns: Set<Int> = icons.map { it.col }.toSet()
    )

    // ══════════════════════════════════════════════════════════════════
    //  Sheet builders - Dex # first, no IDs, % symbols, icons
    // ══════════════════════════════════════════════════════════════════

    private fun buildSpeciesOverview(index: SpawnDataIndex): SheetData? {
        val species = index.speciesInfo
        if (species.isEmpty()) return null

        val rows = mutableListOf<List<String>>()
        val icons = mutableListOf<CellIcon>()

        rows.add(listOf(
            "", "Dex #", "Name", "Form", "Base Species",
            "Type 1", "Type 2",
            "HP", "Attack", "Defense", "Sp. Atk", "Sp. Def", "Speed", "BST",
            "Catch Rate", "Height (m)", "Weight (kg)",
            "Ability 1", "Ability 2", "Hidden Ability",
            "Egg Group 1", "Egg Group 2",
            "Male Ratio", "Egg Cycles",
            "EXP Group", "Base EXP Yield", "Base Friendship",
            "EV HP", "EV Atk", "EV Def", "EV SpA", "EV SpD", "EV Spe",
            "Has Spawns", "Has Drops", "Has Evolutions",
            "Labels", "Shoulder Mountable",
            "Pre-Evolution", "Aspects", "Added By", "Pokedex Description"
        ))

        for ((key, info) in species.byDex()) {
            val stats = info.baseStats
            val evs = info.evYield
            val abilities = info.abilities ?: emptyList()
            val eggGroups = info.eggGroups ?: emptyList()

            icons.add(CellIcon(info.name, rows.size, 0))
            rows.add(listOf(
                "",
                if (info.nationalDexNumber > 0) info.nationalDexNumber.toString() else "",
                pokemon(info.name),
                info.formName?.let { titleCase(it) } ?: "",
                info.baseSpeciesName?.let { pokemon(it) } ?: "",
                formatTypeName(info.primaryType),
                info.secondaryType?.let { formatTypeName(it) } ?: "",
                stats?.get("hp")?.toString() ?: "",
                stats?.get("atk")?.toString() ?: "",
                stats?.get("def")?.toString() ?: "",
                stats?.get("spa")?.toString() ?: "",
                stats?.get("spd")?.toString() ?: "",
                stats?.get("spe")?.toString() ?: "",
                info.baseStatTotal?.toString() ?: "",
                info.catchRate.toString(),
                "%.1f".format(info.height / 10f),
                "%.1f".format(info.weight / 10f),
                abilities.getOrElse(0) { "" }.let { if (it.isNotEmpty()) formatAbilityName(it) else "" },
                abilities.getOrElse(1) { "" }.let { if (it.isNotEmpty()) formatAbilityName(it) else "" },
                info.hiddenAbility?.let { formatAbilityName(it) } ?: "",
                eggGroups.getOrElse(0) { "" }.let { if (it.isNotEmpty()) formatEggGroupName(it) else "" },
                eggGroups.getOrElse(1) { "" }.let { if (it.isNotEmpty()) formatEggGroupName(it) else "" },
                info.maleRatio?.let { if (it < 0f) "Genderless" else "%.1f%%".format(it * 100) } ?: "",
                info.eggCycles?.toString() ?: "",
                info.experienceGroup?.let { formatExpGroup(it) } ?: "",
                info.baseExperienceYield?.toString() ?: "",
                info.baseFriendship?.toString() ?: "",
                evs?.get("hp")?.toString() ?: "0",
                evs?.get("atk")?.toString() ?: "0",
                evs?.get("def")?.toString() ?: "0",
                evs?.get("spa")?.toString() ?: "0",
                evs?.get("spd")?.toString() ?: "0",
                evs?.get("spe")?.toString() ?: "0",
                if (index.spawnsBySpecies.containsKey(key)) "Yes" else "No",
                if (info.drops?.isNotEmpty() == true) "Yes" else "No",
                if (index.evolutionsBySpecies.containsKey(key)) "Yes" else "No",
                info.labels?.joinToString("; ") { titleCase(it) } ?: "",
                if (info.shoulderMountable) "Yes" else "No",
                info.preEvolution?.let { pokemon(it) } ?: "",
                info.formAspects.joinToString("; ") { formatAspect(it) },
                info.source?.let { titleCase(it) } ?: "",
                info.description?.let { key -> tr(key).takeUnless { it == key } }?.replace(Regex("\\s+"), " ")?.trim() ?: ""
            ))
        }

        return SheetData("Species Overview", rows, icons)
    }

    private fun whereCell(where: SpawnWhere): String =
        where.regions.flatMap { r -> r.places.map { "${it.name}, ${r.displayName} (${rangeText(it.levels)})" } + listOfNotNull(r.otherName.takeIf { _ -> r.other }) }
            .joinToString("; ")

    private fun buildSpawnData(index: SpawnDataIndex): SheetData? {
        val spawns = index.spawnsBySpecies
        if (spawns.isEmpty()) return null

        val rows = mutableListOf<List<String>>()
        val icons = mutableListOf<CellIcon>()

        rows.add(listOf(
            "", "Dex #", "Pokemon", "Form", "Bucket", "Spawn Weight",
            "Level Range", "Context",
            "Biomes", "Time", "Weather",
            "Dimensions", "Structures",
            "Can See Sky", "Min Light", "Max Light",
            "Min Sky Light", "Max Sky Light",
            "Min Y", "Max Y",
            "Nearby Blocks", "Base Blocks",
            "Moon Phase", "Presets",
            "Fluid", "Weight Multipliers", "Min Lure Level", "Max Lure Level", "Rod", "Bait",
            "X Range", "Z Range", "Spawn Drops",
            "Excluded Conditions", "Poke Snack Only", "Slime Chunk Only",
            "Habitat", "Herd", "Warnings", "Spawn ID"
        ))

        for ((speciesKey, spawnList) in spawns.byDex()) {
            for (spawn in spawnList) {
                val weatherText = buildString {
                    spawn.weather.isRaining?.let { append(if (it) "Rain" else "No Rain") }
                    spawn.weather.isThundering?.let {
                        if (isNotEmpty()) append(", ")
                        append(if (it) "Thunder" else "No Thunder")
                    }
                }

                val multipliers = spawn.weightMultipliers.joinToString("; ") { wm ->
                    "${wm.multiplier}x ${wm.displayConditionSummary()}".trim()
                }

                icons.add(CellIcon(spawn.pokemon, rows.size, 0))
                rows.add(listOf(
                    "",
                    dexCell(speciesKey),
                    pokemon(spawn.pokemon),
                    if (spawn.formAspects.isNotBlank()) SpawnDisplayHelper.formatFormAspects(spawn.formAspects) else "",
                    titleCase(spawn.bucket),
                    spawn.weight.toString(),
                    spawn.levelRange,
                    titleCase(spawn.context),
                    spawn.where?.let(::whereCell) ?: spawn.biomes.joinToString("; ") { formatBiomeName(it) },
                    spawn.timeRange?.let { formatSpawnTime(it) } ?: "Any",
                    weatherText.ifEmpty { "Any" },
                    spawn.dimensions.joinToString("; ") { SpawnDisplayHelper.formatDimension(it) },
                    spawn.structures.joinToString("; ") { formatStructureName(it) },
                    spawn.canSeeSky?.let { if (it) "Yes" else "No" } ?: "",
                    spawn.minLight?.toString() ?: "",
                    spawn.maxLight?.toString() ?: "",
                    spawn.minSkyLight?.toString() ?: "",
                    spawn.maxSkyLight?.toString() ?: "",
                    spawn.minY?.toString() ?: "",
                    spawn.maxY?.toString() ?: "",
                    spawn.neededNearbyBlocks.joinToString("; ") { formatBlockName(it) },
                    spawn.neededBaseBlocks.joinToString("; ") { formatBlockName(it) },
                    spawn.moonPhase?.let { formatMoonPhase(it) } ?: "",
                    spawn.presets.joinToString("; ") { titleCase(it) },
                    spawn.fluid?.let { formatId(it) } ?: "",
                    multipliers,
                    spawn.minLureLevel?.toString() ?: "",
                    spawn.maxLureLevel?.toString() ?: "",
                    spawn.rodType?.let { formatItemId(it) } ?: "",
                    spawn.bait?.let { formatItemId(it) } ?: "",
                    WeightConditionParts.rangeText(spawn.minX, spawn.maxX) ?: "",
                    WeightConditionParts.rangeText(spawn.minZ, spawn.maxZ) ?: "",
                    spawn.spawnDrops.joinToString("; ") { formatItemId(it.itemId) },
                    excludedConditions(spawn.anticondition),
                    if (spawn.isPokeSnack == true) "Yes" else "",
                    if (spawn.isSlimeChunk == true) "Yes" else "",
                    spawn.habitat?.habitatName ?: "",
                    spawn.herd?.let { herd -> "${herd.members.joinToString(", ") { pokemon(it.species) }} (max ${herd.maxHerdSize})" } ?: "",
                    spawn.conditionWarnings.joinToString("; "),
                    spawn.id
                ))
            }
        }

        return SheetData("Spawn Data", rows, icons)
    }

    /** One cell describing everything a spawn must NOT meet, e.g. `Biomes: Desert; Raining`. */
    private fun excludedConditions(anti: SpawnAntiCondition?): String {
        if (anti == null || anti.isEmpty) return ""
        val parts = mutableListOf<String>()
        if (anti.biomes.isNotEmpty()) parts.add("Biomes: " + anti.biomes.joinToString(", ") { formatBiomeName(it) })
        if (anti.structures.isNotEmpty()) parts.add("Structures: " + anti.structures.joinToString(", ") { formatStructureName(it) })
        if (anti.dimensions.isNotEmpty()) parts.add("Dimensions: " + anti.dimensions.joinToString(", ") { SpawnDisplayHelper.formatDimension(it) })
        if (anti.neededBaseBlocks.isNotEmpty()) parts.add("Base blocks: " + anti.neededBaseBlocks.joinToString(", ") { formatBlockName(it) })
        if (anti.neededNearbyBlocks.isNotEmpty()) parts.add("Nearby blocks: " + anti.neededNearbyBlocks.joinToString(", ") { formatBlockName(it) })
        anti.timeRange?.let { parts.add("Time: " + formatTimeRange(it)) }
        anti.isRaining?.let { parts.add(if (it) "Rain" else "No rain") }
        anti.isThundering?.let { parts.add(if (it) "Thunder" else "No thunder") }
        if (anti.minY != null || anti.maxY != null) parts.add("Y: ${anti.minY ?: "-"} to ${anti.maxY ?: "-"}")
        if (anti.minLight != null || anti.maxLight != null) parts.add("Light: ${anti.minLight ?: "-"} to ${anti.maxLight ?: "-"}")
        anti.moonPhase?.let { parts.add("Moon: $it") }
        return parts.joinToString("; ")
    }

    private fun buildEvolutionData(index: SpawnDataIndex): SheetData? {
        val evolutions = index.evolutionsBySpecies
        if (evolutions.isEmpty()) return null

        val rows = mutableListOf<List<String>>()
        val icons = mutableListOf<CellIcon>()

        rows.add(listOf(
            "", "Dex #", "From", "From Form",
            "To", "To Form",
            "Method", "Requirements",
            "Required Item", "Consumes Held Item"
        ))

        for ((fromKey, evoList) in evolutions.byDex()) {
            for (evo in evoList) {
                icons.add(CellIcon(evo.fromSpecies, rows.size, 0))
                rows.add(listOf(
                    "",
                    dexCell(fromKey),
                    pokemon(evo.fromSpecies),
                    evo.fromAspects.joinToString("; ") { formatAspect(it) },
                    pokemon(evo.toSpecies),
                    evo.toAspects.joinToString("; ") { formatAspect(it) },
                    titleCase(evo.variant),
                    evo.requirements.joinToString("; ") { it.displayText },
                    evo.requiredContext?.let { item(it) } ?: "",
                    if (evo.consumeHeldItem) "Yes" else "No"
                ))
            }
        }

        return SheetData("Evolutions", rows, icons)
    }

    private fun buildItemDrops(index: SpawnDataIndex): SheetData? {
        val speciesInfo = index.speciesInfo
        val hasDrops = speciesInfo.any { it.value.drops?.isNotEmpty() == true }
        if (!hasDrops) return null

        val rows = mutableListOf<List<String>>()
        val icons = mutableListOf<CellIcon>()

        rows.add(listOf(
            "", "Dex #", "Pokemon", "", "Item", "Drop Chance", "Quantity"
        ))

        val withDrops = speciesInfo.filterValues { it.drops?.isNotEmpty() == true }

        for ((_, info) in withDrops.byDex()) {
            for (drop in info.drops!!) {
                val rowIdx = rows.size
                icons.add(CellIcon(info.name, rowIdx, 0))
                icons.add(CellIcon("item:${drop.itemId}", rowIdx, 3))

                val qty = if (drop.quantityRange != null) {
                    drop.quantityRange.replace("-", "-")
                } else {
                    drop.quantity.toString()
                }

                rows.add(listOf(
                    "",
                    if (info.nationalDexNumber > 0) info.nationalDexNumber.toString() else "",
                    pokemon(info.name),
                    "", // item icon
                    item(drop.itemId),
                    pct(drop.percentage),
                    qty
                ))
            }
        }

        return SheetData("Item Drops", rows, icons)
    }

    private fun buildMovesets(index: SpawnDataIndex): SheetData? {
        val speciesInfo = index.speciesInfo
        val hasMoves = speciesInfo.any {
            val i = it.value
            i.levelUpMoves?.isNotEmpty() == true || i.eggMoves?.isNotEmpty() == true ||
                i.tutorMoves?.isNotEmpty() == true || i.tmMoves?.isNotEmpty() == true ||
                i.legacyMoves?.isNotEmpty() == true
        }
        if (!hasMoves) return null

        val rows = mutableListOf<List<String>>()

        rows.add(listOf("Dex #", "Pokemon", "Form", "Learn Method", "Level", "Move"))

        for ((_, info) in speciesInfo.byDex()) {
            fun addMove(method: String, level: String, move: MoveDetail) {
                rows.add(listOf(
                    if (info.nationalDexNumber > 0) info.nationalDexNumber.toString() else "",
                    pokemon(info.name),
                    info.formName?.let { titleCase(it) } ?: "",
                    method, level,
                    moveName(move.name)
                ))
            }

            info.levelUpMoves?.sortedBy { it.level }?.forEach { lum ->
                // Level 0 is how a move learned on evolving is stored.
                for (move in lum.moves) {
                    if (lum.level <= 0) addMove("Evolution", "", move) else addMove("Level Up", lum.level.toString(), move)
                }
            }
            info.eggMoves?.forEach { move -> addMove("Egg", "", move) }
            info.tutorMoves?.forEach { move -> addMove("Tutor", "", move) }
            info.tmMoves?.forEach { move -> addMove("TM", "", move) }
            info.legacyMoves?.forEach { move -> addMove("Legacy", "", move) }
        }

        return SheetData("Learnsets", rows)
    }

    /** Every move once, with its stats, how many species learn it, and whether it has a TM. */
    private fun buildMoveReference(index: SpawnDataIndex): SheetData? {
        val byName = linkedMapOf<String, MoveDetail>()
        for (info in index.speciesInfo.values) {
            info.levelUpMoves?.forEach { lum -> lum.moves.forEach { byName.putIfAbsent(it.name.lowercase(), it) } }
            listOfNotNull(info.eggMoves, info.tutorMoves, info.tmMoves, info.legacyMoves)
                .forEach { list -> list.forEach { byName.putIfAbsent(it.name.lowercase(), it) } }
        }
        if (byName.isEmpty()) return null

        val rows = mutableListOf<List<String>>()
        rows.add(listOf(
            "Move", "Type", "Category", "Power", "Accuracy", "PP", "Priority", "Target",
            "Secondary Effect Chance", "Species That Learn It", "Has TM", "Description"
        ))
        for ((id, move) in byName.entries.sortedBy { moveName(it.key).lowercase() }) {
            val template = moveTemplate(id)
            rows.add(listOf(
                moveName(move.name),
                formatTypeName(move.type),
                titleCase(move.category),
                if (move.power > 0) move.power.toString() else "-",
                if (move.accuracy > 0) "${move.accuracy}%" else "-",
                move.pp.toString(),
                template?.let { runCatching { it.priority.toString() }.getOrNull() } ?: "",
                template?.let { runCatching { titleCase(it.target.name.replace(Regex("([a-z])([A-Z])"), "$1 $2").replace('_', ' ')) }.getOrNull() } ?: "",
                template?.let { secondaryEffectChance(it) } ?: "-",
                (index.speciesByMove[id]?.size ?: 0).toString(),
                if (index.tmInfoByMove.containsKey(id)) "Yes" else "No",
                moveDescription(id, template)
            ))
        }
        return SheetData("Moves", rows)
    }

    /** Cobblemon's own move definition; null on a Cobblemon build or pack that doesn't have it. */
    private fun moveTemplate(id: String): com.cobblemon.mod.common.api.moves.MoveTemplate? =
        try { com.cobblemon.mod.common.api.moves.Moves.getByName(id.lowercase()) } catch (_: Throwable) { null }

    private fun moveDescription(id: String, template: com.cobblemon.mod.common.api.moves.MoveTemplate?): String {
        val key = "cobblemon.move.${id.lowercase()}.desc"
        val translated = tr(key)
        if (translated != key) return translated
        return try { template?.description?.string.orEmpty().takeUnless { it == key }.orEmpty() } catch (_: Throwable) { "" }
    }

    /** The chance (in percent) of the move's side effect, e.g. Thunderbolt's 10% paralysis; "-" if it has none. */
    private fun secondaryEffectChance(template: com.cobblemon.mod.common.api.moves.MoveTemplate): String {
        val chance = try { template.effectChances.firstOrNull { it > 0.0 } } catch (_: Throwable) { null } ?: return "-"
        return if (chance == chance.toLong().toDouble()) "${chance.toLong()}%" else "%.1f%%".format(chance)
    }

    /** Every ability once, with its description and how many species have it (counting a species once, forms included in it). */
    private fun buildAbilityReference(index: SpawnDataIndex): SheetData? {
        class Holders(val raw: String) {
            val normal = mutableSetOf<String>()
            val hidden = mutableSetOf<String>()
        }
        fun idOf(name: String) = name.lowercase().replace(" ", "").replace("-", "").replace("_", "")

        val byAbility = linkedMapOf<String, Holders>()
        for ((key, info) in index.speciesInfo) {
            val species = info.baseSpeciesName ?: key
            info.abilities?.forEach { byAbility.getOrPut(idOf(it)) { Holders(it) }.normal.add(species) }
            info.hiddenAbility?.let { byAbility.getOrPut(idOf(it)) { Holders(it) }.hidden.add(species) }
        }
        if (byAbility.isEmpty()) return null

        val rows = mutableListOf<List<String>>()
        rows.add(listOf("Ability", "Species With It", "Species With It As Hidden", "Total Species", "Description"))
        for ((id, holders) in byAbility.entries.sortedBy { formatAbilityName(it.value.raw).lowercase() }) {
            val descKey = "cobblemon.ability.$id.desc"
            val description = tr(descKey).takeIf { it != descKey } ?: ""
            rows.add(listOf(
                formatAbilityName(holders.raw),
                holders.normal.size.toString(),
                holders.hidden.size.toString(),
                (holders.normal + holders.hidden).size.toString(),
                description
            ))
        }
        return SheetData("Abilities", rows)
    }

    private fun buildTmRecipes(index: SpawnDataIndex): SheetData? {
        val tms = index.allTms()
        if (tms.isEmpty()) return null

        val rows = mutableListOf<List<String>>()
        rows.add(listOf("Move", "Type", "Ingredients", "Recipe Unlock", "Species That Learn It"))
        for (tm in tms.sortedBy { moveName(it.moveName).lowercase() }) {
            val ingredients = tm.ingredients.joinToString("; ") { ing ->
                val name = ing.displayItemId?.let { item(it) } ?: ing.tagId?.let { "#${formatId(it)}" } ?: "?"
                "${ing.count}x $name"
            }
            rows.add(listOf(
                moveName(tm.moveName),
                tm.elementalType?.let { formatTypeName(it) } ?: "",
                ingredients,
                if (tm.passivelyObtained) "Always available" else "Own a Pokemon that knows the move",
                (index.speciesByMove[tm.moveName.lowercase()]?.size ?: 0).toString()
            ))
        }
        return SheetData("TM Recipes", rows)
    }

    private fun buildHerds(index: SpawnDataIndex): SheetData? {
        val herds = index.allHerds
        if (herds.isEmpty()) return null

        val rows = mutableListOf<List<String>>()
        val icons = mutableListOf<CellIcon>()
        rows.add(listOf(
            "", "Leader", "Members", "Max Herd Size", "Has Alpha", "Bucket",
            "Level Range", "Biomes", "Time", "Weather"
        ))
        for (herd in herds.sortedBy { dexOf(it.leader.species) }) {
            val c = herd.conditions
            icons.add(CellIcon(herd.leader.species, rows.size, 0))
            rows.add(listOf(
                "",
                pokemon(herd.leader.species),
                herd.members.joinToString("; ") { m -> pokemon(m.species) + (if (m.isAlpha) " (Alpha)" else "") },
                herd.maxHerdSize.toString(),
                if (herd.hasAlpha) "Yes" else "No",
                titleCase(herd.bucket),
                c.levelRange,
                c.where?.let(::whereCell) ?: c.biomes.joinToString("; ") { formatBiomeName(it) },
                c.timeRange?.let { formatTimeRange(it) } ?: "Any",
                weatherText(c)
            ))
        }
        return SheetData("Herds", rows, icons)
    }

    private fun weatherText(spawn: SpawnInfo): String = buildString {
        spawn.weather.isRaining?.let { append(if (it) "Rain" else "No Rain") }
        spawn.weather.isThundering?.let {
            if (isNotEmpty()) append(", ")
            append(if (it) "Thunder" else "No Thunder")
        }
    }.ifEmpty { "Any" }

    private fun buildNatures(): SheetData {
        fun stat(code: String?) = when (code) {
            "atk" -> "Attack"
            "def" -> "Defense"
            "spa" -> "Sp. Atk"
            "spd" -> "Sp. Def"
            "spe" -> "Speed"
            null -> "-"
            else -> code
        }
        val rows = mutableListOf<List<String>>()
        rows.add(listOf("Nature", "Increased Stat", "Decreased Stat"))
        for (n in NatureData.NATURES) rows.add(listOf(n.name, stat(n.increasedStat), stat(n.decreasedStat)))
        return SheetData("Natures", rows)
    }

    private fun buildMarks(index: SpawnDataIndex): SheetData? {
        val marks = index.allMarks()
        if (marks.isEmpty()) return null
        val rows = mutableListOf<List<String>>()
        rows.add(listOf("Mark", "Title", "Description", "Chance", "Group"))
        for (m in marks.sortedBy { it.sortOrder }) {
            rows.add(listOf(
                tr(m.nameKey),
                m.titleKey?.let { tr(it, "[Pokemon]") } ?: "",
                tr(m.descriptionKey),
                m.rarityPercent?.let { "%.2f%%".format(it) } ?: "",
                m.group?.let { titleCase(it) } ?: ""
            ))
        }
        return SheetData("Marks", rows)
    }

    /** What this export contains and where each kind of data came from. */
    private fun buildAbout(index: SpawnDataIndex, sheetNames: List<String>): SheetData {
        val mods = try { com.cobbledex.platform.PlatformHelper.getLoadedMods() } catch (_: Throwable) { emptyMap() }
        val rows = mutableListOf<List<String>>()
        rows.add(listOf("Item", "Value"))
        rows.add(listOf("Exported", LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))))
        rows.add(listOf("CobbleDex version", mods[CobbleDexMod.MOD_ID] ?: mods[CobbleDexMod.NEOFORGE_MOD_ID] ?: "unknown"))
        rows.add(listOf("Cobblemon version", mods["cobblemon"] ?: "unknown"))
        rows.add(listOf("Species and forms", index.allSpeciesNames.size.toString()))
        rows.add(listOf("World", if (DataAvailability.isLocalWorld()) "Singleplayer / LAN" else "Server"))
        rows.add(listOf("Server sent CobbleDex data", if (ServerDataView.isActive()) "Yes" else "No"))
        rows.add(listOf("Species data from", index.speciesInfoSourceTier.displayName))
        rows.add(listOf("Spawn data from", index.spawnSourceTier.displayName))
        rows.add(listOf("Evolution data from", index.evolutionSourceTier.displayName))
        rows.add(listOf("Obtainment data from", index.obtainmentSourceTier.displayName))
        rows.add(listOf("Sheets", sheetNames.joinToString(", ")))
        return SheetData("About", rows)
    }

    private fun buildObtainmentData(index: SpawnDataIndex): SheetData? {
        val obtainment = index.obtainmentBySpecies
        if (obtainment.isEmpty()) return null

        val rows = mutableListOf<List<String>>()
        val icons = mutableListOf<CellIcon>()

        rows.add(listOf(
            "", "Pokemon", "Form", "Method", "Description",
            "Required Items", "Block", "Structure", "Dimension",
            "Notes", "Source"
        ))

        for ((_, obtainList) in obtainment.entries.sortedBy { it.key }) {
            for (info in obtainList) {
                icons.add(CellIcon(info.pokemon, rows.size, 0))
                rows.add(listOf(
                    "",
                    pokemon(info.pokemon),
                    if (info.formAspects.isNotBlank()) SpawnDisplayHelper.formatFormAspects(info.formAspects) else "",
                    titleCase(info.method),
                    info.description,
                    info.items.joinToString("; ") { item(it) },
                    info.block?.let { formatBlockName(it) } ?: "",
                    info.structure?.let { formatStructureName(it) } ?: "",
                    info.dimension?.let { SpawnDisplayHelper.formatDimension(it) } ?: "",
                    info.notes.joinToString("; "),
                    titleCase(info.source)
                ))
            }
        }

        return SheetData("Special Obtainment", rows, icons)
    }

    private fun buildFossilData(index: SpawnDataIndex): SheetData? {
        val fossils = index.fossilsBySpecies
        if (fossils.isEmpty()) return null

        val rows = mutableListOf<List<String>>()
        val icons = mutableListOf<CellIcon>()

        rows.add(listOf("", "Pokemon", "Fossil Items", "Extra Tags"))

        for ((_, fossilList) in fossils.entries.sortedBy { it.key }) {
            for (fossil in fossilList) {
                icons.add(CellIcon(fossil.resultSpecies, rows.size, 0))
                rows.add(listOf(
                    "",
                    pokemon(fossil.resultSpecies),
                    fossil.fossilItems.joinToString("; ") { item(it) },
                    fossil.extraTags ?: ""
                ))
            }
        }

        return SheetData("Fossils", rows, icons)
    }

    private fun buildRidingData(index: SpawnDataIndex): SheetData? {
        val riding = index.ridingBySpecies
        if (riding.isEmpty()) return null

        val rows = mutableListOf<List<String>>()
        val icons = mutableListOf<CellIcon>()

        rows.add(listOf(
            "", "Pokemon", "Mount Types", "Seats",
            "Mount Type", "Riding Style",
            "Speed Min", "Speed Max",
            "Accel Min", "Accel Max",
            "Maneuver Min", "Maneuver Max",
            "Jump Min", "Jump Max",
            "Stamina Min", "Stamina Max"
        ))

        for ((species, info) in riding.entries.sortedBy { it.key }) {
            for (mount in info.mounts) {
                icons.add(CellIcon(species, rows.size, 0))
                rows.add(listOf(
                    "",
                    pokemon(species),
                    info.allMountTypes.joinToString(", "),
                    info.seats.toString(),
                    mount.mountType,
                    mount.ridingStyle,
                    mount.speedMin.toString(),
                    mount.speedMax.toString(),
                    mount.accelMin.toString(),
                    mount.accelMax.toString(),
                    mount.skillMin.toString(),
                    mount.skillMax.toString(),
                    mount.jumpMin.toString(),
                    mount.jumpMax.toString(),
                    mount.staminaMin.toString(),
                    mount.staminaMax.toString()
                ))
            }
        }

        return SheetData("Riding Data", rows, icons)
    }

    private fun buildTypeChart(): SheetData {
        val types = listOf(
            "Normal", "Fire", "Water", "Electric", "Grass", "Ice",
            "Fighting", "Poison", "Ground", "Flying", "Psychic", "Bug",
            "Rock", "Ghost", "Dragon", "Dark", "Steel", "Fairy"
        )

        val chart = mapOf(
            "Normal"   to mapOf("Rock" to 0.5, "Ghost" to 0.0, "Steel" to 0.5),
            "Fire"     to mapOf("Fire" to 0.5, "Water" to 0.5, "Grass" to 2.0, "Ice" to 2.0, "Bug" to 2.0, "Rock" to 0.5, "Dragon" to 0.5, "Steel" to 2.0),
            "Water"    to mapOf("Fire" to 2.0, "Water" to 0.5, "Grass" to 0.5, "Ground" to 2.0, "Rock" to 2.0, "Dragon" to 0.5),
            "Electric" to mapOf("Water" to 2.0, "Electric" to 0.5, "Grass" to 0.5, "Ground" to 0.0, "Flying" to 2.0, "Dragon" to 0.5),
            "Grass"    to mapOf("Fire" to 0.5, "Water" to 2.0, "Grass" to 0.5, "Poison" to 0.5, "Ground" to 2.0, "Flying" to 0.5, "Bug" to 0.5, "Rock" to 2.0, "Dragon" to 0.5, "Steel" to 0.5),
            "Ice"      to mapOf("Fire" to 0.5, "Water" to 0.5, "Grass" to 2.0, "Ice" to 0.5, "Ground" to 2.0, "Flying" to 2.0, "Dragon" to 2.0, "Steel" to 0.5),
            "Fighting" to mapOf("Normal" to 2.0, "Ice" to 2.0, "Poison" to 0.5, "Flying" to 0.5, "Psychic" to 0.5, "Bug" to 0.5, "Rock" to 2.0, "Ghost" to 0.0, "Dark" to 2.0, "Steel" to 2.0, "Fairy" to 0.5),
            "Poison"   to mapOf("Grass" to 2.0, "Poison" to 0.5, "Ground" to 0.5, "Rock" to 0.5, "Ghost" to 0.5, "Steel" to 0.0, "Fairy" to 2.0),
            "Ground"   to mapOf("Fire" to 2.0, "Electric" to 2.0, "Grass" to 0.5, "Poison" to 2.0, "Flying" to 0.0, "Bug" to 0.5, "Rock" to 2.0, "Steel" to 2.0),
            "Flying"   to mapOf("Electric" to 0.5, "Grass" to 2.0, "Fighting" to 2.0, "Bug" to 2.0, "Rock" to 0.5, "Steel" to 0.5),
            "Psychic"  to mapOf("Fighting" to 2.0, "Poison" to 2.0, "Psychic" to 0.5, "Dark" to 0.0, "Steel" to 0.5),
            "Bug"      to mapOf("Fire" to 0.5, "Grass" to 2.0, "Fighting" to 0.5, "Poison" to 0.5, "Flying" to 0.5, "Psychic" to 2.0, "Ghost" to 0.5, "Dark" to 2.0, "Steel" to 0.5, "Fairy" to 0.5),
            "Rock"     to mapOf("Fire" to 2.0, "Ice" to 2.0, "Fighting" to 0.5, "Ground" to 0.5, "Flying" to 2.0, "Bug" to 2.0, "Steel" to 0.5),
            "Ghost"    to mapOf("Normal" to 0.0, "Psychic" to 2.0, "Ghost" to 2.0, "Dark" to 0.5),
            "Dragon"   to mapOf("Dragon" to 2.0, "Steel" to 0.5, "Fairy" to 0.0),
            "Dark"     to mapOf("Fighting" to 0.5, "Psychic" to 2.0, "Ghost" to 2.0, "Dark" to 0.5, "Fairy" to 0.5),
            "Steel"    to mapOf("Fire" to 0.5, "Water" to 0.5, "Electric" to 0.5, "Ice" to 2.0, "Rock" to 2.0, "Steel" to 0.5, "Fairy" to 2.0),
            "Fairy"    to mapOf("Fire" to 0.5, "Fighting" to 2.0, "Poison" to 0.5, "Dragon" to 2.0, "Dark" to 2.0, "Steel" to 0.5)
        )

        val rows = mutableListOf<List<String>>()
        rows.add(listOf("Attacker \\ Defender") + types)
        for (attacker in types) {
            val matchups = chart[attacker] ?: emptyMap()
            rows.add(listOf(attacker) + types.map { defender ->
                when (val eff = matchups[defender] ?: 1.0) {
                    0.0 -> "0"; 0.5 -> "0.5"; 1.0 -> "1"; 2.0 -> "2"; else -> eff.toString()
                }
            })
        }

        return SheetData("Type Chart", rows) // no icons
    }

    // ══════════════════════════════════════════════════════════════════
    //  JSON companion - the same sheets as plain data for wikis and tools
    // ══════════════════════════════════════════════════════════════════

    private fun jsonPathFor(xlsx: Path): Path =
        xlsx.resolveSibling(xlsx.fileName.toString().removeSuffix(".xlsx") + ".json")

    /** `{ "<sheet name>": [ { "<column>": "<value>", ... }, ... ] }`; icon columns (blank header) are left out. */
    private fun writeJson(path: Path, sheets: List<SheetData>) {
        val root = com.google.gson.JsonObject()
        for (sheet in sheets) {
            val header = sheet.rows.firstOrNull() ?: continue
            val columns = header.indices.filter { header[it].isNotBlank() }
            val array = com.google.gson.JsonArray()
            for (row in sheet.rows.drop(1)) {
                val obj = com.google.gson.JsonObject()
                for (c in columns) {
                    val cell = row.getOrElse(c) { "" }
                    if (cell.isEmpty()) continue
                    if (isNumeric(cell)) {
                        val number: Number = if (cell.contains('.')) cell.toDouble() else cell.toLong()
                        obj.addProperty(header[c], number)
                    } else {
                        obj.addProperty(header[c], cell)
                    }
                }
                array.add(obj)
            }
            root.add(sheet.name, array)
        }
        Files.writeString(path, com.google.gson.GsonBuilder().disableHtmlEscaping().create().toJson(root))
    }

    // ══════════════════════════════════════════════════════════════════
    //  XLSX writer - OOXML SpreadsheetML + DrawingML icons
    // ══════════════════════════════════════════════════════════════════

    private const val ICON_COL_WIDTH = 5.5
    private const val DATA_ROW_HEIGHT_ICON = 30.0    // rows with icons
    private const val DATA_ROW_HEIGHT_PLAIN = 18.0   // rows without icons
    private const val MAX_COL_WIDTH = 55.0
    private const val MAX_WRAP_LINES = 20            // Excel caps a row at 409pt
    private val WRAP_CHARS_PER_LINE = ((MAX_COL_WIDTH - 3) / 1.2).toInt()
    private const val HEADER_ROW_HEIGHT = 24.0
    private const val EMU_PER_PX = 9525              // Excel EMU units per pixel
    private const val CAPTURE_OWNER = "spreadsheet-export"
    private const val ICON_EMU = IconCapture.ICON_SIZE * EMU_PER_PX // 32 * 9525 = 304800
    private const val ICON_OFFSET_EMU = 19050        // 2px padding

    private fun writeXlsx(path: Path, sheets: List<SheetData>, icons: IconRegistry) {
        val stringPool = LinkedHashMap<String, Int>()
        for (sheet in sheets) {
            for (row in sheet.rows) {
                for (cell in row) {
                    if (cell.isNotEmpty() && !isNumeric(cell)) {
                        stringPool.putIfAbsent(cell, stringPool.size)
                    }
                }
            }
        }

        val buf = ByteArrayOutputStream()
        ZipOutputStream(buf).use { zip ->
            zip.addXml("[Content_Types].xml", buildContentTypes(sheets, icons))
            zip.addXml("_rels/.rels", RELS_ROOT)
            zip.addXml("xl/workbook.xml", buildWorkbook(sheets))
            zip.addXml("xl/_rels/workbook.xml.rels", buildWorkbookRels(sheets.size))
            zip.addXml("xl/styles.xml", STYLES_XML)
            zip.addXml("xl/sharedStrings.xml", buildSharedStrings(stringPool))

            // Write media images
            for ((key, png) in icons.pngByKey) {
                val idx = icons.mediaIndex[key] ?: continue
                zip.putNextEntry(ZipEntry("xl/media/image$idx.png"))
                zip.write(png)
                zip.closeEntry()
            }

            // Write sheets + drawings
            for ((i, sheet) in sheets.withIndex()) {
                val sheetNum = i + 1
                val hasDrawing = sheet.hasIcons && sheet.icons.any { icons.mediaIndex.containsKey(it.cacheKey) }

                zip.addXml("xl/worksheets/sheet$sheetNum.xml",
                    buildSheetXml(sheet, stringPool, hasDrawing))

                if (hasDrawing) {
                    zip.addXml("xl/worksheets/_rels/sheet$sheetNum.xml.rels",
                        buildSheetRels(sheetNum))
                    zip.addXml("xl/drawings/drawing$sheetNum.xml",
                        buildDrawingXml(sheet, icons))
                    zip.addXml("xl/drawings/_rels/drawing$sheetNum.xml.rels",
                        buildDrawingRels(sheet, icons))
                }
            }
        }

        Files.write(path, buf.toByteArray())
    }

    private fun ZipOutputStream.addXml(entryName: String, content: String) {
        putNextEntry(ZipEntry(entryName))
        write(content.toByteArray(Charsets.UTF_8))
        closeEntry()
    }

    private fun isNumeric(s: String): Boolean {
        if (s.isEmpty()) return false
        // Don't treat "5%" or "12.5%" as numeric - they have a % suffix
        if (s.endsWith("%")) return false
        return s.matches(Regex("""-?\d+(\.\d+)?"""))
    }

    private fun colLetter(col: Int): String {
        var c = col
        val sb = StringBuilder()
        while (true) {
            sb.insert(0, ('A' + c % 26))
            c = c / 26 - 1
            if (c < 0) break
        }
        return sb.toString()
    }

    private fun xmlEscape(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    private fun autoColumnWidths(sheet: SheetData): List<Double> {
        val numCols = sheet.rows.maxOfOrNull { it.size } ?: return emptyList()
        return (0 until numCols).map { col ->
            if (col in sheet.iconColumns) {
                ICON_COL_WIDTH
            } else {
                val maxLen = sheet.rows.maxOf { row -> row.getOrElse(col) { "" }.length }
                (maxLen * 1.2 + 3).coerceIn(8.0, MAX_COL_WIDTH)
            }
        }
    }

    // ── Content Types ────────────────────────────────────────────────

    private fun buildContentTypes(sheets: List<SheetData>, icons: IconRegistry): String {
        val sb = StringBuilder()
        sb.append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        sb.append("""<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">""")
        sb.append("""<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>""")
        sb.append("""<Default Extension="xml" ContentType="application/xml"/>""")

        if (icons.pngByKey.isNotEmpty()) {
            sb.append("""<Default Extension="png" ContentType="image/png"/>""")
        }

        sb.append("""<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>""")
        sb.append("""<Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>""")
        sb.append("""<Override PartName="/xl/sharedStrings.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sharedStrings+xml"/>""")

        for ((i, sheet) in sheets.withIndex()) {
            val n = i + 1
            sb.append("""<Override PartName="/xl/worksheets/sheet$n.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>""")
            if (sheet.hasIcons && sheet.icons.any { icons.mediaIndex.containsKey(it.cacheKey) }) {
                sb.append("""<Override PartName="/xl/drawings/drawing$n.xml" ContentType="application/vnd.openxmlformats-officedocument.drawing+xml"/>""")
            }
        }

        sb.append("</Types>")
        return sb.toString()
    }

    // ── Root rels ────────────────────────────────────────────────────

    private val RELS_ROOT = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
</Relationships>"""

    // ── Workbook ─────────────────────────────────────────────────────

    private fun buildWorkbook(sheets: List<SheetData>): String {
        val sheetEntries = sheets.withIndex().joinToString("\n") { (i, s) ->
            """<sheet name="${xmlEscape(s.name)}" sheetId="${i + 1}" r:id="rId${i + 1}"/>"""
        }
        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
<sheets>
$sheetEntries
</sheets>
</workbook>"""
    }

    private fun buildWorkbookRels(sheetCount: Int): String {
        val sb = StringBuilder()
        sb.append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        sb.append("""<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""")
        for (i in 1..sheetCount) {
            sb.append("""<Relationship Id="rId$i" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet$i.xml"/>""")
        }
        sb.append("""<Relationship Id="rId${sheetCount + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>""")
        sb.append("""<Relationship Id="rId${sheetCount + 2}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/sharedStrings" Target="sharedStrings.xml"/>""")
        sb.append("</Relationships>")
        return sb.toString()
    }

    // ── Styles (13pt Calibri, blue headers) ──────────────────────────

    // Style 0 = 13pt body, Style 1 = 13pt bold, Style 2 = 13pt bold white on blue
    private val STYLES_XML = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
<fonts count="3">
<font><sz val="13"/><name val="Calibri"/></font>
<font><b/><sz val="13"/><name val="Calibri"/></font>
<font><b/><sz val="13"/><color rgb="FFFFFFFF"/><name val="Calibri"/></font>
</fonts>
<fills count="3">
<fill><patternFill patternType="none"/></fill>
<fill><patternFill patternType="gray125"/></fill>
<fill><patternFill patternType="solid"><fgColor rgb="FF4472C4"/></patternFill></fill>
</fills>
<borders count="1">
<border><left/><right/><top/><bottom/><diagonal/></border>
</borders>
<cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>
<cellXfs count="5">
<xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/>
<xf numFmtId="0" fontId="1" fillId="0" borderId="0" xfId="0" applyFont="1"/>
<xf numFmtId="0" fontId="2" fillId="2" borderId="0" xfId="0" applyFont="1" applyFill="1"/>
<xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0" applyAlignment="1"><alignment horizontal="center" vertical="center"/></xf>
<xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0" applyAlignment="1"><alignment horizontal="left" vertical="center" wrapText="1"/></xf>
</cellXfs>
</styleSheet>"""

    // ── Shared strings ───────────────────────────────────────────────

    private fun buildSharedStrings(pool: LinkedHashMap<String, Int>): String {
        val sb = StringBuilder()
        sb.append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        sb.append("""<sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" count="${pool.size}" uniqueCount="${pool.size}">""")
        for (str in pool.keys) {
            sb.append("<si><t>").append(xmlEscape(str)).append("</t></si>")
        }
        sb.append("</sst>")
        return sb.toString()
    }

    // ── Sheet XML ────────────────────────────────────────────────────

    private fun buildSheetXml(
        sheet: SheetData,
        stringPool: Map<String, Int>,
        hasDrawing: Boolean
    ): String {
        val sb = StringBuilder()
        val numCols = sheet.rows.maxOfOrNull { it.size } ?: 0
        val widths = autoColumnWidths(sheet)
        val dataRowHt = if (sheet.hasIcons) DATA_ROW_HEIGHT_ICON else DATA_ROW_HEIGHT_PLAIN
        // A column that hit the width cap wraps its text and grows the row to fit, so nothing is cut off.
        // The last column is left alone: its text spills into the empty cells to its right.
        val wrapCols = widths.indices.filter { it != numCols - 1 && it !in sheet.iconColumns && widths[it] >= MAX_COL_WIDTH }.toSet()

        sb.append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        sb.append("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">""")

        // Freeze header row
        sb.append("<sheetViews><sheetView workbookViewId=\"0\">")
        sb.append("""<pane ySplit="1" topLeftCell="A2" activePane="bottomLeft" state="frozen"/>""")
        sb.append("</sheetView></sheetViews>")

        // Column widths
        if (widths.isNotEmpty()) {
            sb.append("<cols>")
            for ((i, w) in widths.withIndex()) {
                val colNum = i + 1
                sb.append("""<col min="$colNum" max="$colNum" width="${"%.2f".format(w)}" customWidth="1"/>""")
            }
            sb.append("</cols>")
        }

        sb.append("<sheetData>")
        for ((rowIdx, row) in sheet.rows.withIndex()) {
            val rowNum = rowIdx + 1
            val wrapLines = if (rowIdx == 0 || wrapCols.isEmpty()) 1 else wrapCols.maxOf { c ->
                (row.getOrElse(c) { "" }.length + WRAP_CHARS_PER_LINE - 1) / WRAP_CHARS_PER_LINE
            }.coerceIn(1, MAX_WRAP_LINES)
            val ht = if (rowIdx == 0) HEADER_ROW_HEIGHT else maxOf(dataRowHt, wrapLines * DATA_ROW_HEIGHT_PLAIN)
            sb.append("""<row r="$rowNum" ht="${"%.1f".format(ht)}" customHeight="1">""")

            for ((colIdx, cell) in row.withIndex()) {
                val ref = "${colLetter(colIdx)}$rowNum"
                if (cell.isEmpty()) continue

                val style = when {
                    rowIdx == 0 -> " s=\"2\""
                    isNumeric(cell) || cell == "-" || cell == "Yes" || cell == "No" ||
                        (cell.endsWith("%") && isNumeric(cell.dropLast(1))) -> " s=\"3\""
                    colIdx in wrapCols -> " s=\"4\""
                    else -> ""
                }

                if (isNumeric(cell)) {
                    sb.append("""<c r="$ref"$style><v>$cell</v></c>""")
                } else {
                    val ssi = stringPool[cell] ?: continue
                    sb.append("""<c r="$ref" t="s"$style><v>$ssi</v></c>""")
                }
            }
            sb.append("</row>")
        }
        sb.append("</sheetData>")

        // Auto-filter
        if (numCols > 0 && sheet.rows.size > 1) {
            val lastCol = colLetter(numCols - 1)
            sb.append("""<autoFilter ref="A1:${lastCol}${sheet.rows.size}"/>""")
        }

        // Drawing reference
        if (hasDrawing) {
            sb.append("""<drawing r:id="rId1"/>""")
        }

        sb.append("</worksheet>")
        return sb.toString()
    }

    // ── Sheet rels (links sheet → drawing) ───────────────────────────

    private fun buildSheetRels(sheetNum: Int): String {
        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/drawing" Target="../drawings/drawing$sheetNum.xml"/>
</Relationships>"""
    }

    // ── Drawing XML (twoCellAnchor for each icon) ────────────────────

    private fun buildDrawingXml(sheet: SheetData, icons: IconRegistry): String {
        val sb = StringBuilder()
        sb.append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        sb.append("""<xdr:wsDr xmlns:xdr="http://schemas.openxmlformats.org/drawingml/2006/spreadsheetDrawing" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">""")

        // Build local rId map for this sheet's drawing
        val localRIds = mutableMapOf<String, Int>()
        var rIdCounter = 0
        for (icon in sheet.icons) {
            if (icon.cacheKey !in localRIds && icons.mediaIndex.containsKey(icon.cacheKey)) {
                rIdCounter++
                localRIds[icon.cacheKey] = rIdCounter
            }
        }

        var picId = 0
        for (icon in sheet.icons) {
            val rId = localRIds[icon.cacheKey] ?: continue
            picId++

            // twoCellAnchor: pin image to span from (col, row) to (col+1, row+1)
            sb.append("<xdr:twoCellAnchor editAs=\"oneCell\">")
            sb.append("<xdr:from>")
            sb.append("<xdr:col>${icon.col}</xdr:col><xdr:colOff>$ICON_OFFSET_EMU</xdr:colOff>")
            sb.append("<xdr:row>${icon.row}</xdr:row><xdr:rowOff>$ICON_OFFSET_EMU</xdr:rowOff>")
            sb.append("</xdr:from>")
            sb.append("<xdr:to>")
            sb.append("<xdr:col>${icon.col}</xdr:col><xdr:colOff>${ICON_OFFSET_EMU + ICON_EMU}</xdr:colOff>")
            sb.append("<xdr:row>${icon.row + 1}</xdr:row><xdr:rowOff>0</xdr:rowOff>")
            sb.append("</xdr:to>")
            sb.append("<xdr:pic>")
            sb.append("<xdr:nvPicPr><xdr:cNvPr id=\"$picId\" name=\"img$picId\"/><xdr:cNvPicPr><a:picLocks noChangeAspect=\"1\"/></xdr:cNvPicPr></xdr:nvPicPr>")
            sb.append("<xdr:blipFill><a:blip r:embed=\"rId$rId\"/><a:stretch><a:fillRect/></a:stretch></xdr:blipFill>")
            sb.append("<xdr:spPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"$ICON_EMU\" cy=\"$ICON_EMU\"/></a:xfrm><a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></xdr:spPr>")
            sb.append("</xdr:pic>")
            sb.append("<xdr:clientData/>")
            sb.append("</xdr:twoCellAnchor>")
        }

        sb.append("</xdr:wsDr>")
        return sb.toString()
    }

    // ── Drawing rels (links rIds → media images) ─────────────────────

    private fun buildDrawingRels(sheet: SheetData, icons: IconRegistry): String {
        val localRIds = mutableMapOf<String, Int>()
        var rIdCounter = 0
        for (icon in sheet.icons) {
            if (icon.cacheKey !in localRIds && icons.mediaIndex.containsKey(icon.cacheKey)) {
                rIdCounter++
                localRIds[icon.cacheKey] = rIdCounter
            }
        }

        val sb = StringBuilder()
        sb.append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        sb.append("""<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""")
        for ((key, rId) in localRIds) {
            val mediaIdx = icons.mediaIndex[key] ?: continue
            sb.append("""<Relationship Id="rId$rId" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="../media/image$mediaIdx.png"/>""")
        }
        sb.append("</Relationships>")
        return sb.toString()
    }
}
