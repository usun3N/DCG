package io.github.usun3n.dcm.inject;

import io.github.usun3n.dcm.DcmMod;
import io.github.usun3n.dcm.mixin.ChunkMapAccessor;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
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
     */
    public void commit(ServerLevel level, Map<Long, CompoundTag> expectedInputs, Map<Long, CompoundTag> results,
                       BooleanSupplier stillValid, Consumer<Outcome> done) {
        ChunkMap chunkMap = level.getChunkSource().chunkMap;
        List<Long> positions = new ArrayList<>(results.keySet());
        List<CompletableFuture<Optional<CompoundTag>>> reads = new ArrayList<>(positions.size());
        for (long pos : positions) {
            reads.add(chunkMap.read(new ChunkPos(pos)));
        }
        CompletableFuture.allOf(reads.toArray(new CompletableFuture[0])).whenComplete((v, err) -> server.execute(() -> {
            if (err != null) {
                DcmMod.LOGGER.warn("[DCM] injection pre-read failed", err);
                done.accept(Outcome.ERROR);
                return;
            }
            if (!stillValid.getAsBoolean()) {
                done.accept(Outcome.LEASE_INVALID);
                return;
            }
            ChunkMapAccessor acc = (ChunkMapAccessor) chunkMap;
            for (int i = 0; i < positions.size(); i++) {
                long pos = positions.get(i);
                if (acc.dcm$getVisibleChunkIfPresent(pos) != null || acc.dcm$getUpdatingChunkIfPresent(pos) != null
                        || acc.dcm$pendingUnloads().containsKey(pos)) {
                    done.accept(Outcome.CHUNK_LOADED);
                    return;
                }
                CompoundTag onDisk = reads.get(i).join().orElse(null);
                if (!Objects.equals(onDisk, expectedInputs.get(pos))) {
                    done.accept(Outcome.DISK_CHANGED);
                    return;
                }
            }
            try {
                for (long pos : positions) {
                    ChunkPos cp = new ChunkPos(pos);
                    chunkMap.write(cp, results.get(pos));
                    acc.dcm$markPosition(cp, ChunkStatus.ChunkType.PROTOCHUNK);
                }
            } catch (RuntimeException e) {
                DcmMod.LOGGER.error("[DCM] injection write failed", e);
                done.accept(Outcome.ERROR);
                return;
            }
            done.accept(Outcome.INJECTED);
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
                DcmMod.LOGGER.warn("[DCM] input read failed", err);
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
