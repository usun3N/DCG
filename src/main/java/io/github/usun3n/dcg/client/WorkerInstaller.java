package io.github.usun3n.dcg.client;

import io.github.usun3n.dcg.DcgMod;
import io.github.usun3n.dcg.worker.WorkerRuntime;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import net.minecraft.SharedConstants;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.forgespi.locating.IModFile;
import net.minecraftforge.versions.forge.ForgeVersion;

/**
 * Installs and launches the managed worker (spec §3.3).
 *
 * <pre>
 * .minecraft/dcg-worker/
 *   eula-consent.txt              written only after the player agreed in {@link WorkerConsentScreen}
 *   bundles/&lt;hash&gt;.zip            worldgen bundles received from servers
 *   &lt;mc&gt;-&lt;forge&gt;/                  Forge dedicated server installed with --installServer
 *     mods/                       the server's mods (copied from this client) + dcg
 *     worlds/&lt;worldId&gt;/            scratch world built from the bundle
 *     logs/worker-out.log         stdout/stderr of the last worker
 * </pre>
 */
public final class WorkerInstaller {
    private static final String FORGE_MAVEN = "https://maven.minecraftforge.net/net/minecraftforge/forge/";

    private final Path root;
    private final String mcVersion = SharedConstants.getCurrentVersion().getName();
    private final String forgeVersion = ForgeVersion.getVersion();

    public WorkerInstaller(Path gameDir) {
        this.root = gameDir.resolve("dcg-worker");
    }

    public Path root() {
        return root;
    }

    public Path installDir() {
        return root.resolve(mcVersion + "-" + forgeVersion);
    }

    public Path bundleFile(String hashHex) {
        return root.resolve("bundles").resolve(hashHex + ".zip");
    }

    // ------------------------------------------------------------------ consent

    public boolean hasConsent() {
        return Files.exists(root.resolve("eula-consent.txt"));
    }

    public void recordConsent() throws IOException {
        Files.createDirectories(root);
        Files.writeString(root.resolve("eula-consent.txt"),
                "Agreed to the Minecraft EULA (https://aka.ms/MinecraftEULA) for the DCG worker at " + Instant.now() + "\n");
    }

    // ------------------------------------------------------------------ install

    public boolean installed() {
        return Files.exists(argsFile());
    }

    private Path argsFile() {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        return installDir().resolve("libraries/net/minecraftforge/forge/" + mcVersion + "-" + forgeVersion + "/"
                + (windows ? "win_args.txt" : "unix_args.txt"));
    }

