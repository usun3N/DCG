package io.github.usun3n.dcg.worker;

import io.github.usun3n.dcg.DcgMod;
import io.github.usun3n.dcg.task.ChunkBatch;
import io.github.usun3n.dcg.task.Task;
import io.github.usun3n.dcg.worker.ipc.IpcProtocol;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkStatus;

/**
 * Start-up self-test (spec §3.3): how much generation this PC can take. Runs real tasks through the
 * engine in a scratch area far from anything players visit, then reports chunks/s so the server can
 * hand out enough work from the start instead of ramping up from a pessimistic guess.
 *
 * <ol>
 *   <li>warm-up: 16 chunks to CARVERS (JIT, caches)</li>
 *   <li>B1: 64 chunks to CARVERS at once</li>
 *   <li>pregen: one 4×4 tile decorated in order (plus its ring)</li>
 * </ol>
 * Internal tasks use negative ids; their results never leave the worker.
 */
final class WorkerBenchmark {
    /** Scratch area: chunk 120000 ≈ block 1.9M, inside the default world border. */
    private static final int ORIGIN = 120_000;
    private static final String OVERWORLD = "minecraft:overworld";

    private final GenerationEngine engine;
    private volatile float b1;
    private volatile float pregen;
    private int step;
    private long startNanos;
    private int stepChunks;

    WorkerBenchmark(GenerationEngine engine) {
        this.engine = engine;
    }

    float b1() {
        return b1;
    }

    float pregen() {
        return pregen;
    }

    void start() {
        if (Boolean.getBoolean("dcg.skipBenchmark")) {
            return;
        }
        next();
    }

    /** Called from the engine's result path (server thread). */
    void onResult(IpcProtocol.Result r) {
        double seconds = Math.max(0.001, (System.nanoTime() - startNanos) / 1e9);
        if (!r.ok()) {
            DcgMod.LOGGER.warn("[DCG] worker benchmark step {} failed: {}", step, r.error());
            return;
        }
        float rate = (float) (stepChunks / seconds);
        switch (step) {
            case 1 -> DcgMod.LOGGER.info("[DCG] benchmark warm-up: {} chunks/s", String.format("%.1f", rate));
            case 2 -> {
                b1 = rate;
                DcgMod.LOGGER.info("[DCG] benchmark B1: {} chunks/s to carvers", String.format("%.1f", rate));
            }
            case 3 -> {
                pregen = rate;
                DcgMod.LOGGER.info("[DCG] benchmark pregen: {} decorated chunks/s (one tile)", String.format("%.1f", rate));
            }
            default -> {
            }
        }
        next();
    }

    private void next() {
        step++;
        try {
            switch (step) {
                case 1 -> run(square(ORIGIN, ORIGIN, 4), new long[0], ChunkStatus.CARVERS, 16);
                case 2 -> run(square(ORIGIN + 16, ORIGIN, 8), new long[0], ChunkStatus.CARVERS, 64);
                case 3 -> {
                    long[] interior = square(ORIGIN + 48, ORIGIN, 4);
                    run(square(ORIGIN + 47, ORIGIN - 1, 6), interior, ChunkStatus.FEATURES, interior.length);
                }
                default -> DcgMod.LOGGER.info("[DCG] worker benchmark done: B1 {} chunks/s, pregen {} chunks/s, {} concurrent tasks",
                        String.format("%.1f", b1), String.format("%.1f", pregen), engine.maxConcurrent());
            }
        } catch (IOException e) {
            DcgMod.LOGGER.warn("[DCG] worker benchmark could not start", e);
        }
    }

    private void run(long[] outputs, long[] order, ChunkStatus target, int countedChunks) throws IOException {
        List<ChunkBatch.Entry> inputs = new ArrayList<>();
        for (long pos : outputs) {
            inputs.add(new ChunkBatch.Entry(pos, null)); // regenerate from scratch every time
        }
        stepChunks = countedChunks;
        startNanos = System.nanoTime();
        engine.submit(new IpcProtocol.Task(-step, order.length == 0 ? Task.KIND_B1 : Task.KIND_PREGEN, OVERWORLD,
                target.toString(), outputs, order, ChunkBatch.encode(inputs)));
    }

    private static long[] square(int x0, int z0, int size) {
        long[] out = new long[size * size];
        int i = 0;
        for (int z = z0; z < z0 + size; z++) {
            for (int x = x0; x < x0 + size; x++) {
                out[i++] = ChunkPos.asLong(x, z);
            }
        }
        return out;
    }
}
