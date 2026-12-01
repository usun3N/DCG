package io.github.usun3n.dcm;

import com.mojang.logging.LogUtils;
import io.github.usun3n.dcm.config.DcmClientConfig;
import io.github.usun3n.dcm.config.DcmServerConfig;
import io.github.usun3n.dcm.mixin.ChunkMapAccessor;
import io.github.usun3n.dcm.net.DcmNetwork;
import net.minecraft.server.level.ServerLevel;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.event.lifecycle.FMLCommonSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import org.slf4j.Logger;

/**
 * Entry point. One jar runs in three modes (spec §1.3): server, client, worker.
 */
@Mod(DcmMod.MOD_ID)
public final class DcmMod {
    public static final String MOD_ID = "dcm";
    public static final Logger LOGGER = LogUtils.getLogger();

    public DcmMod(FMLJavaModLoadingContext context) {
        DcmMode mode = DcmMode.current();
        LOGGER.info("[DCM] loading in {} mode", mode);

        context.registerConfig(ModConfig.Type.SERVER, DcmServerConfig.SPEC, "dcm-server.toml");
        context.registerConfig(ModConfig.Type.CLIENT, DcmClientConfig.SPEC, "dcm-client.toml");

        DcmNetwork.init();
        context.getModEventBus().addListener(this::commonSetup);
        MinecraftForge.EVENT_BUS.register(new DcmServerEvents());
        MinecraftForge.EVENT_BUS.addListener(this::onServerStarted);
    }

    private void commonSetup(FMLCommonSetupEvent event) {
        event.enqueueWork(DcmNetwork::registerMessages);
    }

    private void onServerStarted(ServerStartedEvent event) {
        // Smoke test for the mixin/refmap pipeline: read ChunkMap's private view distance.
        for (ServerLevel level : event.getServer().getAllLevels()) {
            int viewDistance = ((ChunkMapAccessor) level.getChunkSource().chunkMap).dcm$getViewDistance();
            LOGGER.info("[DCM] {} chunk map view distance = {}", level.dimension().location(), viewDistance);
        }
    }
}
