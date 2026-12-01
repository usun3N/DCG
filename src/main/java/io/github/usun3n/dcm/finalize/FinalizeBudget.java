package io.github.usun3n.dcm.finalize;

/**
 * Adaptive per-tick time budget for main-thread chunk finalization (spec §6B.2).
 *
 * <ul>
 *   <li>Base budget {@code baseMs} per tick.</li>
 *   <li>If the 20-tick average MSPT exceeds {@code msptHigh}, halve the budget (at most once per
 *       20 ticks), never below {@code minMs}.</li>
 *   <li>If it drops below {@code msptLow}, grow by 1 ms per second back to the base.</li>
 *   <li>The budget only gates <em>starting</em> the next item; a started item always runs to completion.</li>
 * </ul>
 *
 * Not thread-safe: used from the server thread only.
 */
public final class FinalizeBudget {
    static final int WINDOW = 20;
    private static final long MS = 1_000_000L;

    private final long baseNanos;
    private final long minNanos;
    private final long highNanos;
    private final long lowNanos;

    private final long[] tickNanos = new long[WINDOW];
    private int tickCount;
    private long tickSum;

    private long budgetNanos;
    private long spentThisTick;
    private int ticksSinceHalve = WINDOW;
    private int ticksSinceGrow;

    public FinalizeBudget(int baseMs, int minMs, int msptHigh, int msptLow) {
        if (minMs > baseMs) {
            throw new IllegalArgumentException("minMs > baseMs");
        }
        this.baseNanos = baseMs * MS;
        this.minNanos = minMs * MS;
        this.highNanos = msptHigh * MS;
        this.lowNanos = msptLow * MS;
        this.budgetNanos = baseNanos;
    }

    /** Call at the start of each server tick. */
    public void beginTick() {
        spentThisTick = 0;
    }

    /** Whether another finalization may start in this tick. */
    public boolean canStart() {
        return spentThisTick < budgetNanos;
    }

    /** Record time spent on one finalization. */
    public void spend(long nanos) {
        spentThisTick += Math.max(0, nanos);
    }

    /** Call at the end of each server tick with the tick's total duration. */
    public void endTick(long tickDurationNanos) {
        int slot = tickCount % WINDOW;
        tickSum += tickDurationNanos - tickNanos[slot];
        tickNanos[slot] = tickDurationNanos;
        tickCount++;
        ticksSinceHalve++;
        ticksSinceGrow++;

        long avg = averageTickNanos();
        if (avg > highNanos) {
            if (ticksSinceHalve >= WINDOW && budgetNanos > minNanos) {
                budgetNanos = Math.max(minNanos, budgetNanos / 2);
                ticksSinceHalve = 0;
            }
            ticksSinceGrow = 0;
        } else if (avg < lowNanos) {
            if (ticksSinceGrow >= WINDOW && budgetNanos < baseNanos) {
                budgetNanos = Math.min(baseNanos, budgetNanos + MS);
                ticksSinceGrow = 0;
            }
        } else {
            ticksSinceGrow = 0;
        }
    }

    public long averageTickNanos() {
        int n = Math.min(tickCount, WINDOW);
        return n == 0 ? 0 : tickSum / n;
    }

    public long budgetNanos() {
        return budgetNanos;
    }

    public long spentThisTick() {
        return spentThisTick;
    }
}
