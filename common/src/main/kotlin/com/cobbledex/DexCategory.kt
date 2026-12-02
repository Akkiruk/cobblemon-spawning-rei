package com.cobbledex

import com.cobbledex.config.CobbleDexConfig
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.item.Item
import net.minecraft.world.item.Items

/** INPUT/OUTPUT drive viewer recipe lookup; DISPLAY renders an icon without making it a lookup key. */
enum class SlotRole { INPUT, OUTPUT, DISPLAY }

data class PokemonSlotDef(
    val species: String,
    val aspects: Set<String> = emptySet(),
    val x: Int,
    val y: Int,
    val role: SlotRole,
    val disableBackground: Boolean = true,
    val disableHighlight: Boolean = true,
    /**
     * When set, replaces this slot's default species-info tooltip on hover - used by grid pages
     * (move learners, item droppers) where the same cell means something more specific ("learns
     * this via Legacy TM", "drops this at 12% x2") than "here's this Pokémon's dex entry".
     *
     * Needed because JEI (unlike REI/EMI) resolves a slot's own ingredient tooltip *before* ever
     * consulting the recipe category's tooltip zones - by JEI's own design, "ingredient tooltips
     * from recipe slots are already handled by JEI" and the category-level path is only consulted
     * for everything else. Without this, hovering the icon itself showed the generic species
     * tooltip and only the gaps *between* icons showed the grid's per-cell info.
     */
    val cellTooltip: List<Component>? = null,
)

data class ItemSlotDef(
    val itemId: String,
    val x: Int,
    val y: Int,
    val role: SlotRole,
    /** Slot box size in px. REI honours this; JEI/EMI use their fixed slot size. */
    val size: Int = 18,
)

/**
 * A clickable text region bound to a move - the viewer plugin turns it into a click target that
 * opens the "every Pokémon that can learn this move" grid. Requires no external mod.
 */
data class MoveLinkDef(
    val moveName: String,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
)

/**
 * A clickable text region that jumps to another CobbleDex category's pages for [species] - used by
 * the spawn page's "Spawns in a herd" pointer to open the Herds tab.
 */
data class CategoryLinkDef(
    val categoryId: String,
    val species: String,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
)

class RecipeHandle(
    val recipeIdPath: String,
    val inputSpecies: List<String>,
    val outputSpecies: List<String>,
    layoutFactory: () -> PanelLayout,
    private val _width: (() -> Int)? = null,
    private val _height: (() -> Int)? = null,
    private val _slots: () -> Slots = { Slots() },
    /**
     * Cheap proxy for how large this recipe's page is likely to render - a count already sitting on
     * the recipe data (spawn conditions, evolution methods, obtainment routes...), never a layout
     * build. Lets [CategorySizer] measure only the largest-looking handles in a category instead of
     * laying out every one of them just to find the category's max bounds. 0 (the default) means "no
     * signal" - [CategorySizer] falls back to measuring every handle for a category where nothing
     * sets this.
     */
    val sizeHint: Int = 0,
    /**
     * Move-name click targets, independent of [_slots] - only needed when a page is actually
     * rendered (or by a viewer's own input-handler wiring), never for sizing or validation.
     * [MovesDex]'s per-species page is the reason this exists: its [_slots] otherwise had no need
     * for the real layout at all (just a fixed Pokémon slot), but used to build it anyway solely to
     * read `moveLinks` off it - which meant [ViewerParityGuard]'s validation pass (which touches
     * every handle's slots to check item-lookup keys) forced that same expensive build too, even
     * though it never looks at moveLinks itself. Defaults to reading off [Slots.moveLinks] so
     * categories that set it there (e.g. [TmRecipeDex], which needs the real layout for `itemSlots`
     * regardless) keep working unchanged.
     */
    private val _moveLinks: (() -> List<MoveLinkDef>)? = null,
) {
    data class Slots(
        val pokemon: List<PokemonSlotDef> = emptyList(),
        val items: List<ItemSlotDef> = emptyList(),
        val catalogInputIds: List<String> = emptyList(),
        val moveLinks: List<MoveLinkDef> = emptyList(),
        /** Set on a move-learner grid: the move it lists learners for, so viewers can key nav on it. */
        val moveKey: String? = null,
        /**
         * Set on a TM *crafting* recipe: the move this TM teaches, so viewers can bind its disc
         * entry here as the recipe's OUTPUT ("R on this disc" -> shows how to craft it).
         */
        val tmDiscMove: String? = null,
        /**
         * Set on a move-learners recipe ("which Pokémon learn move X"): the same move, but as the
         * recipe's INPUT ("U on this disc" -> shows what it teaches). Deliberately a separate field
         * from [tmDiscMove] rather than reused for both directions - EMI's existing output-stack
         * builder reads [tmDiscMove] unconditionally, so setting it here too would have silently
         * made every move-learners recipe claim to "produce" the disc in EMI as a side effect.
         */
        val tmDiscMoveInput: String? = null,
        /** Clickable regions that jump to another category's pages (e.g. spawn -> Herds). */
        val categoryLinks: List<CategoryLinkDef> = emptyList(),
    )

    val layout: PanelLayout by lazy(LazyThreadSafetyMode.NONE) {
        try {
            layoutFactory()
        } catch (e: Exception) {
            DebugLog.once("layout-$recipeIdPath") { "Layout failed: ${e.message}" }
            PanelLayout.error("Data unavailable")
        }
    }
    val width: Int by lazy(LazyThreadSafetyMode.NONE) {
        try { _width?.invoke() ?: layout.width } catch (_: Exception) { 200 }
    }
    val height: Int by lazy(LazyThreadSafetyMode.NONE) {
        try { _height?.invoke() ?: layout.height } catch (_: Exception) { 100 }
    }
    val hasExplicitSize: Boolean get() = _width != null && _height != null
    val slots: Slots by lazy(LazyThreadSafetyMode.NONE) {
        try {
            _slots()
        } catch (e: Exception) {
            DebugLog.once("slots-$recipeIdPath") { "Slots failed: ${e.message}" }
            Slots()
        }
    }
    val moveLinks: List<MoveLinkDef> by lazy(LazyThreadSafetyMode.NONE) {
        try { _moveLinks?.invoke() ?: slots.moveLinks } catch (_: Exception) { emptyList() }
    }

    fun lookupInputSpecies(): List<String> = lookupSpecies(inputSpecies, outputSpecies)

    fun lookupOutputSpecies(): List<String> = lookupSpecies(outputSpecies, inputSpecies)

    fun lookupInputItemIds(): List<String> {
        val currentSlots = slots
        return (currentSlots.catalogInputIds + currentSlots.items.filter { it.role == SlotRole.INPUT }.map { it.itemId })
            .filter { it.isNotBlank() }
            .distinct()
    }

    fun lookupOutputItemIds(): List<String> = slots.items
        .filter { it.role == SlotRole.OUTPUT }
        .map { it.itemId }
        .filter { it.isNotBlank() }
        .distinct()

    fun explicitWidthOrNull(): Int? = if (_width != null) width else null

    fun explicitHeightOrNull(): Int? = if (_height != null) height else null

    private fun lookupSpecies(primary: List<String>, fallback: List<String>): List<String> =
        (if (primary.isNotEmpty()) primary else fallback)
            .filter { it.isNotBlank() }
            .distinct()
}

