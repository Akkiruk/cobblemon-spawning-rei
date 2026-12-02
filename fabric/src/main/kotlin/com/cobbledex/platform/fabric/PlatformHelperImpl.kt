@file:Suppress("unused")

package com.cobbledex.platform.fabric

import net.fabricmc.loader.api.FabricLoader
import java.nio.file.Path

object PlatformHelperImpl {

    @JvmStatic
    fun getConfigDir(): Path = FabricLoader.getInstance().configDir

    @JvmStatic
    fun getGameDir(): Path = FabricLoader.getInstance().gameDir

    @JvmStatic
    fun isModLoaded(modId: String): Boolean = FabricLoader.getInstance().isModLoaded(modId)

    @JvmStatic
    fun getLoadedMods(): Map<String, String> =
        FabricLoader.getInstance().allMods.associate { it.metadata.id to it.metadata.version.friendlyString }

    @JvmStatic
    fun getModName(modId: String): String? =
        FabricLoader.getInstance().getModContainer(modId).map { it.metadata.name }.orElse(null)
}
