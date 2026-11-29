package com.cobbledex

import com.cobbledex.config.CobbleDexConfig

object RecipeBuilder {
    private val FORM_REASON_PRIORITY = listOf(
        "typing",
        "abilities",
        "base stat total",
        "base stats",
        "form-specific evolution data",
        "form-specific spawn data",
        "form-specific obtainment data",
        "drops",
        "level-up moves",
        "egg moves",
        "tutor moves",
        "tm moves",
        "form-specific riding data",
        "labels",
        "body metrics",
        "catch rate",
        "ev yield",
        "egg groups",
        "gender ratio",
        "egg cycles",
        "experience group",
        "base experience",
        "base friendship",
        "shoulder mount",
        "form-specific fossil data",
        MaterialFormPolicy.OWN_LOOK_REASON,
    ).withIndex().associate { (index, value) -> value to index }

    private data class EvolutionTargetPage(
        val targetSpeciesName: String,
        val targetAspects: Set<String>,
        val methods: List<EvolutionMethodRecipeData>,
        val priority: Int,
    )

    fun buildAllOverviewRecipes(): List<PokemonOverviewRecipeData> =
        PageProjectionBuilder.allPokemon().map { PokemonOverviewRecipeData(it) }

    fun buildOverviewFor(speciesName: String): PokemonOverviewRecipeData? =
        PageProjectionBuilder.pokemon(speciesName)?.let { PokemonOverviewRecipeData(it) }

    fun buildSpawnRecipes(species: String, spawns: List<SpawnInfo>): List<SpawnRecipeData> {
        return SpawnPageBuilder.sortedSpawns(spawns).mapNotNull { entry ->
            try {
                SpawnRecipeData(
                    species, entry.spawn, entry.formVariants, entry.habitats,
                    entry.overallIndex, entry.overallTotal,
                )
            } catch (e: Exception) {
                DebugLog.once("recipe-spawn-$species-${entry.spawn.id}") { "Failed: ${e.message}" }
                null
            }
        }
    }

    private const val SPAWN_INDEX_MAX_ROWS = 20

    /**
     * The "N ways to spawn" summary; null when the species has one spawn (or none). Rows are 1:1 with
     * the detail pages that follow it (same order), because both come from [SpawnPageBuilder.sortedSpawns].
     */
    fun buildSpawnIndex(species: String, spawns: List<SpawnInfo>): SpawnIndexRecipeData? {
        val entries = SpawnPageBuilder.sortedSpawns(spawns)
        if (entries.size < 2) return null

        val rows = entries.map { e ->
            SpawnIndexRow(
                bucket = e.spawn.bucket,
                locator = when {
                    e.spawn.herd != null -> tr("cobbledex-rei-emi-jei.spawn.index.herd_row")
                    e.habitats.isNotEmpty() && e.spawn.biomes.isEmpty() ->
                        e.habitats.first().habitatName + (if (e.habitats.size > 1) " +${e.habitats.size - 1}" else "")
                    else -> SpawnPageModel.locatorFor(e.spawn)
                },
                time = SpawnPageModel.normalizeTime(e.spawn.timeRange),
                pokeSnack = e.spawn.isPokeSnack == true,
                herd = e.spawn.herd != null,
                fishing = e.spawn.isFishing,
                formNote = summarizeForms(e.formVariants),
            )
        }
        val shown = rows.take(SPAWN_INDEX_MAX_ROWS)
        val bestBiome = SpawnDataIndex.headlineSpawnBiome(entries.map { it.spawn })?.takeIf { entries.none { e -> e.spawn.where != null } }?.let { formatBiomeName(it) }
        return SpawnIndexRecipeData(species, shown, hiddenCount = rows.size - shown.size, bestBiome = bestBiome)
    }

    private fun summarizeForms(variants: List<String>): String? = when {
        variants.isEmpty() -> null
        variants.size > 3 -> "${variants.size} forms"
        else -> variants.joinToString(", ")
    }

    fun buildAllEvolutionRecipes(
        snapshot: CobbleDexDataSnapshot = SpawnDataIndex.currentSnapshot(),
    ): List<EvolutionRecipeData> {
        val queries = CobbleDexDataQueries(snapshot)
        val speciesNames = if (snapshot.allSpeciesNames.isNotEmpty()) {
            snapshot.allSpeciesNames
        } else {
            (snapshot.speciesInfo.keys + snapshot.evolutionsBySpecies.keys)
                .map(SpeciesNameNormalizer::normalize)
                .distinct()
                .sorted()
        }

        // Pass the same `queries` into every species' page build below instead of letting each one
        // construct (and immediately throw away) its own - CobbleDexDataQueries.getFormsOf() caches
        // per-instance, and a fresh instance per species turned that into an accidental O(n^2): every
        // one of ~1400 species re-scanning the *entire* species list once. Measured at ~1.4s of the
        // JEI "moves"/"evolution" registerRecipes cost on a 1400-species pack before this fix.
        return speciesNames
            .map(SpeciesNameNormalizer::normalize)
            .filter(queries::shouldSurfaceSpecies)
            .flatMap { species -> buildEvolutionPagesFor(species, snapshot, queries) }
    }

    fun buildEvolutionPagesFor(
        speciesName: String,
        snapshot: CobbleDexDataSnapshot = SpawnDataIndex.currentSnapshot(),
        queries: CobbleDexDataQueries = CobbleDexDataQueries(snapshot),
    ): List<EvolutionRecipeData> {
        val normalized = SpeciesNameNormalizer.normalize(speciesName)
        if (!queries.shouldSurfaceSpecies(normalized)) return emptyList()

        val info = queries.getSpeciesInfo(normalized)
        val sourceAspects = info?.formAspects ?: emptySet()
        val targets = buildEvolutionTargets(normalized, sourceAspects, snapshot, queries)
        if (targets.isEmpty()) {
            return listOf(
                EvolutionRecipeData(
                    sourceSpeciesName = normalized,
                    sourceAspects = sourceAspects,
                    pageIndex = 1,
                    pageTotal = 1,
                    totalOutcomes = 0,
                )
            )
        }

        val total = targets.size
        return targets.mapIndexed { index, target ->
            EvolutionRecipeData(
                sourceSpeciesName = normalized,
                sourceAspects = sourceAspects,
                targetSpeciesName = target.targetSpeciesName,
                targetAspects = target.targetAspects,
                methods = target.methods,
                pageIndex = index + 1,
                pageTotal = total,
                totalOutcomes = total,
            )
        }
    }