interface DexCategory {
    /**
     * Numerically prefixed ("01_overview", "02_spawns", ...) matching [DexCategory.ALL]'s order -
     * not cosmetic. JEI's default recipe-category sort ignores plugin registration order entirely
     * and sorts by this UID string alphabetically (`RecipeCategorySortingConfig.getDefaultSortOrder`:
     * vanilla crafting, then `minecraft:`-namespaced types, then natural string order) - with plain
     * words like "drops"/"evolution" this put Drops before Overview as JEI's default tab. REI and
     * EMI both already respect our registration order without needing this, so the prefix is a
     * JEI-only workaround, not a REI/EMI requirement - but keeping every id prefixed either way
     * means the two never drift apart again.
     */
    val id: String
    val titleKey: String
    val icon: Item
    /**
     * Panel bounds for this category, measured across all its recipes and cached per data
     * version ([CategorySizer.getBounds]). Every category measures itself the same way, so this
     * is a computed default rather than fifteen identical overrides.
     */
    val maxSize: CategorySizer.PanelSize
        get() = CategorySizer.getBounds(this)
    val supportsRecipeTree: Boolean get() = false

    /**
     * True for a reference page that isn't about any one Pokémon (the nature and mark tables), so
     * [ViewerParityGuard] doesn't flag its handles for carrying no species/item lookup key - they
     * legitimately have none. Declared here rather than as a list of ids inside the guard so it
     * can't drift out of sync with [id] when a category is renamed.
     */
    val allowsGlobalHandles: Boolean get() = false

    fun isEnabled(config: CobbleDexConfig): Boolean
    fun buildAllRecipes(): List<RecipeHandle>
    fun buildRecipesFor(species: String): List<RecipeHandle>
    fun buildUsagesFor(species: String): List<RecipeHandle> = emptyList()
    fun buildRecipesForItem(itemId: String): List<RecipeHandle> = emptyList()

    /** Displays to show when a [MoveLinkDef] for [moveName] is clicked (viewer-agnostic). */
    fun buildRecipesForMove(moveName: String): List<RecipeHandle> = emptyList()

    companion object {
        val ALL: List<DexCategory> = listOf(
            PokemonOverviewDex, SpawnDex, EvolutionDex, ObtainmentDex, DropDex,
            StatsDex, MovesDex, TmRecipeDex, PokedexInfoDex, PokemonDescriptionDex, FossilDex,
            TypeChartDex, NatureDex, MarksDex, JobsDex, FormsDex, RidingDex, HerdsDex
        )
    }
}

private fun pokemonInput(species: String, x: Int = 8, y: Int = 3) =
    PokemonSlotDef(species, emptySet(), x, y, SlotRole.INPUT)

private fun pokemonOutput(species: String, x: Int = 8, y: Int = 3) =
    PokemonSlotDef(species, emptySet(), x, y, SlotRole.OUTPUT)

// ----- Pokemon Overview -----

object PokemonOverviewDex : DexCategory {
    override val id = "01_overview"
    override val titleKey = "category.cobbledex-rei-emi-jei.overview"
    override val icon: Item = Items.COMPASS
    override val supportsRecipeTree = true
    override fun isEnabled(config: CobbleDexConfig) = true

