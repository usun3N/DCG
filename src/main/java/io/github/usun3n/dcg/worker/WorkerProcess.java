package io.github.usun3n.dcg.worker;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import io.github.usun3n.dcg.DcgMod;
import java.util.Locale;

/** OS-level helpers for the worker process. */
public final class WorkerProcess {
    private static final int BELOW_NORMAL_PRIORITY_CLASS = 0x00004000;

    /** The two kernel32 functions needed; declared here because jna-platform 5.12 lacks SetPriorityClass. */
    private interface Kernel32 extends Library {
        Pointer GetCurrentProcess();

        boolean SetPriorityClass(Pointer process, int priorityClass);
    }

    private WorkerProcess() {
    }

    /**
     * Run the whole worker below normal priority so the game stays responsive (spec §3.3).
     * Java thread priorities are mostly ignored on Linux, so the process priority is used instead.
     */
    public static void lowerOwnPriority() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        try {
            if (os.contains("win")) {
                Kernel32 k = Native.load("kernel32", Kernel32.class);
                if (!k.SetPriorityClass(k.GetCurrentProcess(), BELOW_NORMAL_PRIORITY_CLASS)) {
                    DcgMod.LOGGER.warn("[DCG] SetPriorityClass failed");
                }
            } else {
                long pid = ProcessHandle.current().pid();
                new ProcessBuilder("renice", "-n", "10", "-p", Long.toString(pid)).inheritIO().start().waitFor();
            }
        } catch (Throwable e) {
            DcgMod.LOGGER.warn("[DCG] could not lower worker priority: {}", e.toString());
        }
    }
}
