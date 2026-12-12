package io.github.usun3n.dcg.inject;

import io.github.usun3n.dcg.DcgMod;
import io.github.usun3n.dcg.mixin.ChunkMapAccessor;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongPredicate;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkStatus;

/**
 * Writes worker results into the server world as mid-generation chunks (spec §3.5). This is the
 * only path by which worker output becomes world data.
 *
 * <p>Conditions, checked on the server thread immediately before writing:
 * <ol>
 *   <li>the lease is still valid ({@code stillValid})</li>
 *   <li>no output chunk has a ChunkHolder (visible, updating or pending unload)</li>
 *   <li>the on-disk state of every output equals what was sent to the worker as input</li>
 * </ol>
 * Writes go through the ChunkMap's own IOWorker, whose pending-write cache serves later reads, so
 * there is no window where vanilla could see a half-written state. Holders are created on the server
 * thread only, so none can appear between the check and the write.
 */
public final class Injector {
    public enum Outcome { INJECTED, LEASE_INVALID, CHUNK_LOADED, DISK_CHANGED, ERROR }

    private final MinecraftServer server;

    public Injector(MinecraftServer server) {
        this.server = server;
    }

    /**
     * @param expectedInputs pos → server tag at issue time (null = absent)
     * @param results        pos → tag to write
     * @param allowPartial   if true (B1), chunks that gained a ChunkHolder or changed on disk are
     *                       skipped while the remaining independent chunks are still injected
     */
    public void commit(ServerLevel level, Map<Long, CompoundTag> expectedInputs, Map<Long, CompoundTag> results,
                       BooleanSupplier stillValid, boolean allowPartial, LongPredicate chunkAllowed,
                       BiConsumer<Outcome, List<Long>> done) {
        ChunkMap chunkMap = level.getChunkSource().chunkMap;
        List<Long> positions = new ArrayList<>(results.keySet());
        List<CompletableFuture<Optional<CompoundTag>>> reads = new ArrayList<>(positions.size());
        for (long pos : positions) {
            reads.add(chunkMap.read(new ChunkPos(pos)));
        }
        CompletableFuture.allOf(reads.toArray(new CompletableFuture[0])).whenComplete((v, err) -> server.execute(() -> {
            if (err != null) {
                DcgMod.LOGGER.warn("[DCG] injection pre-read failed", err);
                done.accept(Outcome.ERROR, List.of());
                return;
            }
            if (!stillValid.getAsBoolean()) {
                done.accept(Outcome.LEASE_INVALID, List.of());
                return;
            }
            ChunkMapAccessor acc = (ChunkMapAccessor) chunkMap;
            List<Long> toWrite = new ArrayList<>(positions.size());
            Outcome firstSkip = null;
            for (int i = 0; i < positions.size(); i++) {
                long pos = positions.get(i);
                if (!chunkAllowed.test(pos)
                        || acc.dcg$getVisibleChunkIfPresent(pos) != null || acc.dcg$getUpdatingChunkIfPresent(pos) != null
                        || acc.dcg$pendingUnloads().containsKey(pos)) {
                    if (!allowPartial) {
                        done.accept(Outcome.CHUNK_LOADED, List.of());
                        return;
                    }
                    if (firstSkip == null) {
                        firstSkip = Outcome.CHUNK_LOADED;
                    }
                    continue;
                }
                CompoundTag onDisk = reads.get(i).join().orElse(null);
                if (!Objects.equals(onDisk, expectedInputs.get(pos))) {
                    if (!allowPartial) {
                        done.accept(Outcome.DISK_CHANGED, List.of());
                        return;
                    }
                    if (firstSkip == null) {
                        firstSkip = Outcome.DISK_CHANGED;
                    }
                    continue;
                }
                toWrite.add(pos);
            }
            if (toWrite.isEmpty()) {
                done.accept(firstSkip != null ? firstSkip : Outcome.CHUNK_LOADED, List.of());
                return;
            }
            try {
                for (long pos : toWrite) {
                    ChunkPos cp = new ChunkPos(pos);
                    chunkMap.write(cp, results.get(pos));
                    acc.dcg$markPosition(cp, ChunkStatus.ChunkType.PROTOCHUNK);
                }
            } catch (RuntimeException e) {
                DcgMod.LOGGER.error("[DCG] injection write failed", e);
                done.accept(Outcome.ERROR, List.of());
                return;
            }
            done.accept(Outcome.INJECTED, toWrite);
        }));
    }

    /** Read the current on-disk state of chunks (for task inputs). Completes on the server thread. */
    public void readInputs(ServerLevel level, long[] positions, Consumer<Map<Long, CompoundTag>> done, Runnable failed) {
        ChunkMap chunkMap = level.getChunkSource().chunkMap;
        List<CompletableFuture<Optional<CompoundTag>>> reads = new ArrayList<>(positions.length);
        for (long pos : positions) {
            reads.add(chunkMap.read(new ChunkPos(pos)));
        }
        CompletableFuture.allOf(reads.toArray(new CompletableFuture[0])).whenComplete((v, err) -> server.execute(() -> {
            if (err != null) {
                DcgMod.LOGGER.warn("[DCG] input read failed", err);
                failed.run();
                return;
            }
            Map<Long, CompoundTag> out = new java.util.HashMap<>();
            for (int i = 0; i < positions.length; i++) {
                out.put(positions[i], reads.get(i).join().orElse(null));
            }
            done.accept(out);
        }));
    }
}
