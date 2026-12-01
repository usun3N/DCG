package io.github.usun3n.dcm.server;

import io.github.usun3n.dcm.DcmMod;
import io.github.usun3n.dcm.config.DcmServerConfig;
import io.github.usun3n.dcm.fingerprint.Fingerprint;
import io.github.usun3n.dcm.net.DcmMessages;
import io.github.usun3n.dcm.net.DcmNetwork;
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
            for (String glob : DcmServerConfig.WORLDGEN_CONFIGS.get()) {
                FileSystem fs = FileSystems.getDefault();
                PathMatcher m = fs.getPathMatcher("glob:" + glob);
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
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
                for (var e : files.entrySet()) {
                    ZipEntry entry = new ZipEntry(e.getKey());
                    entry.setTime(FIXED_TIME);
                    zip.putNextEntry(entry);
                    zip.write(Files.readAllBytes(e.getValue()));
                    zip.closeEntry();
                }
            }
            bundle = bytes.toByteArray();
            hash = HexFormat.of().parseHex(Fingerprint.sha(bundle));
            DcmMod.LOGGER.info("[DCM] worldgen bundle: {} files, {} KiB, {}", files.size(), bundle.length >> 10, hashHex());
        } catch (IOException e) {
            DcmMod.LOGGER.error("[DCM] could not build the worldgen bundle; workers disabled", e);
            bundle = new byte[0];
            hash = new byte[0];
        }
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
        int chunk = DcmNetwork.DOWNLOAD_FRAGMENT_BYTES;
        int total = (bundle.length + chunk - 1) / chunk;
        for (int i = 0; i < total; i++) {
            sendQueue.add(new Object[] {player.getUUID(), i, total});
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
        int chunk = DcmNetwork.DOWNLOAD_FRAGMENT_BYTES;
        int from = index * chunk;
        int to = Math.min(bundle.length, from + chunk);
        byte[] part = java.util.Arrays.copyOfRange(bundle, from, to);
        DcmNetwork.send(player, new DcmMessages.BundleChunk(index, total, part));
    }
}
