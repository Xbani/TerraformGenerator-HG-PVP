package org.terraform.coregen.floating;

import org.bukkit.Material;
import org.bukkit.generator.BlockPopulator;
import org.bukkit.generator.LimitedRegion;
import org.bukkit.generator.WorldInfo;
import org.jetbrains.annotations.NotNull;
import org.terraform.biome.BiomeBank;
import org.terraform.biome.cavepopulators.MasterCavePopulatorDistributor;
import org.terraform.coregen.TerraformPopulator;
import org.terraform.data.TerraformWorld;
import org.terraform.main.TerraformGeneratorPlugin;

import java.util.EnumSet;
import java.util.Random;

/**
 * Runs classic TerraformGenerator biome decoration, ores, and cave decorators strictly on
 * floating island land columns via {@link VoidSafePopulatorData}.
 */
public final class FloatingIslandPopulator extends BlockPopulator {
    private final FloatingIslandGenerator floating;
    private final MasterCavePopulatorDistributor caveDistributor = new MasterCavePopulatorDistributor();

    public FloatingIslandPopulator(FloatingIslandGenerator floating) {
        this.floating = floating;
    }

    @Override
    public void populate(
            @NotNull WorldInfo worldInfo,
            @NotNull Random ignored,
            int chunkX,
            int chunkZ,
            @NotNull LimitedRegion limitedRegion
    ) {
        TerraformWorld tw = TerraformWorld.get(worldInfo.getName(), worldInfo.getSeed());
        VoidSafePopulatorData data = new VoidSafePopulatorData(limitedRegion, tw, chunkX, chunkZ, floating);
        Random random = tw.getHashedRand(571162, chunkX, chunkZ);

        EnumSet<BiomeBank> banks = EnumSet.noneOf(BiomeBank.class);
        int minX = chunkX * 16;
        int minZ = chunkZ * 16;
        boolean anyLand = false;

        org.terraform.coregen.ChunkCache cache = org.terraform.coregen.bukkit.TerraformGenerator.getCache(tw, chunkX, chunkZ);
        for (int rawX = minX; rawX < minX + 16; rawX++) {
            for (int rawZ = minZ; rawZ < minZ + 16; rawZ++) {
                if (!floating.isLand(rawX, rawZ)) continue;
                anyLand = true;
                int cachedY = cache.getTransformedHeight(rawX & 0xF, rawZ & 0xF);
                int surfaceY = cachedY > tw.minY ? cachedY : floating.surface(tw, rawX, rawZ, tw.minY);
                BiomeBank bank = floating.biome(tw, rawX, rawZ);
                if (bank == null) continue;
                banks.add(bank);
                if (floating.edgeDistance(rawX, rawZ) < 2.0) continue;
                try {
                    if (!bank.isDry() && data.getType(rawX, surfaceY + 1, rawZ) != Material.WATER) {
                        continue;
                    }
                    bank.getHandler().populateSmallItems(tw, random, rawX, surfaceY, rawZ, data);
                } catch (Throwable ex) {
                    TerraformGeneratorPlugin.logger.debug("Floating smallItem skip at " + rawX + "," + rawZ + ": " + ex.getMessage());
                }
            }
        }

        if (!anyLand) return;

        try {
            TerraformPopulator.populateOres(tw, random, data);
        } catch (Throwable ex) {
            TerraformGeneratorPlugin.logger.debug("Floating ore skip at chunk " + chunkX + "," + chunkZ + ": " + ex.getMessage());
        }

        for (BiomeBank bank : banks) {
            try {
                bank.getHandler().populateLargeItems(tw, random, data);
            } catch (Throwable ex) {
                TerraformGeneratorPlugin.logger.debug("Floating largeItem skip (" + bank + ") at chunk " + chunkX + "," + chunkZ + ": " + ex.getMessage());
            }
        }

        if (floating.hasCaves()) {
            try {
                caveDistributor.populate(tw, random, data, true);
            } catch (Throwable ex) {
                TerraformGeneratorPlugin.logger.debug("Floating cave skip at chunk " + chunkX + "," + chunkZ + ": " + ex.getMessage());
            }
        }
    }
}