    fun buildEvolutionRecipesInto(
        speciesName: String,
        snapshot: CobbleDexDataSnapshot = SpawnDataIndex.currentSnapshot(),
    ): List<EvolutionRecipeData> {
        val queries = CobbleDexDataQueries(snapshot)
        val normalized = SpeciesNameNormalizer.normalize(speciesName)
        if (!queries.shouldSurfaceSpecies(normalized)) return emptyList()

        val incomingSources = queries.getEvolutionsTo(normalized)
            .map { evolution -> resolveEvolutionSourceKey(evolution, queries) }

        // The immediate parent for a mega/primal/gmax-style transform isn't
        // always the base species - e.g. "Mega Midnight" transforms from
        // "Midnight", not from base Lucario (see resolveTransformParent).
        val transformParentSource = queries.getSpeciesInfo(normalized)
            ?.takeIf { info -> info.formAspects.isNotEmpty() }
            ?.let { info -> resolveTransformParent(normalized, info.formAspects, queries)?.first }

        return (incomingSources + listOfNotNull(transformParentSource))
            .distinct()
            .flatMap { source -> buildEvolutionPagesFor(source, snapshot, queries) }
            .filter { page -> SpeciesNameNormalizer.normalize(page.targetSpeciesName.orEmpty()) == normalized }
    }

    fun buildEvolutionRecipesForItem(
        itemId: String,
        snapshot: CobbleDexDataSnapshot = SpawnDataIndex.currentSnapshot(),
    ): List<EvolutionRecipeData> {
        val normalizedItem = itemId.lowercase()
        val queries = CobbleDexDataQueries(snapshot)
        val sourceSpecies = snapshot.evolutionsBySpecies.values
            .flatten()
            .filter { evolution ->
                evolution.itemRequirements.any { requirement -> requirement.itemId.equals(normalizedItem, ignoreCase = true) }
            }
            .map { evolution -> resolveEvolutionSourceKey(evolution, queries) }
            .distinct()

        return sourceSpecies.flatMap { species -> buildEvolutionPagesFor(species, snapshot, queries) }.filter { page ->
            page.methods.any { method ->
                method.itemRequirements.any { requirement -> requirement.itemId.equals(normalizedItem, ignoreCase = true) }
            }
        }
    }

    fun buildAllUnifiedObtainmentRecipes(): List<UnifiedObtainmentRecipeData> {
        return PageProjectionBuilder.allPokemon()
            .flatMap { projection -> buildUnifiedObtainmentPages(projection.speciesName, projection.obtainmentRoutes) }
    }

    fun buildUnifiedObtainmentFor(speciesName: String): List<UnifiedObtainmentRecipeData> {
        val projection = PageProjectionBuilder.pokemon(speciesName) ?: return emptyList()
        return buildUnifiedObtainmentPages(projection.speciesName, projection.obtainmentRoutes)
    }

    fun buildUnifiedObtainmentForItem(itemId: String): List<UnifiedObtainmentRecipeData> {
        return PageProjectionBuilder.allPokemon().flatMap { projection ->
            val routes = projection.obtainmentRoutes.filter { route -> itemId in route.itemIds }
            buildUnifiedObtainmentPages(projection.speciesName, routes)
        }
    }

    private fun buildUnifiedObtainmentPages(
        speciesName: String,
        routes: List<ObtainmentRoute>,
    ): List<UnifiedObtainmentRecipeData> {
        if (routes.isEmpty()) return emptyList()
        val pages = MeasuredPagePlanner.paginate(
            items = routes,
            fixedHeight = ObtainmentPageBuilder.measureUnifiedFixedHeight(),
            spacingHeight = ObtainmentPageBuilder.UNIFIED_ROUTE_SPACING,
            measureItemHeight = { route, _ -> ObtainmentPageBuilder.measureUnifiedRouteHeight(speciesName, route) },
        )
        val pageTotal = pages.size
        return pages.mapIndexed { index, pageRoutes ->
            UnifiedObtainmentRecipeData(
                speciesName = speciesName,
                routes = pageRoutes,
                pageIndex = index + 1,
                pageTotal = pageTotal,
                totalRoutes = routes.size,
            )
        }
    }

    fun buildAllDropRecipes(): List<DropRecipeData> {
        val recipes = mutableListOf<DropRecipeData>()
        for ((species, info) in SpawnDataIndex.speciesInfo) {
            if (!SpawnDataIndex.shouldSurfaceSpecies(species)) continue
            val drops = info.drops ?: continue
            if (drops.isEmpty()) continue
            recipes.addAll(paginateDrops(species, drops))
        }
        return recipes
    }

    fun buildDropsFor(speciesName: String): List<DropRecipeData> {
        if (!SpawnDataIndex.shouldSurfaceSpecies(speciesName)) return emptyList()
        val info = SpawnDataIndex.getSpeciesInfo(speciesName) ?: return emptyList()
        val drops = info.drops ?: return emptyList()
        if (drops.isEmpty()) return emptyList()
        return paginateDrops(speciesName, drops)
    }

    fun buildDropRecipesForItem(itemId: String): List<DropRecipeData> {
        val species = SpawnDataIndex.getSpeciesDroppingItem(itemId).distinct()
        if (species.isEmpty()) return emptyList()
        return species.mapNotNull { buildDropsFor(it).firstOrNull() }
    }

    // --- Item-dropper lookup ---
    //
    // Looking up an item shows a grid of every Pokémon that drops it, paginated into grids rather
    // than one page per Pokémon (common items like leather or bones have dozens of droppers).

