package io.github.usun3n.dcg.net;

import io.github.usun3n.dcg.DcgMod;
import io.github.usun3n.dcg.config.DcgServerConfig;
import io.github.usun3n.dcg.net.DcgMessages.*;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;

/**
 * The {@code dcg:main} channel (spec §7).
 *
 * <p>Presence is negotiated by FML during login: with {@code requireClientMod=true} a client without
 * the mod is rejected there. Everything DCG-specific (handshake, bundle, streaming, tasks) is play
 * phase. Payload limits: 32767 B server-bound, 1 MiB client-bound — uploads are always fragmented.
 */
public final class DcgNetwork {
    /** Bump on any incompatible packet change. Also part of the fingerprint (spec §3.1). */
    public static final String PROTOCOL = "2";
    public static final int PROTOCOL_INT = 2;

    public static final int MAX_SERVERBOUND_PAYLOAD = 32767;
    public static final int MAX_CLIENTBOUND_PAYLOAD = 1 << 20;
    /** Fragment body size for UploadFragment (spec §7.4). */
    public static final int UPLOAD_FRAGMENT_BYTES = 30_000;
    /** Fragment body size for DownloadFragment / BundleChunk. */
    public static final int DOWNLOAD_FRAGMENT_BYTES = 1_000_000;

    public static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            ResourceLocation.fromNamespaceAndPath(DcgMod.MOD_ID, "main"),
            () -> PROTOCOL,
            DcgNetwork::clientAcceptsServer,
            DcgNetwork::serverAcceptsClient);

    private static int nextId;

    private DcgNetwork() {
    }

    /** Clients with the mod can still join servers without it. */
    private static boolean clientAcceptsServer(String serverVersion) {
        return PROTOCOL.equals(serverVersion)
                || NetworkRegistry.ABSENT.version().equals(serverVersion)
                || NetworkRegistry.ACCEPTVANILLA.equals(serverVersion);
    }

    private static boolean serverAcceptsClient(String clientVersion) {
        if (PROTOCOL.equals(clientVersion)) {
            return true;
        }
        boolean absent = NetworkRegistry.ABSENT.version().equals(clientVersion)
                || NetworkRegistry.ACCEPTVANILLA.equals(clientVersion);
        boolean required = !DcgServerConfig.SPEC.isLoaded() || DcgServerConfig.REQUIRE_CLIENT_MOD.get();
        return absent && !required;
    }

    /** Forces class init so the channel is created during mod construction. */
    public static void init() {
    }

    public static void registerMessages() {
        // server → client
        s2c(Hello.class, Hello::encode, Hello::decode, (m, c) -> ClientBridge.get().onHello(m));
        s2c(FingerprintVerdict.class, FingerprintVerdict::encode, FingerprintVerdict::decode, (m, c) -> ClientBridge.get().onVerdict(m));
        s2c(BundleChunk.class, BundleChunk::encode, BundleChunk::decode, (m, c) -> ClientBridge.get().onBundleChunk(m));
        s2c(Manifest.class, Manifest::encode, Manifest::decode, (m, c) -> ClientBridge.get().onManifest(m));
        s2c(Blob.class, Blob::encode, Blob::decode, (m, c) -> ClientBridge.get().onBlob(m));
        s2c(Assign.class, Assign::encode, Assign::decode, (m, c) -> ClientBridge.get().onAssign(m));
        s2c(DownloadFragment.class, DownloadFragment::encode, DownloadFragment::decode, (m, c) -> ClientBridge.get().onDownloadFragment(m));
        s2c(LeaseRevoke.class, LeaseRevoke::encode, LeaseRevoke::decode, (m, c) -> ClientBridge.get().onRevoke(m));

        // client → server
        c2s(HelloReply.class, HelloReply::encode, HelloReply::decode, ServerNetHandler::onHelloReply);
        c2s(BundleRequest.class, BundleRequest::encode, BundleRequest::decode, ServerNetHandler::onBundleRequest);
        c2s(FingerprintReport.class, FingerprintReport::encode, FingerprintReport::decode, ServerNetHandler::onFingerprint);
        c2s(CacheReply.class, CacheReply::encode, CacheReply::decode, ServerNetHandler::onCacheReply);
        c2s(WorkerStatus.class, WorkerStatus::encode, WorkerStatus::decode, ServerNetHandler::onWorkerStatus);
        c2s(UploadFragment.class, UploadFragment::encode, UploadFragment::decode, ServerNetHandler::onUploadFragment);
        c2s(UploadComplete.class, UploadComplete::encode, UploadComplete::decode, ServerNetHandler::onUploadComplete);
        c2s(TaskDecline.class, TaskDecline::encode, TaskDecline::decode, ServerNetHandler::onTaskDecline);
    }

    public static void send(ServerPlayer player, Object message) {
        CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), message);
    }

    public static void sendToServer(Object message) {
        CHANNEL.sendToServer(message);
    }

    public static boolean hasMod(ServerPlayer player) {
        return CHANNEL.isRemotePresent(player.connection.connection);
    }

    private static <M> void s2c(Class<M> type, BiConsumer<M, FriendlyByteBuf> enc, Function<FriendlyByteBuf, M> dec,
                                BiConsumer<M, NetworkEvent.Context> handler) {
        CHANNEL.messageBuilder(type, nextId++, NetworkDirection.PLAY_TO_CLIENT)
                .encoder(enc).decoder(dec)
                .consumerMainThread((M msg, Supplier<NetworkEvent.Context> ctx) -> handler.accept(msg, ctx.get()))
                .add();
    }

    private static <M> void c2s(Class<M> type, BiConsumer<M, FriendlyByteBuf> enc, Function<FriendlyByteBuf, M> dec,
                                BiConsumer<M, ServerPlayer> handler) {
        CHANNEL.messageBuilder(type, nextId++, NetworkDirection.PLAY_TO_SERVER)
                .encoder(enc).decoder(dec)
                .consumerMainThread((M msg, Supplier<NetworkEvent.Context> ctx) -> {
                    ServerPlayer sender = ctx.get().getSender();
                    if (sender != null) {
                        handler.accept(msg, sender);
                    }
                })
                .add();
    }
}
