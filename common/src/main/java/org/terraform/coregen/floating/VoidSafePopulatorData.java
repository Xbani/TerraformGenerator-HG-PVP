package org.terraform.coregen.floating;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.block.Biome;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.EntityType;
import org.bukkit.generator.LimitedRegion;
import org.jetbrains.annotations.NotNull;
import org.terraform.coregen.populatordata.PopulatorDataSpigotAPI;
import org.terraform.data.TerraformWorld;

/**
 * PopulatorData wrapper for procedural floating islands:
 * - Caches a 48x48 column footprint around the target chunk for O(1) void/edge/surface checks.
 * - Prevents any populator from placing blocks/entities or reading water/biomes into sky void or below keels.
 * - Allows tree canopies/vines/leaves to overhang slightly past island cliffs cleanly.
 * - Replaces loose sand/gravel near island rims with stable sandstone/stone so edges never crumble.
 */
public final class VoidSafePopulatorData extends PopulatorDataSpigotAPI {
    private static final int GRID_SIZE = 48;
    private static final byte STATE_UNINIT = 0;
    private static final byte STATE_VOID_FAR = 1;
    private static final byte STATE_VOID_NEAR = 2;
    private static final byte STATE_LAND = 3;

    private final FloatingIslandGenerator floating;
    private final TerraformWorld tw;
    private final int baseX;
    private final int baseZ;

    private final byte[] colState = new byte[GRID_SIZE * GRID_SIZE];
    private final short[] colSurface = new short[GRID_SIZE * GRID_SIZE];
    private final short[] colBottom = new short[GRID_SIZE * GRID_SIZE];
    private final float[] colEdge = new float[GRID_SIZE * GRID_SIZE];
    private final boolean[] colCenterPad = new boolean[GRID_SIZE * GRID_SIZE];

    public VoidSafePopulatorData(
            LimitedRegion lr,
            TerraformWorld tw,
            int chunkX,
            int chunkZ,
            FloatingIslandGenerator floating
    ) {
        super(lr, tw, chunkX, chunkZ);
        this.floating = floating;
        this.tw = tw;
        this.baseX = (chunkX << 4) - 16;
        this.baseZ = (chunkZ << 4) - 16;
    }

    @Override
    public @NotNull Material getType(int x, int y, int z) {
        if (!lr.isInRegion(x, y, z)) return Material.AIR;
        return lr.getType(x, y, z);
    }

    @Override
    public Biome getBiome(int rawX, int rawZ) {
        if (!lr.isInRegion(rawX, 50, rawZ)) return Biome.THE_VOID;
        return lr.getBiome(rawX, 50, rawZ);
    }

    @Override
    public void addEntity(float rawX, float rawY, float rawZ, @NotNull EntityType type) {
        int ix = (int) Math.floor(rawX);
        int iy = (int) Math.floor(rawY);
        int iz = (int) Math.floor(rawZ);
        if (!lr.isInRegion(ix, iy, iz) || !floating.isLand(ix, iz)) return;
        super.addEntity(rawX, rawY, rawZ, type);
    }

    @Override
    public void setType(int x, int y, int z, @NotNull Material type) {
        if (!lr.isInRegion(x, y, z)) return;
        int idx = colIndex(x, z);
        if (!canPlaceAt(x, y, z, type, idx)) return;
        Material safe = safeMaterialFor(x, z, type, idx);
        lr.setType(x, y, z, safe);
    }

    @Override
    public void setBlockData(int x, int y, int z, @NotNull BlockData data) {
        if (!lr.isInRegion(x, y, z)) return;
        Material type = data.getMaterial();
        int idx = colIndex(x, z);
        if (!canPlaceAt(x, y, z, type, idx)) return;

        Material safe = safeMaterialFor(x, z, type, idx);
        if (safe == type) {
            lr.setBlockData(x, y, z, data);
        } else {
            lr.setBlockData(x, y, z, Bukkit.createBlockData(safe));
        }
    }

    @Override
    public void setSpawner(int rawX, int rawY, int rawZ, @NotNull EntityType type) {
        if (!lr.isInRegion(rawX, rawY, rawZ) || !floating.isLand(rawX, rawZ)) return;
        super.setSpawner(rawX, rawY, rawZ, type);
    }