    override fun buildAllRecipes(): List<RecipeHandle> =
        RecipeBuilder.buildAllOverviewRecipes().map(::toHandle)

    override fun buildRecipesFor(species: String): List<RecipeHandle> {
        val recipe = RecipeBuilder.buildOverviewFor(species) ?: return emptyList()
        return listOf(toHandle(recipe))
    }

    private fun toHandle(d: PokemonOverviewRecipeData) = RecipeHandle(
        recipeIdPath = "overview/${sanitizePath(d.speciesName)}",
        inputSpecies = listOf(d.speciesName),
        outputSpecies = emptyList(),
        layoutFactory = { PokemonInfoPageBuilder.buildOverview(d) },
        _slots = { RecipeHandle.Slots(pokemon = listOf(pokemonInput(d.speciesName))) },
    )
}

// ----- Spawn -----

object SpawnDex : DexCategory {
    override val id = "02_spawns"
    override val titleKey = "category.cobbledex-rei-emi-jei.spawn"
    override val icon: Item = Items.GRASS_BLOCK
    override fun isEnabled(config: CobbleDexConfig) = true

    override fun buildAllRecipes(): List<RecipeHandle> {
        val withSpecials = SpawnDataIndex.obtainmentBySpecies.filterValues { list -> list.any { it.kind != null } }.keys
        return (SpawnDataIndex.spawnsBySpecies.keys + withSpecials).flatMap { buildRecipesFor(it) }
    }

    override fun buildRecipesFor(species: String): List<RecipeHandle> {
        if (!SpawnDataIndex.shouldSurfaceSpecies(species)) return emptyList()
        val spawns = SpawnDataIndex.getSpawnsFor(species)
        if (spawns.isEmpty() && RecipeBuilder.spawnSpecials(species).isEmpty()) return emptyList()
        val pages = RecipeBuilder.buildSpawnPages(species, spawns)
        return pages.where.map(::whereHandle) + pages.ways.map(::toHandle) + listOfNotNull(pages.special?.let(::specialHandle))
    }

    private fun toHandle(d: SpawnRecipeData): RecipeHandle {
        var result: SpawnLayout.SpawnLayoutResult? = null
        fun res() = result ?: SpawnPageBuilder.build(d).also { result = it }
        return RecipeHandle(
            recipeIdPath = "spawn/${sanitizePath(d.speciesName)}/${sanitizePath(d.spawn.bucket)}/${d.spawnIndex}",
            inputSpecies = emptyList(),
            outputSpecies = listOf(d.speciesName),
            layoutFactory = { res().layout },
            _slots = {
                RecipeHandle.Slots(
                    pokemon = listOf(pokemonInput(d.speciesName)),
                    items = res().itemSlots,
                    categoryLinks = res().categoryLinks,
                )
            },
            // Raw ids, not the translated text: a loose proxy, but translating here for every handle
            // costs more than CategorySizer's candidate margin does.
            sizeHint = d.spawn.biomes.sumOf { it.length } + d.spawn.structures.sumOf { it.length } +
                d.spawn.dimensions.sumOf { it.length } + d.habitats.size * 24 +
                d.mergedFormVariants.sumOf { it.length },
        )
    }

    // The first page keeps the old index id so bookmarks still land on it.
    private fun whereHandle(d: SpawnWhereRecipeData) = RecipeHandle(
        recipeIdPath = "spawn/${sanitizePath(d.speciesName)}/index" + if (d.page > 0) "_${d.page + 1}" else "",
        inputSpecies = emptyList(),
        outputSpecies = listOf(d.speciesName),
        layoutFactory = { SpawnPageBuilder.buildWhere(d) },
        _slots = { RecipeHandle.Slots(pokemon = listOf(pokemonInput(d.speciesName))) },
        sizeHint = d.sections.sumOf { s -> s.rows.sumOf { 24 + it.place.name.length } },
    )

    private fun specialHandle(d: SpawnSpecialRecipeData): RecipeHandle {
        var result: SpawnLayout.SpawnLayoutResult? = null
        fun res() = result ?: SpawnPageBuilder.buildSpecial(d).also { result = it }
        return RecipeHandle(
            recipeIdPath = "spawn/${sanitizePath(d.speciesName)}/special",
            inputSpecies = emptyList(),
            outputSpecies = listOf(d.speciesName),
            layoutFactory = { res().layout },
            _slots = { RecipeHandle.Slots(pokemon = listOf(pokemonInput(d.speciesName)), items = res().itemSlots) },
            sizeHint = d.sources.sumOf { 40 + it.description.length + it.items.size * 20 },
        )
    }
}

// ----- Evolution -----

object EvolutionDex : DexCategory {
    override val id = "03_evolution"
    override val titleKey = "category.cobbledex-rei-emi-jei.evolution"
    override val icon: Item = Items.EXPERIENCE_BOTTLE
    override fun isEnabled(config: CobbleDexConfig) = config.showEvolutions

    override fun buildAllRecipes(): List<RecipeHandle> =
        RecipeBuilder.buildAllEvolutionRecipes().map(::toHandle)

