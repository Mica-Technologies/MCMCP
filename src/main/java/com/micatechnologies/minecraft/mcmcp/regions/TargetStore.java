package com.micatechnologies.minecraft.mcmcp.regions;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import javax.annotation.Nullable;

/**
 * The named build targets of one world, kept in its {@code mcmcp-targets} folder.
 *
 * <p>Names are layered with {@code /}: {@code alto1873/structure}, {@code alto1873/fitout-L13},
 * {@code alto1873/life}. A pattern ending {@code /*} means every layer under it, merged in the order
 * the layers were <em>created</em>, so a later phase wins over an earlier one cell by cell even when the
 * earlier one is saved again (the structure re-run after the fit-out must not cover the fit-out). That
 * is how the builder that asked for this layers its work (2026-10-26).
 *
 * <p>Saving under an existing name merges by default, the new cells winning; {@code replace} starts
 * the layer over. An index beside the files records when each was created and last saved.
 *
 * <p>No Minecraft class: it is handed the folder. Calls come from worker threads, and a caller makes
 * a new store for every call, so the lock is not the store's own: it is one per folder, shared by
 * every store on it (#236, #237: a lock per instance serialised nothing, and concurrent saves lost
 * each other's entries and collided on one temp file).
 *
 * <p>The index is a convenience over the files, never the only record of them: one file per layer is
 * the truth. A missing, corrupt or short index is rebuilt from the files, the last good index is kept
 * as {@code index.json.bak}, and an index is never written with fewer entries than the one it
 * replaces unless a layer was deleted on purpose.
 */
public final class TargetStore {

