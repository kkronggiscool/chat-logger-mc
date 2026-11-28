package dev.chatlogger;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Holds the active logging session and handles JSON persistence. */
public final class ChatLogger {
    private static final Logger LOGGER = LoggerFactory.getLogger("chatlogger");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    // "<Name> message" style lines
    // Optional prefix (rank/tags), then "<Name> message"
    private static final Pattern PLAYER_LINE = Pattern.compile("^.{0,60}?<([^<>\\s]{1,32})>\\s*(.*)$", Pattern.DOTALL);
    // Legacy formatting codes: section sign + any character
    private static final Pattern FORMAT_CODES = Pattern.compile("\u00a7.");

    private static String clean(String s) {
        return FORMAT_CODES.matcher(s).replaceAll("").replace("\u00a7", "").trim();
    }

    private static String serverKey;
    private static Path file;
    private static JsonArray entries;
    private static int newEntries;
    private static boolean dirty;

    private ChatLogger() {}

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
        Path path = logDirectory().resolve(key + ".json");
        JsonArray loaded;
        try {
            Files.createDirectories(path.getParent());
            loaded = load(path);
        } catch (IOException e) {
            LOGGER.error("Could not prepare {}", path, e);
            return "Could not read " + path + ": " + e.getMessage();
        }
        serverKey = key;
        file = path;
        entries = loaded;
        newEntries = 0;
        dirty = false;
        return (loaded.isEmpty() ? "Started logging " : "Continuing log for ") + key
                + " (" + loaded.size() + " existing messages) -> " + path;
    }

    public static synchronized String stop() {
        if (!isActive()) {
            return "Not currently logging.";
        }
        String key = serverKey;
        Path path = file;
        int added = newEntries;
        int total = entries.size();
        try {
            save();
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
            save();
        } catch (IOException e) {
            LOGGER.error("Failed to save {}", file, e);
        }
        clear();
    }

    public static synchronized void autosave() {
        if (!isActive() || !dirty) return;
        try {
            save();
        } catch (IOException e) {
            LOGGER.error("Autosave failed for {}", file, e);
        }
    }

    public static synchronized String status() {
        if (!isActive()) return "Not logging.";
        return "Logging " + serverKey + " - " + newEntries + " new this session, " + entries.size() + " total -> " + file;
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
        entries.add(o);
        newEntries++;
        dirty = true;
    }

    // ---- internals ----

    private static void clear() {
        serverKey = null;
        file = null;
        entries = null;
        newEntries = 0;
        dirty = false;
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

    private static JsonArray load(Path path) throws IOException {
        if (!Files.exists(path)) return new JsonArray();
        try (Reader r = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            JsonElement el = GSON.fromJson(r, JsonElement.class);
            if (el == null) return new JsonArray();
            if (el.isJsonArray()) return el.getAsJsonArray();
            throw new IllegalStateException("root is not an array");
        } catch (RuntimeException e) {
            // Never overwrite a file we can't parse: move it aside first.
            Path backup = path.resolveSibling(path.getFileName() + ".corrupt-" + System.currentTimeMillis());
            Files.move(path, backup, StandardCopyOption.REPLACE_EXISTING);
            LOGGER.warn("Existing log was unreadable; moved to {}", backup, e);
            return new JsonArray();
        }
    }

    private static void save() throws IOException {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try (Writer w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
            GSON.toJson(entries, w);
        }
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
        dirty = false;
    }
}
