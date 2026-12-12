package io.github.usun3n.dcg.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class SecretRedactorTest {

    private static String redact(String path, String text) {
        return new String(SecretRedactor.redact(path, text.getBytes(StandardCharsets.UTF_8)).data(), StandardCharsets.UTF_8);
    }

    @Test
    void tomlQuotedSecretsAreBlankedKeepingQuotesAndComments() {
        String in = """
                [discord]
                \t# the bot token
                \tbotToken = "abc.def.ghi" # keep me
                \twebhookUrl = 'https://example.org/hook'
                \tdatabasePassword = "p\\"w"
                \tregionWeight = 10
                """;
        String out = redact("config-root/config/sdlink.toml", in);
        assertTrue(out.contains("botToken = \"\" # keep me"));
        assertTrue(out.contains("webhookUrl = ''"));
        assertTrue(out.contains("databasePassword = \"\""));
        assertTrue(out.contains("# the bot token"));
        assertTrue(out.contains("regionWeight = 10"));
        assertTrue(out.contains("[discord]"));
    }

    @Test
    void jsonSecretsAreBlankedAndStructureKept() {
        String in = "{\n  \"apiKey\": \"sk-123\",\n  \"enabled\": true,\n  \"accessKey\": \"x\"\n}";
        String out = redact("config-root/config/mod.json", in);
        assertEquals("{\n  \"apiKey\": \"\",\n  \"enabled\": true,\n  \"accessKey\": \"\"\n}", out);
    }

    @Test
    void unquotedFormatsAreBlankedButFlagsAndNumbersKept() {
        String in = "S:token=abcdef\nB:tokenEnabled=true\npassword: hunter2\nI:passwordLength=12\n";
        String out = redact("config-root/config/legacy.cfg", in);
        assertEquals("S:token=\nB:tokenEnabled=true\npassword: \nI:passwordLength=12\n", out);
    }

    @Test
    void discordWebhooksAndBotTokensAreBlankedAnywhere() {
        String in = "notes = \"post to https://discord.com/api/webhooks/123/abc-DEF here\"\n"
                + "x = \"" + String.join(".", "MTIzNDU2Nzg5MDEyMzQ1Njc4", "GaBcDe", "abcdefghijklmnopqrstuvwxyz01234") + "\"\n"; // built at runtime: no token-shaped literal in the repo
        String out = redact("config-root/config/a.toml", in);
        assertFalse(out.contains("discord.com/api/webhooks"));
        assertFalse(out.contains("GaBcDe"));
    }

    @Test
    void worldgenSettingsAreNotTouched() {
        String in = """
                secretRoomChance = 0.25
                secretRoomLootTable = "mymod:chests/secret_room"
                author = "someone"
                tokenizerMode = 2
                biome = "minecraft:plains"
                """;
        assertEquals(in, redact("config-root/config/structures.toml", in));
    }

    @Test
    void binaryPassesThroughWhileNonUtf8TextStillRedactsSecrets() {
        byte[] zip = {'P', 'K', 3, 4, (byte) 0xff, 't', 'o', 'k', 'e', 'n', '='};
        assertArrayEquals(zip, SecretRedactor.redact("config-root/config/paxi/datapacks/pack.zip", zip).data());
        byte[] latin1Secret = "token = \"café\"".getBytes(StandardCharsets.ISO_8859_1);
        assertEquals("token = \"\"",
                new String(SecretRedactor.redact("config-root/config/a.toml", latin1Secret).data(), StandardCharsets.ISO_8859_1));
        byte[] latin1Safe = "biome = \"café\"".getBytes(StandardCharsets.ISO_8859_1);
        assertArrayEquals(latin1Safe, SecretRedactor.redact("config-root/config/a.toml", latin1Safe).data());
    }

    @Test
    void tripleQuotedTomlAndMinifiedJsonSecretsAreBlanked() {
        String toml = "botToken = \"\"\"secret-token\"\"\"\nwebhookUrl = '''https://example.org/h'''\n";
        String outToml = redact("config-root/config/bot.toml", toml);
        assertEquals("botToken = \"\"\"\"\"\"\nwebhookUrl = ''''''\n", outToml);

        String json = "{\"name\":\"server\",\"apiKey\":\"sk-999\",\"password\":\"hunter2\",\"enabled\":true}";
        String outJson = redact("config-root/config/mod.json", json);
        assertEquals("{\"name\":\"server\",\"apiKey\":\"\",\"password\":\"\",\"enabled\":true}", outJson);
    }

    @Test
    void windowsLineEndingsAreKept() {
        assertEquals("password=\r\nport=25565\r\n", redact("config-root/config/db.properties", "password=s3cret\r\nport=25565\r\n"));
    }

    @Test
    void unchangedFileKeepsTheSameBytesSoTheBundleHashIsStable() {
        byte[] in = "a = 1\r\nb = \"x\"\r\n".getBytes(StandardCharsets.UTF_8);
        SecretRedactor.Result r = SecretRedactor.redact("serverconfig/x.toml", in);
        assertEquals(0, r.redacted());
        assertArrayEquals(in, r.data());
    }
}
