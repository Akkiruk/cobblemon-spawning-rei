package com.cobbledex.rei

import com.cobbledex.CobbleDexMod
import com.cobbledex.DebugLog
import com.cobbledex.DexCategory
import com.cobbledex.PanelLayout
import com.cobbledex.PanelPage
import com.cobbledex.ViewerBudget
import com.cobbledex.Paged
import com.cobbledex.PokemonItemCache
import com.cobbledex.RecipeBuildCache
import com.cobbledex.RecipeHandle
import com.cobbledex.SlotRole
import com.cobbledex.SpawnDataIndex
import com.cobbledex.SpawnDisplayHelper
import com.cobbledex.ViewerParityGuard
import com.cobbledex.config.CobbleDexConfig
import com.cobbledex.contentFor
import com.cobbledex.paged
import com.cobbledex.rei.entry.MoveEntry
import com.cobbledex.rei.entry.MoveEntryDefinition
import com.cobbledex.rei.entry.MoveEntryType
import com.cobbledex.rei.entry.PokemonEntry
import com.cobbledex.rei.entry.PokemonEntryDefinition
import com.cobbledex.rei.entry.PokemonEntryType
import me.shedaniel.math.Rectangle
import me.shedaniel.rei.api.client.plugins.REIClientPlugin
import me.shedaniel.rei.api.client.gui.Renderer
import me.shedaniel.rei.api.client.gui.widgets.Widget
import me.shedaniel.rei.api.client.gui.widgets.Widgets
import me.shedaniel.rei.api.client.registry.category.CategoryRegistry
import me.shedaniel.rei.api.client.registry.display.DisplayRegistry
import me.shedaniel.rei.api.client.registry.display.DynamicDisplayGenerator
import me.shedaniel.rei.api.client.registry.entry.EntryRegistry
import me.shedaniel.rei.api.client.view.ViewSearchBuilder
import me.shedaniel.rei.api.common.category.CategoryIdentifier
import me.shedaniel.rei.api.common.display.Display
import me.shedaniel.rei.api.common.entry.EntryIngredient
import me.shedaniel.rei.api.common.entry.EntryStack
import me.shedaniel.rei.api.common.entry.type.EntryTypeRegistry
import me.shedaniel.rei.api.common.util.EntryStacks
import me.shedaniel.rei.api.client.registry.display.DisplayCategory
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceLocation
import java.util.Optional

/**
 * Wraps [RecipeHandle]/[DexCategory] for REI. Shared behavior - pagination ([RecipeHandle.paginate],
 * [RecipeHandle.contentFor]), the clickable move/category-jump links, and per-slot ingredient
 * resolution - belongs on [RecipeHandle]/[PanelLayout] and gets reused by [com.cobbledex.jei] and
 * [com.cobbledex.emi] too. If REI needs something the other two viewers would also need, extend the
 * shared layer rather than adding a REI-only copy here.
 */
open class CobbleDexREIPlugin : REIClientPlugin {

    companion object {
        private val categoryIds = mutableMapOf<String, CategoryIdentifier<GenericDisplay>>()

        fun categoryId(def: DexCategory): CategoryIdentifier<GenericDisplay> =
            categoryIds.getOrPut(def.id) { CategoryIdentifier.of(CobbleDexMod.MOD_ID, def.id) }
    }

    private val emiActive: Boolean by lazy {
        try {
            Class.forName("dev.emi.emi.api.EmiPlugin")
            DebugLog.info("EMI detected - skipping REI plugin (native EMI plugin handles registration)")
            true
        } catch (_: ClassNotFoundException) { false }
    }

    // not in REI's api
    private val wantedReloads by lazy {
        runCatching { Class.forName("me.shedaniel.rei.impl.common.plugins.ReloadManagerImpl").getMethod("countUninterruptedRunningReloadTasks") }.getOrNull()
    }

