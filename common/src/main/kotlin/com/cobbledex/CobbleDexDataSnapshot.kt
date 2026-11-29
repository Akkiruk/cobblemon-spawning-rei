package com.cobbledex


data class CobbleDexDataSnapshot(
    val loadState: SpawnDataIndex.LoadState = SpawnDataIndex.LoadState.NOT_LOADED,
    val spawnsBySpecies: Map<String, List<SpawnInfo>> = emptyMap(),
    val evolutionsBySpecies: Map<String, List<EvolutionInfo>> = emptyMap(),
    val evolutionsToSpecies: Map<String, List<EvolutionInfo>> = emptyMap(),
    val speciesInfo: Map<String, EvolutionDataLoader.SpeciesBasicInfo> = emptyMap(),
    val obtainmentBySpecies: Map<String, List<ObtainmentInfo>> = emptyMap(),
    val fossilsBySpecies: Map<String, List<FossilCombo>> = emptyMap(),
    val dropsByItem: Map<String, List<String>> = emptyMap(),
    val speciesByMove: Map<String, List<String>> = emptyMap(),
    val jobRules: List<JobRule> = emptyList(),
    val ridingBySpecies: Map<String, RidingInfo> = emptyMap(),
    /** Native Cobblemon TMs keyed by lower-cased move id (1.8.0+); empty on older Cobblemon. */
    val tmInfoByMove: Map<String, TmInfo> = emptyMap(),
    /** Pokémon Marks (1.8.0+); empty on older Cobblemon. */
    val marks: List<MarkInfo> = emptyList(),
    /** Herds keyed by each member species (1.8.0+); empty on older Cobblemon or dedicated servers. */
    val herdsBySpecies: Map<String, List<HerdInfo>> = emptyMap(),
    /** Every herd once, deduped by roster - the browsable list for the Herds category. */
    val allHerds: List<HerdInfo> = emptyList(),
    /** Species with no listed spawn left in the world's regions. Empty when we can't see all of them. */
    val notWild: Set<String> = emptySet(),
    /** What raid dens hold, only known on worlds with regions. */
    val raidSpecies: Set<String> = emptySet(),
    /** `biome token -> summed competing spawn weight`, for [SpawnBiomeRanking]. */
    val spawnBiomeCrowd: Map<String, Float> = emptyMap(),
    val allSpeciesNames: List<String> = emptyList(),
    val spawnSourceTier: DataSourceTier = DataSourceTier.UNAVAILABLE,
    val evolutionSourceTier: DataSourceTier = DataSourceTier.UNAVAILABLE,
    val speciesInfoSourceTier: DataSourceTier = DataSourceTier.UNAVAILABLE,
    val obtainmentSourceTier: DataSourceTier = DataSourceTier.UNAVAILABLE,
    val fossilSourceTier: DataSourceTier = DataSourceTier.UNAVAILABLE,
    val ridingSourceTier: DataSourceTier = DataSourceTier.UNAVAILABLE,
    val dataVersion: Long = 0,
) {
    val hasData: Boolean get() = allSpeciesNames.isNotEmpty()
    val isFullyLoaded: Boolean get() = loadState == SpawnDataIndex.LoadState.FULLY_LOADED
}