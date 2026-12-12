package io.github.usun3n.dcg.server;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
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

    /** Inline JSON/JSON5 string pair {@code "key": "value"} for minified single-line JSON. */
    private static final Pattern INLINE_JSON_PAIR = Pattern.compile(
            "(\"([A-Za-z0-9_.\\- ]{1,80}?)\"\\s*:\\s*\")(?:\\\\.|[^\"\\\\])*(\")");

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

    /** @return the file with secrets blanked (falls back to ISO-8859-1 if not valid UTF-8) */
    public static Result redact(String path, byte[] data) {
        if (!isText(path)) {
            return new Result(data, 0);
        }
        Charset charset = StandardCharsets.UTF_8;
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data)).toString();
        } catch (CharacterCodingException e) {
            charset = StandardCharsets.ISO_8859_1;
            text = new String(data, StandardCharsets.ISO_8859_1);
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
        ByteBuffer bytes = charset.encode(out);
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
        if (m.matches() && SECRET_KEY.matcher(m.group(2)).find()) {
            String head = m.group(1);
            String value = m.group(3);
            if (!value.isEmpty()) {
                char q = value.charAt(0);
                if (q == '"' || q == '\'') {
                    String triple = q == '"' ? "\"\"\"" : "'''";
                    if (value.startsWith(triple)) {
                        int close = closingTripleQuote(value, triple);
                        if (close >= 0) {
                            return head + triple + triple + value.substring(close + 3);
                        }
                        return out;
                    }
                    int close = closingQuote(value, q);
                    if (close >= 0) {
                        return head + q + q + value.substring(close + 1);
                    }
                    return out; // multi-line or malformed: leave it
                }
                if (unquotedValues) {
                    String v = value.strip();
                    if (!v.equalsIgnoreCase("true") && !v.equalsIgnoreCase("false") && !v.matches("-?\\d+(\\.\\d+)?")) {
                        return head;
                    }
                }
            }
        }
        // Handle minified single-line JSON/JSON5 objects like {"apiKey":"sk-123","password":"abc"}
        if (out.indexOf('"') >= 0 && out.indexOf(':') >= 0) {
            Matcher jm = INLINE_JSON_PAIR.matcher(out);
            StringBuilder sb = null;
            while (jm.find()) {
                if (SECRET_KEY.matcher(jm.group(2)).find()) {
                    if (sb == null) {
                        sb = new StringBuilder();
                    }
                    jm.appendReplacement(sb, Matcher.quoteReplacement(jm.group(1) + jm.group(3)));
                }
            }
            if (sb != null) {
                jm.appendTail(sb);
                return sb.toString();
            }
        }
        return out;
    }

    private static int closingTripleQuote(String value, String triple) {
        boolean escape = triple.charAt(0) == '"';
        for (int i = 3; i <= value.length() - 3; i++) {
            if (escape && value.charAt(i) == '\\') {
                i++;
            } else if (value.startsWith(triple, i)) {
                return i;
            }
        }
        return -1;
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
