package dev.xantha.vss.client.prediction;

import com.google.gson.JsonObject;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.compat.srtg.SrtgNativeBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLongArray;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Client-side {@link PredictionLodSource} backed by SRTG's native {@code lod()} generator.
 * Runs cleanly on both singleplayer and dedicated multiplayer clients using the server-synced
 * SRTG world definition and seed.
 */
public final class SrtgLodSource implements PredictionLodSource {
    private static final int COL_GROUND = 0;
    private static final int COL_CAP = 1;
    private static final int COL_WATER = 2;
    private static final int COL_ICE = 3;
    private static final int COL_SURFACE = 4;
    private static final int COL_SOIL = 5;
    private static final int COL_ROCK = 6;
    private static final int COL_SOIL_DEPTH = 7;
    private static final int COL_BIOME = 8;
    private static final int COL_CROWN_BOTTOM = 9;
    private static final int COL_CROWN_TOP = 10;
    private static final int COL_FOLIAGE = 11;
    private static final int COL_TRUNK = 12;
    private static final int COL_RUNS_FROM = 14;
    private static final int COL_RUNS = 15;

    private static final int FLUID_SOLID = 0;
    private static final int FLUID_WATER = 1;
    private static final int MAX_VOLUME_RUNS = 4096;
    private static final int BIOME_CACHE_SIZE = 16384;
    private static final int BIOME_CACHE_MASK = BIOME_CACHE_SIZE - 1;

    private final SrtgNativeBridge.Session session;
    private final int minY;
    private final int maxY;
    private final int airBlockId;
    private final int waterBlockId;
    private final int iceBlockId;
    private final int snowBlockId;
    private final int snowLayerBlockId;
    private final int powderSnowBlockId;
    private final int fallbackStoneId;
    private final AtomicIntegerArray stateToBlockId;
    private final AtomicIntegerArray stateSkipThinCap;
    private final AtomicLongArray biomeCacheKeys = new AtomicLongArray(BIOME_CACHE_SIZE);
    private final AtomicIntegerArray biomeCacheValues = new AtomicIntegerArray(BIOME_CACHE_SIZE);
    private final List<Holder<Biome>> biomes;
    private final int[] nativeBiomeToIndex;
    private final ThreadLocal<Scratch> scratch = ThreadLocal.withInitial(Scratch::new);

    private SrtgLodSource(SrtgNativeBridge.Session session, int minY, int height, Registry<Biome> biomeRegistry) {
        this.session = session;
        this.minY = minY;
        this.maxY = minY + height;
        this.airBlockId = BuiltInRegistries.BLOCK.getId(Blocks.AIR);
        this.waterBlockId = BuiltInRegistries.BLOCK.getId(Blocks.WATER);
        this.iceBlockId = BuiltInRegistries.BLOCK.getId(Blocks.ICE);
        this.snowBlockId = BuiltInRegistries.BLOCK.getId(Blocks.SNOW_BLOCK);
        this.snowLayerBlockId = BuiltInRegistries.BLOCK.getId(Blocks.SNOW);
        this.powderSnowBlockId = BuiltInRegistries.BLOCK.getId(Blocks.POWDER_SNOW);
        this.fallbackStoneId = BuiltInRegistries.BLOCK.getId(Blocks.STONE);
        this.stateToBlockId = new AtomicIntegerArray(Math.max(1, session.stateCount()));
        this.stateSkipThinCap = new AtomicIntegerArray(Math.max(1, session.stateCount()));
        for (int i = 0; i < this.stateToBlockId.length(); i++) {
            this.stateToBlockId.set(i, -1);
            this.stateSkipThinCap.set(i, 0);
        }
        for (int i = 0; i < BIOME_CACHE_SIZE; i++) {
            this.biomeCacheValues.set(i, -1);
        }

        Holder<Biome> fallbackBiome = biomeRegistry.getHolder(Biomes.PLAINS)
                .<Holder<Biome>>map(holder -> holder)
                .orElseGet(() -> biomeRegistry.holders().findFirst().orElseThrow());
        String[] rawBiomes = session.biomeNames();
        List<Holder<Biome>> resolvedBiomes = new ArrayList<>();
        resolvedBiomes.add(fallbackBiome);
        java.util.HashMap<ResourceLocation, Integer> seen = new java.util.HashMap<>();
        fallbackBiome.unwrapKey().ifPresent(key -> seen.put(key.location(), 0));
        int[] map = new int[rawBiomes.length];
        for (int i = 0; i < rawBiomes.length; i++) {
            String raw = rawBiomes[i];
            ResourceLocation rl = raw == null ? null : ResourceLocation.tryParse(raw);
            Holder<Biome> holder = rl == null ? fallbackBiome
                    : biomeRegistry.getHolder(ResourceKey.create(Registries.BIOME, rl))
                            .<Holder<Biome>>map(ref -> ref)
                            .orElse(fallbackBiome);
            ResourceLocation key = holder.unwrapKey().map(ResourceKey::location).orElse(null);
            if (key == null) {
                map[i] = 0;
                continue;
            }
            Integer existing = seen.get(key);
            if (existing != null) {
                map[i] = existing;
            } else {
                int idx = resolvedBiomes.size();
                resolvedBiomes.add(holder);
                seen.put(key, idx);
                map[i] = idx;
            }
        }
        this.biomes = List.copyOf(resolvedBiomes);
        this.nativeBiomeToIndex = map;
    }

