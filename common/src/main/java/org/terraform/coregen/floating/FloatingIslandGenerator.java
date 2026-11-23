package org.terraform.coregen.floating;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.generator.BiomeProvider;
import org.bukkit.generator.BlockPopulator;
import org.bukkit.generator.WorldInfo;
import org.jetbrains.annotations.NotNull;
import org.terraform.biome.BiomeBank;
import org.terraform.biome.BiomeHandler;
import org.terraform.biome.BiomeSection;
import org.terraform.coregen.ChunkCache;
import org.terraform.coregen.HeightMap;
import org.terraform.coregen.bukkit.TerraformGenerator;
import org.terraform.data.TerraformWorld;
import org.terraform.main.TerraformGeneratorPlugin;
import org.terraform.main.config.TConfig;
import org.terraform.utils.GenUtils;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Uses the native Bukkit pipeline, so normal terrain transforms cannot fill the void. */
public final class FloatingIslandGenerator extends TerraformGenerator {
    private static final Map<String, FloatingIslandGenerator> WORLDS = new ConcurrentHashMap<>();
    private final FloatingIslandSettings settings;
    private final int[] spawn;
    private final Map<Long, Map<Integer, BiomeBank>> palettes = new ConcurrentHashMap<>();

    public FloatingIslandGenerator(String worldName, FloatingIslandSettings settings) {
        this.settings = settings;
        int searchX = settings.ignoreSpawnHeight ? settings.texture.centerX() : HeightMap.spawnCenterX;
        int searchZ = settings.ignoreSpawnHeight ? settings.texture.centerZ() : HeightMap.spawnCenterZ;
        spawn = settings.texture.nearestLand(searchX, searchZ);
        if (!settings.ignoreSpawnHeight) {
            int radius = "advanced".equalsIgnoreCase(TConfig.c.HEIGHT_MAP_SPAWN_MODE)
                    ? Math.max(0, TConfig.c.HEIGHT_MAP_SPAWN_ADVANCED_RADIUS)
                    : "simple".equalsIgnoreCase(TConfig.c.HEIGHT_MAP_SPAWN_MODE)
                      ? Math.max(0, TConfig.c.HEIGHT_MAP_SPAWN_FLAT_RADIUS) : 0;
            if ("advanced".equalsIgnoreCase(TConfig.c.HEIGHT_MAP_SPAWN_MODE)
                    && radius > 0 && settings.maxThickness < 6) {
                throw new IllegalArgumentException("Advanced spawn needs max-thickness >= 6");
            }
            if (radius > 4096) throw new IllegalArgumentException("Spawn radius exceeds texture limit");
            if (radius > 0) {
                for (int dx = -radius; dx <= radius; dx++) for (int dz = -radius; dz <= radius; dz++) {
                    if ((long) dx * dx + (long) dz * dz > (long) radius * radius) continue;
                    if (settings.texture.color(HeightMap.spawnCenterX + dx, HeightMap.spawnCenterZ + dz) == 0) {
                        throw new IllegalArgumentException("Spawn core intersects void; paint land over the spawn disc or reduce its radius");
                    }
                }
            }
        }
        WORLDS.put(worldName, this);
    }

    public static FloatingIslandGenerator forWorld(String worldName) { return WORLDS.get(worldName); }
    public static void registerWorld(String worldName, FloatingIslandGenerator gen) { if (worldName != null && gen != null) WORLDS.put(worldName, gen); }
    public static void removeWorld(String worldName) { if (worldName != null) WORLDS.remove(worldName); }
    public static void clearWorlds() { WORLDS.clear(); }

    public boolean isProceduralBiomes() { return settings.proceduralBiomes; }
    public boolean hasCaves() { return settings.caves; }
    public boolean isLand(int x, int z) { return settings.texture.color(x, z) != 0; }
    public double edgeDistance(int x, int z) { return settings.texture.edgeDistance(x, z); }
    public int centerX() { return settings.texture.centerX(); }
    public int centerZ() { return settings.texture.centerZ(); }