    // REI reloads twice when you join and freezes the game till the first one gives up, 5 s at most. So this
    // doesn't sit in the load itself, and leaves when its reload has been called off
    private fun loaded(): Boolean {
        val loading = SpawnDataIndex.loading() ?: return true
        while (!loading.isDone) {
            if (wantedReloads?.invoke(null) == 0) return false
            Thread.sleep(20)
        }
        return true
    }

    override fun registerEntryTypes(registry: EntryTypeRegistry) {
        if (emiActive) return
        try {
            registry.register(PokemonEntryType.POKEMON.id, PokemonEntryDefinition())
            registry.register(MoveEntryType.MOVE.id, MoveEntryDefinition())
            DebugLog.info("Pokémon + move entry types registered")
        } catch (e: Exception) {
            DebugLog.warn("registerEntryTypes failed: ${e.message}")
        }
    }

    private fun ensureEntryTypeAvailable() {
        try { PokemonEntryType.POKEMON.definition } catch (_: Exception) {
            try {
                EntryTypeRegistry.getInstance().register(PokemonEntryType.POKEMON.id, PokemonEntryDefinition())
            } catch (e: Exception) {
                DebugLog.warnOnce("rei-entry-type-pokemon") { "Failed to register PokemonEntryType: ${e.message}" }
            }
        }
        try { MoveEntryType.MOVE.definition } catch (_: Exception) {
            try {
                EntryTypeRegistry.getInstance().register(MoveEntryType.MOVE.id, MoveEntryDefinition())
            } catch (e: Exception) {
                DebugLog.warnOnce("rei-entry-type-move") { "Failed to register MoveEntryType: ${e.message}" }
            }
        }
    }

    override fun registerCategories(registry: CategoryRegistry) {
        if (emiActive) return
        ensureEntryTypeAvailable()
        val config = CobbleDexConfig.get()
        val registered = mutableListOf<String>()
        for (def in DexCategory.ALL) {
            if (!def.isEnabled(config)) continue
            registry.add(GenericCategory(def))
            registered.add(def.id)
        }
        DebugLog.info("REI categories registered (${registered.joinToString(" + ")})")
    }

    override fun registerDisplays(registry: DisplayRegistry) {
        if (emiActive) return
        ensureEntryTypeAvailable()
        if (!loaded()) return
        val config = CobbleDexConfig.get()

        for (def in DexCategory.ALL) {
            if (!def.isEnabled(config)) continue
            if (def is com.cobbledex.NatureDex) {
                val handles = RecipeBuildCache.getOrBuild(def)
                ViewerParityGuard.warn(def, handles, "REI")
                handles.paged(ViewerBudget.current()).forEach { registry.add(GenericDisplay(it, def)) }
            } else {
                registry.registerDisplayGenerator(categoryId(def), GenericDisplayGenerator(def))
            }
        }
        DebugLog.info("Registered dynamic display generators")
    }

    private class PokemonStackEntry(val stack: EntryStack<PokemonEntry>, val isForm: Boolean)

    /** Species/form filter chain shared by [registerEntries] and [registerCollapsibleEntries]. */
    private fun buildPokemonStacks(): Pair<List<PokemonStackEntry>, Int> {
        if (!loaded()) return emptyList<PokemonStackEntry>() to 0
        val config = CobbleDexConfig.get()
        val queries = SpawnDataIndex.currentQueries()

        val stacks = mutableListOf<PokemonStackEntry>()
        var hiddenNoModel = 0
        for (species in SpawnDataIndex.allSpeciesNames) {
            val info = queries.getSpeciesInfo(species) ?: continue
            if (info.isForm && !config.registerFormEntries) continue
            if (!queries.shouldSurfaceSpecies(species)) continue
            if (!PokemonItemCache.canRender(species)) {
                DebugLog.trackMissingModel(species)
                hiddenNoModel++
                continue
            }
            stacks.add(PokemonStackEntry(EntryStack.of(PokemonEntryType.POKEMON, PokemonEntry(species)), info.isForm))
        }
        return stacks to hiddenNoModel
    }