    public static PredictionLodSource open(PredictionLodContext context) {
        JsonObject params = context.parameters();
        if (!params.has("definition")) {
            throw new IllegalArgumentException("Missing SRTG world definition in VSS LOD parameters");
        }
        var defElement = params.get("definition");
        String definitionJson = defElement.isJsonPrimitive() ? defElement.getAsString() : defElement.toString();
        int minY = params.has("minY") ? params.get("minY").getAsInt() : context.profile().minY();
        int height = params.has("height") ? params.get("height").getAsInt() : context.profile().height();
        SrtgNativeBridge.Session session = SrtgNativeBridge.openOrBorrow(
                definitionJson, context.profile().seed(), minY, height);
        try {
            Registry<Biome> biomeRegistry = context.registries().registryOrThrow(Registries.BIOME);
            VSSLogger.info("VSS SRTG compat opened native LOD session (seed=" + context.profile().seed()
                    + ", minY=" + minY + ", height=" + height
                    + ", states=" + session.stateCount()
                    + ", biomes=" + session.biomeNames().length
                    + ", vanilla=" + session.vanilla()
                    + ", borrowed=" + session.borrowed() + ")");
            return new SrtgLodSource(session, minY, height, biomeRegistry);
        } catch (RuntimeException | Error failure) {
            session.close();
            throw failure;
        }
    }

    @Override
    public int cacheRevision() {
        return 2;
    }

    @Override
    public List<Holder<Biome>> biomes() {
        return biomes;
    }

    @Override
    public Holder<Biome> biome(int quartX, int quartY, int quartZ) {
        int bx = quartX << 2;
        int bz = quartZ << 2;
        int cached = getCachedBiome(bx, bz);
        if (cached >= 0 && cached < biomes.size()) {
            return biomes.get(cached);
        }
        ClientColumnSample s = sample(bx, bz, 1);
        int idx = s.biomeIndex();
        return idx >= 0 && idx < biomes.size() ? biomes.get(idx) : biomes.get(0);
    }

    private void cacheBiome(int blockX, int blockZ, int biomeIndex) {
        int qx = blockX >> 2;
        int qz = blockZ >> 2;
        long key = (((long) qx) << 32) | (qz & 0xFFFFFFFFL);
        int slot = ((qx * 0x9E3779B9) ^ (qz * 0x85EBCA6B)) & BIOME_CACHE_MASK;
        biomeCacheKeys.setRelease(slot, key);
        biomeCacheValues.setRelease(slot, biomeIndex);
    }

    private int getCachedBiome(int blockX, int blockZ) {
        int qx = blockX >> 2;
        int qz = blockZ >> 2;
        long key = (((long) qx) << 32) | (qz & 0xFFFFFFFFL);
        int slot = ((qx * 0x9E3779B9) ^ (qz * 0x85EBCA6B)) & BIOME_CACHE_MASK;
        int value = biomeCacheValues.getAcquire(slot);
        return value >= 0 && biomeCacheKeys.getAcquire(slot) == key ? value : -1;
    }

    @Override
    public int waterTint(int x, int y, int z) {
        Holder<Biome> b = biome(x >> 2, y >> 2, z >> 2);
        return 0xB2000000 | b.value().getWaterColor();
    }

    @Override
    public int surfaceColor(int x, int y, int z) {
        Holder<Biome> b = biome(x >> 2, y >> 2, z >> 2);
        return b.value().getGrassColor(x, z);
    }

