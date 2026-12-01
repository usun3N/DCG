package io.github.usun3n.dcg.finalize;

import io.github.usun3n.dcg.DcgMode;
import io.github.usun3n.dcg.config.DcgServerConfig;
import net.minecraft.Util;
import net.minecraft.server.level.ServerChunkCache;

/**
 * Applies {@link FinalizeBudget} to chunk tasks run between ticks (spec §6B).
 *
 * <p>Before the next tick is due, chunk tasks run freely (that time is idle anyway). Once the
 * tick is due, vanilla would keep running them for up to 50 ms more; here each additional task
 * needs budget. Ordering inside the mailbox stays vanilla (closest ticket level first).
 */
public final class FinalizeGate {
    private static FinalizeBudget budget;
    private static long tickStart;
    private static long overrunTasks;
    private static long deferred;

    private FinalizeGate() {
    }

    public static boolean active() {
        return DcgMode.current() == DcgMode.SERVER && DcgServerConfig.SPEC.isLoaded()
                && DcgServerConfig.FINALIZE_ENABLED.get();
    }

    public static synchronized void reset() {
        budget = null;
    }

    private static FinalizeBudget budget() {
        if (budget == null) {
            budget = new FinalizeBudget(DcgServerConfig.FINALIZE_BUDGET_MS.get(), Math.min(
                    DcgServerConfig.FINALIZE_MIN_BUDGET_MS.get(), DcgServerConfig.FINALIZE_BUDGET_MS.get()),
                    DcgServerConfig.FINALIZE_MSPT_HIGH.get(), DcgServerConfig.FINALIZE_MSPT_LOW.get());
        }
        return budget;
    }

    /** Server thread, start of tick. */
    public static void onTickStart() {
        if (!active()) {
            return;
        }
        tickStart = System.nanoTime();
        budget().beginTick();
    }

    /** Server thread, end of tick. */
    public static void onTickEnd() {
        if (!active() || tickStart == 0) {
            return;
        }
        budget().endTick(System.nanoTime() - tickStart);
    }

    /** Replacement for {@code ServerChunkCache.pollTask()} inside {@code MinecraftServer.pollTaskInternal}. */
    public static boolean poll(ServerChunkCache cache, long nextTickTime) {
        if (!active() || Util.getMillis() < nextTickTime) {
            return cache.pollTask();
        }
        FinalizeBudget b = budget();
        if (!b.canStart()) {
            deferred++;
            return false;
        }
        long t0 = System.nanoTime();
        boolean ran = cache.pollTask();
        if (ran) {
            b.spend(System.nanoTime() - t0);
            overrunTasks++;
        }
        return ran;
    }

    public static String statsLine() {
        if (!active() || budget == null) {
            return "finalize: off";
        }
        return String.format("finalize: budget=%.1fms avgTick=%.1fms overrunTasks=%d deferred=%d",
                budget.budgetNanos() / 1e6, budget.averageTickNanos() / 1e6, overrunTasks, deferred);
    }
}