    override fun registerEntries(registry: EntryRegistry) {
        if (emiActive) return
        ensureEntryTypeAvailable()

        var registered = 0
        var formCount = 0
        val (stacks, hiddenNoModel) = buildPokemonStacks()
        // Read after building: on NeoForge the index is first built from inside this very reload, so a count taken
        // before would be 0 for entries that were registered with full data. If the build produced nothing while
        // the index has species by now, REI registered too early and the count stays 0 so it is asked again.
        val indexSize = com.cobbledex.SpawnDataIndex.speciesInfo.size
        com.cobbledex.RecipeViewerReloader.reiRegisteredSpeciesCount = if (stacks.isEmpty() && indexSize > 0) 0 else indexSize
        var hidden = hiddenNoModel
        for (entry in stacks) {
            try {
                registry.addEntry(entry.stack)
                if (entry.isForm) formCount++ else registered++
            } catch (e: Exception) {
                val species = entry.stack.value?.species
                DebugLog.once("entry-fail-$species") { "Entry registration failed for $species: ${e.message}" }
                hidden++
            }
        }
        DebugLog.info("Registered $registered Pokémon entries + $formCount forms ($hidden hidden - no model)")

        val tmDiscs = com.cobbledex.TmDiscStacks.all()
        for (entry in tmDiscs) {
            try {
                registry.addEntry(EntryStacks.of(entry.stack))
            } catch (e: Exception) {
                DebugLog.once("tm-entry-fail-${entry.moveName}") { "TM entry registration failed for ${entry.moveName}: ${e.message}" }
            }
        }
        if (tmDiscs.isNotEmpty()) DebugLog.info("Registered ${tmDiscs.size} native TM disc entries")

        DebugLog.printSummary()
    }

    override fun registerCollapsibleEntries(registry: me.shedaniel.rei.api.client.registry.entry.CollapsibleEntryRegistry) {
        if (emiActive) return
        val tmStacks = com.cobbledex.TmDiscStacks.all().map { EntryStacks.of(it.stack) }
        if (tmStacks.isNotEmpty()) {
            try {
                registry.group(
                    ResourceLocation.fromNamespaceAndPath(CobbleDexMod.MOD_ID, "cobblemon_tms"),
                    Component.translatable("cobbledex-rei-emi-jei.collapsible.tms"),
                    tmStacks,
                )
                DebugLog.info("Registered 'Cobblemon TMs' collapsible group (${tmStacks.size})")
            } catch (e: Exception) {
                DebugLog.warn("Collapsible TM group registration failed: ${e.message}")
            }
        }

        if (CobbleDexConfig.get().collapsePokemonEntries) {
            val (pokemonStacks, _) = buildPokemonStacks()
            if (pokemonStacks.isNotEmpty()) {
                try {
                    registry.group(
                        ResourceLocation.fromNamespaceAndPath(CobbleDexMod.MOD_ID, "cobblemon_pokemon"),
                        Component.translatable("cobbledex-rei-emi-jei.collapsible.pokemon"),
                        pokemonStacks.map { it.stack },
                    )
                    DebugLog.info("Registered 'Cobblemon' Pokémon collapsible group (${pokemonStacks.size})")
                } catch (e: Exception) {
                    DebugLog.warn("Collapsible Pokémon group registration failed: ${e.message}")
                }
            }
        }
    }

    /**
     * REI sorts plugins ascending by priority and registers them in that order (see
     * [me.shedaniel.rei.api.common.plugins.REIPlugin.compareTo]), so a high priority defers this
     * plugin's registration until after other mods'. This only nudges where the collapsed "Cobblemon"
     * group lands in the default/registration-order item-panel sort - the exact position still depends
     * on the user's chosen REI sort mode, so treat this as best-effort, not a guarantee.
     */
    override fun getPriority(): Double = 1000.0

