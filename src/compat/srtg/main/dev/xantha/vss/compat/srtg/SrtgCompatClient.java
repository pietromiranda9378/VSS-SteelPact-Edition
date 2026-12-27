package dev.xantha.vss.compat.srtg;

import dev.xantha.vss.client.prediction.PredictionLodBackends;
import dev.xantha.vss.client.prediction.SrtgLodSource;
import dev.xantha.vss.common.VSSLogger;

/** Client-only registration for SRTG ({@code terraintool}) native LOD prediction. */
final class SrtgCompatClient {
    private SrtgCompatClient() {
    }

    static void register() {
        if (!net.minecraftforge.fml.ModList.get().isLoaded("terraintool")) {
            return;
        }
        PredictionLodBackends.register(
                SrtgNativeBridge.BACKEND_ID,
                SrtgNativeBridge.BACKEND_REVISION,
                SrtgNativeBridge.BACKEND_REVISION,
                SrtgLodSource::open
        );
        VSSLogger.info("VSS registered SRTG native LOD prediction backend (" + SrtgNativeBridge.BACKEND_ID + ")");
    }
}