    fun buildItemDroppersForItem(itemId: String): List<ItemDroppersRecipeData> {
        val species = SpawnDataIndex.getSpeciesDroppingItem(itemId)
            .distinct()
            .filter { SpawnDataIndex.shouldSurfaceSpecies(it) && PokemonItemCache.canRender(it) }
            .sortedBy { SpawnDataIndex.getSpeciesInfo(it)?.nationalDexNumber?.takeIf { n -> n > 0 } ?: Int.MAX_VALUE }
        if (species.isEmpty()) return emptyList()

        val droppers = species.mapNotNull { sp ->
            val entries = SpawnDataIndex.getSpeciesInfo(sp)?.drops
                ?.filter { it.itemId.equals(itemId, ignoreCase = true) }
                ?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            ItemDropper(sp, entries)
        }
        if (droppers.isEmpty()) return emptyList()

        val pages = droppers.chunked(SpawnDisplayHelper.ITEM_DROPPERS_PER_PAGE)
        return pages.mapIndexed { i, chunk ->
            ItemDroppersRecipeData(itemId, chunk, i + 1, pages.size, droppers.size)
        }
    }

    /** Every item-dropper grid, one family per dropped item - used for "view all" browsing and panel sizing. */
    fun buildAllItemDropperRecipes(): List<ItemDroppersRecipeData> =
        SpawnDataIndex.dropsByItem.keys.sorted().flatMap { buildItemDroppersForItem(it) }

    private fun paginateDrops(speciesName: String, drops: List<DropEntryInfo>): List<DropRecipeData> {
        val pages = MeasuredPagePlanner.paginate(
            items = drops,
            fixedHeight = DropPageBuilder.measureFixedHeight(),
            measureItemHeight = { drop, _ -> DropPageBuilder.measureEntryHeight(drop) },
        )
        val totalPages = pages.size
        return pages.mapIndexed { index, pageDrops ->
            DropRecipeData(
                speciesName = speciesName,
                drops = pageDrops,
                pageIndex = index + 1,
                pageTotal = totalPages,
                totalDrops = drops.size
            )
        }
    }

    fun buildAllStatsRecipes(): List<StatsRecipeData> {
        val recipes = mutableListOf<StatsRecipeData>()
        for ((species, info) in SpawnDataIndex.speciesInfo) {
            if (!SpawnDataIndex.shouldSurfaceSpecies(species)) continue
            val stats = info.baseStats ?: continue
            val bst = info.baseStatTotal ?: continue
            if (stats.isEmpty()) continue
            recipes.add(StatsRecipeData(species, stats, bst, info.primaryType, info.secondaryType, info.evYield))
        }
        return recipes
    }

    fun buildStatsFor(speciesName: String): StatsRecipeData? {
        if (!SpawnDataIndex.shouldSurfaceSpecies(speciesName)) return null
        val info = SpawnDataIndex.getSpeciesInfo(speciesName) ?: return null
        val stats = info.baseStats ?: return null
        val bst = info.baseStatTotal ?: return null
        if (stats.isEmpty()) return null
        return StatsRecipeData(speciesName, stats, bst, info.primaryType, info.secondaryType, info.evYield)
    }

    fun buildAllPokedexInfoRecipes(): List<PokedexInfoRecipeData> {
        val recipes = mutableListOf<PokedexInfoRecipeData>()
        for ((species, info) in SpawnDataIndex.speciesInfo) {
            if (!SpawnDataIndex.shouldSurfaceSpecies(species)) continue
            recipes.add(buildPokedexInfoFrom(species, info))
        }
        return recipes
    }

    fun buildPokedexInfoFor(speciesName: String): PokedexInfoRecipeData? {
        if (!SpawnDataIndex.shouldSurfaceSpecies(speciesName)) return null
        val info = SpawnDataIndex.getSpeciesInfo(speciesName) ?: return null
        return buildPokedexInfoFrom(speciesName, info)
    }

    private fun buildPokedexInfoFrom(species: String, info: EvolutionDataLoader.SpeciesBasicInfo): PokedexInfoRecipeData {
        return PokedexInfoRecipeData(
            speciesName = species,
            abilities = info.abilities ?: emptyList(),
            hiddenAbility = info.hiddenAbility,
            eggGroups = info.eggGroups ?: emptyList(),
            maleRatio = info.maleRatio,
            eggCycles = info.eggCycles,
            catchRate = info.catchRate,
            baseFriendship = info.baseFriendship,
            experienceGroup = info.experienceGroup,
            baseExperienceYield = info.baseExperienceYield,
            height = info.height,
            weight = info.weight,
            description = info.description,
            shoulderMountable = info.shoulderMountable,
            source = info.source
        )
    }

    // Cost budget per page. Move rows cost 1; a method section header (grouped layout only) costs 1.
    private const val MOVES_PER_PAGE = 14

    fun buildAllMovesRecipes(): List<MovesRecipeData> {
        val recipes = mutableListOf<MovesRecipeData>()
        for ((species, info) in SpawnDataIndex.speciesInfo) {
            if (!SpawnDataIndex.shouldSurfaceSpecies(species)) continue
            recipes.addAll(buildMovesPages(species, info))
        }
        return recipes
    }

    fun buildMovesFor(speciesName: String): List<MovesRecipeData> {
        if (!SpawnDataIndex.shouldSurfaceSpecies(speciesName)) return emptyList()
        val info = SpawnDataIndex.getSpeciesInfo(speciesName) ?: return emptyList()
        return buildMovesPages(speciesName, info)
    }

    private val GROUPED_METHOD_ORDER = mapOf("levelup" to 0, "egg" to 1, "tutor" to 2, "tm" to 3, "legacy" to 4)

