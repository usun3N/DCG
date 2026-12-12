package io.github.usun3n.dcg.server;

import io.github.usun3n.dcg.DcgMod;
import io.github.usun3n.dcg.config.DcgServerConfig;
import io.github.usun3n.dcg.fingerprint.Fingerprint;
import io.github.usun3n.dcg.net.DcgMessages;
import io.github.usun3n.dcg.net.DcgNetwork;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;

/**
 * The worldgen bundle (spec §3.2): everything a worker needs besides the mods to generate exactly
 * like the server — level.dat (seed, world preset, enabled datapacks), the world's datapacks,
 * the world's serverconfig, and the files listed in {@code worldgenConfigs}.
 *
 * <p>The zip is built deterministically (sorted entries, fixed timestamps) so its hash identifies
 * the content. It contains the seed; it is only sent to clients that run a worker.
 */
public final class BundleService {
    private static final long FIXED_TIME = 315532800000L; // 1980-01-01

    private final MinecraftServer server;
    private byte[] bundle = new byte[0];
    private byte[] hash = new byte[0];
    private final ArrayDeque<Object[]> sendQueue = new ArrayDeque<>();

    public BundleService(MinecraftServer server) {
        this.server = server;
    }

    public void build() {
        try {
            TreeMap<String, Path> files = new TreeMap<>();
            Path world = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
            Path levelDat = server.getWorldPath(LevelResource.LEVEL_DATA_FILE);
            if (Files.exists(levelDat)) {
                files.put("level.dat", levelDat);
            }
            addTree(files, world.resolve("datapacks"), "datapacks/");
            addTree(files, world.resolve("serverconfig"), "serverconfig/");
            Path root = server.getServerDirectory().toPath().toAbsolutePath().normalize();
            List<? extends String> globs = DcgServerConfig.WORLDGEN_CONFIGS.get();
            if (globs.isEmpty()) {
                autoCollectConfigs(files, root);
            } else {
                for (String glob : globs) {
                    FileSystem fs = FileSystems.getDefault();
                    PathMatcher m;
                    try {
                        m = fs.getPathMatcher("glob:" + glob);
                    } catch (IllegalArgumentException ex) {
                        DcgMod.LOGGER.warn("[DCG] ignoring invalid worldgenConfigs glob '{}': {}", glob, ex.getMessage());
                        continue;
                    }
                    try (Stream<Path> s = Files.walk(root.resolve("config"))) {
                        s.filter(Files::isRegularFile).forEach(p -> {
                            Path rel = root.relativize(p);
                            if (m.matches(rel) || m.matches(Path.of(rel.toString().replace('\\', '/')))) {
                                files.put("config-root/" + rel.toString().replace('\\', '/'), p);
                            }
                        });
                    } catch (IOException ignored) {
                        // no config dir
                    }
                }
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            List<String> redactedFiles = new ArrayList<>();
            int redactedValues = 0;
            try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
                for (var e : files.entrySet()) {
                    byte[] data = Files.readAllBytes(e.getValue());
                    if (isConfigEntry(e.getKey())) {
                        SecretRedactor.Result r = SecretRedactor.redact(e.getKey(), data);
                        if (r.redacted() > 0) {
                            data = r.data();
                            redactedValues += r.redacted();
                            redactedFiles.add(e.getKey());
                        }
                    }
                    ZipEntry entry = new ZipEntry(e.getKey());
                    entry.setTime(FIXED_TIME);
                    zip.putNextEntry(entry);
                    zip.write(data);
                    zip.closeEntry();
                }
            }
            bundle = bytes.toByteArray();
            hash = HexFormat.of().parseHex(Fingerprint.sha(bundle));
            DcgMod.LOGGER.info("[DCG] worldgen bundle: {} files, {} KiB, {}", files.size(), bundle.length >> 10, hashHex());
            if (!redactedFiles.isEmpty()) {
                // Names only: the values themselves must never reach the log either.
                DcgMod.LOGGER.info("[DCG] worldgen bundle: blanked {} secret value(s) in {}", redactedValues, redactedFiles);
            }
        } catch (IOException e) {
            DcgMod.LOGGER.error("[DCG] could not build the worldgen bundle; workers disabled", e);
            bundle = new byte[0];
            hash = new byte[0];
        }
    }

    private static final long AUTO_MAX_FILE_BYTES = 4L * 1024 * 1024;
    private static final long AUTO_MAX_TOTAL_BYTES = 16L * 1024 * 1024;
    private static final List<String> AUTO_CLIENT_ONLY_PREFIXES = List.of(
            "config/fancymenu/", "config/drippyloadingscreen/", "config/xaero/",
            "config/oculus/", "config/embeddium/", "config/jade/", "config/jei/",
            "config/sounds/", "config/sound_physics_remastered/", "config/presencefootsteps/",
            "config/ok_zoomer/", "config/crash_assistant/");
    private static final List<String> AUTO_ALLOWED_EXTS = List.of(
            ".toml", ".json", ".json5", ".cfg", ".properties", ".yaml", ".yml", ".snbt", ".mcmeta", ".js");

