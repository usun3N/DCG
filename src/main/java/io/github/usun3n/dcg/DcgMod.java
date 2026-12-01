package io.github.usun3n.dcg;

import com.mojang.logging.LogUtils;
import io.github.usun3n.dcg.config.DcgClientConfig;
import io.github.usun3n.dcg.config.DcgServerConfig;
import io.github.usun3n.dcg.net.DcgNetwork;
import io.github.usun3n.dcg.worker.WorkerRuntime;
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
@Mod(DcgMod.MOD_ID)
public final class DcgMod {
    public static final String MOD_ID = "dcg";
    public static final Logger LOGGER = LogUtils.getLogger();

    public DcgMod(FMLJavaModLoadingContext context) {
        DcgMode mode = DcgMode.current();
        LOGGER.info("[DCG] loading in {} mode", mode);

        context.registerConfig(ModConfig.Type.SERVER, DcgServerConfig.SPEC, "dcg-server.toml");
        context.registerConfig(ModConfig.Type.CLIENT, DcgClientConfig.SPEC, "dcg-client.toml");

        DcgNetwork.init();
        context.getModEventBus().addListener(this::commonSetup);
        switch (mode) {
            case SERVER -> MinecraftForge.EVENT_BUS.register(new DcgServerEvents());
            case WORKER -> MinecraftForge.EVENT_BUS.register(new WorkerRuntime());
            case CLIENT -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT, () -> () ->
                    io.github.usun3n.dcg.client.DcgClient.init(context));
        }
    }

    private void commonSetup(FMLCommonSetupEvent event) {
        event.enqueueWork(DcgNetwork::registerMessages);
    }
}