    /** Download the Forge installer and install a dedicated server (blocking; call off-thread). */
    public void install(Consumer<String> progress) throws IOException, InterruptedException {
        Path dir = installDir();
        Files.createDirectories(dir);
        String coord = mcVersion + "-" + forgeVersion;
        Path installer = dir.resolve("forge-" + coord + "-installer.jar");
        if (!Files.exists(installer)) {
            progress.accept("downloading Forge installer");
            HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL)
                    .connectTimeout(Duration.ofSeconds(20)).build();
            HttpRequest req = HttpRequest.newBuilder(URI.create(FORGE_MAVEN + coord + "/forge-" + coord + "-installer.jar"))
                    .timeout(Duration.ofMinutes(5)).header("User-Agent", "dcg-worker-installer").build();
            Path tmp = installer.resolveSibling(installer.getFileName() + ".part");
            HttpResponse<Path> resp = http.send(req, HttpResponse.BodyHandlers.ofFile(tmp));
            if (resp.statusCode() != 200) {
                Files.deleteIfExists(tmp);
                throw new IOException("Forge installer download failed: HTTP " + resp.statusCode());
            }
            Files.move(tmp, installer, StandardCopyOption.REPLACE_EXISTING);
        }
        progress.accept("installing Forge server (this downloads the Minecraft server and libraries)");
        Process p = new ProcessBuilder(javaExecutable(), "-jar", installer.toString(), "--installServer", dir.toString())
                .directory(dir.toFile()).redirectErrorStream(true)
                .redirectOutput(dir.resolve("installer.log").toFile()).start();
        int code = p.waitFor();
        if (code != 0 || !installed()) {
            throw new IOException("Forge server install failed (exit " + code + "), see " + dir.resolve("installer.log"));
        }
        progress.accept("installed");
    }

    // ------------------------------------------------------------------ prepare + launch

    public record Launched(Process process, CompletableFuture<Integer> port, String token) {
    }

    /**
     * Prepare the instance (mods, world from the bundle, configs) and start the worker.
     *
     * @param serverMods mod ids the server has (from the FML handshake)
     */
    public Launched launch(UUID worldId, Path bundle, String bundleHash, Collection<String> serverMods,
                           int memoryMb, int threads, boolean keepWorld) throws IOException {
        if (!hasConsent()) {
            throw new IOException("Minecraft EULA not accepted for the worker");
        }
        Path dir = installDir();
        syncMods(dir.resolve("mods"), serverMods);

        Path world = dir.resolve("worlds").resolve(worldId.toString());
        Path marker = world.resolve("dcg-bundle.txt");
        boolean sameBundle = Files.exists(marker) && Files.readString(marker).trim().equals(bundleHash);
        if (!keepWorld || !sameBundle) {
            deleteTree(world);
        }
        Files.createDirectories(world);
        unpackBundle(bundle, world, dir);
        Files.writeString(marker, bundleHash);

        int gamePort;
        try (ServerSocket s = new ServerSocket(0)) {
            gamePort = s.getLocalPort();
        }
        Files.writeString(dir.resolve("server.properties"), String.join("\n",
                "online-mode=false", "server-ip=127.0.0.1", "server-port=" + gamePort, "max-players=1",
                "view-distance=2", "simulation-distance=2", "spawn-protection=0", "enable-query=false",
                "enable-rcon=false", "sync-chunk-writes=false", "motd=dcg-worker", "level-name=" + worldId) + "\n");
        // Written only because the player accepted the EULA in the consent screen (hasConsent()).
        Files.writeString(dir.resolve("eula.txt"), "# accepted by the player in the DCG consent screen\neula=true\n");

        String token = UUID.randomUUID().toString().replace("-", "");
        List<String> cmd = new ArrayList<>();
        cmd.add(javaExecutable());
        cmd.add("-Xmx" + memoryMb + "M");
        cmd.add("-Ddcg.mode=worker");
        cmd.add("-Ddcg.port=0");
        cmd.add("-Ddcg.token=" + token);
        cmd.add("-Ddcg.parentPid=" + ProcessHandle.current().pid());
        cmd.add("-Ddcg.bundleHash=" + bundleHash);
        cmd.add("-Dmax.bg.threads=" + Math.max(1, threads));
        cmd.add("-Dlog4j2.formatMsgNoLookups=true");
        cmd.add("@" + dir.relativize(argsFile()).toString().replace('\\', '/'));
        cmd.add("--nogui");
        cmd.add("--universe");
        cmd.add("worlds");
        cmd.add("--world");
        cmd.add(worldId.toString());

        Files.createDirectories(dir.resolve("logs"));
        Process process = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        CompletableFuture<Integer> port = new CompletableFuture<>();
        Path log = dir.resolve("logs/worker-out.log");
        Thread reader = new Thread(() -> pump(process.getInputStream(), log, port), "dcg-worker-stdout");
        reader.setDaemon(true);
        reader.start();
        process.onExit().thenRun(() -> port.completeExceptionally(new IOException("worker exited with " + process.exitValue())));
        return new Launched(process, port, token);
    }

    private static void pump(InputStream in, Path log, CompletableFuture<Integer> port) {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
             PrintWriter w = new PrintWriter(Files.newBufferedWriter(log, StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                w.println(line);
                w.flush();
                int i = line.indexOf(WorkerRuntime.READY_LINE);
                if (i >= 0) {
                    try {
                        port.complete(Integer.parseInt(line.substring(i + WorkerRuntime.READY_LINE.length()).trim()));
                    } catch (NumberFormatException ignored) {
                        // keep waiting
                    }
                }
            }
        } catch (IOException ignored) {
            // process ended
        }
    }

    /** Copy the jars of the server's mods (that this client also has) into the worker's mods folder. */
    private void syncMods(Path modsDir, Collection<String> serverMods) throws IOException {
        Files.createDirectories(modsDir);
        try (var s = Files.list(modsDir)) {
            for (Path p : s.toList()) {
                if (p.getFileName().toString().endsWith(".jar")) {
                    Files.delete(p);
                }
            }
        }
        Set<Path> jars = new LinkedHashSet<>();
        Set<String> wanted = new LinkedHashSet<>(serverMods);
        wanted.add(DcgMod.MOD_ID);
        for (String id : wanted) {
            if (id.equals("minecraft") || id.equals("forge")) {
                continue;
            }
            var info = ModList.get().getModFileById(id);
            if (info == null) {
                continue;
            }
            IModFile file = info.getFile();
            Path path = file.getFilePath();
            if (path.getFileSystem().equals(FileSystems.getDefault())
                    && Files.isRegularFile(path) && path.getFileName().toString().endsWith(".jar")) {
                jars.add(path);
            } else if (id.equals(DcgMod.MOD_ID)) {
                throw new IOException("dcg is not running from a jar (development environment): use worker.externalAddress");
            }
        }
        for (Path jar : jars) {
            Files.copy(jar, modsDir.resolve(jar.getFileName().toString()), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** level.dat + datapacks + serverconfig into the world, config-root/** into the instance dir. */
    private static void unpackBundle(Path bundle, Path world, Path instance) throws IOException {
        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(bundle))) {
            ZipEntry e;
            while ((e = zip.getNextEntry()) != null) {
                if (e.isDirectory()) {
                    continue;
                }
                String name = e.getName();
                Path target;
                if (name.startsWith("config-root/")) {
                    target = instance.resolve(name.substring("config-root/".length())).normalize();
                    if (!target.startsWith(instance)) {
                        throw new IOException("bad bundle entry " + name);
                    }
                } else {
                    target = world.resolve(name).normalize();
                    if (!target.startsWith(world)) {
                        throw new IOException("bad bundle entry " + name);
                    }
                }
                Files.createDirectories(target.getParent());
                Files.copy(zip, target, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    static String javaExecutable() {
        return ProcessHandle.current().info().command().orElse("java");
    }

    static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        Files.walkFileTree(dir, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
                Files.delete(d);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
