package io.github.usun3n.dcg.client;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

/**
 * Jars that are not ordinary mods but that other mods need to load at all: language providers (GML, KFF...),
 * libraries, and mod locators / transformation services (Sinytra Connector). They do not show up in the
 * server's mod id list, so the worker sync copies them from the client's mods folder unconditionally.
 */
final class InfrastructureJars {
    static final Set<String> MOD_TYPES = Set.of("LANGPROVIDER", "LIBRARY", "GAMELIBRARY");
    static final List<String> SERVICES = List.of(
            "META-INF/services/net.minecraftforge.forgespi.language.IModLanguageProvider",
            "META-INF/services/net.minecraftforge.forgespi.locating.IModLocator",
            "META-INF/services/net.minecraftforge.forgespi.locating.IDependencyLocator",
            "META-INF/services/cpw.mods.modlauncher.api.ITransformationService");

    private static final List<String> CLIENT_ONLY_JAR_MARKERS = List.of(
            "optifine", "oculus", "iris", "embeddium", "rubidium", "sodium", "vulkanmod",
            "essential", "immediatelyfast", "entityculling");

    private InfrastructureJars() {
    }

    static boolean isInfrastructure(Path jar) throws IOException {
        String fileName = jar.getFileName().toString().toLowerCase(Locale.ROOT);
        for (String marker : CLIENT_ONLY_JAR_MARKERS) {
            if (fileName.contains(marker)) {
                return false;
            }
        }
        try (JarFile jf = new JarFile(jar.toFile())) {
            // OptiFine is a client-only transformation service; it must never reach a dedicated server.
            if (jf.getEntry("net/optifine/") != null || jf.getEntry("optifine/OptiFineTransformationService.class") != null) {
                return false;
            }
            Manifest mf = jf.getManifest();
            String type = mf == null ? null : mf.getMainAttributes().getValue("FMLModType");
            if (type != null && MOD_TYPES.contains(type.trim())) {
                return true;
            }
            for (String svc : SERVICES) {
                if (jf.getEntry(svc) != null) {
                    return true;
                }
            }
            return false;
        }
    }
}
