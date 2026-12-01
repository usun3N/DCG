package io.github.usun3n.dcg.server;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class BundleServiceTest {

    @Test
    void autoIncludeAcceptsWorldgenConfigsPaxiAndKubeJs() {
        assertTrue(BundleService.shouldAutoIncludeConfig("config/terrablender.toml", 512));
        assertTrue(BundleService.shouldAutoIncludeConfig("config/regions_unexplored/regions_unexplored-common.toml", 2048));
        assertTrue(BundleService.shouldAutoIncludeConfig("config/paxi/datapacks/custom_worldgen.zip", 100_000));
        assertTrue(BundleService.shouldAutoIncludeConfig("kubejs/server_scripts/worldgen.js", 1024));
    }

    @Test
    void autoIncludeRejectsClientConfigsBackupsDcgAndHugeFiles() {
        assertFalse(BundleService.shouldAutoIncludeConfig("config/alexscaves-client.toml", 512));
        assertFalse(BundleService.shouldAutoIncludeConfig("config/aether_redux_client.toml", 512));
        assertFalse(BundleService.shouldAutoIncludeConfig("config/dcg-server.toml", 512));
        assertFalse(BundleService.shouldAutoIncludeConfig("config/dcg-client.toml", 512));
        assertFalse(BundleService.shouldAutoIncludeConfig("config/fancymenu/customization/title.txt", 512));
        assertFalse(BundleService.shouldAutoIncludeConfig("config/cataclysm-1.toml.bak", 512));
        assertFalse(BundleService.shouldAutoIncludeConfig("config/random.zip", 1024));
        assertFalse(BundleService.shouldAutoIncludeConfig("config/huge.json", 5L * 1024 * 1024));
    }
}