    /**
     * Collapse the per-method learn lists into one [MoveEntry] per unique move (keyed by
     * lower-cased move name), merging every method that reaches it. First-seen [MoveDetail] wins;
     * all lists resolve from the same Cobblemon move template, so the stats are identical.
     */
    internal fun mergeMoveEntries(info: EvolutionDataLoader.SpeciesBasicInfo): List<MoveEntry> {
        class Acc(val move: MoveDetail) {
            val levels = sortedSetOf<Int>()
            var egg = false
            var tutor = false
            var tm = false
            var legacy = false
        }
        val byName = LinkedHashMap<String, Acc>()
        fun slot(move: MoveDetail): Acc = byName.getOrPut(move.name.lowercase()) { Acc(move) }

        info.levelUpMoves?.forEach { lum -> lum.moves.forEach { slot(it).levels.add(lum.level) } }
        info.eggMoves?.forEach { slot(it).egg = true }
        info.tutorMoves?.forEach { slot(it).tutor = true }
        info.tmMoves?.forEach { slot(it).tm = true }
        info.legacyMoves?.forEach { slot(it).legacy = true }

        return byName.values.map { MoveEntry(it.move, it.levels.toList(), it.egg, it.tutor, it.tm, it.legacy) }
    }

    private fun flatComparator(): Comparator<MoveEntry> =
        compareBy<MoveEntry>(
            { if (it.isLevelUp) 0 else 1 },
            { if (it.isLevelUp) it.levelUpLevels.min() else 0 },
            { it.move.name.lowercase() },
        )

    private fun groupedComparator(): Comparator<MoveEntry> =
        compareBy<MoveEntry>(
            { GROUPED_METHOD_ORDER[it.primaryMethod()] ?: Int.MAX_VALUE },
            { if (it.isLevelUp) it.levelUpLevels.min() else 0 },
            { it.move.name.lowercase() },
        )

    private fun buildMovesPages(species: String, info: EvolutionDataLoader.SpeciesBasicInfo): List<MovesRecipeData> {
        val entries = mergeMoveEntries(info)
        if (entries.isEmpty()) return emptyList()

        val grouped = CobbleDexConfig.get().groupMovesByMethod
        val ordered = entries.sortedWith(if (grouped) groupedComparator() else flatComparator())

        // Paginate by cost: every move row costs 1; in grouped mode, a row that starts a new method
        // group - or opens a page, since the renderer re-emits the group header at the top of every
        // page - costs an extra 1 for that header. `preceding` is null exactly at the start of a
        // page (see MeasuredPagePlanner), which is what forces the repeated per-page header cost.
        val pages = MeasuredPagePlanner.paginate(
            items = ordered,
            maxHeight = MOVES_PER_PAGE,
            measureItemHeight = { entry, preceding ->
                val startsGroup = grouped && (preceding == null || preceding.primaryMethod() != entry.primaryMethod())
                1 + if (startsGroup) 1 else 0
            },
        )

        val pageCount = pages.size
        return pages.mapIndexed { idx, pageEntries ->
            MovesRecipeData(species, pageEntries, idx + 1, pageCount, grouped)
        }
    }

    // --- Fossil recipes ---

    fun buildAllFossilRecipes(): List<FossilRecipeData> {
        val recipes = mutableListOf<FossilRecipeData>()
        for ((species, combos) in SpawnDataIndex.fossilsBySpecies) {
            if (!SpawnDataIndex.shouldSurfaceSpecies(species)) continue
            for (combo in combos) {
                recipes.add(FossilRecipeData(species, combo.fossilItems, combo.extraTags))
            }
        }
        return recipes
    }

    fun buildFossilsFor(speciesName: String): List<FossilRecipeData> {
        if (!SpawnDataIndex.shouldSurfaceSpecies(speciesName)) return emptyList()
        val combos = SpawnDataIndex.getFossilsFor(speciesName)
        if (combos.isEmpty()) return emptyList()
        return combos.map { FossilRecipeData(speciesName, it.fossilItems, it.extraTags) }
    }

    fun buildFossilRecipesForItem(itemId: String): List<FossilRecipeData> {
        return SpawnDataIndex.fossilsBySpecies.flatMap { (species, combos) ->
            if (!SpawnDataIndex.shouldSurfaceSpecies(species)) return@flatMap emptyList()
            combos.filter { it.fossilItems.contains(itemId) }
                .map { FossilRecipeData(species, it.fossilItems, it.extraTags) }
        }
    }

    // --- Type chart recipes ---

    fun buildAllTypeChartRecipes(): List<TypeChartRecipeData> {
        val recipes = mutableListOf<TypeChartRecipeData>()
        for ((species, info) in SpawnDataIndex.speciesInfo) {
            if (!SpawnDataIndex.shouldSurfaceSpecies(species)) continue
            val matchups = TypeChart.getMatchups(info.primaryType, info.secondaryType)
            recipes.add(TypeChartRecipeData(
                species, info.primaryType, info.secondaryType,
                matchups.weaknesses, matchups.resistances, matchups.immunities
            ))
        }
        return recipes
    }

    fun buildTypeChartFor(speciesName: String): TypeChartRecipeData? {
        if (!SpawnDataIndex.shouldSurfaceSpecies(speciesName)) return null
        val info = SpawnDataIndex.getSpeciesInfo(speciesName) ?: return null
        val matchups = TypeChart.getMatchups(info.primaryType, info.secondaryType)
        return TypeChartRecipeData(
            speciesName, info.primaryType, info.secondaryType,
            matchups.weaknesses, matchups.resistances, matchups.immunities
        )
    }

    // --- Nature table recipes ---

    fun buildNatureRecipes(): List<NatureRecipeData> {
        return listOf(NatureRecipeData(NatureData.NATURES))
    }

    // --- Native TM recipes ---

    private fun tmData(tm: TmInfo) = TmRecipeData(tm, SpawnDataIndex.getSpeciesWithMove(tm.moveName).size)

    fun buildAllTmRecipes(): List<TmRecipeData> = SpawnDataIndex.allTms().map(::tmData)

    fun buildTmRecipesForMove(moveName: String): List<TmRecipeData> =
        SpawnDataIndex.getTmForMove(moveName)?.let { listOf(tmData(it)) } ?: emptyList()

