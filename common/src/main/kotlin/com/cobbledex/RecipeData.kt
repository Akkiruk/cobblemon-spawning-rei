package com.cobbledex

data class SpawnRecipeData(
    val speciesName: String,
    val spawn: SpawnInfo,
    val mergedFormVariants: List<String> = emptyList(),
    val habitats: List<HabitatContext> = emptyList(),
    /** Position of this spawn among all of the species' spawns, and the total. */
    val spawnIndex: Int = 1,
    val spawnTotal: Int = 1,
)

/** One page of "where to find it": places grouped by region. Long lists run over several pages. */
data class SpawnWhereRecipeData(
    val speciesName: String,
    val sections: List<SpawnPlaces.Section>,
    val page: Int = 0,
    val pageCount: Int = 1,
    /** Friendly name of the biome with the best odds overall; first page only. */
    val bestBiome: String? = null,
    val specials: List<ObtainmentInfo> = emptyList(),
    /** The rarity every place shares, said once at the top instead of on each row. */
    val sharedBucket: String? = null,
)

/** Gifts, trades, events and one-off encounters from `special_obtainment` entries that have a kind. */
data class SpawnSpecialRecipeData(
    val speciesName: String,
    val sources: List<ObtainmentInfo>,
    val way: Int,
    val wayTotal: Int,
)

data class PokemonOverviewRecipeData(
    val projection: PokemonPageProjection,
) {
    val speciesName: String get() = projection.speciesName
}

data class EvolutionMethodRecipeData(
    val requirementText: String,
    val itemRequirements: List<EvolutionItemInfo> = emptyList(),
)

data class EvolutionRecipeData(
    val sourceSpeciesName: String,
    val sourceAspects: Set<String> = emptySet(),
    val targetSpeciesName: String? = null,
    val targetAspects: Set<String> = emptySet(),
    val methods: List<EvolutionMethodRecipeData> = emptyList(),
    val pageIndex: Int = 1,
    val pageTotal: Int = 1,
    val totalOutcomes: Int = if (targetSpeciesName == null) 0 else 1,
) {
    val isTerminal: Boolean get() = targetSpeciesName == null
}

data class UnifiedObtainmentRecipeData(
    val speciesName: String,
    val routes: List<ObtainmentRoute>,
    val pageIndex: Int = 1,
    val pageTotal: Int = 1,
    val totalRoutes: Int = routes.size,
)

data class TypeChartRecipeData(
    val speciesName: String,
    val primaryType: String,
    val secondaryType: String?,
    val weaknesses: Map<String, Float>,
    val resistances: Map<String, Float>,
    val immunities: List<String>
)

data class NatureRecipeData(
    val natures: List<NatureInfo>,
    val pageIndex: Int = 0,
    val pageTotal: Int = 1
)

data class TmRecipeData(
    val tm: TmInfo,
    /** Number of species that can learn this move (any method), for a summary line. */
    val learnerCount: Int,
)

data class MarkRecipeData(
    val marks: List<MarkInfo>,
    val pageIndex: Int = 0,
    val pageTotal: Int = 1,
)

data class HerdRecipeData(
    val herd: HerdInfo,
    /** The species the viewer navigated from, marked with a ◄ on the roster; null when browsing. */
    val fromSpecies: String? = null,
)