    public static final String FOLDER = "mcmcp-targets";
    private static final String INDEX = "index.json";
    private static final String BACKUP = "index.json.bak";
    private static final String SUFFIX = ".target.gz";
    private static final String REPORTS = "reports";
    private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9_.-]{0,63}(/[a-z0-9][a-z0-9_.-]{0,63}){0,7}");
    private static final int MOVE_ATTEMPTS = 6;

    /** One lock per canonical folder, shared by every store made on it. */
    private static final Map<String, Object> LOCKS = new ConcurrentHashMap<>();
    private static final AtomicLong NONCE = new AtomicLong();

    private final File folder;
    private final Object lock;

    public TargetStore(File folder) {
        this.folder = folder;
        this.lock = LOCKS.computeIfAbsent(canonicalPath(folder), key -> new Object());
    }

    private static String canonicalPath(File folder) {
        try {
            return folder.getCanonicalPath();
        }
        catch (IOException e) {
            return folder.getAbsolutePath();
        }
    }

    /** What the index knows about a layer. */
    public static final class Entry {
        public final String name;
        public final int dimension;
        public final long created;
        public final long updated;
        public final long cells;
        public final long bytes;
        /** Cells the layer keeps tile-entity data for (#238); 0 for an entry written before it was counted. */
        public final long nbtCells;

        Entry(String name, int dimension, long created, long updated, long cells, long bytes) {
            this(name, dimension, created, updated, cells, bytes, 0L);
        }

        Entry(String name, int dimension, long created, long updated, long cells, long bytes, long nbtCells) {
            this.name = name;
            this.dimension = dimension;
            this.created = created;
            this.updated = updated;
            this.cells = cells;
            this.bytes = bytes;
            this.nbtCells = nbtCells;
        }

        public JsonObject toJson() {
            JsonObject json = new JsonObject();
            json.addProperty("name", name);
            json.addProperty("dimension", dimension);
            json.addProperty("cells", cells);
            json.addProperty("kb", Math.max(1L, bytes / 1024L));
            json.addProperty("created", created);
            json.addProperty("updated", updated);
            if (nbtCells > 0) {
                json.addProperty("nbtCells", nbtCells);
            }
            return json;
        }
    }

    /**
     * A failure as a caller can act on it: the exception class and message, and the cause's. A bare
     * path ({@code ./Alto/mcmcp-targets/index.json}) is what an {@code IOException} from the file
     * system says, which names neither what went wrong nor that it was a file at all.
     */
    public static String describeFailure(Throwable failure) {
        StringBuilder text = new StringBuilder();
        Throwable current = failure;
        for (int depth = 0; current != null && depth < 4; depth++) {
            if (depth > 0) {
                text.append(", caused by ");
            }
            text.append(current.getClass().getSimpleName());
            if (current.getMessage() != null) {
                text.append(": ").append(current.getMessage());
            }
            Throwable cause = current.getCause();
            current = cause == current ? null : cause;
        }
        return text.toString();
    }

    /**
     * A name as given, trimmed and lower-cased. Names are stored lower case, and a caller writing
     * {@code Alto1873/StairN} means the same layer, so it is folded rather than refused (#148).
     */
    public static String normalise(String name) {
        return name == null ? null : name.trim().toLowerCase(java.util.Locale.ROOT);
    }

    /** A message for the caller when a name cannot be used, or null when it can. */
    @Nullable
    public static String checkName(String name) {
        if (name == null || !NAME.matcher(name).matches()) {
            return "A target name is lower-case letters, digits, '_', '-' and '.', in up to 8 parts separated "
                + "by '/' (building/phase), e.g. 'alto1873/fitout-l13'.";
        }
        return null;
    }

    /** Whether a pattern names layers: {@code a/*} (every layer under a) or {@code *} (all). */
    public static boolean isPattern(String pattern) {
        return pattern.equals("*") || pattern.endsWith("/*");
    }

    public static boolean matches(String pattern, String name) {
        if (pattern.equals("*")) {
            return true;
        }
        if (pattern.endsWith("/*")) {
            return name.startsWith(pattern.substring(0, pattern.length() - 1));
        }
        return pattern.equals(name);
    }

    /** Every layer, in creation order. */
    public List<Entry> list() {
        synchronized (lock) {
            List<Entry> entries = new ArrayList<>(readIndex().values());
            entries.sort(Comparator.comparingLong((Entry e) -> e.created).thenComparing(e -> e.name));
            return entries;
        }
    }

    /** The layers a name or pattern means, in the order they are merged. */
    public List<Entry> resolve(String pattern) {
        synchronized (lock) {
            List<Entry> out = new ArrayList<>();
            for (Entry entry : list()) {
                if (matches(pattern, entry.name)) {
                    out.add(entry);
                }
            }
            return out;
        }
    }

    @Nullable
    public BuildTarget load(String name) throws IOException {
        synchronized (lock) {
            File file = file(name);
            if (!file.isFile()) {
                return null;
            }
            try (InputStream in = new FileInputStream(file)) {
                return BuildTarget.read(in);
            }
        }
    }

    /**
     * The union of the layers a name or pattern means, later layers winning per cell. Null when it
     * means none.
     *
     * @throws IOException when the layers are in different dimensions, or one cannot be read
     */
    @Nullable
    public BuildTarget union(String pattern) throws IOException {
        synchronized (lock) {
            BuildTarget union = null;
            for (Entry entry : resolve(pattern)) {
                BuildTarget layer = load(entry.name);
                if (layer == null) {
                    continue;
                }
                if (union == null) {
                    union = new BuildTarget(layer.dimension());
                }
                else if (union.dimension() != layer.dimension()) {
                    throw new IOException("'" + pattern + "' spans dimensions " + union.dimension() + " and "
                        + layer.dimension() + "; check one dimension's layers at a time.");
                }
                union.merge(layer);
            }
            return union;
        }
    }

    /**
     * Saves a layer. Merges into what is there unless {@code replace}; a different dimension always
     * replaces, since a target belongs to one world.
     *
     * @return the saved layer's entry
     */
    public Entry save(String name, BuildTarget target, boolean replace, long now) throws IOException {
        String bad = checkName(name);
        if (bad != null) {
            throw new IOException(bad);
        }
        synchronized (lock) {
            Map<String, Entry> index = readIndex();
            Entry previous = index.get(name);
            BuildTarget saved = target;
            if (!replace && previous != null) {
                BuildTarget existing = load(name);
                if (existing != null && existing.dimension() == target.dimension()) {
                    existing.merge(target);
                    saved = existing;
                }
            }
            File file = file(name);
            File parent = file.getParentFile();
            if (!parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
                throw new IOException("could not create " + parent);
            }
            File temporary = uniqueTemporary(parent, file.getName());
            try {
                try (OutputStream out = new FileOutputStream(temporary)) {
                    saved.write(out);
                }
                move(temporary, file);
            }
            finally {
                Files.deleteIfExists(temporary.toPath());
            }
            Entry entry = new Entry(name, saved.dimension(), previous == null ? now : previous.created, now,
                saved.cells(), file.length(), saved.nbtCells());
            index.put(name, entry);
            writeIndex(index, false);
            return entry;
        }
    }

    /** Deletes the layers a name or pattern means; returns their names. */
    public List<String> delete(String pattern) throws IOException {
        synchronized (lock) {
            Map<String, Entry> index = readIndex();
            List<String> deleted = new ArrayList<>();
            for (Entry entry : resolve(pattern)) {
                Files.deleteIfExists(file(entry.name).toPath());
                index.remove(entry.name);
                deleted.add(entry.name);
            }
            if (!deleted.isEmpty()) {
                writeIndex(index, true);
            }
            return deleted;
        }
    }

    private static final String DEFAULTS = "verify-defaults.json";

    /**
     * This world's verify defaults ({@code ignore}, {@code compare}, {@code sameAs}, {@code ignoreFor}),
     * applied before a call's own: a modpack's runtime state, set once rather than passed every call.
     */
    public JsonObject readDefaults() {
        synchronized (lock) {
            File file = new File(folder, DEFAULTS);
            if (!file.isFile()) {
                return new JsonObject();
            }
            try {
                JsonElement parsed = Json.parse(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
                return parsed != null && parsed.isJsonObject() ? parsed.getAsJsonObject() : new JsonObject();
            }
            catch (IOException | RuntimeException e) {
                return new JsonObject();
            }
        }
    }

    public void writeDefaults(JsonObject defaults) throws IOException {
        synchronized (lock) {
            if (!folder.isDirectory() && !folder.mkdirs() && !folder.isDirectory()) {
                throw new IOException("could not create " + folder);
            }
            File temporary = uniqueTemporary(folder, DEFAULTS);
            try {
                Files.write(temporary.toPath(), Json.writePretty(defaults).getBytes(StandardCharsets.UTF_8));
                move(temporary, new File(folder, DEFAULTS));
            }
            finally {
                Files.deleteIfExists(temporary.toPath());
            }
        }
    }

    private File file(String name) {
        return new File(folder, name.replace('/', File.separatorChar) + SUFFIX);
    }

    /** A temporary name no other write shares, beside what it will become. */
    private static File uniqueTemporary(File parent, String name) {
        return new File(parent, name + "." + System.nanoTime() + "-" + NONCE.incrementAndGet() + ".tmp");
    }

    /**
     * Moves a finished temporary file over its target, atomically where the file system can. On Windows a
     * file another process has open (a virus scanner, a backup, someone's editor) refuses the move for a
     * moment, so it is tried a few times before it is reported.
     */
    private static void move(File from, File to) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < MOVE_ATTEMPTS; attempt++) {
            try {
                try {
                    Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
                }
                catch (AtomicMoveNotSupportedException e) {
                    Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
                return;
            }
            catch (IOException e) {
                last = e;
                try {
                    Thread.sleep(40L * (attempt + 1));
                }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        throw new IOException("could not replace " + to.getName() + " (" + describeFailure(last) + ")", last);
    }

    /** The index as written, or null when it is missing or unreadable. */
    @Nullable
    private static Map<String, Entry> parseIndex(File file) {
        if (!file.isFile()) {
            return null;
        }
        try {
            JsonElement parsed = Json.parse(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            if (parsed == null || !parsed.isJsonObject()) {
                return null;
            }
            Map<String, Entry> index = new LinkedHashMap<>();
            for (Map.Entry<String, JsonElement> item : parsed.getAsJsonObject().entrySet()) {
                if (!item.getValue().isJsonObject()) {
                    continue;
                }
                JsonObject e = item.getValue().getAsJsonObject();
                index.put(item.getKey(), new Entry(item.getKey(), Json.getInt(e, "dimension", 0),
                    Json.getLong(e, "created", 0L), Json.getLong(e, "updated", 0L), Json.getLong(e, "cells", 0L),
                    Json.getLong(e, "bytes", 0L), Json.getLong(e, "nbtCells", 0L)));
            }
            return index;
        }
        catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * The index, made whole: the file as written (or its backup when it is unreadable), plus an entry for
     * every layer file it does not list. A lost entry cannot stay lost, since the layer's own file says
     * what the entry would.
     */
    private Map<String, Entry> readIndex() {
        Map<String, Entry> index = parseIndex(new File(folder, INDEX));
        if (index == null) {
            index = parseIndex(new File(folder, BACKUP));
        }
        if (index == null) {
            index = new LinkedHashMap<>();
        }
        if (folder.isDirectory()) {
            recover(folder, "", index);
        }
        return index;
    }

    /** Adds an entry, read from its file, for each layer file under {@code dir} the index lacks. */
    private void recover(File dir, String prefix, Map<String, Entry> index) {
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            String leaf = child.getName();
            if (child.isDirectory()) {
                if (prefix.isEmpty() && REPORTS.equals(leaf)) {
                    continue;
                }
                recover(child, prefix + leaf + "/", index);
            }
            else if (leaf.endsWith(SUFFIX)) {
                String name = prefix + leaf.substring(0, leaf.length() - SUFFIX.length());
                if (index.containsKey(name) || checkName(name) != null) {
                    continue;
                }
                try (InputStream in = new FileInputStream(child)) {
                    BuildTarget layer = BuildTarget.read(in);
                    long modified = child.lastModified();
                    index.put(name, new Entry(name, layer.dimension(), modified, modified, layer.cells(),
                        child.length(), layer.nbtCells()));
                }
                catch (IOException | RuntimeException e) {
                    // A file that is not a readable layer is not listed; it is left where it is.
                }
            }
        }
    }

    /**
     * Writes the index through a temporary file of its own and an atomic move, after keeping the one it
     * replaces as the backup. Refuses to write fewer entries than the file holds now unless a layer was
     * deleted on purpose: an index that shrinks without a delete is a lost update, and the next call
     * would have taken the loss for the truth.
     */
    private void writeIndex(Map<String, Entry> index, boolean deliberateShrink) throws IOException {
        if (!folder.isDirectory() && !folder.mkdirs() && !folder.isDirectory()) {
            throw new IOException("could not create " + folder);
        }
        File file = new File(folder, INDEX);
        Map<String, Entry> onDisk = parseIndex(file);
        if (!deliberateShrink && onDisk != null && index.size() < onDisk.size()) {
            throw new IOException("refusing to write an index of " + index.size() + " targets over one of "
                + onDisk.size() + ": nothing was deleted, so entries would be lost");
        }
        JsonObject json = new JsonObject();
        for (Entry entry : index.values()) {
            JsonObject e = new JsonObject();
            e.addProperty("dimension", entry.dimension);
            e.addProperty("created", entry.created);
            e.addProperty("updated", entry.updated);
            e.addProperty("cells", entry.cells);
            e.addProperty("bytes", entry.bytes);
            if (entry.nbtCells > 0) {
                e.addProperty("nbtCells", entry.nbtCells);
            }
            json.add(entry.name, e);
        }
        if (onDisk != null && !onDisk.isEmpty()) {
            try {
                Files.copy(file.toPath(), new File(folder, BACKUP).toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            catch (IOException e) {
                // The backup is a courtesy; failing to take it must not fail the save.
            }
        }
        File temporary = uniqueTemporary(folder, INDEX);
        try {
            Files.write(temporary.toPath(), Json.writePretty(json).getBytes(StandardCharsets.UTF_8));
            move(temporary, file);
        }
        finally {
            Files.deleteIfExists(temporary.toPath());
        }
    }
}
