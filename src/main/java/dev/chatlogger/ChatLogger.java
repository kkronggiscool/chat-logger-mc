package dev.chatlogger;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Holds the active logging session and appends JSON Lines (one JSON object per line). */
public final class ChatLogger {
    private static final Logger LOGGER = LoggerFactory.getLogger("chatlogger");
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create(); // compact = single line
    // Optional prefix (rank/tags), then "<Name> message"
    private static final Pattern PLAYER_LINE = Pattern.compile("^.{0,60}?<([^<>\\s]{1,32})>\\s*(.*)$", Pattern.DOTALL);
    // Legacy formatting codes: section sign + any character
    private static final Pattern FORMAT_CODES = Pattern.compile("§.");

    private static String serverKey;
    private static Path file;
    private static List<String> pending;
    private static boolean needLeadingNewline;
    private static int existingCount;
    private static int newEntries;

    private ChatLogger() {}

    private static String clean(String s) {
        return FORMAT_CODES.matcher(s).replaceAll("").replace("§", "").trim();
    }

    public static synchronized boolean isActive() {
        return serverKey != null;
    }

    public static synchronized String start() {
        if (isActive()) {
            return "Already logging " + serverKey + ". Use /chatlog stop first.";
        }
        String key = currentServerKey();
        if (key == null) {
            return "You must be connected to a multiplayer server.";
        }
        Path dir = logDirectory();
        Path path = dir.resolve(key + ".jsonl");
        int count;
        boolean newline = false;
        try {
            Files.createDirectories(dir);
            migrateOldJson(dir.resolve(key + ".json"), path);
            count = 0;
            if (Files.exists(path)) {
                for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                    if (!line.isBlank()) count++;
                }
                newline = endsWithoutNewline(path);
            }
        } catch (IOException e) {
            LOGGER.error("Could not prepare {}", path, e);
            return "Could not read " + path + ": " + e.getMessage();
        }
        serverKey = key;
        file = path;
        pending = new ArrayList<>();
        needLeadingNewline = newline;
        existingCount = count;
        newEntries = 0;
        return (count == 0 ? "Started logging " : "Continuing log for ") + key
                + " (" + count + " existing messages) -> " + path;
    }

    public static synchronized String stop() {
        if (!isActive()) {
            return "Not currently logging.";
        }
        String key = serverKey;
        Path path = file;
        int added = newEntries;
        int total = existingCount + newEntries;
        try {
            flush();
        } catch (IOException e) {
            LOGGER.error("Failed to save {}", path, e);
            return "Failed to save " + path + ": " + e.getMessage() + " (still logging, will retry)";
        }
        clear();
        return "Stopped logging " + key + ". Saved " + added + " new messages (" + total + " total) -> " + path;
    }

    /** Used for disconnect / game close: save and stop without feedback. */
    public static synchronized void stopAndSave() {
        if (!isActive()) return;
        try {
            flush();
        } catch (IOException e) {
            LOGGER.error("Failed to save {}", file, e);
        }
        clear();
    }

    public static synchronized void autosave() {
        if (!isActive() || pending.isEmpty()) return;
        try {
            flush();
        } catch (IOException e) {
            LOGGER.error("Autosave failed for {}", file, e);
        }
    }

    public static synchronized String status() {
        if (!isActive()) return "Not logging.";
        return "Logging " + serverKey + " - " + newEntries + " new this session, "
                + (existingCount + newEntries) + " total -> " + file;
    }

    public static synchronized void record(String username, String text, String type, Instant timestamp) {
        if (!isActive() || text == null) return;

        String user = username == null ? "" : clean(username);
        String content = clean(text);
        String kind = type;

        if (user.isEmpty()) {
            Matcher m = PLAYER_LINE.matcher(content);
            if (m.matches()) {
                user = m.group(1);
                content = m.group(2).trim();
                kind = "CHAT"; // a player's chat line delivered as a system message
            } else {
                kind = "SYSTEM";
            }
        } else if (content.startsWith("<" + user + ">")) {
            content = content.substring(user.length() + 2).trim();
        }

        JsonObject o = new JsonObject();
        o.addProperty("username", user);
        o.addProperty("message", content);
        o.addProperty("timestamp", (timestamp != null ? timestamp : Instant.now()).toString());
        o.addProperty("type", kind);
        pending.add(GSON.toJson(o));
        newEntries++;
    }

    // ---- internals ----

    private static void clear() {
        serverKey = null;
        file = null;
        pending = null;
        needLeadingNewline = false;
        existingCount = 0;
        newEntries = 0;
    }

    private static Path logDirectory() {
        String home = System.getenv("USERPROFILE");
        if (home == null || home.isBlank()) {
            home = System.getProperty("user.home");
        }
        return Paths.get(home, "Documents");
    }

    /** e.g. "DonutSMP.net:25565" -> "donutsmp.net"; null when not on a multiplayer server. */
    private static String currentServerKey() {
        ServerData data = Minecraft.getInstance().getCurrentServer();
        if (data == null || data.ip == null || data.ip.isBlank()) return null;
        String ip = data.ip.trim().toLowerCase(Locale.ROOT);
        if (ip.endsWith(":25565")) {
            ip = ip.substring(0, ip.length() - 6);
        }
        ip = ip.replaceAll("[^a-z0-9._-]", "_");
        return ip.isEmpty() ? null : ip;
    }

    /** True if the file is non-empty and its last byte is not a newline (e.g. crash mid-write). */
    private static boolean endsWithoutNewline(Path path) throws IOException {
        try (RandomAccessFile f = new RandomAccessFile(path.toFile(), "r")) {
            if (f.length() == 0) return false;
            f.seek(f.length() - 1);
            int last = f.read();
            return last != '\n';
        }
    }

    /**
     * One-time conversion: if an old pretty-printed "<server>.json" array exists and no .jsonl does,
     * write its entries to the .jsonl. The old file is left untouched.
     */
    private static void migrateOldJson(Path oldFile, Path newFile) throws IOException {
        if (!Files.exists(oldFile) || Files.exists(newFile)) return;
        try (var r = Files.newBufferedReader(oldFile, StandardCharsets.UTF_8)) {
            JsonElement el = GSON.fromJson(r, JsonElement.class);
            if (el == null || !el.isJsonArray()) return;
            List<String> lines = new ArrayList<>();
            for (JsonElement e : el.getAsJsonArray()) {
                lines.add(GSON.toJson(e));
            }
            Files.write(newFile, lines, StandardCharsets.UTF_8);
            LOGGER.info("Converted {} entries from {} to {}", lines.size(), oldFile, newFile);
        } catch (RuntimeException e) {
            LOGGER.warn("Could not convert old log {}; leaving it alone", oldFile, e);
        }
    }

    private static void flush() throws IOException {
        if (pending.isEmpty()) return;
        StringBuilder sb = new StringBuilder();
        if (needLeadingNewline) sb.append('\n');
        for (String line : pending) sb.append(line).append('\n');
        Files.writeString(file, sb.toString(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        needLeadingNewline = false;
        pending.clear();
    }
}