    // The Pokemon Overview navigator only ever calls buildRecipesFor per
    // category (never buildUsagesFor) - so a species with no INCOMING
    // evolution (e.g. a base form like Eevee) showed no Evolution tab at all,
    // even though it has plenty of OUTGOING branches. Combine both directions
    // here so every member of a family (base or evolved) shows its full
    // evolution info - what it comes from AND what it can become.
    override fun buildRecipesFor(species: String): List<RecipeHandle> {
        val incoming = RecipeBuilder.buildEvolutionRecipesInto(species).filter { it.targetSpeciesName != null }
        val outgoing = RecipeBuilder.buildEvolutionPagesFor(species).filter { it.targetSpeciesName != null }
        val combined = incoming + outgoing
        if (combined.isEmpty()) {
            // Neither direction has real data - fall back to the plain
            // "no evolutions" placeholder instead of showing nothing.
            return RecipeBuilder.buildEvolutionPagesFor(species).map(::toHandle)
        }
        val total = combined.size
        return combined
            .mapIndexed { index, data -> data.copy(pageIndex = index + 1, pageTotal = total, totalOutcomes = total) }
            .map(::toHandle)
    }

    override fun buildUsagesFor(species: String): List<RecipeHandle> =
        RecipeBuilder.buildEvolutionPagesFor(species).map(::toHandle)

    override fun buildRecipesForItem(itemId: String): List<RecipeHandle> =
        RecipeBuilder.buildEvolutionRecipesForItem(itemId).map(::toHandle)

    private fun toHandle(d: EvolutionRecipeData): RecipeHandle {
        var evolutionResult: SpawnDisplayHelper.EvolutionLayoutResult? = null
        return RecipeHandle(
            recipeIdPath = "evolution/${sanitizePath(d.sourceSpeciesName)}_${d.pageIndex}",
            inputSpecies = listOf(d.sourceSpeciesName),
            outputSpecies = listOfNotNull(d.targetSpeciesName),
            layoutFactory = {
                val r = evolutionResult ?: EvolutionPageBuilder.build(d)
                evolutionResult = r
                r.layout
            },
            _slots = {
                val r = evolutionResult ?: EvolutionPageBuilder.build(d).also { evolutionResult = it }
                RecipeHandle.Slots(
                    pokemon = r.pokemonSlots,
                    items = r.itemSlots,
                    catalogInputIds = d.methods.flatMap { method -> method.itemRequirements.map(EvolutionItemInfo::itemId) }.distinct(),
                )
            },
            // requirementText is already-resolved display text (no tr() needed here), so its length
            // is a direct proxy for the "very long evolution requirement list" width risk the
            // CategorySizer.computeBounds comment warns about - not just a raw method/item count.
            sizeHint = d.methods.sumOf { it.requirementText.length + it.itemRequirements.size * 8 },
        )
    }
}

// ----- Obtainment -----

object ObtainmentDex : DexCategory {
    override val id = "04_obtainment"
    override val titleKey = "category.cobbledex-rei-emi-jei.obtainment"
    override val icon: Item = Items.NETHER_STAR
    override val supportsRecipeTree = true
    override fun isEnabled(config: CobbleDexConfig) = config.showObtainment

    override fun buildAllRecipes() =
        RecipeBuilder.buildAllUnifiedObtainmentRecipes().map(::toUnifiedHandle)

    override fun buildRecipesFor(species: String): List<RecipeHandle> =
        RecipeBuilder.buildUnifiedObtainmentFor(species).map(::toUnifiedHandle)

    override fun buildRecipesForItem(itemId: String): List<RecipeHandle> =
        RecipeBuilder.buildUnifiedObtainmentForItem(itemId).map(::toUnifiedHandle)

    private fun toUnifiedHandle(d: UnifiedObtainmentRecipeData) = RecipeHandle(
        recipeIdPath = "obtainment/${sanitizePath(d.speciesName)}_${d.pageIndex}",
        inputSpecies = emptyList(),
        outputSpecies = listOf(d.speciesName),
        layoutFactory = { ObtainmentPageBuilder.buildUnified(d) },
        _slots = {
            RecipeHandle.Slots(
                pokemon = listOf(pokemonOutput(d.speciesName, 8, 3)),
                catalogInputIds = d.routes.flatMap { it.itemIds }.distinct(),
            )
        },
        // obtainment.description/notes are already-resolved display text (no tr() needed here), so
        // their length is a direct proxy for how much a route actually renders, not just a route/item
        // count.
        sizeHint = d.routes.sumOf {
            it.obtainment.description.length + it.obtainment.notes.sumOf { n -> n.length } + it.itemIds.size * 8
        },
    )
}

// ----- Drops -----

object DropDex : DexCategory {
    override val id = "05_drops"
    override val titleKey = "category.cobbledex-rei-emi-jei.drops"
    override val icon: Item = Items.DIAMOND
    override val supportsRecipeTree = true
    override fun isEnabled(config: CobbleDexConfig) = config.showDrops

    override fun buildAllRecipes() =
        RecipeBuilder.buildAllDropRecipes().map(::toHandle) +
            RecipeBuilder.buildAllItemDropperRecipes().map(::toItemDroppersHandle)

