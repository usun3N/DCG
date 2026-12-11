package io.github.usun3n.dcg.server;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Blanks secrets in config files before they go into the worldgen bundle (spec §3.2). The bundle is
 * sent to every client that runs a worker, and the automatic config collection picks up whole
 * {@code config/} trees — including Discord bot tokens, webhook URLs and database passwords of
 * server-side mods. A worker never needs those values, and worldgen never depends on them.
 *
 * <p>Line based, so it works for TOML, JSON, JSON5, YAML, .properties, .cfg, SNBT and KubeJS scripts
 * without parsing them: a {@code key = value} / {@code key: value} line whose key names a secret gets
 * its value emptied (quoted values keep their quotes, so the file still parses), and Discord webhook
 * URLs and bot tokens are blanked wherever they appear. Deterministic, so the bundle hash stays stable.
 */
public final class SecretRedactor {
    /**
     * Key names that hold credentials. Kept narrow so worldgen settings are never touched: "auth" alone
     * is not enough (author…), and "secret" only as a whole word or suffix ("clientSecret", not
     * "secretRoomLootTable").
     */
    private static final Pattern SECRET_KEY = Pattern.compile(
            "(?i)(token|passw(or)?d|passphrase|\\bpwd\\b|secret$|secret[_\\-.]?key|webhook|api[_\\-.]?key"
                    + "|access[_\\-.]?key|private[_\\-.]?key|credential|auth[_\\-.]?(key|code)|license[_\\-.]?key)");

    /** {@code [S:]["']key["'] = value} or {@code key: value}; group 1 = everything up to the value, 2 = key. */
    private static final Pattern ASSIGNMENT = Pattern.compile(
            "^(\\s*(?:[A-Za-z]:)?[\"']?([A-Za-z0-9_.\\- ]{1,80}?)[\"']?\\s*[:=]\\s*)(.*)$");

    private static final Pattern DISCORD_WEBHOOK = Pattern.compile(
            "https?://(?:[a-z]+\\.)?discord(?:app)?\\.com/api/webhooks/[A-Za-z0-9_/\\-]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern DISCORD_BOT_TOKEN = Pattern.compile(
            "[MNO][A-Za-z\\d_\\-]{23,27}\\.[A-Za-z\\d_\\-]{6}\\.[A-Za-z\\d_\\-]{27,40}");

    /** Text formats worth scanning; anything else (zip, nbt, png…) is passed through untouched. */
    private static final List<String> TEXT_EXTS = List.of(
            ".toml", ".json", ".json5", ".cfg", ".properties", ".yaml", ".yml", ".snbt", ".js", ".conf", ".txt", ".ini");

    public record Result(byte[] data, int redacted) {
    }

    private SecretRedactor() {
    }

    public static boolean isText(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        for (String ext : TEXT_EXTS) {
            if (lower.endsWith(ext)) {
                return true;
            }
        }
        return false;
    }

    /** @return the file with secrets blanked, or the input unchanged if it is not UTF-8 text */
    public static Result redact(String path, byte[] data) {
        if (!isText(path)) {
            return new Result(data, 0);
        }
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data)).toString();
        } catch (CharacterCodingException e) {
            return new Result(data, 0);
        }
        boolean unquotedValues = unquotedFormat(path);
        String[] lines = text.split("\n", -1);
        int count = 0;
        for (int i = 0; i < lines.length; i++) {
            String before = lines[i];
            boolean cr = before.endsWith("\r");
            String after = redactLine(cr ? before.substring(0, before.length() - 1) : before, unquotedValues) + (cr ? "\r" : "");
            if (!after.equals(before)) {
                lines[i] = after;
                count++;
            }
        }
        if (count == 0) {
            return new Result(data, 0);
        }
        CharBuffer out = CharBuffer.wrap(String.join("\n", lines));
        ByteBuffer bytes = StandardCharsets.UTF_8.encode(out);
        byte[] result = new byte[bytes.remaining()];
        bytes.get(result);
        return new Result(result, count);
    }

    /** Formats whose string values are usually unquoted. */
    private static boolean unquotedFormat(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".properties") || lower.endsWith(".cfg") || lower.endsWith(".yaml")
                || lower.endsWith(".yml") || lower.endsWith(".conf") || lower.endsWith(".ini") || lower.endsWith(".txt");
    }

    static String redactLine(String line, boolean unquotedValues) {
        String out = DISCORD_WEBHOOK.matcher(line).replaceAll("");
        out = DISCORD_BOT_TOKEN.matcher(out).replaceAll("");
        String trimmed = out.stripLeading();
        if (trimmed.startsWith("#") || trimmed.startsWith("//") || trimmed.startsWith(";") || trimmed.startsWith("[")) {
            return out; // comments and TOML/INI section headers
        }
        Matcher m = ASSIGNMENT.matcher(out);
        if (!m.matches() || !SECRET_KEY.matcher(m.group(2)).find()) {
            return out;
        }
        String head = m.group(1);
        String value = m.group(3);
        if (value.isEmpty()) {
            return out;
        }
        char q = value.charAt(0);
        if (q == '"' || q == '\'') {
            int close = closingQuote(value, q);
            if (close < 0) {
                return out; // multi-line or malformed: leave it
            }
            return head + q + q + value.substring(close + 1);
        }
        if (!unquotedValues) {
            return out; // numbers, booleans, objects, arrays: not a credential string
        }
        String v = value.strip();
        if (v.equalsIgnoreCase("true") || v.equalsIgnoreCase("false") || v.matches("-?\\d+(\\.\\d+)?")) {
            return out;
        }
        return head;
    }

    private static int closingQuote(String value, char q) {
        for (int i = 1; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == q) {
                return i;
            }
        }
        return -1;
    }
}
