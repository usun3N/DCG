package io.github.usun3n.dcm.cache;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;

/**
 * {@code world/dcm/world.json}: the world's stable id used as the client cache key (spec §4.4).
 */
public final class WorldIdentity {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private WorldIdentity() {
    }

    public static UUID loadOrCreate(Path dcmDir) throws IOException {
        Path file = dcmDir.resolve("world.json");
        if (Files.exists(file)) {
            try (Reader r = Files.newBufferedReader(file)) {
                JsonObject o = GSON.fromJson(r, JsonObject.class);
                if (o != null && o.has("worldId")) {
                    return UUID.fromString(o.get("worldId").getAsString());
                }
            } catch (RuntimeException ignored) {
                // corrupt: fall through and issue a new id (clients will simply re-download)
            }
        }
        UUID id = UUID.randomUUID();
        JsonObject o = new JsonObject();
        o.addProperty("worldId", id.toString());
        o.addProperty("createdAt", Instant.now().toString());
        Files.createDirectories(dcmDir);
        Path tmp = dcmDir.resolve("world.json.tmp");
        try (Writer w = Files.newBufferedWriter(tmp)) {
            GSON.toJson(o, w);
        }
        Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        return id;
    }
}