    override fun buildRecipesFor(species: String) =
        RecipeBuilder.buildDropsFor(species).map(::toHandle)

    override fun buildRecipesForItem(itemId: String) =
        RecipeBuilder.buildItemDroppersForItem(itemId).map(::toItemDroppersHandle)

    private fun toItemDroppersHandle(d: ItemDroppersRecipeData): RecipeHandle {
        var result: SpawnDisplayHelper.ItemDroppersLayoutResult? = null
        fun res() = result ?: DropPageBuilder.buildItemDroppers(d).also { result = it }
        return RecipeHandle(
            recipeIdPath = "drops/droppers_${sanitizePath(d.itemId.replace(':', '_').replace('/', '_'))}_${d.pageIndex}",
            inputSpecies = emptyList(),
            outputSpecies = emptyList(),
            layoutFactory = { res().layout },
            _width = { SpawnDisplayHelper.itemDroppersPanelSize(d).width },
            _height = { SpawnDisplayHelper.itemDroppersPanelSize(d).height },
            _slots = {
                RecipeHandle.Slots(
                    pokemon = res().pokemonSlots,
                    // Item as OUTPUT (header icon + "recipes for") and catalog INPUT ("uses of"), so
                    // every viewer resolves an item lookup to this grid - and nothing else.
                    items = listOf(ItemSlotDef(d.itemId, PanelLayout.PADDING, 4, SlotRole.OUTPUT)),
                    catalogInputIds = listOf(d.itemId),
                )
            },
        )
    }

    private fun toHandle(d: DropRecipeData) = RecipeHandle(
        recipeIdPath = "drops/${sanitizePath(d.speciesName)}_${d.pageIndex}",
        inputSpecies = listOf(d.speciesName),
        outputSpecies = emptyList(),
        layoutFactory = { DropPageBuilder.build(d) },
        _slots = {
            RecipeHandle.Slots(
                pokemon = listOf(pokemonInput(d.speciesName)),
                // DISPLAY: the drop icons are shown & hoverable, but an item lookup should land on
                // the dropper grid, not on every species that happens to drop the item.
                items = d.drops.mapIndexed { i, drop ->
                    ItemSlotDef(drop.itemId, 8, 34 + i * 20, SlotRole.DISPLAY)
                },
            )
        },
    )
}

// ----- Stats -----

object StatsDex : DexCategory {
    override val id = "06_stats"
    override val titleKey = "category.cobbledex-rei-emi-jei.stats"
    override val icon: Item = Items.BOOK
    override val supportsRecipeTree = true
    override fun isEnabled(config: CobbleDexConfig) = config.showStats

    override fun buildAllRecipes() =
        RecipeBuilder.buildAllStatsRecipes().map(::toHandle)

    override fun buildRecipesFor(species: String): List<RecipeHandle> {
        val r = RecipeBuilder.buildStatsFor(species) ?: return emptyList()
        return listOf(toHandle(r))
    }

    private fun toHandle(d: StatsRecipeData) = RecipeHandle(
        recipeIdPath = "stats/${sanitizePath(d.speciesName)}",
        inputSpecies = listOf(d.speciesName),
        outputSpecies = emptyList(),
        layoutFactory = { PokemonInfoPageBuilder.buildStats(d) },
        _slots = { RecipeHandle.Slots(pokemon = listOf(pokemonInput(d.speciesName))) },
    )
}

// ----- Moves -----

object MovesDex : DexCategory {
    override val id = "07_moves"
    override val titleKey = "category.cobbledex-rei-emi-jei.moves"
    override val icon: Item = Items.PAPER
    override val supportsRecipeTree = true
    override fun isEnabled(config: CobbleDexConfig) = config.showMoves

    override fun buildAllRecipes() =
        RecipeBuilder.buildAllMovesRecipes().map(::toHandle) +
            RecipeBuilder.buildAllMoveLearnerRecipes().map(::toMoveLearnersHandle)

    override fun buildRecipesFor(species: String) =
        RecipeBuilder.buildMovesFor(species).map(::toHandle)

    override fun buildRecipesForItem(itemId: String): List<RecipeHandle> {
        if (!TmItemUtils.isTmItem(itemId)) return emptyList()
        return RecipeBuilder.buildMoveLearnersForItem(itemId).map(::toMoveLearnersHandle)
    }

    override fun buildRecipesForMove(moveName: String): List<RecipeHandle> =
        RecipeBuilder.buildMoveLearnersForMove(moveName).map(::toMoveLearnersHandle)

    private fun toHandle(d: MovesRecipeData): RecipeHandle {
        var result: SpawnDisplayHelper.MovesLayoutResult? = null
        fun res() = result ?: MovePageBuilder.buildMoves(d).also { result = it }
        return RecipeHandle(
            recipeIdPath = "moves/${sanitizePath(d.speciesName)}_${d.pageIndex}",
            inputSpecies = listOf(d.speciesName),
            outputSpecies = emptyList(),
            layoutFactory = { res().layout },
            _width = { SpawnDisplayHelper.movesPanelSize(d).width },
            _height = { SpawnDisplayHelper.movesPanelSize(d).height },
            // Pokemon slot is fixed/known upfront - doesn't need the real layout, so _slots no
            // longer touches res() at all. moveLinks (the only thing that DID need it) is now its
            // own separately-lazy RecipeHandle property, resolved only when a viewer actually clicks
            // a move name - not by ViewerParityGuard's item-lookup validation pass, which used to
            // force this same build via handle.slots on every one of ~1400 species, every load.
            _slots = { RecipeHandle.Slots(pokemon = listOf(pokemonInput(d.speciesName))) },
            _moveLinks = { res().moveLinks },
        )
    }

