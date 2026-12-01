package io.github.usun3n.dcm.client;

import java.util.concurrent.atomic.AtomicBoolean;
import oshi.SystemInfo;
import oshi.hardware.PowerSource;

/**
 * "Running on battery?" for idle pre-generation (spec §6A.6). Queried through OSHI (shipped with
 * Minecraft) on a background thread at most every 30 s; unknown counts as mains power.
 */
final class BatteryMonitor {
    private static final long INTERVAL_MS = 30_000;

    private final AtomicBoolean onBattery = new AtomicBoolean();
    private final AtomicBoolean checking = new AtomicBoolean();
    private volatile long lastCheck;

    boolean onBattery() {
        long now = System.currentTimeMillis();
        if (now - lastCheck > INTERVAL_MS && checking.compareAndSet(false, true)) {
            lastCheck = now;
            Thread t = new Thread(() -> {
                try {
                    boolean battery = false;
                    for (PowerSource ps : new SystemInfo().getHardware().getPowerSources()) {
                        if (!ps.isPowerOnLine() && ps.isDischarging()) {
                            battery = true;
                        }
                    }
                    onBattery.set(battery);
                } catch (Throwable ignored) {
                    onBattery.set(false);
                } finally {
                    checking.set(false);
                }
            }, "dcm-battery");
            t.setDaemon(true);
            t.start();
        }
        return onBattery.get();
    }
}