    fun buildTmRecipesForItem(itemId: String): List<TmRecipeData> = when {
        TmItemUtils.isNativeTm(itemId) -> buildAllTmRecipes()
        else -> {
            val byType = elementalTypeOfGem(itemId)?.let { SpawnDataIndex.getTmsForType(it) } ?: emptyList()
            val byIngredient = SpawnDataIndex.getTmsUsingItem(itemId)
            (byType + byIngredient).distinctBy { it.moveName }.map(::tmData)
        }
    }

    /** `cobblemon:fire_gem` / `fire_gem_block` / `fire_gem_cluster` -> `"fire"`. */
    private fun elementalTypeOfGem(itemId: String): String? {
        if (!itemId.startsWith("cobblemon:")) return null
        val path = itemId.substringAfter(':')
        if (!path.contains("_gem")) return null
        return path.substringBefore("_gem").takeIf { it.isNotBlank() && it.all(Char::isLetter) }
    }

    // --- Herds ---

    fun buildAllHerdRecipes(): List<HerdRecipeData> =
        SpawnDataIndex.allHerdsList().map { HerdRecipeData(it, fromSpecies = null) }

    fun buildHerdsFor(species: String): List<HerdRecipeData> =
        SpawnDataIndex.getHerdsFor(species).map { HerdRecipeData(it, fromSpecies = species) }

    // --- Marks reference ---

    private const val MARKS_PER_PAGE = 12

    fun buildMarkRecipes(): List<MarkRecipeData> {
        val marks = SpawnDataIndex.allMarks()
            .sortedWith(compareBy({ it.sortOrder }, { it.indexNumber ?: Int.MAX_VALUE }, { it.id }))
        if (marks.isEmpty()) return emptyList()
        val pages = marks.chunked(MARKS_PER_PAGE)
        return pages.mapIndexed { i, page -> MarkRecipeData(page, i, pages.size) }
    }

    // --- Pokemon description recipes ---

    /**
     * `info.description` is a Cobblemon pokedex lang *key*, not the text itself (resolved via
     * [tr] at render time in [SpawnDisplayHelper.buildPokemonDescriptionLayout]) - a key can be
     * non-blank while still not resolving to any real translation (e.g. a form's own flavor text
     * was never authored, so Cobblemon still hands back a key, just one nothing maps to). Checking
     * only [String.isBlank] on the key let a Pokédex Entry tab register - and open to a blank page -
     * for exactly that case; this must ask the same question the renderer already does.
     */
    private fun hasResolvableDescription(description: String?): Boolean {
        if (description.isNullOrBlank()) return false
        val resolved = tr(description)
        return resolved != description && resolved.isNotBlank()
    }

    fun buildAllDescriptionRecipes(): List<PokemonDescriptionRecipeData> {
        val recipes = mutableListOf<PokemonDescriptionRecipeData>()
        for ((species, info) in SpawnDataIndex.speciesInfo) {
            if (!SpawnDataIndex.shouldSurfaceSpecies(species)) continue
            val description = info.description
            if (!hasResolvableDescription(description)) continue
            recipes.add(PokemonDescriptionRecipeData(species, description!!))
        }
        return recipes
    }

    fun buildDescriptionFor(speciesName: String): PokemonDescriptionRecipeData? {
        if (!SpawnDataIndex.shouldSurfaceSpecies(speciesName)) return null
        val info = SpawnDataIndex.getSpeciesInfo(speciesName) ?: return null
        val description = info.description
        if (!hasResolvableDescription(description)) return null
        return PokemonDescriptionRecipeData(speciesName, description!!)
    }

    // --- Cobbleworkers Jobs ---

    fun buildAllJobsRecipes(): List<JobRecipeData> {
        if (!SpawnDataIndex.hasJobRules()) return emptyList()
        val recipes = mutableListOf<JobRecipeData>()
        for ((species, _) in SpawnDataIndex.speciesInfo) {
            if (!SpawnDataIndex.shouldSurfaceSpecies(species)) continue
            val matches = SpawnDataIndex.getJobsFor(species)
            for (match in matches) {
                recipes.add(JobRecipeData(species, match))
            }
        }
        return recipes
    }

    fun buildJobsFor(speciesName: String): List<JobRecipeData> {
        if (!SpawnDataIndex.shouldSurfaceSpecies(speciesName)) return emptyList()
        val matches = SpawnDataIndex.getJobsFor(speciesName)
        return matches.map { JobRecipeData(speciesName, it) }
    }

    // --- Move learner lookup ---
    //
    // Looking up a move (via its TM/egg/tutor disc, or from the Moves page) shows a grid of every
    // Pokémon that can learn it by ANY method - level-up, egg, tutor, TM or legacy - matching the
    // data on the per-species Moves page. Paginated into grids rather than one page per Pokémon
    // (200+ learners).

    fun buildMoveLearnersForItem(itemId: String): List<MoveLearnersRecipeData> {
        val moveName = TmItemUtils.extractMove(itemId) ?: return emptyList()
        return buildMoveLearnersForMove(moveName)
    }

    /** One species' full learn-method index, keyed by lowercased move name - see [speciesMoveMethods]. */
    class SpeciesMoveMethods(
        val methodsByMove: Map<String, List<LearnMethod>>,
        val detailByMove: Map<String, MoveDetail>,
    )