    private fun toMoveLearnersHandle(d: MoveLearnersRecipeData): RecipeHandle {
        var result: SpawnDisplayHelper.MoveLearnersLayoutResult? = null
        fun res() = result ?: MovePageBuilder.buildMoveLearners(d).also { result = it }
        return RecipeHandle(
            recipeIdPath = "moves/move_learners_${sanitizePath(d.moveName)}_${d.pageIndex}",
            inputSpecies = emptyList(),
            outputSpecies = emptyList(),
            layoutFactory = { res().layout },
            _width = { SpawnDisplayHelper.moveLearnersPanelSize(d).width },
            _height = { SpawnDisplayHelper.moveLearnersPanelSize(d).height },
            _slots = {
                RecipeHandle.Slots(
                    pokemon = res().pokemonSlots,
                    catalogInputIds = TmItemUtils.tmItemIds(d.moveName),
                    moveKey = d.moveName,
                    tmDiscMoveInput = d.moveName,
                )
            },
        )
    }
}

// ----- Native TM Recipes -----

object TmRecipeDex : DexCategory {
    override val id = "08_tm_recipes"
    override val titleKey = "category.cobbledex-rei-emi-jei.tm_recipes"
    override val icon: Item = Items.MUSIC_DISC_CAT
    override val supportsRecipeTree = true
    override fun isEnabled(config: CobbleDexConfig) = config.showTmRecipes

    override fun buildAllRecipes() = RecipeBuilder.buildAllTmRecipes().map(::toHandle)

    // TM recipes are not per-species; the "which TMs can this Pokémon learn" question is answered by
    // the TM column on the Moves page.
    override fun buildRecipesFor(species: String) = emptyList<RecipeHandle>()

    override fun buildRecipesForItem(itemId: String) =
        RecipeBuilder.buildTmRecipesForItem(itemId).map(::toHandle)

    override fun buildRecipesForMove(moveName: String) =
        RecipeBuilder.buildTmRecipesForMove(moveName).map(::toHandle)

    private fun toHandle(d: TmRecipeData): RecipeHandle {
        var result: SpawnDisplayHelper.TmLayoutResult? = null
        fun res() = result ?: MechanicPageBuilder.buildTmRecipe(d).also { result = it }
        return RecipeHandle(
            recipeIdPath = "tm_recipes/${sanitizePath(d.tm.moveName)}",
            inputSpecies = emptyList(),
            outputSpecies = emptyList(),
            layoutFactory = { res().layout },
            _slots = {
                RecipeHandle.Slots(
                    items = res().itemSlots,
                    moveLinks = res().moveLinks,
                    tmDiscMove = d.tm.moveName,
                    catalogInputIds = (listOf(TmItemUtils.NATIVE_TM_ID, TmItemUtils.BLANK_TM_ID) +
                        d.tm.elementalType?.let { listOf("cobblemon:${it}_gem") }.orEmpty() +
                        d.tm.ingredients.flatMap { it.itemIds }).distinct(),
                )
            },
        )
    }
}

// ----- Pokédex Info -----

object PokedexInfoDex : DexCategory {
    override val id = "09_pokedex_info"
    override val titleKey = "category.cobbledex-rei-emi-jei.pokedex_info"
    override val icon: Item = Items.WRITABLE_BOOK
    override val supportsRecipeTree = true
    override fun isEnabled(config: CobbleDexConfig) = config.showPokedexInfo

    override fun buildAllRecipes() =
        RecipeBuilder.buildAllPokedexInfoRecipes().map(::toHandle)

    override fun buildRecipesFor(species: String): List<RecipeHandle> {
        val r = RecipeBuilder.buildPokedexInfoFor(species) ?: return emptyList()
        return listOf(toHandle(r))
    }

    private fun toHandle(d: PokedexInfoRecipeData) = RecipeHandle(
        recipeIdPath = "pokedex_info/${sanitizePath(d.speciesName)}",
        inputSpecies = listOf(d.speciesName),
        outputSpecies = emptyList(),
        layoutFactory = { PokemonInfoPageBuilder.buildPokedex(d) },
        _slots = { RecipeHandle.Slots(pokemon = listOf(pokemonInput(d.speciesName))) },
    )
}

// ----- Pokemon Description -----

object PokemonDescriptionDex : DexCategory {
    override val id = "10_pokemon_description"
    override val titleKey = "category.cobbledex-rei-emi-jei.pokemon_description"
    override val icon: Item = Items.BOOK
    override val supportsRecipeTree = true
    override fun isEnabled(config: CobbleDexConfig) = config.showPokemonDescription

    override fun buildAllRecipes() =
        RecipeBuilder.buildAllDescriptionRecipes().map(::toHandle)