    public boolean isNearLand(int x, int z, int radius) {
        if (isLand(x, z)) return true;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                if (dx * dx + dz * dz <= radius * radius && isLand(x + dx, z + dz)) {
                    return true;
                }
            }
        }
        return false;
    }

    public BiomeBank biome(long seed, int x, int z) {
        if (!isLand(x, z)) return null;
        if (!settings.proceduralBiomes) {
            return palettes.computeIfAbsent(seed, settings::paletteFor).get(settings.texture.color(x, z));
        }
        return BiomeBank.PLAINS;
    }

    public BiomeBank biome(TerraformWorld tw, int x, int z) {
        if (!isLand(x, z)) return null;
        if (!settings.proceduralBiomes) {
            return palettes.computeIfAbsent(tw.getSeed(), settings::paletteFor).get(settings.texture.color(x, z));
        }
        ChunkCache cache = TerraformGenerator.getCache(tw, x >> 4, z >> 4);
        BiomeBank cached = cache.getBiome(x, z);
        if (cached != null) return cached;

        BiomeBank bank = BiomeBank.calculateHeightIndependentBiome(tw, x, z);
        if (!bank.isDry() || bank == BiomeBank.SWAMP || bank == BiomeBank.MANGROVE || bank == BiomeBank.MUDDY_BOG) {
            BiomeBank replacement = null;
            int highestDom = Integer.MIN_VALUE;
            for (BiomeSection sect : BiomeSection.getSurroundingSections(tw, x, z)) {
                BiomeBank sb = sect.getBiomeBank();
                if (sb.isDry() && sb != BiomeBank.SWAMP && sb != BiomeBank.MANGROVE && sb != BiomeBank.MUDDY_BOG) {
                    int compDist = (int) sect.getDominanceBasedOnRadius(x, z);
                    if (compDist > highestDom) {
                        replacement = sb;
                        highestDom = compDist;
                    }
                }
            }
            bank = replacement != null ? replacement : BiomeBank.PLAINS;
        }
        return cache.cacheBiome(x, z, bank);
    }

    public int surface(long seed, int x, int z, int minY) {
        if (!isLand(x, z)) return minY - 1;
        double localAlt = settings.altitudeAt(x, z);
        double base = settings.texture.surface(seed, x, z, localAlt, settings.relief,
                settings.bevelWidth, settings.bevelDepth);
        if (settings.ignoreSpawnHeight) return (int) Math.floor(base);
        return (int) Math.floor(HeightMap.applyFloatingSpawnHeight(x, z, base, localAlt));
    }

    public int surface(TerraformWorld tw, int x, int z, int minY) {
        if (!isLand(x, z)) return minY - 1;
        if (!settings.proceduralBiomes) return surface(tw.getSeed(), x, z, minY);

        ChunkCache cache = TerraformGenerator.getCache(tw, x >> 4, z >> 4);
        double cached = cache.getHeightMapHeight(x, z);
        if (cached != ChunkCache.CHUNKCACHE_INVAL) {
            return (int) Math.floor(cached);
        }

        double localAlt = settings.altitudeAt(x, z);
        double edgeDist = settings.texture.edgeDistance(x, z);
        double edge = BiomeTexture.smoothStep((edgeDist - 1.0) / settings.bevelWidth);
        double classicH = HeightMap.getRiverlessHeight(tw, x, z);
        double reliefDelta = Math.max(-5.0, Math.min(26.0, classicH - 68.0)) * settings.proceduralReliefScale * edge;
        double distCenter = Math.hypot((double) x - settings.texture.centerX(), (double) z - settings.texture.centerZ());
        double centerFlat = BiomeTexture.smoothStep((distCenter - 9.0) / 14.0);
        double finalY = localAlt + reliefDelta * centerFlat - settings.bevelDepth * (1.0 - edge);

        cache.cacheHeightMap(x, z, finalY);
        return (int) Math.floor(finalY);
    }

    public int thickness(int x, int z) {
        int depth = settings.texture.thickness(x, z, settings.minThickness, settings.maxThickness, settings.bevelWidth);
        if (!settings.ignoreSpawnHeight && HeightMap.isInsideSpawnCoreArea(x, z)) {
            depth = Math.max(depth, HeightMap.getSpawnCoreRequiredDepth(x, z));
        }
        return depth;
    }

    public int bottom(TerraformWorld tw, int x, int z, int top) {
        int thick = thickness(x, z);
        if (settings.proceduralBiomes) {
            double edgeDist = settings.texture.edgeDistance(x, z);
            double edgeWeight = BiomeTexture.smoothStep((edgeDist - 2.0) / Math.max(4.0, settings.bevelWidth));
            double keelWave = BiomeTexture.relief(tw.getSeed() ^ 0x51A7L, x * 2, z * 2) * 6.0 * edgeWeight;
            thick = (int) Math.round(Math.max(4.0, thick + keelWave));
        }
        int bottom = top - thick + 1;
        bottom = Math.max(tw.minY + 4, bottom);
        return Math.min(top - 3, bottom);
    }

    public void fillCache(TerraformWorld tw, int chunkX, int chunkZ, ChunkCache cache) {
        short voidSentinel = (short) Math.max(tw.minY, TerraformGeneratorPlugin.injector.getMinY());
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int wx = (chunkX << 4) + x;
                int wz = (chunkZ << 4) + z;
                if (!isLand(wx, wz)) {
                    cache.writeTransformedHeight(x, z, voidSentinel);
                    continue;
                }
                if (settings.proceduralBiomes) {
                    biome(tw, wx, wz);
                    int top = surface(tw, wx, wz, tw.minY);
                    int bot = bottom(tw, wx, wz, top);
                    cache.writeTransformedHeight(x, z, (short) top);
                    cache.cacheHighestGround(wx, wz, (short) top);
                    double edgeDist = settings.texture.edgeDistance(wx, wz);
                    double distCenter = Math.hypot((double) wx - settings.texture.centerX(), (double) wz - settings.texture.centerZ());
                    for (int y = top; y >= bot; y--) {
                        if (settings.caves && edgeDist >= 5.0 && distCenter >= 12.0
                                && y <= top - 3 && y >= bot + 3) {
                            boolean carve = tw.noiseCaveRegistry.canNoiseCarve(wx, y, wz, top, cache)
                                    || (edgeDist >= 8.0 && tw.noiseCaveRegistry.canGenerateCarve(wx, y, wz, top, cache));
                            if (carve) {
                                cache.cacheNonSolid(x, y, z);
                                continue;
                            }
                        }
                        cache.cacheSolid(x, y, z);
                    }
                } else {
                    int top = surface(tw.getSeed(), wx, wz, tw.minY);
                    cache.writeTransformedHeight(x, z, (short) top);
                    cache.cacheHighestGround(wx, wz, (short) top);
                }
            }
        }
    }

    @Override
    public void generateNoise(@NotNull WorldInfo info, @NotNull Random ignored, int cx, int cz,
                              @NotNull ChunkData data) {
        validateWorldHeight(info);
        if (!settings.proceduralBiomes) {
            generatePaletteIsland(info, cx, cz, data);
            return;
        }

        TerraformWorld tw = TerraformWorld.get(info.getName(), info.getSeed());
        ChunkCache cache = TerraformGenerator.getCache(tw, cx, cz);
        Random transformRandom = tw.getHashedRand(cx, cz, 31278);
        short voidSentinel = (short) Math.max(info.getMinHeight(), TerraformGeneratorPlugin.injector.getMinY());

        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int wx = (cx << 4) + x;
                int wz = (cz << 4) + z;
                if (!isLand(wx, wz)) {
                    cache.writeTransformedHeight(x, z, voidSentinel);
                    continue;
                }

                BiomeBank bank = biome(tw, wx, wz);
                if (bank == null) continue;
                int top = surface(tw, wx, wz, info.getMinHeight());
                int bottom = bottom(tw, wx, wz, top);
                cache.writeTransformedHeight(x, z, (short) top);
                cache.cacheHighestGround(wx, wz, (short) top);

                int deepTop = bottom + Math.max(2, (top - bottom) / 3);
                Random colRand = columnRandom(info.getSeed(), wx, wz);
                if (deepTop >= bottom) {
                    data.setRegion(x, bottom, z, x + 1, Math.min(top, deepTop + 1), z + 1, Material.DEEPSLATE);
                }
                if (deepTop + 1 <= top) {
                    data.setRegion(x, deepTop + 1, z, x + 1, top + 1, z + 1, Material.STONE);
                }
                if (deepTop + 2 <= top) {
                    data.setBlock(x, deepTop + 1, z, GenUtils.randChoice(colRand, Material.DEEPSLATE, Material.STONE));
                }

                double edgeDist = settings.texture.edgeDistance(wx, wz);
                double distCenter = Math.hypot((double) wx - settings.texture.centerX(), (double) wz - settings.texture.centerZ());

                Material[] crust = bank.getHandler().getSurfaceCrust(colRand);
                for (int i = 0; i < crust.length && top - i > bottom; i++) {
                    Material m = safeCrustMaterial(crust[i], edgeDist);
                    data.setBlock(x, top - i, z, m);
                }

                for (int y = top; y >= bottom; y--) {
                    if (settings.caves && edgeDist >= 5.0 && distCenter >= 12.0
                            && y <= top - 3 && y >= bottom + 3) {
                        boolean carve = tw.noiseCaveRegistry.canNoiseCarve(wx, y, wz, top, cache)
                                || (edgeDist >= 8.0 && tw.noiseCaveRegistry.canGenerateCarve(wx, y, wz, top, cache));
                        if (carve) {
                            data.setBlock(x, y, z, Material.CAVE_AIR);
                            cache.cacheNonSolid(x, y, z);
                            continue;
                        }
                    }
                    cache.cacheSolid(x, y, z);
                }

                if (edgeDist >= 6.0 && distCenter >= 12.0) {
                    BiomeHandler transformHandler = bank.getHandler().getTransformHandler();
                    if (transformHandler != null) {
                        transformHandler.transformTerrain(cache, tw, transformRandom, data, x, z, cx, cz);
                    }
                }

                // Enforce clean flying-island bottom silhouette after transforms
                if (bottom > info.getMinHeight()) {
                    data.setRegion(x, info.getMinHeight(), z, x + 1, bottom, z + 1, Material.AIR);
                }
            }
        }
    }

    private void generatePaletteIsland(WorldInfo info, int cx, int cz, ChunkData data) {
        for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) {
            int wx = (cx << 4) + x, wz = (cz << 4) + z;
            BiomeBank bank = biome(info.getSeed(), wx, wz);
            if (bank == null) continue;
            int top = surface(info.getSeed(), wx, wz, info.getMinHeight());
            int bottom = top - thickness(wx, wz) + 1;
            data.setRegion(x, bottom, z, x + 1, top + 1, z + 1, Material.STONE);
            Material[] crust = bank.getHandler().getSurfaceCrust(columnRandom(info.getSeed(), wx, wz));
            for (int i = 0; i < crust.length && top - i > bottom; i++) {
                data.setBlock(x, top - i, z, crust[i].isSolid() ? crust[i] : Material.STONE);
            }
        }
    }

    private static Material safeCrustMaterial(Material m, double edgeDist) {
        if (!m.isSolid()) return Material.STONE;
        if (edgeDist < 3.0) {
            if (m == Material.SAND) return Material.SANDSTONE;
            if (m == Material.RED_SAND) return Material.RED_SANDSTONE;
            if (m == Material.GRAVEL) return Material.STONE;
        }
        return m;
    }

    @Override
    public void generateSurface(@NotNull WorldInfo info, @NotNull Random ignored, int cx, int cz,
                                @NotNull ChunkData data) {
        if (!settings.proceduralBiomes) {
            decorate(info, cx, cz, data);
        }
    }

    @Override
    public int getBaseHeight(@NotNull WorldInfo info, @NotNull Random random, int x, int z,
                             @NotNull org.bukkit.HeightMap heightMap) {
        if (settings.proceduralBiomes) {
            return surface(TerraformWorld.get(info.getName(), info.getSeed()), x, z, info.getMinHeight()) + 1;
        }
        return surface(info.getSeed(), x, z, info.getMinHeight()) + 1;
    }

    private void validateWorldHeight(WorldInfo info) {
        double minAlt = Math.min(settings.altitude, Math.min(settings.centerAltitude, settings.outerAltitude));
        double maxAlt = Math.max(settings.altitude, Math.max(settings.centerAltitude, settings.outerAltitude));
        double low = minAlt - settings.relief - settings.bevelDepth;
        double high = maxAlt + settings.relief + (settings.proceduralBiomes ? 28.0 * settings.proceduralReliefScale : 0.0);
        if (!settings.ignoreSpawnHeight
                && "advanced".equalsIgnoreCase(TConfig.c.HEIGHT_MAP_SPAWN_MODE)
                && TConfig.c.HEIGHT_MAP_SPAWN_ADVANCED_RADIUS > 0) {
            low = Math.min(low, Math.min(TConfig.c.HEIGHT_MAP_SPAWN_ADVANCED_CENTER_Y, TConfig.c.HEIGHT_MAP_SPAWN_ADVANCED_EDGE_Y));
            high = Math.max(high, Math.max(TConfig.c.HEIGHT_MAP_SPAWN_ADVANCED_CENTER_Y, TConfig.c.HEIGHT_MAP_SPAWN_ADVANCED_EDGE_Y));
        }
        if (low - Math.max(settings.maxThickness, 6) < info.getMinHeight() || high + 8 >= info.getMaxHeight()) {
            throw new IllegalArgumentException("Floating island altitude/depth or spawn Y does not fit world height");
        }
    }

    private static Random columnRandom(long seed, int x, int z) {
        return new Random(seed ^ x * 0x9E3779B97F4A7C15L ^ z * 0xC2B2AE3D27D4EB4FL);
    }

    private void decorate(WorldInfo info, int cx, int cz, ChunkData data) {
        for (int x = 4; x < 16; x += 8) for (int z = 4; z < 16; z += 8) {
            int wx = (cx << 4) + x, wz = (cz << 4) + z;
            Random random = columnRandom(info.getSeed() ^ 918273L, wx, wz);
            boolean insideCenterPad = settings.ignoreSpawnHeight
                    ? Math.hypot(wx - settings.texture.centerX(), wz - settings.texture.centerZ()) < 10.0
                    : HeightMap.isInsideSpawnCoreArea(wx, wz);
            if (random.nextDouble() >= settings.treeChance
                    || Math.abs((long) wx - spawn[0]) <= 4 && Math.abs((long) wz - spawn[1]) <= 4
                    || insideCenterPad
                    || settings.texture.edgeDistance(wx, wz) < 4) continue;
            BiomeBank bank = biome(info.getSeed(), wx, wz);
            if (bank == null || !supportsTrees(bank)) continue;
            int top = surface(info.getSeed(), wx, wz, info.getMinHeight());
            if (data.getType(x, top, z) != Material.GRASS_BLOCK) continue;
            int trunkHeight = 4 + random.nextInt(2);
            Material log = bank.name().contains("TAIGA") ? Material.SPRUCE_LOG
                    : bank.name().contains("BIRCH") ? Material.BIRCH_LOG
                    : bank.name().contains("JUNGLE") ? Material.JUNGLE_LOG : Material.OAK_LOG;
            Material leaves = log == Material.SPRUCE_LOG ? Material.SPRUCE_LEAVES
                    : log == Material.BIRCH_LOG ? Material.BIRCH_LEAVES
                    : log == Material.JUNGLE_LOG ? Material.JUNGLE_LEAVES : Material.OAK_LEAVES;
            for (int dy = trunkHeight - 2; dy <= trunkHeight + 1; dy++) {
                int r = dy > trunkHeight ? 1 : 2;
                for (int dx = -r; dx <= r; dx++) for (int dz = -r; dz <= r; dz++) {
                    if (Math.abs(dx) == r && Math.abs(dz) == r) continue;
                    if (settings.texture.color(wx + dx, wz + dz) != 0
                            && data.getType(x + dx, top + dy, z + dz) == Material.AIR) {
                        var leafData = (org.bukkit.block.data.type.Leaves) leaves.createBlockData();
                        leafData.setPersistent(true);
                        data.setBlock(x + dx, top + dy, z + dz, leafData);
                    }
                }
            }
            for (int dy = 1; dy <= trunkHeight; dy++) data.setBlock(x, top + dy, z, log);
        }
    }

    private static boolean supportsTrees(BiomeBank bank) {
        String name = bank.name();
        return name.contains("FOREST") || name.contains("TAIGA") || name.contains("JUNGLE")
                || name.equals("PLAINS") || name.equals("CHERRY_GROVE");
    }

    @Override
    public BiomeProvider getDefaultBiomeProvider(@NotNull WorldInfo info) {
        Set<Biome> biomes = new LinkedHashSet<>();
        biomes.add(Biome.THE_VOID);
        if (settings.proceduralBiomes) {
            for (BiomeBank bank : BiomeBank.values()) {
                biomes.add(bank.getHandler().getBiome());
            }
        } else {
            for (BiomeBank bank : settings.paletteFor(info.getSeed()).values()) {
                biomes.add(bank.getHandler().getBiome());
            }
        }
        List<Biome> available = List.copyOf(biomes);
        return new BiomeProvider() {
            private volatile TerraformWorld cachedTw;

            @Override public @NotNull Biome getBiome(@NotNull WorldInfo world, int x, int y, int z) {
                if (!isLand(x, z)) return Biome.THE_VOID;
                if (!settings.proceduralBiomes) {
                    BiomeBank bank = biome(world.getSeed(), x, z);
                    return bank == null ? Biome.THE_VOID : bank.getHandler().getBiome();
                }
                TerraformWorld tw = cachedTw;
                if (tw == null || tw.getSeed() != world.getSeed()) {
                    tw = TerraformWorld.get(world.getName(), world.getSeed());
                    cachedTw = tw;
                }
                BiomeBank bank = biome(tw, x, z);
                return bank == null ? Biome.THE_VOID : bank.getHandler().getBiome();
            }
            @Override public @NotNull List<Biome> getBiomes(@NotNull WorldInfo world) { return available; }
        };
    }

    @Override
    public Location getFixedSpawnLocation(@NotNull World world, @NotNull Random random) {
        validateWorldHeight(world);
        TerraformWorld tw = TerraformWorld.get(world);
        int y = settings.proceduralBiomes
                ? surface(tw, spawn[0], spawn[1], world.getMinHeight()) + 1
                : surface(world.getSeed(), spawn[0], spawn[1], world.getMinHeight()) + 1;
        return new Location(world, spawn[0] + 0.5, y, spawn[1] + 0.5);
    }

    @Override public @NotNull List<BlockPopulator> getDefaultPopulators(@NotNull World world) {
        if (settings.proceduralBiomes) {
            return List.of(new FloatingIslandPopulator(this));
        }
        return List.of();
    }
    @Override public boolean shouldGenerateStructures() { return false; }
}
