package dev.xantha.vss.compat.srtg;

import com.google.gson.JsonParser;
import dev.xantha.vss.common.VSSLogger;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;

/**
 * Soft-reflection bridge to Sprez's Realistic Terrain Generator (mod id {@code terraintool}).
 * Keeps SRTG strictly optional at runtime and never embeds or alters SRTG code or natives.
 */
public final class SrtgNativeBridge {
    public static final String GENERATOR_CLASS = "dev.terraintool.world.ContinentsChunkGenerator";
    public static final String BACKEND_ID = "srtg:continents";
    public static final int BACKEND_REVISION = 1;
    public static final int INTS_PER_COLUMN = 16;
    public static final int FAILED = Integer.MIN_VALUE;

    private static volatile Handles handles;
    private static volatile boolean lookupFailed;

    private SrtgNativeBridge() {
    }

    public static boolean isSrtgGenerator(ChunkGenerator generator) {
        return generator != null && GENERATOR_CLASS.equals(generator.getClass().getName());
    }

    public static String captureDefinition(ChunkGenerator generator) {
        Handles h = handles();
        if (h == null) {
            return null;
        }
        try {
            // Prefer the exact definition persisted in the world save so prediction matches existing chunks.
            Path worldDir = (Path) h.worldDirField.get(null);
            if (worldDir != null) {
                Path keptFile = (Path) h.keptFileMethod.invoke(null, worldDir);
                if (keptFile != null && Files.exists(keptFile)) {
                    String kept = Files.readString(keptFile, StandardCharsets.UTF_8);
                    return (String) h.asKeptMethod.invoke(null, kept);
                }
            }
            Object lib = h.nativeGetMethod.invoke(null);
            if (lib == null) {
                return null;
            }
            String definition = (String) h.newWorldDefinitionMethod.invoke(null, lib);
            Optional<?> settings = (Optional<?>) h.generatorSettingsMethod.invoke(generator);
            if (settings != null && settings.isPresent()) {
                definition = (String) h.settingsApplyMethod.invoke(settings.get(), definition);
            }
            return definition;
        } catch (Throwable failure) {
            VSSLogger.warn("VSS SRTG compat failed to capture world definition", failure);
            return null;
        }
    }

    public static int[] captureHeights(ChunkGenerator generator) {
        int minY = generator.getMinY();
        int height = generator.getGenDepth();
        Handles h = handles();
        if (h != null) {
            try {
                Object current = h.terrainWorldCurrentMethod.invoke(null);
                if (current != null) {
                    minY = h.terrainWorldMinYField.getInt(current);
                    height = h.terrainWorldHeightField.getInt(current);
                }
            } catch (Throwable ignored) {
                // Fall back to generator heights.
            }
        }
        return new int[]{minY, height};
    }

    public static String extractTerrainMode(String definitionJson) {
        try {
            var root = JsonParser.parseString(definitionJson).getAsJsonObject();
            if (root.has("terrain") && root.get("terrain").isJsonPrimitive()) {
                return root.get("terrain").getAsString();
            }
        } catch (Throwable ignored) {
            // Default below.
        }
        return "blocky";
    }

    public static Session openOrBorrow(String definitionJson, long seed, int minY, int height) {
        Handles h = requireHandles();
        try {
            boolean vanilla = "vanilla".equals(extractTerrainMode(definitionJson));
            // In singleplayer the integrated server already owns a TerrainWorld with the computed continent cache.
            // Borrow it without transferring ownership so the client pays zero extra startup cost or RAM.
            Object current = h.terrainWorldCurrentMethod.invoke(null);
            if (current != null
                    && h.terrainWorldSeedField.getLong(current) == seed
                    && h.terrainWorldMinYField.getInt(current) == minY
                    && h.terrainWorldHeightField.getInt(current) == height) {
                Object lib = h.nativeGetMethod.invoke(null);
                long borrowedHandle = h.terrainWorldHandleField.getLong(current);
                if (lib != null && borrowedHandle != 0L) {
                    boolean active = (Boolean) h.terrainWorldEnterMethod.invoke(current);
                    if (active) {
                        h.terrainWorldExitMethod.invoke(current);
                        VSSLogger.info("VSS SRTG compat borrowing active integrated-server TerrainWorld handle");
                        return new Session(h, lib, borrowedHandle, vanilla, current);
                    }
                }
            }
            return open(definitionJson, seed, minY, height);
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("Failed to open SRTG native world handle", failure);
        }
    }

