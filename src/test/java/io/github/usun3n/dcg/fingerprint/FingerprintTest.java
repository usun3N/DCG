package io.github.usun3n.dcg.fingerprint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonParser;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class FingerprintTest {
    @Test
    void canonicalJsonSortsKeysRecursively() {
        String a = Fingerprint.canonical(JsonParser.parseString("{\"b\":1,\"a\":{\"z\":[1,{\"y\":2,\"x\":3}],\"c\":\"s\"}}"));
        String b = Fingerprint.canonical(JsonParser.parseString("{\"a\":{\"c\":\"s\",\"z\":[1,{\"x\":3,\"y\":2}]},\"b\":1}"));
        assertEquals(a, b);
        assertEquals("{\"a\":{\"c\":\"s\",\"z\":[1,{\"x\":3,\"y\":2}]},\"b\":1}", a);
    }

    @Test
    void mismatchesComparesOnlyRelevantMods() {
        Map<String, String> server = Map.of("seed", "s", "registry/biome", "x", "mod/terrablender", "1.0",
                "mod/adminonly", "2.0", "mod/forge", "47");
        Map<String, String> worker = Map.of("seed", "s", "registry/biome", "x", "mod/terrablender", "1.0",
                "mod/forge", "47", "mod/clientextra", "9");
        assertEquals(List.of("mod/adminonly"), Fingerprint.mismatches(server, worker, List.of()));
        assertTrue(Fingerprint.mismatches(server, worker, List.of("terrablender")).isEmpty());
        Map<String, String> badSeed = new java.util.HashMap<>(worker);
        badSeed.put("seed", "other");
        assertEquals(List.of("seed"), Fingerprint.mismatches(server, badSeed, List.of("terrablender")));
    }

    @Test
    void normalizedModifiersSortInnerArraysButKeepFeatureStepPositions() {
        String a = Fingerprint.canonicalNormalizedModifiers(JsonParser.parseString(
                "{\"carvers\":{\"air\":[\"b:cave\",\"a:cave\"]},\"features\":[[\"f2\",\"f1\"],[\"g1\"]],\"spawners\":{\"monster\":[{\"type\":\"z\",\"weight\":10},{\"type\":\"a\",\"weight\":5}]}}"));
        String b = Fingerprint.canonicalNormalizedModifiers(JsonParser.parseString(
                "{\"spawners\":{\"monster\":[{\"weight\":5,\"type\":\"a\"},{\"type\":\"z\",\"weight\":10}]},\"features\":[[\"f1\",\"f2\"],[\"g1\"]],\"carvers\":{\"air\":[\"a:cave\",\"b:cave\"]}}"));
        assertEquals(a, b);
        // Swapping decoration steps (0 vs 1) MUST still produce a different result
        String swappedSteps = Fingerprint.canonicalNormalizedModifiers(JsonParser.parseString(
                "{\"carvers\":{\"air\":[\"a:cave\",\"b:cave\"]},\"features\":[[\"g1\"],[\"f1\",\"f2\"]],\"spawners\":{\"monster\":[{\"type\":\"a\",\"weight\":5},{\"type\":\"z\",\"weight\":10}]}}"));
        assertTrue(!a.equals(swappedSteps));
    }

    @Test
    void overallIsOrderIndependent() {
        assertEquals(Fingerprint.overall(Map.of("a", "1", "b", "2")),
                Fingerprint.overall(new java.util.LinkedHashMap<>(Map.of("b", "2", "a", "1"))));
    }
}
