package dev.xantha.vss.compat.srtg;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.xantha.vss.api.worldgen.TerrainSnapshot;
import dev.xantha.vss.api.worldgen.TerrainSnapshotContext;
import dev.xantha.vss.api.worldgen.TerrainSnapshotProvider;
import dev.xantha.vss.common.VSSLogger;
import java.util.Optional;

/**
 * Server-side snapshot provider for Sprez's Realistic Terrain Generator ({@code terraintool}).
 * Publishes the exact active world definition so clients run SRTG's native LOD sampler directly.
 */
public final class SrtgSnapshotProvider implements TerrainSnapshotProvider {
    public static final SrtgSnapshotProvider INSTANCE = new SrtgSnapshotProvider();

    private SrtgSnapshotProvider() {
    }

    @Override
    public String id() {
        return SrtgNativeBridge.BACKEND_ID;
    }

    @Override
    public int priority() {
        return 100;
    }

    @Override
    public Optional<TerrainSnapshot> capture(TerrainSnapshotContext context) {
        if (!SrtgNativeBridge.isSrtgGenerator(context.generator())) {
            return Optional.empty();
        }
        String definition = SrtgNativeBridge.captureDefinition(context.generator());
        if (definition == null || definition.isEmpty()) {
            VSSLogger.warn("VSS SRTG compat detected ContinentsChunkGenerator but could not read world definition");
            return Optional.empty();
        }
        int[] heights = SrtgNativeBridge.captureHeights(context.generator());
        String terrainMode = SrtgNativeBridge.extractTerrainMode(definition);

        JsonObject parameters = new JsonObject();
        parameters.addProperty("schema", 1);
        parameters.addProperty("minY", heights[0]);
        parameters.addProperty("height", heights[1]);
        parameters.addProperty("terrain", terrainMode);
        parameters.add("definition", JsonParser.parseString(definition));
        VSSLogger.info("VSS SRTG compat published LOD snapshot (terrain=" + terrainMode
                + ", minY=" + heights[0] + ", height=" + heights[1]
                + ", definitionBytes=" + definition.length() + ")");
        return Optional.of(TerrainSnapshot.lod(SrtgNativeBridge.BACKEND_ID, SrtgNativeBridge.BACKEND_REVISION, parameters));
    }
}