    public static Session open(String definitionJson, long seed, int minY, int height) {
        Handles h = requireHandles();
        try {
            String problem = (String) h.nativeProblemMethod.invoke(null);
            if (problem != null) {
                throw new IllegalStateException("SRTG native library unavailable: " + problem);
            }
            Object lib = h.nativeGetMethod.invoke(null);
            if (lib == null) {
                throw new IllegalStateException("SRTG native library returned null");
            }
            long handle = (Long) h.nativeOpenMethod.invoke(lib, definitionJson, seed, minY, height);
            if (handle == 0L) {
                String error = (String) h.nativeLastErrorMethod.invoke(lib);
                throw new IllegalStateException("SRTG native open failed: " + error);
            }
            boolean vanilla = "vanilla".equals(extractTerrainMode(definitionJson));
            return new Session(h, lib, handle, vanilla, null);
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("Failed to open SRTG native world handle", failure);
        }
    }

    public static BlockState parseState(String stateString, boolean vanilla) {
        Handles h = handles();
        if (h != null) {
            try {
                BlockState parsed = (BlockState) h.substitutesParseMethod.invoke(null, stateString, vanilla);
                if (parsed != null) {
                    return parsed;
                }
            } catch (Throwable ignored) {
                // Fall back to block-id lookup below.
            }
        }
        return Blocks.AIR.defaultBlockState();
    }

    private static Handles requireHandles() {
        Handles h = handles();
        if (h == null) {
            throw new IllegalStateException("SRTG (terraintool) runtime classes are unavailable");
        }
        return h;
    }

    private static Handles handles() {
        Handles cached = handles;
        if (cached != null) {
            return cached;
        }
        if (lookupFailed) {
            return null;
        }
        synchronized (SrtgNativeBridge.class) {
            if (handles != null) {
                return handles;
            }
            if (lookupFailed) {
                return null;
            }
            try {
                ClassLoader loader = SrtgNativeBridge.class.getClassLoader();
                Class<?> generatorClass = Class.forName(GENERATOR_CLASS, false, loader);
                Class<?> settingsClass = Class.forName("dev.terraintool.world.ContinentsSettings", false, loader);
                Class<?> nativeClass = Class.forName("dev.terraintool.world.Native", false, loader);
                Class<?> terrainWorldClass = Class.forName("dev.terraintool.world.TerrainWorld", false, loader);
                Class<?> keptClass = Class.forName("dev.terraintool.world.KeptDefinition", false, loader);
                Class<?> substitutesClass = Class.forName("dev.terraintool.world.Substitutes", false, loader);

                Field worldDirField = terrainWorldClass.getDeclaredField("worldDir");
                worldDirField.setAccessible(true);
                Field terrainWorldHandleField = terrainWorldClass.getDeclaredField("handle");
                terrainWorldHandleField.setAccessible(true);
                Method terrainWorldEnterMethod = terrainWorldClass.getDeclaredMethod("enter");
                terrainWorldEnterMethod.setAccessible(true);
                Method terrainWorldExitMethod = terrainWorldClass.getDeclaredMethod("exit");
                terrainWorldExitMethod.setAccessible(true);

                Handles resolved = new Handles(
                        generatorClass.getMethod("settings"),
                        settingsClass.getMethod("apply", String.class),
                        settingsClass.getMethod("asKept", String.class),
                        keptClass.getMethod("file", Path.class),
                        terrainWorldClass.getMethod("current"),
                        terrainWorldClass.getMethod("newWorldDefinition", nativeClass),
                        worldDirField,
                        terrainWorldClass.getField("seed"),
                        terrainWorldClass.getField("minY"),
                        terrainWorldClass.getField("height"),
                        terrainWorldHandleField,
                        terrainWorldEnterMethod,
                        terrainWorldExitMethod,
                        nativeClass.getMethod("get"),
                        nativeClass.getMethod("problem"),
                        nativeClass.getMethod("lastError"),
                        nativeClass.getMethod("open", String.class, long.class, int.class, int.class),
                        nativeClass.getMethod("close", long.class),
                        nativeClass.getMethod("stateCount"),
                        nativeClass.getMethod("stateString", int.class),
                        nativeClass.getMethod("biomeCount"),
                        nativeClass.getMethod("biomeName", int.class),
                        nativeClass.getMethod("lod", long.class, int.class, int.class, int.class, int.class,
                                ByteBuffer.class, ByteBuffer.class),
                        substitutesClass.getMethod("parse", String.class, boolean.class)
                );
                handles = resolved;
                return resolved;
            } catch (Throwable failure) {
                lookupFailed = true;
                VSSLogger.warn("VSS SRTG compat unavailable: " + failure.getMessage());
                return null;
            }
        }
    }

