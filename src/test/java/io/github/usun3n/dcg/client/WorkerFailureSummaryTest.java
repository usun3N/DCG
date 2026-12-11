package io.github.usun3n.dcg.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import org.junit.jupiter.api.Test;

class WorkerFailureSummaryTest {
    @Test
    void reportsMissingDependencyAndLanguageProvider() {
        List<String> log = List.of(
                "[06:19:29] [main/ERROR] [ne.mi.fm.lo.LanguageLoadingProvider/LOADING]: Missing language gml version [1,) wanted by eatinganimation-1.20.1-5.1.0.jar",
                "[06:19:30] [main/ERROR] [ne.mi.fm.lo.ModSorter/LOADING]: Missing or unsupported mandatory dependencies:",
                "\tMod File: mods/ConnectorExtras-1.11.2+1.20.1.jar#596!/META-INF/jarjar/architectury-bridge-1.11.2+1.20.1.jar",
                "\tFailure message: Mod connectorextras_architectury_bridge requires connectormod 1.0.0-beta.18 or above",
                "[06:19:36] [main/ERROR] [minecraft/Main]: Failed to start the minecraft server",
                "net.minecraftforge.fml.LoadingFailedException: Loading errors encountered: [");
        assertEquals("missing language provider gml (required by eatinganimation-1.20.1-5.1.0.jar); "
                + "missing connectormod (required by connectorextras_architectury_bridge)", WorkerFailureSummary.summarize(log));
    }

    @Test
    void fallsBackToExceptionThenGenericLine() {
        assertEquals("java.lang.OutOfMemoryError: Java heap space", WorkerFailureSummary.summarize(List.of(
                "Exception in thread \"main\" java.lang.OutOfMemoryError: Java heap space")));
        assertEquals("Failed to start the minecraft server", WorkerFailureSummary.summarize(List.of(
                "[main/ERROR] [minecraft/Main]: Failed to start the minecraft server")));
        assertNull(WorkerFailureSummary.summarize(List.of("hello")));
    }

    @Test
    void keepsOnlyRecentLines() {
        WorkerFailureSummary s = new WorkerFailureSummary();
        for (int i = 0; i < WorkerFailureSummary.KEEP_LINES + 10; i++) {
            s.add("line " + i);
        }
        assertEquals(WorkerFailureSummary.KEEP_LINES, s.lines().size());
        assertEquals("line 10", s.lines().get(0));
    }
}