    /**
     * Every method by which [species] learns each of its moves, indexed once instead of once per
     * move. [buildMoveLearnersForMove] used to re-scan a species' entire level-up/TM/egg/tutor/legacy
     * lists from scratch for every single move query - fine looked up once, but
     * [buildAllMoveLearnerRecipes] calls it for every move in the pack (800+), so the same species'
     * lists were being linearly rescanned hundreds of times over. [cache] is shared across the whole
     * `buildAllMoveLearnerRecipes()` pass so each species is indexed exactly once regardless of how
     * many moves ask for it; a one-off single-move lookup just gets its own throwaway cache.
     */
    private fun speciesMoveMethods(species: String, cache: MutableMap<String, SpeciesMoveMethods>): SpeciesMoveMethods =
        cache.getOrPut(species) {
            val info = SpawnDataIndex.getSpeciesInfo(species)
            val methods = mutableMapOf<String, MutableList<LearnMethod>>()
            val details = mutableMapOf<String, MoveDetail>()

            fun record(move: MoveDetail, method: LearnMethod) {
                val key = move.name.lowercase()
                methods.getOrPut(key) { mutableListOf() }.add(method)
                details.putIfAbsent(key, move)
            }

            // distinctBy mirrors the old firstOrNull-per-level-entry behaviour: only one "Level Up"
            // method is ever recorded for a given move at a given level, even if the level's own move
            // list somehow named it twice.
            info?.levelUpMoves?.forEach { entry ->
                entry.moves.distinctBy { it.name.lowercase() }.forEach { move ->
                    record(move, LearnMethod("Level Up", "Lv. ${entry.level}"))
                }
            }
            info?.tmMoves?.forEach { move -> record(move, LearnMethod("TM", null)) }
            info?.eggMoves?.forEach { move -> record(move, LearnMethod("Egg Move", null)) }
            info?.tutorMoves?.forEach { move -> record(move, LearnMethod("Tutor", null)) }
            info?.legacyMoves?.forEach { move -> record(move, LearnMethod("Legacy", null)) }

            SpeciesMoveMethods(methods, details)
        }

    /** Every move-learner grid, one family per move - used for "view all" browsing and panel sizing. */
    fun buildAllMoveLearnerRecipes(): List<MoveLearnersRecipeData> {
        val cache = mutableMapOf<String, SpeciesMoveMethods>()
        return SpawnDataIndex.speciesByMove.keys.sorted().flatMap { buildMoveLearnersForMove(it, cache) }
    }

    fun buildMoveLearnersForMove(
        moveName: String,
        cache: MutableMap<String, SpeciesMoveMethods> = mutableMapOf(),
    ): List<MoveLearnersRecipeData> {
        val species = SpawnDataIndex.getSpeciesWithMove(moveName)
            .distinct()
            .filter { SpawnDataIndex.shouldSurfaceSpecies(it) && PokemonItemCache.canRender(it) }
            .sortedBy { SpawnDataIndex.getSpeciesInfo(it)?.nationalDexNumber?.takeIf { n -> n > 0 } ?: Int.MAX_VALUE }
        if (species.isEmpty()) return emptyList()

        val moveKey = moveName.lowercase()
        var sharedDetail: MoveDetail? = null
        val learners = species.map { sp ->
            val smm = speciesMoveMethods(sp, cache)
            smm.detailByMove[moveKey]?.let { sharedDetail = sharedDetail ?: it }
            MoveLearner(sp, smm.methodsByMove[moveKey] ?: emptyList())
        }

        val pages = learners.chunked(SpawnDisplayHelper.MOVE_LEARNERS_PER_PAGE)
        return pages.mapIndexed { i, chunk ->
            MoveLearnersRecipeData(moveName, sharedDetail, chunk, i + 1, pages.size)
        }
    }

    // --- Alternate form recipes ---

    fun buildAllFormRecipes(
        snapshot: CobbleDexDataSnapshot = SpawnDataIndex.currentSnapshot(),
    ): List<FormRecipeData> {
        val queries = CobbleDexDataQueries(snapshot)
        val formsByBase = snapshot.speciesInfo.values
            .filter { info ->
                info.isForm && queries.shouldSurfaceSpecies(info.name)
            }
            .groupBy { info ->
                SpeciesNameNormalizer.normalize(info.baseSpeciesName!!)
            }

        return formsByBase.flatMap { (baseSpeciesName, forms) ->
            buildFormPages(baseSpeciesName, forms, queries)
        }
    }

    fun buildFormsFor(
        speciesName: String,
        snapshot: CobbleDexDataSnapshot = SpawnDataIndex.currentSnapshot(),
    ): List<FormRecipeData> {
        val queries = CobbleDexDataQueries(snapshot)
        val lookupInfo = queries.getSpeciesInfo(speciesName)
        val baseSpeciesName = SpeciesNameNormalizer.normalize(lookupInfo?.baseSpeciesName ?: speciesName)
        val forms = snapshot.speciesInfo.values.filter { info ->
            info.isForm &&
                SpeciesNameNormalizer.normalize(info.baseSpeciesName!!) == baseSpeciesName &&
                queries.shouldSurfaceSpecies(info.name)
        }
        if (forms.isEmpty()) return emptyList()
        return buildFormPages(baseSpeciesName, forms, queries)
    }

    private fun buildFormPages(
        baseSpeciesName: String,
        forms: List<EvolutionDataLoader.SpeciesBasicInfo>,
        queries: CobbleDexDataQueries,
    ): List<FormRecipeData> {
        val sortedForms = forms.sortedBy { formatSpeciesName(it.name) }
        val siblingFormKeys = sortedForms.map { info -> info.name }
        val totalPages = sortedForms.size
        val baseInfo = queries.getSpeciesInfo(baseSpeciesName)

        return sortedForms.mapIndexed { index, info ->
            FormRecipeData(
                baseSpeciesName = baseSpeciesName,
                form = toFormEntry(info.name, info),
                baseInfo = baseInfo,
                siblingFormKeys = siblingFormKeys,
                differenceReasons = describeFormDifferences(
                    queries.materialFormDecision(info.name)?.reasons.orEmpty()
                ),
                pageIndex = index + 1,
                pageTotal = totalPages,
                totalForms = totalPages,
            )
        }
    }

    private fun toFormEntry(key: String, info: EvolutionDataLoader.SpeciesBasicInfo) = FormInfoEntry(
        formKey = key,
        formDisplayName = formatSpeciesName(key),
        primaryType = info.primaryType,
        secondaryType = info.secondaryType,
        abilities = info.abilities ?: emptyList(),
        hiddenAbility = info.hiddenAbility,
        baseStats = info.baseStats,
        baseStatTotal = info.baseStatTotal,
        formAspects = info.formAspects
    )