    // ----- Generic Display wrapping RecipeHandle -----

    class GenericDisplay(val paged: Paged, val def: DexCategory) : Display {

        val handle: RecipeHandle get() = paged.handle
        val page: PanelPage get() = paged.page

        private val cachedInputEntries: List<EntryIngredient> by lazy {
            val pokemon = handle.lookupInputSpecies().map {
                EntryIngredient.of(EntryStack.of(PokemonEntryType.POKEMON, PokemonEntry(it)))
            }
            val items = handle.lookupInputItemIds().mapNotNull { itemId ->
                val stack = SpawnDisplayHelper.resolveItemStack(itemId)
                if (!stack.isEmpty) EntryIngredient.of(EntryStacks.of(stack)) else null
            }
            // The move-learners recipe's real native TM disc, if any - "U" on a disc shows what it
            // teaches. Bare item ids above can't carry this: the native system's move lives in a
            // data component, not the id, so a generic resolveItemStack(id) would build a blank
            // disc indistinguishable from every other move's.
            val tmDisc = handle.slots.tmDiscMoveInput
                ?.let { com.cobbledex.TmDiscStacks.forMove(it) }
                ?.let { listOf(EntryIngredient.of(EntryStacks.of(it))) }
                ?: emptyList()
            pokemon + items + tmDisc
        }

        private val cachedOutputEntries: List<EntryIngredient> by lazy {
            val pokemonEntries = handle.lookupOutputSpecies().map {
                EntryIngredient.of(EntryStack.of(PokemonEntryType.POKEMON, PokemonEntry(it)))
            }
            val itemEntries = handle.lookupOutputItemIds().mapNotNull { itemId ->
                val stack = SpawnDisplayHelper.resolveItemStack(itemId)
                if (!stack.isEmpty) EntryIngredient.of(EntryStacks.of(stack)) else null
            }
            // The TM crafting recipe's real output disc, if any - "R" on a disc shows how to craft
            // it. Same reasoning as the input side above.
            val tmDisc = handle.slots.tmDiscMove
                ?.let { com.cobbledex.TmDiscStacks.forMove(it) }
                ?.let { listOf(EntryIngredient.of(EntryStacks.of(it))) }
                ?: emptyList()
            pokemonEntries + itemEntries + tmDisc
        }

        override fun getInputEntries(): List<EntryIngredient> = cachedInputEntries
        override fun getOutputEntries(): List<EntryIngredient> = cachedOutputEntries
        override fun getCategoryIdentifier(): CategoryIdentifier<*> = categoryId(def)

        override fun getDisplayLocation(): Optional<ResourceLocation> = Optional.of(
            ResourceLocation.fromNamespaceAndPath(CobbleDexMod.MOD_ID, paged.id)
        )
    }

    // ----- Generic Category wrapping DexCategory -----

    class GenericCategory(private val def: DexCategory) : DisplayCategory<GenericDisplay> {

        override fun getCategoryIdentifier(): CategoryIdentifier<out GenericDisplay> = categoryId(def)
        override fun getTitle(): Component = Component.translatable(def.titleKey)
        override fun getIcon(): Renderer = EntryStacks.of(def.icon)
        override fun getDisplayHeight(): Int = def.maxSize.height
        override fun getFixedDisplaysPerPage(): Int = 1
        override fun getDisplayWidth(display: GenericDisplay): Int = display.handle.width

