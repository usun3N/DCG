package io.github.usun3n.dcg.net;

import io.github.usun3n.dcg.net.DcgMessages.*;

/**
 * Indirection so common code never links against client-only classes. The client installs its
 * implementation during client setup; on a dedicated server the no-op default is used.
 */
public interface ClientBridge {
    ClientBridge NOOP = new ClientBridge() {
    };

    Holder HOLDER = new Holder();

    static ClientBridge get() {
        return HOLDER.bridge;
    }

    static void install(ClientBridge bridge) {
        HOLDER.bridge = bridge;
    }

    default void onHello(Hello m) {
    }

    default void onVerdict(FingerprintVerdict m) {
    }

    default void onBundleChunk(BundleChunk m) {
    }

    default void onManifest(Manifest m) {
    }

    default void onBlob(Blob m) {
    }

    default void onAssign(Assign m) {
    }

    default void onDownloadFragment(DownloadFragment m) {
    }

    default void onRevoke(LeaseRevoke m) {
    }

    final class Holder {
        volatile ClientBridge bridge = NOOP;
    }
}