    @Override
    public void setChargedCreeperSpawner(int rawX, int rawY, int rawZ) {
        // Keep spawner placement controlled by Extraction's ShadowMobManager
    }

    private int colIndex(int x, int z) {
        int dx = x - baseX;
        int dz = z - baseZ;
        if (dx < 0 || dx >= GRID_SIZE || dz < 0 || dz >= GRID_SIZE) {
            return -1;
        }
        int idx = dx * GRID_SIZE + dz;
        if (colState[idx] == STATE_UNINIT) {
            populateCol(x, z, idx);
        }
        return idx;
    }

    private void populateCol(int x, int z, int idx) {
        if (!floating.isLand(x, z)) {
            colState[idx] = floating.isNearLand(x, z, 2) ? STATE_VOID_NEAR : STATE_VOID_FAR;
            return;
        }
        int surf = floating.surface(tw, x, z, tw.minY);
        int bot = floating.bottom(tw, x, z, surf);
        colSurface[idx] = (short) surf;
        colBottom[idx] = (short) bot;
        colEdge[idx] = (float) floating.edgeDistance(x, z);
        colCenterPad[idx] = Math.hypot((double) x - floating.centerX(), (double) z - floating.centerZ()) < 11.0;
        colState[idx] = STATE_LAND;
    }

    private boolean canPlaceAt(int x, int y, int z, Material mat, int idx) {
        if (y < tw.minY + 4 || y >= tw.maxY - 2) return false;

        if (idx >= 0) {
            byte st = colState[idx];
            if (st == STATE_VOID_FAR) return false;
            if (st == STATE_VOID_NEAR) return y >= 62 && isCanopyOrFoliage(mat);
            int surface = colSurface[idx];
            int bottom = colBottom[idx];
            if (y < bottom && mat != Material.AIR) return false;
            float edgeDist = colEdge[idx];
            if (edgeDist < 4.0f && (mat == Material.WATER || mat == Material.LAVA)) return false;
            if (colCenterPad[idx] && y > surface) return false;
            if (edgeDist < 3.5f && y > surface && !isCanopyOrFoliage(mat) && mat != Material.AIR) return false;
            return true;
        }

        if (!floating.isLand(x, z)) {
            return y >= 62 && isCanopyOrFoliage(mat) && floating.isNearLand(x, z, 2);
        }

        int surface = floating.surface(tw, x, z, tw.minY);
        int bottom = floating.bottom(tw, x, z, surface);
        if (y < bottom && mat != Material.AIR) return false;

        double edgeDist = floating.edgeDistance(x, z);
        if (edgeDist < 4.0 && (mat == Material.WATER || mat == Material.LAVA)) return false;
        double distCenter = Math.hypot((double) x - floating.centerX(), (double) z - floating.centerZ());
        if (distCenter < 11.0 && y > surface) return false;
        if (edgeDist < 3.5 && y > surface && !isCanopyOrFoliage(mat) && mat != Material.AIR) return false;
        return true;
    }

    private Material safeMaterialFor(int x, int z, Material original, int idx) {
        double edgeDist;
        if (idx >= 0) {
            if (colState[idx] != STATE_LAND) return original;
            edgeDist = colEdge[idx];
        } else {
            if (!floating.isLand(x, z)) return original;
            edgeDist = floating.edgeDistance(x, z);
        }
        if (edgeDist < 3.0) {
            if (original == Material.SAND) return Material.SANDSTONE;
            if (original == Material.RED_SAND) return Material.RED_SANDSTONE;
            if (original == Material.GRAVEL) return Material.STONE;
        }
        return original;
    }

    private static boolean isCanopyOrFoliage(Material m) {
        return Tag.LEAVES.isTagged(m)
                || m == Material.VINE
                || m == Material.TWISTING_VINES
                || m == Material.TWISTING_VINES_PLANT
                || m == Material.WEEPING_VINES
                || m == Material.WEEPING_VINES_PLANT
                || m == Material.CAVE_VINES
                || m == Material.CAVE_VINES_PLANT
                || m == Material.GLOW_LICHEN
                || m == Material.MOSS_CARPET
                || m == Material.HANGING_ROOTS
                || m == Material.MANGROVE_ROOTS
                || m == Material.SNOW;
    }
}
