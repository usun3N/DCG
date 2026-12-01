package io.github.usun3n.dcm.client;

import io.github.usun3n.dcm.DcmMod;
import io.github.usun3n.dcm.config.DcmClientConfig;
import io.github.usun3n.dcm.mixin.client.ClientPacketListenerAccessor;
import io.github.usun3n.dcm.net.ClientBridge;
import io.github.usun3n.dcm.net.DcmMessages;
import io.github.usun3n.dcm.net.DcmNetwork;
import java.io.IOException;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.InputEvent;
import net.minecraftforge.client.event.RegisterClientCommandsEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.level.ChunkEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import org.jetbrains.annotations.Nullable;

/**
 * Client entry: handshake, feature A cache, and the worker. Only loaded on the physical client.
 */
public final class DcmClient implements ClientBridge {
    private static final DcmClient INSTANCE = new DcmClient();

    private final Minecraft mc = Minecraft.getInstance();
    @Nullable
    private ClientCache cache;
    @Nullable
    private WorkerManager worker;

    private DcmClient() {
    }

    public static void init(FMLJavaModLoadingContext context) {
        ClientBridge.install(INSTANCE);
        MinecraftForge.EVENT_BUS.register(new Events());
    }

    // ------------------------------------------------------------------ messages (main thread)

    @Override
    public void onHello(DcmMessages.Hello m) {
        reset();
        if (m.protocol() != DcmNetwork.PROTOCOL_INT) {
            DcmMod.LOGGER.warn("[DCM] server protocol {} != {}", m.protocol(), DcmNetwork.PROTOCOL_INT);
            return;
        }
        boolean cacheOn = (m.features() & DcmMessages.Hello.FEATURE_CACHE) != 0 && m.streamDistanceCap() > 0;
        int sd = 0;
        if (cacheOn) {
            sd = Math.min(m.streamDistanceCap(), mc.options.renderDistance().get());
            try {
                cache = ClientCache.open(m.worldId(), m.dataVersion(), sd, m.trackDistance());
                ClientStreamState.setStreamDistance(sd);
                resizeChunkStorage();
            } catch (IOException e) {
                DcmMod.LOGGER.error("[DCM] could not open chunk cache", e);
                cacheOn = false;
                sd = 0;
            }
        }
        boolean workerOn = (m.features() & DcmMessages.Hello.FEATURE_TASKS) != 0 && DcmClientConfig.WORKER_ENABLED.get();
        DcmNetwork.sendToServer(new DcmMessages.HelloReply(DcmNetwork.PROTOCOL_INT, cacheOn, sd, workerOn,
                WorkerManager.maxThreads(), DcmClientConfig.WORKER_MEMORY_MB.get()));
        if (workerOn) {
            worker = new WorkerManager(m);
            worker.begin();
        }
    }

    private void resizeChunkStorage() {
        if (mc.level != null && mc.getConnection() != null) {
            int serverRadius = ((ClientPacketListenerAccessor) mc.getConnection()).dcm$getServerChunkRadius();
            mc.level.getChunkSource().updateViewRadius(serverRadius);
        }
    }

    @Override
    public void onVerdict(DcmMessages.FingerprintVerdict m) {
        if (worker != null) {
            worker.onVerdict(m);
        }
    }

    @Override
    public void onBundleChunk(DcmMessages.BundleChunk m) {
        if (worker != null) {
            worker.onBundleChunk(m);
        }
    }

    @Override
    public void onManifest(DcmMessages.Manifest m) {
        if (cache != null) {
            cache.onManifest(m);
        }
    }

    @Override
    public void onBlob(DcmMessages.Blob m) {
        if (cache != null) {
            cache.onBlob(m);
        }
    }

    @Override
    public void onAssign(DcmMessages.Assign m) {
        if (worker != null) {
            worker.onAssign(m);
        } else {
            DcmNetwork.sendToServer(new DcmMessages.TaskDecline(m.taskId(), m.lease(), DcmMessages.TaskDecline.WORKER_DOWN));
        }
    }

    @Override
    public void onDownloadFragment(DcmMessages.DownloadFragment m) {
        if (worker != null) {
            worker.onDownloadFragment(m);
        }
    }

    @Override
    public void onRevoke(DcmMessages.LeaseRevoke m) {
        if (worker != null) {
            worker.onRevoke(m);
        }
    }

    private void reset() {
        if (cache != null) {
            cache.close();
            cache = null;
        }
        if (worker != null) {
            worker.close();
            worker = null;
        }
        ClientStreamState.reset();
    }

    // ------------------------------------------------------------------ Forge events

    public static final class Events {
        @net.minecraftforge.eventbus.api.SubscribeEvent
        public void onTick(TickEvent.ClientTickEvent e) {
            if (e.phase != TickEvent.Phase.END) {
                return;
            }
            if (INSTANCE.cache != null) {
                INSTANCE.cache.tick();
            }
            if (INSTANCE.worker != null) {
                INSTANCE.worker.tick();
            }
        }

        @net.minecraftforge.eventbus.api.SubscribeEvent
        public void onLogout(ClientPlayerNetworkEvent.LoggingOut e) {
            INSTANCE.reset();
        }

        @net.minecraftforge.eventbus.api.SubscribeEvent
        public void onChunkLoad(ChunkEvent.Load e) {
            if (e.getLevel().isClientSide() && INSTANCE.cache != null) {
                INSTANCE.cache.onChunkLoad(e.getChunk().getPos().toLong());
            }
        }

        @net.minecraftforge.eventbus.api.SubscribeEvent
        public void onChunkUnload(ChunkEvent.Unload e) {
            if (e.getLevel().isClientSide() && INSTANCE.cache != null) {
                INSTANCE.cache.onChunkUnload(e.getChunk().getPos().toLong());
            }
        }

        @net.minecraftforge.eventbus.api.SubscribeEvent
        public void onKey(InputEvent.Key e) {
            if (INSTANCE.worker != null) {
                INSTANCE.worker.noteInput();
            }
        }

        @net.minecraftforge.eventbus.api.SubscribeEvent
        public void onClientCommands(RegisterClientCommandsEvent e) {
            e.getDispatcher().register(Commands.literal("dcmc").executes(ctx -> {
                ctx.getSource().sendSuccess(() -> Component.literal("[DCM] stream distance " + ClientStreamState.streamDistance()), false);
                if (INSTANCE.cache != null) {
                    String s = INSTANCE.cache.statsLine();
                    ctx.getSource().sendSuccess(() -> Component.literal("  " + s), false);
                }
                String w = INSTANCE.worker == null ? "worker: off" : INSTANCE.worker.statusLine();
                ctx.getSource().sendSuccess(() -> Component.literal("  " + w), false);
                return 1;
            }));
        }
    }
}