    override fun buildRecipesFor(species: String): List<RecipeHandle> {
        val r = RecipeBuilder.buildDescriptionFor(species) ?: return emptyList()
        return listOf(toHandle(r))
    }

    private fun toHandle(d: PokemonDescriptionRecipeData) = RecipeHandle(
        recipeIdPath = "pokemon_description/${sanitizePath(d.speciesName)}",
        inputSpecies = listOf(d.speciesName),
        outputSpecies = emptyList(),
        layoutFactory = { PokemonInfoPageBuilder.buildDescription(d) },
        _slots = { RecipeHandle.Slots(pokemon = listOf(pokemonInput(d.speciesName))) },
    )
}

// ----- Fossils -----

object FossilDex : DexCategory {
    override val id = "11_fossils"
    override val titleKey = "category.cobbledex-rei-emi-jei.fossils"
    override val icon: Item = Items.BONE
    override val supportsRecipeTree = true
    override fun isEnabled(config: CobbleDexConfig) = config.showFossils

    override fun buildAllRecipes() =
        RecipeBuilder.buildAllFossilRecipes().map(::toHandle)

    override fun buildRecipesFor(species: String) =
        RecipeBuilder.buildFossilsFor(species).map(::toHandle)

    override fun buildRecipesForItem(itemId: String) =
        RecipeBuilder.buildFossilRecipesForItem(itemId).map(::toHandle)

    private fun toHandle(d: FossilRecipeData) = RecipeHandle(
        recipeIdPath = "fossils/${sanitizePath(d.speciesName)}",
        inputSpecies = emptyList(),
        outputSpecies = listOf(d.speciesName),
        layoutFactory = { MechanicPageBuilder.buildFossil(d) },
        _slots = {
            RecipeHandle.Slots(
                pokemon = listOf(pokemonOutput(d.speciesName)),
                items = d.fossilItems.mapIndexed { i, itemId ->
                    ItemSlotDef(itemId, 8, 38 + i * 20, SlotRole.INPUT)
                },
            )
        },
    )
}

// ----- Type Chart -----

object TypeChartDex : DexCategory {
    override val id = "12_type_chart"
    override val titleKey = "category.cobbledex-rei-emi-jei.type_chart"
    override val icon: Item = Items.SHIELD
    override val supportsRecipeTree = true
    override fun isEnabled(config: CobbleDexConfig) = config.showTypeChart

    override fun buildAllRecipes() =
        RecipeBuilder.buildAllTypeChartRecipes().map(::toHandle)

    override fun buildRecipesFor(species: String): List<RecipeHandle> {
        val r = RecipeBuilder.buildTypeChartFor(species) ?: return emptyList()
        return listOf(toHandle(r))
    }

    private fun toHandle(d: TypeChartRecipeData) = RecipeHandle(
        recipeIdPath = "type_chart/${sanitizePath(d.speciesName)}",
        inputSpecies = listOf(d.speciesName),
        outputSpecies = emptyList(),
        layoutFactory = { PokemonInfoPageBuilder.buildTypeChart(d) },
        _slots = { RecipeHandle.Slots(pokemon = listOf(pokemonInput(d.speciesName))) },
    )
}

// ----- Natures -----

object NatureDex : DexCategory {
    override val id = "13_natures"
    override val titleKey = "category.cobbledex-rei-emi-jei.natures"
    override val icon: Item = Items.WRITABLE_BOOK
    override val allowsGlobalHandles = true
    override fun isEnabled(config: CobbleDexConfig) = config.showNatures

    override fun buildAllRecipes() =
        RecipeBuilder.buildNatureRecipes().map(::toHandle)

    override fun buildRecipesFor(species: String) = emptyList<RecipeHandle>()

    private fun toHandle(d: NatureRecipeData) = RecipeHandle(
        recipeIdPath = "natures/table_${d.pageIndex}",
        inputSpecies = emptyList(),
        outputSpecies = emptyList(),
        layoutFactory = { MechanicPageBuilder.buildNature(d) },
    )
}

// ----- Herds -----

/** The Pokémon Pasture reads as "a group of Pokémon"; fall back to a lead if the item id ever moves. */
private val HERD_ICON: Item by lazy {
    BuiltInRegistries.ITEM.getOptional(ResourceLocation.parse("cobblemon:pasture")).orElse(Items.LEAD)
}

object HerdsDex : DexCategory {
    override val id = "18_herds"
    override val titleKey = "category.cobbledex-rei-emi-jei.herds"
    override val icon: Item get() = HERD_ICON
    override val supportsRecipeTree = false
    override fun isEnabled(config: CobbleDexConfig) = config.showHerds

    override fun buildAllRecipes() = RecipeBuilder.buildAllHerdRecipes().map(::toHandle)

    override fun buildRecipesFor(species: String) =
        RecipeBuilder.buildHerdsFor(species).map(::toHandle)

    override fun buildUsagesFor(species: String) = buildRecipesFor(species)

