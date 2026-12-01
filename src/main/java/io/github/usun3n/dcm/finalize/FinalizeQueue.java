package io.github.usun3n.dcm.finalize;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.UUID;
import org.jetbrains.annotations.Nullable;

/**
 * Ordering and per-player fairness for pending finalizations (spec §6B.3).
 *
 * <p>Priority classes (lower first): {@link #SLOW_PLAYER_SIM}, {@link #FAST_PLAYER_SIM},
 * {@link #STREAM}, {@link #LOOKAHEAD}; within a class, nearest first.
 * Work attributed to one player may use at most {@code perPlayerShare} of the budget spent over
 * the last second, unless nothing else is waiting.
 *
 * Not thread-safe: used from the server thread only.
 */
public final class FinalizeQueue<T> {
    public static final int SLOW_PLAYER_SIM = 0;
    public static final int FAST_PLAYER_SIM = 1;
    public static final int STREAM = 2;
    public static final int LOOKAHEAD = 3;

    static final int WINDOW_TICKS = 20;

    public record Item<T>(T value, int priorityClass, double distanceSq, @Nullable UUID player, long seq) {
    }

    private final double perPlayerShare;
    private final PriorityQueue<Item<T>> queue = new PriorityQueue<>(
            Comparator.<Item<T>>comparingInt(Item::priorityClass)
                    .thenComparingDouble(Item::distanceSq)
                    .thenComparingLong(Item::seq));
    private long seq;

    // Sliding one-second window of spent time, total and per player.
    private final long[] totalWindow = new long[WINDOW_TICKS];
    private final Map<UUID, long[]> playerWindow = new HashMap<>();
    private long totalSum;
    private final Map<UUID, Long> playerSum = new HashMap<>();
    private int tick;

    public FinalizeQueue(double perPlayerShare) {
        this.perPlayerShare = perPlayerShare;
    }

    public void add(T value, int priorityClass, double distanceSq, @Nullable UUID player) {
        queue.add(new Item<>(value, priorityClass, distanceSq, player, seq++));
    }

    public int size() {
        return queue.size();
    }

    public boolean isEmpty() {
        return queue.isEmpty();
    }

    /**
     * Next item to finalize, or null if empty. Items of players over their share are skipped
     * while any other item is waiting.
     */
    @Nullable
    public Item<T> poll() {
        if (queue.isEmpty()) {
            return null;
        }
        List<Item<T>> skipped = new ArrayList<>();
        Item<T> chosen = null;
        while (!queue.isEmpty()) {
            Item<T> next = queue.poll();
            if (next.player() == null || !overShare(next.player())) {
                chosen = next;
                break;
            }
            skipped.add(next);
        }
        if (chosen == null) {
            // Everyone waiting is over their share: no one else to protect, take the best one.
            chosen = skipped.remove(0);
        }
        queue.addAll(skipped);
        return chosen;
    }

    /** Record time spent on a finalization attributed to {@code player} (may be null). */
    public void recordSpent(@Nullable UUID player, long nanos) {
        int slot = tick % WINDOW_TICKS;
        totalWindow[slot] += nanos;
        totalSum += nanos;
        if (player != null) {
            playerWindow.computeIfAbsent(player, p -> new long[WINDOW_TICKS])[slot] += nanos;
            playerSum.merge(player, nanos, Long::sum);
        }
    }

    /** Advance the one-second window; call once per server tick. */
    public void nextTick() {
        tick++;
        int slot = tick % WINDOW_TICKS;
        totalSum -= totalWindow[slot];
        totalWindow[slot] = 0;
        var it = playerWindow.entrySet().iterator();
        while (it.hasNext()) {
            var e = it.next();
            long old = e.getValue()[slot];
            if (old != 0) {
                e.getValue()[slot] = 0;
                long sum = playerSum.merge(e.getKey(), -old, Long::sum);
                if (sum <= 0) {
                    playerSum.remove(e.getKey());
                    it.remove();
                }
            }
        }
    }

    boolean overShare(UUID player) {
        long mine = playerSum.getOrDefault(player, 0L);
        return totalSum > 0 && mine > perPlayerShare * totalSum;
    }
}
