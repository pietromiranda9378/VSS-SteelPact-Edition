package dev.xantha.vss.compat.srtg;

import dev.xantha.vss.api.worldgen.TerrainSnapshots;

/** Server-safe registration entry point for SRTG ({@code terraintool}) LOD snapshots. */
public final class SrtgCompat {
    private SrtgCompat() {
    }

    public static void registerServer() {
        TerrainSnapshots.register(SrtgSnapshotProvider.INSTANCE);
    }

    public static void registerClient() {
        SrtgCompatClient.register();
    }
}
