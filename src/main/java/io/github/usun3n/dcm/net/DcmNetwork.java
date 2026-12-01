package io.github.usun3n.dcm.net;

import io.github.usun3n.dcm.DcmMod;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.simple.SimpleChannel;

/**
 * The {@code dcm:main} channel (spec §7).
 *
 * <p>1.20.1 has no configuration phase: the handshake ({@code DcmHello}/{@code DcmHelloReply})
 * goes in the login phase as login packets; everything else is play phase.
 * Payload limits: 32767 B server-bound, 1 MiB client-bound — uploads are always fragmented.
 */
public final class DcmNetwork {
    /** Bump on any incompatible packet change. Also part of the fingerprint (spec §3.1). */
    public static final String PROTOCOL = "1";

    public static final int MAX_SERVERBOUND_PAYLOAD = 32767;
    public static final int MAX_CLIENTBOUND_PAYLOAD = 1 << 20;
    /** Fragment body size for UploadFragment (spec §7.4). */
    public static final int UPLOAD_FRAGMENT_BYTES = 30_000;

    public static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            ResourceLocation.fromNamespaceAndPath(DcmMod.MOD_ID, "main"),
            () -> PROTOCOL,
            PROTOCOL::equals,
            PROTOCOL::equals);

    private static int nextId;

    private DcmNetwork() {
    }

    /** Forces class init so the channel is created during mod construction. */
    public static void init() {
    }

    public static void registerMessages() {
        // Messages are added per milestone (M1: feature A, M2: handshake/bundle, M3: B1 tasks).
    }

    static int nextId() {
        return nextId++;
    }
}