    private fun buildEvolutionTargets(
        sourceSpeciesName: String,
        sourceAspects: Set<String>,
        snapshot: CobbleDexDataSnapshot,
        queries: CobbleDexDataQueries,
    ): List<EvolutionTargetPage> {
        val exactAspects = normalizeAspects(sourceAspects)
        val directTargets = queries.getEvolutionsFrom(sourceSpeciesName)
            .filter { evolution -> normalizeAspects(evolution.fromAspects) == exactAspects }
            .groupBy { evolution -> resolveEvolutionTargetKey(evolution.toSpecies, evolution.toAspects, snapshot, queries) }
            .map { (targetSpeciesName, evolutions) ->
                EvolutionTargetPage(
                    targetSpeciesName = targetSpeciesName,
                    targetAspects = evolutions.first().toAspects,
                    methods = evolutions.map { evolution ->
                        EvolutionMethodRecipeData(
                            requirementText = evolution.displayRequirements,
                            itemRequirements = evolution.itemRequirements,
                        )
                    }.distinctBy { method ->
                        method.requirementText to method.itemRequirements.map(EvolutionItemInfo::itemId)
                    },
                    priority = 0,
                )
            }

        // Mega/Mega-Z/Gmax-style transforms have no real Cobblemon Evolution
        // data behind them at all (confirmed via /cobbledex forms: Lucario's
        // 23 forms and its species.evolutions/form.evolutions are all empty) -
        // Cobblemon just registers them as forms with a distinguishing aspect.
        // So the only way to find these is to compare aspect sets across the
        // whole family (base + every sibling form) and infer parent/child
        // transform edges from them - see resolveTransformParent's comment.
        val sourceAspectsRaw = sourceAspects.map { it.lowercase() }.toSet()
        val normalizedSource = SpeciesNameNormalizer.normalize(sourceSpeciesName)
        val megaStones = JarDataCache.getCachedMegaStones()
        val family = buildFamilyAspectMembers(sourceSpeciesName, queries)
        val transformTargets = family.mapNotNull { (targetKey, targetAspects) ->
            if (targetAspects == sourceAspectsRaw || !targetAspects.containsAll(sourceAspectsRaw)) return@mapNotNull null
            val parent = findTransformParent(targetAspects, family) ?: return@mapNotNull null
            if (parent.second != sourceAspectsRaw) return@mapNotNull null
            // Cobblemon's own data has no item for this transform (see this block's header
            // comment) - Mega Showdown's separate mega-stone registry is the one place that
            // mapping exists, keyed by the species that Mega Evolves and the aspect it gains.
            val addedAspects = targetAspects - parent.second
            val stoneItems = addedAspects.mapNotNull { aspect -> megaStones[normalizedSource to aspect] }
                .distinct()
                .map { itemId -> EvolutionItemInfo(itemId, tr("cobbledex-rei-emi-jei.evo.item.hold")) }
            EvolutionTargetPage(
                targetSpeciesName = targetKey,
                targetAspects = targetAspects,
                methods = listOf(EvolutionMethodRecipeData(parent.third, stoneItems)),
                priority = 1,
            )
        }

        return (directTargets + transformTargets)
            .distinctBy { target -> target.targetSpeciesName }
            .sortedWith(
                compareBy<EvolutionTargetPage>({ it.priority }, { targetSortWeight(it.targetSpeciesName, snapshot) }, { formatSpeciesName(it.targetSpeciesName) })
            )
    }

    // Not private: DerivedDataBuilder reuses this to index the "what evolves
    // into X" reverse map by the exact aspect-qualified form (e.g.
    // "lucario_midnight"), not just the bare species name - see its usage there.
    fun resolveEvolutionTargetKey(
        targetSpeciesName: String,
        targetAspects: Set<String>,
        snapshot: CobbleDexDataSnapshot,
        queries: CobbleDexDataQueries,
    ): String {
        val normalizedTarget = SpeciesNameNormalizer.normalize(targetSpeciesName)
        if (targetAspects.isEmpty()) return normalizedTarget

        val targetAspectKey = normalizeAspects(targetAspects)
        val resolvedForm = queries.findFormByAspects(normalizedTarget, targetAspectKey)?.name

        return when {
            resolvedForm == null -> normalizedTarget
            queries.shouldSurfaceSpecies(resolvedForm) -> resolvedForm
            else -> normalizedTarget
        }
    }

    private fun normalizeAspects(aspects: Set<String>): Set<String> =
        aspects.map { aspect ->
            aspect.lowercase().replace(Regex("[^a-z0-9]"), "")
        }.filter { it.isNotBlank() }.toSet()

    // (speciesKey, raw lowercase aspects) for the base species plus every
    // sibling form - used to infer mega/primal/gmax-style transform edges
    // by comparing aspect sets directly, since Cobblemon doesn't back these
    // with real Evolution data (see buildEvolutionTargets' comment). Aspects
    // are kept raw/unstripped here (not run through normalizeAspects) so
    // markers like "mega_z" or "chef-costume" stay recognizable by prefix/
    // suffix in transformMethodTextFor and the costume filter upstream.
    private fun buildFamilyAspectMembers(
        speciesName: String,
        queries: CobbleDexDataQueries,
    ): List<Pair<String, Set<String>>> {
        val realBaseName = queries.getSpeciesInfo(speciesName)?.baseSpeciesName
            ?.let(SpeciesNameNormalizer::normalize)
            ?: SpeciesNameNormalizer.normalize(speciesName)
        val siblings = queries.getFormsOf(realBaseName).map { info ->
            info.name to info.formAspects.map { it.lowercase() }.toSet()
        }
        return listOf(realBaseName to emptySet<String>()) + siblings
    }

    private val TRANSFORM_ASPECT_MARKERS = mapOf(
        "cobbledex-rei-emi-jei.evo.form_change.mega" to setOf("mega"),
        "cobbledex-rei-emi-jei.evo.form_change.primal" to setOf("primal"),
        "cobbledex-rei-emi-jei.evo.form_change.ultra_burst" to setOf("ultra_burst"),
        "cobbledex-rei-emi-jei.evo.form_change.gmax" to setOf("gmax", "gigantamax"),
    )

