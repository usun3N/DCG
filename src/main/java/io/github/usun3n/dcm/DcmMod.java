package io.github.usun3n.dcm;

import com.mojang.logging.LogUtils;
import io.github.usun3n.dcm.config.DcmClientConfig;
import io.github.usun3n.dcm.config.DcmServerConfig;
import io.github.usun3n.dcm.net.DcmNetwork;
import io.github.usun3n.dcm.worker.WorkerRuntime;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.DistExecutor;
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
        switch (mode) {
            case SERVER -> MinecraftForge.EVENT_BUS.register(new DcmServerEvents());
            case WORKER -> MinecraftForge.EVENT_BUS.register(new WorkerRuntime());
            case CLIENT -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT, () -> () ->
                    io.github.usun3n.dcm.client.DcmClient.init(context));
        }
    }

    private void commonSetup(FMLCommonSetupEvent event) {
        event.enqueueWork(DcmNetwork::registerMessages);
    }
}
