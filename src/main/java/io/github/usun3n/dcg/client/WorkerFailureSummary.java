package io.github.usun3n.dcg.client;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps the last lines of the worker's console and turns them into a one-line cause when the worker dies
 * before it is ready. Forge 1.20.1 exits with code 0 after "Failed to start the minecraft server", so the
 * exit code alone says nothing.
 */
public final class WorkerFailureSummary {
    public static final int KEEP_LINES = 200;
    private static final int MAX_REASONS = 2;

    private static final Pattern MISSING_LANGUAGE =
            Pattern.compile("Missing language (\\S+) version (\\S+) wanted by (\\S+)");
    private static final Pattern MOD_REQUIRES =
            Pattern.compile("Mod (\\S+) requires (\\S+)(?: (\\S+))?(?: or above)?");
    private static final Pattern NEEDS_LANGUAGE =
            Pattern.compile("(\\S+) needs language provider (\\S+)");
    private static final Pattern EXCEPTION =
            Pattern.compile("(?:Exception in thread \"[^\"]*\"|Caused by:)\\s*(.*)");

    private final Deque<String> lines = new ArrayDeque<>();

    public synchronized void add(String line) {
        if (lines.size() >= KEEP_LINES) {
            lines.removeFirst();
        }
        lines.addLast(line);
    }

    public synchronized List<String> lines() {
        return new ArrayList<>(lines);
    }

    /** Short cause for the player, or {@code null} if nothing recognisable was logged. */
    public String summarize() {
        return summarize(lines());
    }

    static String summarize(List<String> lines) {
        Set<String> reasons = new LinkedHashSet<>();
        for (String line : lines) {
            Matcher m = MISSING_LANGUAGE.matcher(line);
            if (m.find()) {
                reasons.add("missing language provider " + m.group(1) + " (required by " + m.group(3) + ")");
                continue;
            }
            m = MOD_REQUIRES.matcher(line);
            if (m.find()) {
                reasons.add("missing " + m.group(2) + " (required by " + m.group(1) + ")");
                continue;
            }
            m = NEEDS_LANGUAGE.matcher(line);
            if (m.find()) {
                reasons.add("missing language provider " + m.group(2) + " (required by " + m.group(1) + ")");
            }
        }
        if (reasons.isEmpty()) {
            for (String line : lines) {
                Matcher m = EXCEPTION.matcher(line);
                if (m.find() && !m.group(1).isBlank()) {
                    reasons.add(m.group(1).trim());
                    if (reasons.size() >= MAX_REASONS) {
                        break;
                    }
                }
            }
        }
        if (reasons.isEmpty()) {
            for (String line : lines) {
                if (line.contains("Failed to start the minecraft server")) {
                    return "Failed to start the minecraft server";
                }
            }
            return null;
        }
        List<String> out = new ArrayList<>(reasons);
        String joined = String.join("; ", out.subList(0, Math.min(MAX_REASONS, out.size())));
        return out.size() > MAX_REASONS ? joined + " (+" + (out.size() - MAX_REASONS) + " more)" : joined;
    }
}