        override fun setupDisplay(display: GenericDisplay, bounds: Rectangle): List<Widget> {
            val widgets = mutableListOf<Widget>()
            val handle = display.handle
            val page = display.page
            val content = handle.contentFor(page)
            val w = handle.width
            val h = page.height

            val yOff = (bounds.height - h).coerceAtLeast(0) / 2
            val px = bounds.x
            val py = bounds.y + yOff

            // The mod paints its own opaque surface instead of REI's recipe-base sprite, which is
            // light in REI's default theme and left the light panel text unreadable (issue #42).
            // Added before the slots so it sits behind the Pokémon icons, not over them.
            widgets.add(Widgets.createDrawableWidget { gfx, _, _, _ ->
                PanelLayout.renderSurface(gfx, px, py, w, h)
            })

            for (slot in content.pokemonSlots) {
                val entry = EntryStack.of(PokemonEntryType.POKEMON, PokemonEntry(slot.species, slot.aspects))
                // REI's slot-background sprite is 18x18; blitting it into a 20x20 box bleeds the
                // neighbouring texels (an arrow + an adjacent slot edge) and paints those "arrow"
                // artefacts between framed grid cells. Framed cells → 18x18 inside the 20px cell;
                // the borderless single-Pokémon slot on detail pages keeps its larger icon.
                val box = if (slot.disableBackground)
                    Rectangle(px + slot.x, py + slot.y, 20, 20)
                else
                    Rectangle(px + slot.x + 1, py + slot.y + 1, 18, 18)
                val s = Widgets.createSlot(box)
                    .entries(listOf(entry))
                if (slot.role == SlotRole.INPUT) s.markInput() else s.markOutput()
                if (slot.disableBackground) s.disableBackground()
                if (slot.disableHighlight) s.disableHighlight()
                widgets.add(s)
            }

            for (slot in content.itemSlots) {
                val stack = SpawnDisplayHelper.resolveItemStack(slot.itemId)
                if (!stack.isEmpty) {
                    val s = Widgets.createSlot(Rectangle(px + slot.x, py + slot.y, slot.size, slot.size))
                        .entries(listOf(EntryStacks.of(stack)))
                    when (slot.role) {
                        SlotRole.INPUT -> s.markInput()
                        SlotRole.OUTPUT -> s.markOutput()
                        SlotRole.DISPLAY -> {}
                    }
                    s.disableBackground()
                    widgets.add(s)
                }
            }

            widgets.add(Widgets.createDrawableWidget { gfx, _, _, _ ->
                gfx.pose().pushPose()
                gfx.pose().translate(px.toFloat(), py.toFloat(), 0f)
                handle.layout.renderRange(gfx, page.top, page.bottom, page.shift)
                gfx.pose().popPose()
            })

            // Move-name links: an invisible button over each name that opens the move's learner grid.
            for (link in content.moveLinks) {
                val move = link.moveName
                val button = MoveLinkButton(px + link.x, py + link.y, link.width, link.height) {
                    ViewSearchBuilder.builder()
                        .addRecipesFor(EntryStack.of(MoveEntryType.MOVE, MoveEntry(move)))
                        .open()
                }
                widgets.add(Widgets.wrapVanillaWidget(button))
            }

            // Category jump links (e.g. the spawn page's "Spawns in a herd" pointer -> Herds tab).
            for (link in content.categoryLinks) {
                val button = MoveLinkButton(px + link.x, py + link.y, link.width, link.height) {
                    val catId = CategoryIdentifier.of<GenericDisplay>(CobbleDexMod.MOD_ID, link.categoryId)
                    ViewSearchBuilder.builder()
                        .addRecipesFor(EntryStack.of(PokemonEntryType.POKEMON, PokemonEntry(link.species)))
                        .addUsagesFor(EntryStack.of(PokemonEntryType.POKEMON, PokemonEntry(link.species)))
                        .filterCategory(catId)
                        .open()
                }
                widgets.add(Widgets.wrapVanillaWidget(button))
            }

            for (zone in content.tooltipZones) {
                if (zone.lines.isNotEmpty()) {
                    widgets.add(Widgets.createTooltip(
                        Rectangle(px + zone.x, py + zone.y, zone.width, zone.height),
                        zone.lines,
                    ))
                }
            }

            return widgets
        }
    }

    // ----- Generic DynamicDisplayGenerator -----