    private fun toHandle(d: HerdRecipeData): RecipeHandle {
        var result: SpawnDisplayHelper.HerdLayoutResult? = null
        fun res() = result ?: MechanicPageBuilder.buildHerd(d).also { result = it }
        val memberSpecies = d.herd.members.map { it.species }.distinct()
        return RecipeHandle(
            recipeIdPath = "herds/${sanitizePath(d.herd.id)}" + (d.fromSpecies?.let { "/from-${sanitizePath(it)}" } ?: ""),
            inputSpecies = memberSpecies,
            outputSpecies = emptyList(),
            layoutFactory = { res().layout },
            _slots = { RecipeHandle.Slots(pokemon = res().pokemonSlots) },
        )
    }
}

// ----- Marks -----

object MarksDex : DexCategory {
    override val id = "14_marks"
    override val titleKey = "category.cobbledex-rei-emi-jei.marks"
    override val icon: Item = Items.NAME_TAG
    override val allowsGlobalHandles = true
    override fun isEnabled(config: CobbleDexConfig) = config.showMarks

    override fun buildAllRecipes() = RecipeBuilder.buildMarkRecipes().map(::toHandle)

    override fun buildRecipesFor(species: String) = emptyList<RecipeHandle>()

    private fun toHandle(d: MarkRecipeData) = RecipeHandle(
        recipeIdPath = "marks/page_${d.pageIndex}",
        inputSpecies = emptyList(),
        outputSpecies = emptyList(),
        layoutFactory = { MechanicPageBuilder.buildMark(d) },
    )
}

// ----- Cobbleworkers Jobs -----

object JobsDex : DexCategory {
    override val id = "15_jobs"
    override val titleKey = "category.cobbledex-rei-emi-jei.jobs"
    override val icon: Item = Items.IRON_PICKAXE
    override val supportsRecipeTree = true
    override fun isEnabled(config: CobbleDexConfig) = config.showJobs

    override fun buildAllRecipes(): List<RecipeHandle> {
        if (!SpawnDataIndex.hasJobRules()) return emptyList()
        return RecipeBuilder.buildAllJobsRecipes().map(::toHandle)
    }

    override fun buildRecipesFor(species: String): List<RecipeHandle> {
        if (!SpawnDataIndex.hasJobRules()) return emptyList()
        return RecipeBuilder.buildJobsFor(species).map(::toHandle)
    }

    private fun toHandle(d: JobRecipeData) = RecipeHandle(
        recipeIdPath = "jobs/${sanitizePath(d.speciesName)}/${sanitizePath(d.match.rule.id)}",
        inputSpecies = listOf(d.speciesName),
        outputSpecies = emptyList(),
        layoutFactory = { MechanicPageBuilder.buildJob(d.speciesName, d.match) },
        _slots = { RecipeHandle.Slots(pokemon = listOf(pokemonInput(d.speciesName))) },
    )
}

// ----- Alternate Forms -----

object FormsDex : DexCategory {
    override val id = "16_forms"
    override val titleKey = "category.cobbledex-rei-emi-jei.forms"
    override val icon: Item = Items.AMETHYST_SHARD
    override val supportsRecipeTree = true
    override fun isEnabled(config: CobbleDexConfig) = config.showAlternateForms

    override fun buildAllRecipes(): List<RecipeHandle> {
        return RecipeBuilder.buildAllFormRecipes().map(::toHandle)
    }

    override fun buildRecipesFor(species: String): List<RecipeHandle> {
        // If species is itself a form, show its base species' form list for sibling navigation
        val info = SpawnDataIndex.getSpeciesInfo(species)
        val lookupKey = info?.baseSpeciesName ?: species
        return RecipeBuilder.buildFormsFor(lookupKey).map(::toHandle)
    }

    private fun toHandle(d: FormRecipeData): RecipeHandle {
        var formResult: SpawnDisplayHelper.FormLayoutResult? = null
        return RecipeHandle(
            recipeIdPath = "forms/${sanitizePath(d.baseSpeciesName)}_${d.pageIndex}",
            inputSpecies = d.lookupSpecies(),
            outputSpecies = emptyList(),
            layoutFactory = {
                val r = formResult ?: PokemonInfoPageBuilder.buildForms(d)
                formResult = r
                r.layout
            },
            _slots = {
                val r = formResult ?: PokemonInfoPageBuilder.buildForms(d).also { formResult = it }
                RecipeHandle.Slots(pokemon = r.pokemonSlots)
            },
        )
    }
}

// ----- Riding Data -----

object RidingDex : DexCategory {
    override val id = "17_riding"
    override val titleKey = "category.cobbledex-rei-emi-jei.riding"
    override val icon: Item = Items.SADDLE
    override val supportsRecipeTree = true
    override fun isEnabled(config: CobbleDexConfig) = config.showRiding

    override fun buildAllRecipes() =
        RecipeBuilder.buildAllRidingRecipes().map(::toHandle)

    override fun buildRecipesFor(species: String): List<RecipeHandle> {
        return RecipeBuilder.buildRidingFor(species).map(::toHandle)
    }

    private fun toHandle(d: RidingRecipeData) = RecipeHandle(
        recipeIdPath = "riding/${sanitizePath(d.speciesName)}/${d.mount.mountType.lowercase()}",
        inputSpecies = listOf(d.speciesName),
        outputSpecies = emptyList(),
        layoutFactory = { PokemonInfoPageBuilder.buildRiding(d) },
        _slots = { RecipeHandle.Slots(pokemon = listOf(pokemonInput(d.speciesName))) },
    )
}