    public static final class Session implements AutoCloseable {
        private final Handles h;
        private final Object lib;
        private final long handle;
        private final boolean vanilla;
        private final Object borrowedTerrainWorld;
        private final int stateCount;
        private final String[] biomeNames;
        private boolean closed;
        private int activeUsers;

        private Session(Handles h, Object lib, long handle, boolean vanilla, Object borrowedTerrainWorld)
                throws ReflectiveOperationException {
            this.h = h;
            this.lib = lib;
            this.handle = handle;
            this.vanilla = vanilla;
            this.borrowedTerrainWorld = borrowedTerrainWorld;
            this.stateCount = (Integer) h.nativeStateCountMethod.invoke(lib);
            int biomeCount = (Integer) h.nativeBiomeCountMethod.invoke(lib);
            String[] names = new String[Math.max(0, biomeCount)];
            for (int i = 0; i < names.length; i++) {
                names[i] = (String) h.nativeBiomeNameMethod.invoke(lib, i);
            }
            this.biomeNames = names;
        }

        public boolean borrowed() {
            return borrowedTerrainWorld != null;
        }

        public boolean vanilla() {
            return vanilla;
        }

        public int stateCount() {
            return stateCount;
        }

        public String[] biomeNames() {
            return biomeNames;
        }

        public String stateString(int stateId) {
            try {
                return (String) h.nativeStateStringMethod.invoke(lib, stateId);
            } catch (Throwable failure) {
                throw new IllegalStateException("Failed to read SRTG state " + stateId, failure);
            }
        }

        public String lastError() {
            try {
                return (String) h.nativeLastErrorMethod.invoke(lib);
            } catch (Throwable ignored) {
                return "unknown";
            }
        }

        public int lod(int originX, int originZ, int size, int step, ByteBuffer columnsBuf, ByteBuffer runsBuf) {
            synchronized (this) {
                if (closed) {
                    throw new java.util.concurrent.CancellationException("SRTG native session closed");
                }
                activeUsers++;
            }
            boolean enteredBorrowed = false;
            try {
                if (borrowedTerrainWorld != null) {
                    enteredBorrowed = (Boolean) h.terrainWorldEnterMethod.invoke(borrowedTerrainWorld);
                    if (!enteredBorrowed) {
                        throw new java.util.concurrent.CancellationException("SRTG TerrainWorld closed");
                    }
                }
                return (Integer) h.nativeLodMethod.invoke(lib, handle, originX, originZ, size, step, columnsBuf, runsBuf);
            } catch (java.util.concurrent.CancellationException cancelled) {
                throw cancelled;
            } catch (Throwable failure) {
                throw new IllegalStateException("SRTG native lod call failed at " + originX + "," + originZ, failure);
            } finally {
                if (enteredBorrowed) {
                    try {
                        h.terrainWorldExitMethod.invoke(borrowedTerrainWorld);
                    } catch (Throwable ignored) {
                        // Nothing safe to do on exit failure.
                    }
                }
                synchronized (this) {
                    activeUsers--;
                    if (closed && activeUsers == 0) {
                        closeNative();
                    }
                }
            }
        }

        @Override
        public void close() {
            boolean closeNow;
            synchronized (this) {
                if (closed) {
                    return;
                }
                closed = true;
                closeNow = activeUsers == 0;
            }
            if (closeNow) {
                closeNative();
            }
        }

        private void closeNative() {
            if (borrowedTerrainWorld != null) {
                return;
            }
            try {
                h.nativeCloseMethod.invoke(lib, handle);
            } catch (Throwable failure) {
                VSSLogger.warn("VSS SRTG compat failed to close native handle", failure);
            }
        }
    }

    private record Handles(
            Method generatorSettingsMethod,
            Method settingsApplyMethod,
            Method asKeptMethod,
            Method keptFileMethod,
            Method terrainWorldCurrentMethod,
            Method newWorldDefinitionMethod,
            Field worldDirField,
            Field terrainWorldSeedField,
            Field terrainWorldMinYField,
            Field terrainWorldHeightField,
            Field terrainWorldHandleField,
            Method terrainWorldEnterMethod,
            Method terrainWorldExitMethod,
            Method nativeGetMethod,
            Method nativeProblemMethod,
            Method nativeLastErrorMethod,
            Method nativeOpenMethod,
            Method nativeCloseMethod,
            Method nativeStateCountMethod,
            Method nativeStateStringMethod,
            Method nativeBiomeCountMethod,
            Method nativeBiomeNameMethod,
            Method nativeLodMethod,
            Method substitutesParseMethod
    ) {
    }
}