    private inner class GenericDisplayGenerator(private val def: DexCategory) : DynamicDisplayGenerator<GenericDisplay> {

        @Volatile private var cachedVersion = -1L
        @Volatile private var cachedBudgetBucket = -1
        @Volatile private var cachedDisplays: List<GenericDisplay>? = null

        private fun forValue(handles: List<RecipeHandle>): Optional<List<GenericDisplay>> {
            if (handles.isEmpty()) return Optional.empty()
            ViewerParityGuard.warn(def, handles, "REI")
            return Optional.of(handles.paged(ViewerBudget.current()).map { GenericDisplay(it, def) })
        }

        override fun getRecipeFor(entry: EntryStack<*>): Optional<List<GenericDisplay>> {
            when (val value = entry.value ?: return Optional.empty()) {
                is PokemonEntry -> return forValue(def.buildRecipesFor(value.species))
                is MoveEntry -> return forValue(def.buildRecipesForMove(value.moveName))
                is net.minecraft.world.item.ItemStack -> return forValue(recipesForStack(value))
            }
            return Optional.empty()
        }

        override fun getUsageFor(entry: EntryStack<*>): Optional<List<GenericDisplay>> {
            when (val value = entry.value ?: return Optional.empty()) {
                is PokemonEntry -> return forValue(def.buildUsagesFor(value.species))
                is MoveEntry -> return forValue(def.buildRecipesForMove(value.moveName))
                is net.minecraft.world.item.ItemStack -> return forValue(recipesForStack(value))
            }
            return Optional.empty()
        }

        /**
         * A native TM disc carries its move in a data component, not the id, so a per-move disc entry
         * must resolve to that one TM's recipe. The blank disc (no component) still falls through to
         * `buildRecipesForItem`, which lists every TM.
         */
        private fun recipesForStack(stack: net.minecraft.world.item.ItemStack): List<RecipeHandle> {
            com.cobbledex.TmDiscStacks.moveOf(stack)?.let { move ->
                return def.buildRecipesForMove(move)
            }
            val itemId = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.item).toString()
            return def.buildRecipesForItem(itemId)
        }

        override fun generate(builder: ViewSearchBuilder): Optional<List<GenericDisplay>> {
            // Per-entry lookups are handled by getRecipeFor/getUsageFor.
            // generate() only handles "view all" browsing.
            if (builder.recipesFor.isNotEmpty() || builder.usagesFor.isNotEmpty()) {
                return Optional.empty()
            }

            if (!SpawnDataIndex.hasData()) return Optional.empty()
            val version = SpawnDataIndex.dataVersion
            val budget = ViewerBudget.current()
            val bucket = ViewerBudget.bucket(budget)
            cachedDisplays?.let { if (cachedVersion == version && cachedBudgetBucket == bucket) return Optional.of(it) }

            val handles = RecipeBuildCache.getOrBuild(def)
            ViewerParityGuard.warn(def, handles, "REI")
            val all = handles.paged(budget).map { GenericDisplay(it, def) }
            cachedDisplays = all
            cachedVersion = version
            cachedBudgetBucket = bucket
            return if (all.isEmpty()) Optional.empty() else Optional.of(all)
        }
    }

    /** Invisible click target laid over a move name; faint highlight on hover. */
    private class MoveLinkButton(
        x: Int, y: Int, w: Int, h: Int,
        private val onPress: () -> Unit,
    ) : net.minecraft.client.gui.components.AbstractWidget(x, y, w, h, Component.empty()) {

        override fun renderWidget(
            graphics: net.minecraft.client.gui.GuiGraphics,
            mouseX: Int, mouseY: Int, delta: Float,
        ) {
            if (isHovered) graphics.fill(x, y, x + width, y + height, com.cobbledex.DexColors.HOVER)
        }

        override fun onClick(mouseX: Double, mouseY: Double) = onPress()

        override fun updateWidgetNarration(output: net.minecraft.client.gui.narration.NarrationElementOutput) {}
    }
}