    @Override
    public int foliageColor(int x, int y, int z) {
        Holder<Biome> b = biome(x >> 2, y >> 2, z >> 2);
        return b.value().getFoliageColor();
    }

    @Override
    public ClientColumnSample sample(int blockX, int blockZ, int stepBlocks) {
        ClientColumnSample[] out = new ClientColumnSample[1];
        sampleGrid(blockX, blockZ, Math.max(1, stepBlocks), 1, 1, out, 0, 1, false);
        return out[0];
    }

    @Override
    public void sampleGrid(int x, int z, int step, int width, int height,
                           ClientColumnSample[] target, int offset, int stride, boolean preview) {
        if (width <= 0 || height <= 0) {
            return;
        }
        int safeStep = Math.max(1, step);
        int tile = Math.min(width, height);
        Scratch buf = scratch.get();
        for (int tz = 0; tz < height; tz += tile) {
            int remZ = height - tz;
            for (int tx = 0; tx < width; tx += tile) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new CancellationException("SRTG LOD sampling interrupted");
                }
                int remX = width - tx;
                int size = Math.min(tile, Math.max(remX, remZ));
                if (size > remX && size > remZ) {
                    size = Math.min(remX, remZ);
                }
                int copyW = Math.min(size, remX);
                int copyH = Math.min(size, remZ);
                if (allFilled(target, offset, stride, tx, tz, copyW, copyH)) {
                    continue;
                }
                int originX = x + tx * safeStep;
                int originZ = z + tz * safeStep;
                int runsLen = callNativeLod(buf, originX, originZ, size, safeStep);
                IntBuffer cols = buf.colsInts;
                IntBuffer runs = buf.runsInts;
                for (int rz = 0; rz < copyH; rz++) {
                    int targetRow = offset + (tz + rz) * stride + tx;
                    int nativeRow = rz * size;
                    for (int rx = 0; rx < copyW; rx++) {
                        int at = targetRow + rx;
                        if (target[at] != null) {
                            continue;
                        }
                        int base = (nativeRow + rx) * SrtgNativeBridge.INTS_PER_COLUMN;
                        ClientColumnSample built = buildSample(cols, base, runs, runsLen, buf, safeStep);
                        cacheBiome(originX + rx * safeStep, originZ + rz * safeStep, built.biomeIndex());
                        target[at] = built;
                    }
                }
            }
        }
    }

    private static boolean allFilled(ClientColumnSample[] target, int offset, int stride,
                                     int tx, int tz, int copyW, int copyH) {
        for (int rz = 0; rz < copyH; rz++) {
            int row = offset + (tz + rz) * stride + tx;
            for (int rx = 0; rx < copyW; rx++) {
                if (target[row + rx] == null) {
                    return false;
                }
            }
        }
        return true;
    }

    private int callNativeLod(Scratch buf, int originX, int originZ, int size, int step) {
        int colInts = size * size * SrtgNativeBridge.INTS_PER_COLUMN;
        buf.ensureCols(colInts);
        int runCap = Math.max(6, size * size * 6);
        buf.ensureRuns(runCap);
        buf.colsBuf.clear();
        buf.runsBuf.clear();
        int needed = session.lod(originX, originZ, size, step, buf.colsBuf, buf.runsBuf);
        if (needed > buf.runsCapInts) {
            buf.ensureRuns(needed);
            buf.colsBuf.clear();
            buf.runsBuf.clear();
            needed = session.lod(originX, originZ, size, step, buf.colsBuf, buf.runsBuf);
        }
        if (needed == SrtgNativeBridge.FAILED || needed < 0 || needed > buf.runsCapInts) {
            throw new IllegalStateException("SRTG native lod failed at " + originX + "," + originZ
                    + " size=" + size + " step=" + step + " error=" + session.lastError());
        }
        buf.colsBuf.rewind();
        buf.runsBuf.rewind();
        return needed;
    }

    private ClientColumnSample buildSample(IntBuffer cols, int base, IntBuffer runs, int runsLen, Scratch buf, int step) {
        int ground = clamp(cols.get(base + COL_GROUND), minY + 2, maxY - 2);
        int soilDepth = Math.max(0, cols.get(base + COL_SOIL_DEPTH));
        int soilStart = Math.max(minY, ground - 1 - soilDepth);
        int rawBiome = cols.get(base + COL_BIOME);
        int biomeIdx = rawBiome >= 0 && rawBiome < nativeBiomeToIndex.length ? nativeBiomeToIndex[rawBiome] : 0;

        int rockId = resolveBlockId(cols.get(base + COL_ROCK), fallbackStoneId);
        int soilId = resolveBlockId(cols.get(base + COL_SOIL), rockId);
        int surfaceId = resolveBlockId(cols.get(base + COL_SURFACE), soilId);

        buf.resetRunBuilder();
        buf.emitRun(minY, soilStart, rockId, FLUID_SOLID, airBlockId);
        buf.emitRun(soilStart, ground - 1, soilId, FLUID_SOLID, airBlockId);
        buf.emitRun(ground - 1, ground, surfaceId, FLUID_SOLID, airBlockId);

        int cursor = ground;
        int surfaceY = ground;
        int topBlock = surfaceId;
        int fluidY = ground;
        int fluid = FLUID_SOLID;
        int flags = 0;

        int water = Math.min(maxY - 1, cols.get(base + COL_WATER));
        int runFrom = cols.get(base + COL_RUNS_FROM);
        int runCount = cols.get(base + COL_RUNS);
        boolean validRuns = runCount > 0 && runFrom >= 0 && ((long) runFrom + runCount) * 3L <= runsLen;
        boolean hasLowRun = validRuns && runs.get(runFrom * 3) <= ground;

        if (water > ground) {
            fluid = FLUID_WATER;
            fluidY = water;
            if (cols.get(base + COL_ICE) != 0) {
                buf.emitRun(cursor, water - 1, waterBlockId, FLUID_WATER, airBlockId);
                buf.emitRun(water - 1, water, iceBlockId, FLUID_SOLID, airBlockId);
                flags |= ClientColumnSample.FLAG_ICE;
            } else {
                buf.emitRun(cursor, water, waterBlockId, FLUID_WATER, airBlockId);
            }
            cursor = water;
        } else {
            int rawCap = cols.get(base + COL_CAP);
            if (rawCap >= 0 && !hasLowRun) {
                int capId = resolveBlockId(rawCap, airBlockId);
                boolean snow = isSnowBlock(capId);
                boolean allowCap = capId != airBlockId
                        && (step >= 2 ? (snow || capId == iceBlockId) : !isThinCapState(rawCap));
                if (allowCap) {
                    buf.emitRun(cursor, cursor + 1, capId, FLUID_SOLID, airBlockId);
                    if (snow) {
                        flags |= ClientColumnSample.FLAG_SNOW;
                    }
                    topBlock = capId;
                    surfaceY = cursor + 1;
                    cursor = cursor + 1;
                }
            }
        }

        // At coarse steps (>= 4 blocks per cell), single sampled structures and trees extrude into
        // oversized floating prisms; emit terrain/water/snow only so distant hills retain clean contour.
        boolean emitDetails = step < 4;
        if (emitDetails && validRuns) {
            for (int k = 0; k < runCount; k++) {
                int rIdx = (runFrom + k) * 3;
                int rBot = Math.max(cursor, runs.get(rIdx));
                int rTop = Math.min(maxY - 1, runs.get(rIdx + 1));
                if (rTop <= rBot) {
                    continue;
                }
                int rBlock = resolveBlockId(runs.get(rIdx + 2), airBlockId);
                if (rBlock != airBlockId) {
                    buf.emitRun(rBot, rTop, rBlock, FLUID_SOLID, airBlockId);
                }
                cursor = rTop;
            }
        }

        int crownBottom = cols.get(base + COL_CROWN_BOTTOM);
        int crownTop = Math.min(maxY - 1, cols.get(base + COL_CROWN_TOP));
        int treeHeight = 0;
        if (emitDetails && crownBottom != Integer.MIN_VALUE && crownTop > Math.max(cursor, crownBottom)) {
            int cBot = Math.max(cursor, crownBottom);
            int rawTrunk = cols.get(base + COL_TRUNK);
            if (rawTrunk >= 0 && cBot > cursor) {
                int trunkId = resolveBlockId(rawTrunk, airBlockId);
                if (trunkId != airBlockId) {
                    buf.emitRun(cursor, cBot, trunkId, FLUID_SOLID, airBlockId);
                }
            }
            int foliageId = resolveBlockId(cols.get(base + COL_FOLIAGE), airBlockId);
            if (foliageId != airBlockId) {
                buf.emitRun(cBot, crownTop, foliageId, FLUID_SOLID, airBlockId);
                flags |= ClientColumnSample.FLAG_TREE_HERE;
                treeHeight = crownTop - cBot;
            }
        }

        if (fluid == FLUID_SOLID) {
            fluidY = surfaceY;
        }
        PredictionColumnVolume volume = new PredictionColumnVolume(buf.outRuns, buf.outLen);
        return new ClientColumnSample(
                surfaceY, fluidY, biomeIdx, topBlock,
                0, 0, 0, treeHeight,
                fluid, flags, 0,
                soilId, rockId,
                ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN,
                ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN,
                volume
        );
    }

    private boolean isSnowBlock(int blockId) {
        return blockId == snowBlockId || blockId == snowLayerBlockId || blockId == powderSnowBlockId;
    }

    private boolean isThinCapState(int stateId) {
        if (stateId < 0 || stateId >= stateSkipThinCap.length()) {
            return false;
        }
        return stateSkipThinCap.get(stateId) == 1;
    }

    private int resolveBlockId(int stateId, int fallbackId) {
        if (stateId < 0 || stateId >= stateToBlockId.length()) {
            return fallbackId;
        }
        int cached = stateToBlockId.get(stateId);
        if (cached >= 0) {
            return cached;
        }
        String raw = session.stateString(stateId);
        int id = fallbackId;
        int thinCap = 0;
        if (raw != null && !raw.isEmpty()) {
            int bracket = raw.indexOf('[');
            String name = bracket > 0 ? raw.substring(0, bracket) : raw;
            if (name.startsWith("terraintool:")) {
                String path = name.substring("terraintool:".length());
                Block mapped = mapTerrainToolBlock(path);
                id = BuiltInRegistries.BLOCK.getId(mapped);
                if (path.endsWith("_layer") && isThinLayerProperty(raw, bracket)) {
                    thinCap = 1;
                }
            } else {
                // Always enable SRTG's built-in 1.21+ -> 1.20.1 vanilla substitution fallback.
                BlockState state = SrtgNativeBridge.parseState(raw, true);
                Block block = state.getBlock();
                if (block != Blocks.AIR || name.equals("minecraft:air")) {
                    id = BuiltInRegistries.BLOCK.getId(block);
                } else {
                    ResourceLocation rl = ResourceLocation.tryParse(name);
                    if (rl != null) {
                        var found = BuiltInRegistries.BLOCK.getOptional(rl);
                        if (found.isPresent()) {
                            id = BuiltInRegistries.BLOCK.getId(found.get());
                        }
                    }
                }
            }
        }
        stateSkipThinCap.set(stateId, thinCap);
        stateToBlockId.compareAndSet(stateId, -1, id);
        return id;
    }

    private static boolean isThinLayerProperty(String raw, int bracket) {
        if (bracket < 0) {
            return true;
        }
        int layersIdx = raw.indexOf("layers=", bracket);
        if (layersIdx < 0) {
            return false;
        }
        int digitIdx = layersIdx + "layers=".length();
        if (digitIdx >= raw.length()) {
            return false;
        }
        char c = raw.charAt(digitIdx);
        return c >= '1' && c <= '3';
    }

    private static Block mapTerrainToolBlock(String path) {
        return switch (path) {
            // 13 full-height ground layers (PredictionVoxySource uses defaultBlockState(), where *_layer is 2/16 tall).
            case "andesite_layer" -> Blocks.ANDESITE;
            case "coarse_dirt_layer" -> Blocks.COARSE_DIRT;
            case "dirt_layer" -> Blocks.DIRT;
            case "grass_layer" -> Blocks.GRASS_BLOCK;
            case "gravel_layer" -> Blocks.GRAVEL;
            case "moss_layer" -> Blocks.MOSS_BLOCK;
            case "mud_layer" -> Blocks.MUD;
            case "podzol_layer" -> Blocks.PODZOL;
            case "red_sand_layer" -> Blocks.RED_SAND;
            case "sand_layer" -> Blocks.SAND;
            case "smooth_basalt_layer" -> Blocks.SMOOTH_BASALT;
            case "stone_layer" -> Blocks.STONE;
            case "tuff_layer" -> Blocks.TUFF;
            // 24 foliage blocks -> vanilla 1.20.1 leaves (avoids missing/opaque-black foliage textures in coarse LODs).
            case "acacia_foliage" -> Blocks.ACACIA_LEAVES;
            case "aspen_foliage", "birch_foliage", "yellow_poplar_foliage" -> Blocks.BIRCH_LEAVES;
            case "azalea_foliage" -> Blocks.AZALEA_LEAVES;
            case "cherry_foliage" -> Blocks.CHERRY_LEAVES;
            case "dark_oak_foliage" -> Blocks.DARK_OAK_LEAVES;
            case "fan_palm_foliage", "jungle_foliage", "palm_foliage" -> Blocks.JUNGLE_LEAVES;
            case "fir_foliage", "juniper_foliage", "larch_foliage", "pine_foliage", "spruce_foliage" -> Blocks.SPRUCE_LEAVES;
            case "mangrove_foliage" -> Blocks.MANGROVE_LEAVES;
            case "beech_foliage", "hawthorn_foliage", "maple_foliage", "oak_foliage",
                    "orange_poplar_foliage", "pale_oak_foliage", "red_poplar_foliage", "willow_foliage" -> Blocks.OAK_LEAVES;
            // 10 branch + 10 fallen_log variants -> vanilla 1.20.1 logs.
            case "acacia_branch", "acacia_fallen_log" -> Blocks.ACACIA_LOG;
            case "birch_branch", "birch_fallen_log" -> Blocks.BIRCH_LOG;
            case "cherry_branch", "cherry_fallen_log" -> Blocks.CHERRY_LOG;
            case "dark_oak_branch", "dark_oak_fallen_log" -> Blocks.DARK_OAK_LOG;
            case "jungle_branch", "jungle_fallen_log" -> Blocks.JUNGLE_LOG;
            case "mangrove_branch", "mangrove_fallen_log" -> Blocks.MANGROVE_LOG;
            case "spruce_branch", "spruce_fallen_log" -> Blocks.SPRUCE_LOG;
            case "oak_branch", "oak_fallen_log", "pale_oak_branch", "pale_oak_fallen_log",
                    "poplar_branch", "poplar_fallen_log" -> Blocks.OAK_LOG;
            // Thin flora, saplings, litter, moss carpets, vines, and small cacti become air in LOD columns.
            default -> Blocks.AIR;
        };
    }

    private static int clamp(int value, int min, int max) {
        return value < min ? min : Math.min(value, max);
    }

    @Override
    public void close() {
        session.close();
    }

    private static final class Scratch {
        ByteBuffer colsBuf;
        IntBuffer colsInts;
        int colsCapInts;
        ByteBuffer runsBuf;
        IntBuffer runsInts;
        int runsCapInts;
        int[] outRuns = new int[64];
        int outLen;

        void ensureCols(int ints) {
            if (colsCapInts >= ints) {
                return;
            }
            colsCapInts = Math.max(ints, Math.max(16, colsCapInts * 2));
            colsBuf = ByteBuffer.allocateDirect(colsCapInts * 4).order(ByteOrder.nativeOrder());
            colsInts = colsBuf.asIntBuffer();
        }

        void ensureRuns(int ints) {
            if (runsCapInts >= ints) {
                return;
            }
            runsCapInts = Math.max(ints, Math.max(64, runsCapInts * 2));
            runsBuf = ByteBuffer.allocateDirect(runsCapInts * 4).order(ByteOrder.nativeOrder());
            runsInts = runsBuf.asIntBuffer();
        }

        void resetRunBuilder() {
            outLen = 0;
        }

        void emitRun(int lo, int hi, int blockId, int fluidKind, int airId) {
            if (hi <= lo || blockId < 0 || blockId == airId) {
                return;
            }
            if (outLen > 0) {
                int prevTop = outRuns[outLen - 3];
                int prevBlock = outRuns[outLen - 2];
                int prevFluid = outRuns[outLen - 1];
                if (lo < prevTop) {
                    lo = prevTop;
                    if (hi <= lo) {
                        return;
                    }
                }
                if (lo == prevTop && prevBlock == blockId && prevFluid == fluidKind) {
                    outRuns[outLen - 3] = hi;
                    return;
                }
            }
            if (outLen >= MAX_VOLUME_RUNS * 4) {
                return;
            }
            if (outLen + 4 > outRuns.length) {
                outRuns = Arrays.copyOf(outRuns, Math.min(MAX_VOLUME_RUNS * 4, outRuns.length * 2));
            }
            outRuns[outLen++] = lo;
            outRuns[outLen++] = hi;
            outRuns[outLen++] = blockId;
            outRuns[outLen++] = fluidKind;
        }
    }
}