    /**
     * When {@code general.worldgenConfigs} is empty, automatically ship common server configs and
     * KubeJS/Paxi worldgen data so dropping the jar into a modpack works without manual config lists.
     */
    private static void autoCollectConfigs(TreeMap<String, Path> files, Path root) {
        long[] total = {0L};
        for (String dirName : List.of("config", "kubejs/startup_scripts", "kubejs/server_scripts", "kubejs/data")) {
            Path dir = root.resolve(dirName);
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (Stream<Path> s = Files.walk(dir)) {
                List<Path> list = s.filter(Files::isRegularFile).sorted().toList();
                for (Path p : list) {
                    long sz;
                    try {
                        sz = Files.size(p);
                    } catch (IOException ignored) {
                        continue;
                    }
                    String rel = root.relativize(p).toString().replace('\\', '/');
                    if (!shouldAutoIncludeConfig(rel, sz)) {
                        continue;
                    }
                    if (total[0] + sz > AUTO_MAX_TOTAL_BYTES) {
                        continue;
                    }
                    files.put("config-root/" + rel, p);
                    total[0] += sz;
                }
            } catch (IOException ignored) {
                // skip unreadable dir
            }
        }
    }

    static boolean shouldAutoIncludeConfig(String relPath, long sizeBytes) {
        if (sizeBytes <= 0 || sizeBytes > AUTO_MAX_FILE_BYTES) {
            return false;
        }
        String lower = relPath.toLowerCase(java.util.Locale.ROOT);
        for (String prefix : AUTO_CLIENT_ONLY_PREFIXES) {
            if (lower.startsWith(prefix)) {
                return false;
            }
        }
        String fileName = lower.substring(lower.lastIndexOf('/') + 1);
        if (fileName.contains("-client.") || fileName.contains("_client.")
                || fileName.startsWith("dcg-") || fileName.endsWith(".bak")
                || fileName.contains(".backup") || fileName.endsWith(".tmp") || fileName.endsWith(".log")) {
            return false;
        }
        // Global datapacks (Paxi / OpenLoader / global_packs) may ship .zip packs inside config/
        if (lower.endsWith(".zip") && (lower.contains("/paxi/") || lower.contains("/openloader/") || lower.contains("/global_packs/"))) {
            return true;
        }
        for (String ext : AUTO_ALLOWED_EXTS) {
            if (lower.endsWith(ext)) {
                return true;
            }
        }
        return false;
    }

    /** Config files from the server (not datapacks or level.dat): scanned for secrets before bundling. */
    static boolean isConfigEntry(String bundlePath) {
        return bundlePath.startsWith("config-root/") || bundlePath.startsWith("serverconfig/");
    }

    private static void addTree(TreeMap<String, Path> files, Path dir, String prefix) throws IOException {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> s = Files.walk(dir)) {
            List<Path> list = new ArrayList<>(s.filter(Files::isRegularFile).toList());
            for (Path p : list) {
                files.put(prefix + dir.relativize(p).toString().replace('\\', '/'), p);
            }
        }
    }

    public boolean ready() {
        return bundle.length > 0;
    }

    public byte[] hash() {
        return hash;
    }

    public String hashHex() {
        return HexFormat.of().formatHex(hash);
    }

    public long size() {
        return bundle.length;
    }

    public void request(ServerPlayer player, byte[] requestedHash) {
        if (!ready() || !java.util.Arrays.equals(requestedHash, hash)) {
            return;
        }
        UUID id = player.getUUID();
        for (Object[] pending : sendQueue) {
            if (id.equals(pending[0])) {
                return; // already sending bundle to this player
            }
        }
        int chunk = DcgNetwork.DOWNLOAD_FRAGMENT_BYTES;
        int total = (bundle.length + chunk - 1) / chunk;
        for (int i = 0; i < total; i++) {
            sendQueue.add(new Object[] {id, i, total});
        }
    }

    /** Send at most one fragment per tick to keep the connection responsive. */
    public void tick() {
        Object[] next = sendQueue.poll();
        if (next == null) {
            return;
        }
        ServerPlayer player = server.getPlayerList().getPlayer((UUID) next[0]);
        if (player == null) {
            sendQueue.removeIf(o -> o[0].equals(next[0]));
            return;
        }
        int index = (Integer) next[1];
        int total = (Integer) next[2];
        int chunk = DcgNetwork.DOWNLOAD_FRAGMENT_BYTES;
        int from = index * chunk;
        int to = Math.min(bundle.length, from + chunk);
        byte[] part = java.util.Arrays.copyOfRange(bundle, from, to);
        DcgNetwork.send(player, new DcgMessages.BundleChunk(index, total, part));
    }
}