    // Recognizes not just an exact aspect match ("mega") but also namespaced
    // variants a mod might register for custom mega-likes ("mega_z",
    // "mega-y") so third-party additions still get labeled sensibly instead
    // of being silently dropped from the evolution chain.
    private fun transformMethodTextFor(addedAspects: Set<String>): String? {
        for ((trKey, markers) in TRANSFORM_ASPECT_MARKERS) {
            val matches = addedAspects.any { aspect ->
                markers.any { marker -> aspect == marker || aspect.startsWith("${marker}_") || aspect.startsWith("${marker}-") }
            }
            if (matches) return tr(trKey)
        }
        return null
    }

    // Finds the closest family member whose aspect set is a proper subset of
    // targetAspects and whose "new" aspects (relative to that member) read as
    // a mega/primal/gmax-style transform. "Closest" = the candidate with the
    // largest aspect set, so e.g. a "Mega Midnight" form (aspects=[mega_y,y])
    // resolves to "Midnight" (aspects=[y]) as its parent rather than jumping
    // all the way back to the base species - both are technically subsets,
    // but Midnight is the direct one.
    private fun findTransformParent(
        targetAspects: Set<String>,
        familyMembers: List<Pair<String, Set<String>>>,
    ): Triple<String, Set<String>, String>? {
        var best: Triple<String, Set<String>, String>? = null
        for ((key, aspects) in familyMembers) {
            if (aspects == targetAspects || !targetAspects.containsAll(aspects)) continue
            val methodText = transformMethodTextFor(targetAspects - aspects) ?: continue
            if (best == null || aspects.size > best.second.size) {
                best = Triple(key, aspects, methodText)
            }
        }
        return best
    }

    private fun resolveTransformParent(
        speciesName: String,
        speciesAspects: Set<String>,
        queries: CobbleDexDataQueries,
    ): Triple<String, Set<String>, String>? {
        val family = buildFamilyAspectMembers(speciesName, queries)
        val targetAspects = speciesAspects.map { it.lowercase() }.toSet()
        return findTransformParent(targetAspects, family)
    }

    private fun resolveEvolutionSourceKey(
        evolution: EvolutionInfo,
        queries: CobbleDexDataQueries,
    ): String {
        val normalizedSource = SpeciesNameNormalizer.normalize(evolution.fromSpecies)
        if (evolution.fromAspects.isEmpty()) return normalizedSource
        return queries.findFormByAspects(normalizedSource, evolution.fromAspects)?.name ?: normalizedSource
    }

    private fun targetSortWeight(
        targetSpeciesName: String,
        snapshot: CobbleDexDataSnapshot,
    ): Int = snapshot.speciesInfo[SpeciesNameNormalizer.normalize(targetSpeciesName)]?.nationalDexNumber ?: Int.MAX_VALUE

    private fun describeFormDifferences(reasons: List<String>): List<String> {
        if (reasons.isEmpty()) return listOf("Distinct material form.")

        return reasons.distinct()
            .sortedBy { reason -> FORM_REASON_PRIORITY[reason.lowercase()] ?: Int.MAX_VALUE }
            .map { reason ->
                when (reason.lowercase()) {
                    "typing" -> "Typing differs from the base species."
                    "abilities" -> "Ability pool differs from the base species."
                    "base stats" -> "Individual base stats differ from the base species."
                    "base stat total" -> "Base stat total differs from the base species."
                    "ev yield" -> "EV yield differs from the base species."
                    "catch rate" -> "Catch rate differs from the base species."
                    "body metrics" -> "Height or weight differs from the base species."
                    "egg groups" -> "Egg groups differ from the base species."
                    "gender ratio" -> "Gender ratio differs from the base species."
                    "egg cycles" -> "Egg cycles differ from the base species."
                    "experience group" -> "Experience group differs from the base species."
                    "base experience" -> "Base experience yield differs from the base species."
                    "base friendship" -> "Base friendship differs from the base species."
                    "labels" -> "Special labels differ from the base species."
                    "drops" -> "Drop table differs from the base species."
                    "level-up moves" -> "Level-up move list differs from the base species."
                    "egg moves" -> "Egg move list differs from the base species."
                    "tutor moves" -> "Tutor move list differs from the base species."
                    "tm moves" -> "TM compatibility differs from the base species."
                    "shoulder mount" -> "Shoulder-mount support differs from the base species."
                    "form-specific spawn data" -> "Spawn data differs from the base species."
                    "form-specific obtainment data" -> "Obtainment routes differ from the base species."
                    "form-specific evolution data" -> "Evolution routes differ from the base species."
                    "form-specific fossil data" -> "Fossil data differs from the base species."
                    "form-specific riding data" -> "Riding data differs from the base species."
                    MaterialFormPolicy.OWN_LOOK_REASON -> "Looks different from the base species."
                    else -> "${reason.replaceFirstChar { ch -> ch.uppercase() }}."
                }
            }
    }

    // --- Riding recipes ---

    fun buildAllRidingRecipes(): List<RidingRecipeData> {
        return SpawnDataIndex.ridingBySpecies.flatMap { (species, info) ->
            if (!SpawnDataIndex.shouldSurfaceSpecies(species)) return@flatMap emptyList()
            info.mounts.mapIndexed { idx, mount ->
                RidingRecipeData(species, mount, idx, info.mounts.size, info.seats, info.allMountTypes, info.conditionalSeats)
            }
        }
    }

    fun buildRidingFor(speciesName: String): List<RidingRecipeData> {
        if (!SpawnDataIndex.shouldSurfaceSpecies(speciesName)) return emptyList()
        val info = SpawnDataIndex.getRidingFor(speciesName) ?: return emptyList()
        return info.mounts.mapIndexed { idx, mount ->
            RidingRecipeData(speciesName, mount, idx, info.mounts.size, info.seats, info.allMountTypes, info.conditionalSeats)
        }
    }
}
