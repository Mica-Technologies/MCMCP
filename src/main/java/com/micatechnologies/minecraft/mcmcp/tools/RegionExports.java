package com.micatechnologies.minecraft.mcmcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.anvil.UploadPieces;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.mcp.OutputFiles;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import javax.annotation.Nullable;

/**
 * Whose each region export is, and removing one (#264).
 *
 * <p>Players share a server's export folder through the companion, so an export records who made it, in
 * a file inside its own folder that lasts as long as the export does, restarts included. The owner is
 * the player, not the agent: agents of one player share one identity. The rules:
 *
 * <ul>
 *   <li>the owner is written only by the call that made the folder, before anything else is in it;</li>
 *   <li>a player adds to, sees and removes only exports recorded as theirs. One with no readable owner,
 *       as all made before this was recorded, is the operator's alone;</li>
 *   <li>the operator (an endpoint caller) sees and removes any, and adds to all but a player's;</li>
 *   <li>a player is told the same of another's export as of one that does not exist.</li>
 * </ul>
 *
 * <p>No Minecraft class here: it is files, and it is tested as files.
 */
final class RegionExports {

    /** Holds the owner. '~' is in no name a caller may give, so no export or upload can be called this. */
    static final String OWNER_FILE = "owner~.json";

    /** The owner recorded for an endpoint caller's export. */
    static final String ENDPOINT = "endpoint";

    /** The most exports one listing names. */
    static final int MAX_LISTED = 200;

    private static final int MAX_DEPTH = 8;
    private static final int MAX_OWNER_BYTES = 4096;
    private static final int JOBS_KEPT = 1024;
    private static final Pattern PLAYER = Pattern.compile("player:[0-9a-z-]{1,64}");

    private static final Object LOCK = new Object();
    /** Calls writing into each export now. Under {@link #LOCK}, as the two below. */
    private static final Map<String, Integer> WRITING = new HashMap<>();
    private static final Set<String> REMOVING = new HashSet<>();
    /** The job that last wrote into each export: it may be between two parts. */
    private static final Map<String, String> JOBS = new LinkedHashMap<String, String>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > JOBS_KEPT;
        }
    };

    private RegionExports() {
    }

    /**
     * The owner key of a caller, from its connection.
     *
     * @throws IllegalArgumentException for a companion caller with no usable id, which must never pass
     *                                  for the operator
     */
    static String caller(boolean companion, @Nullable String playerId) {
        if (!companion) {
            return ENDPOINT;
        }
        String key = "player:" + (playerId == null ? "" : playerId.toLowerCase(Locale.ROOT));
        if (!PLAYER.matcher(key).matches()) {
            throw new IllegalArgumentException("This connection has no player id, so it can own no export.");
        }
        return key;
    }

    /** An export folder held for writing until closed, or why it may not be written. */
    static final class Claim implements Closeable {

        @Nullable
        final String refusal;
        @Nullable
        final File folder;
        @Nullable
        private String key;

        private Claim(@Nullable String refusal, @Nullable File folder, @Nullable String key) {
            this.refusal = refusal;
            this.folder = folder;
            this.key = key;
        }

        @Override
        public void close() {
            synchronized (LOCK) {
                if (key != null) {
                    int left = WRITING.getOrDefault(key, 1) - 1;
                    if (left > 0) {
                        WRITING.put(key, left);
                    }
                    else {
                        WRITING.remove(key);
                    }
                    key = null;
                }
            }
        }
    }

    /**
     * Makes the export {@code name} for {@code caller}, or opens one of theirs to add to.
     *
     * @param job the job the call runs in, or null
     */
    static Claim open(File root, String name, String caller, @Nullable String job) throws IOException {
        String bad = UploadPieces.nameRefusal("name", name);
        if (bad != null) {
            return new Claim(bad, null, null);
        }
        if (!root.isDirectory() && !root.mkdirs()) {
            throw new IOException("Could not make the export folder on the game's machine.");
        }
        File folder = new File(root, name);
        String key = key(root, name);
        synchronized (LOCK) {
            if (REMOVING.contains(key)) {
                return new Claim("The export '" + name + "' is being removed; use another name.", null, null);
            }
            // mkdir is true for the one caller that made it, so two callers cannot both become the owner.
            if (folder.mkdir()) {
                try {
                    writeOwner(folder, caller);
                }
                catch (IOException e) {
                    Files.deleteIfExists(new File(folder, OWNER_FILE).toPath());
                    Files.deleteIfExists(folder.toPath());
                    throw e;
                }
            }
            else if (!isDirectChild(root, folder) || !mayAdd(ownerOf(folder), caller)) {
                return new Claim("The export name '" + name + "' cannot be used here; use another.", null, null);
            }
            WRITING.merge(key, 1, Integer::sum);
            if (job != null) {
                JOBS.put(key, job);
            }
        }
        return new Claim(null, folder, key);
    }

    private static boolean mayAdd(@Nullable String owner, String caller) {
        return caller.equals(owner) || ENDPOINT.equals(caller) && owner == null;
    }

    private static boolean maySeeAndRemove(@Nullable String owner, String caller) {
        return ENDPOINT.equals(caller) || caller.equals(owner);
    }

    /** What a removal did, or why it did not. */
    static final class Removal {

        @Nullable
        final String refusal;
        /** Refused because the caller has no such export. */
        final boolean notFound;
        final int files;
        final long bytes;

        private Removal(@Nullable String refusal, boolean notFound, int files, long bytes) {
            this.refusal = refusal;
            this.notFound = notFound;
            this.files = files;
            this.bytes = bytes;
        }

        private static Removal refused(String why) {
            return new Removal(why, false, 0, 0L);
        }
    }

    /**
     * Deletes the export {@code name}, whole, when {@code caller} may.
     *
     * @param jobRuns whether the job of this id still runs, and so may write to its export again
     */
    static Removal remove(File root, @Nullable String name, String caller, Predicate<String> jobRuns) {
        String bad = UploadPieces.nameRefusal("name", name);
        if (bad != null) {
            return Removal.refused(bad);
        }
        File folder = new File(root, name);
        String key = key(root, name);
        String owner;
        String job;
        synchronized (LOCK) {
            owner = isDirectChild(root, folder) ? ownerOf(folder) : null;
            if (!isDirectChild(root, folder) || !maySeeAndRemove(owner, caller)) {
                return new Removal("You have no export '" + name + "'. server_list_exports names yours.", true, 0, 0L);
            }
            job = JOBS.get(key);
        }
        // Outside the lock: it asks the job manager, which has a lock of its own.
        if (job != null && jobRuns.test(job)) {
            return Removal.refused("Job " + job + " is still exporting into '" + name + "'. Nothing was removed.");
        }
        synchronized (LOCK) {
            if (WRITING.containsKey(key) || !REMOVING.add(key)) {
                return Removal.refused("The export '" + name + "' is still being written or removed. Try again "
                    + "once that ends.");
            }
        }
        long[] removed = new long[2];
        try {
            // Asked again, now that nothing else can make or remove it.
            if (!isDirectChild(root, folder) || !maySeeAndRemove(ownerOf(folder), caller)) {
                return new Removal("You have no export '" + name + "'. server_list_exports names yours.", true, 0, 0L);
            }
            String canonical = folder.getCanonicalPath();
            Path marker = new File(folder, OWNER_FILE).toPath();
            // The owner goes last: a removal cut short by a file in use can be asked for again.
            deleteInside(folder, 0, removed);
            Files.deleteIfExists(marker);
            try {
                Files.delete(folder.toPath());
            }
            catch (IOException e) {
                if (owner != null) {
                    writeOwner(folder, owner);
                }
                throw e;
            }
            OutputFiles.forgetUnder(canonical);
            synchronized (LOCK) {
                JOBS.remove(key);
            }
            return new Removal(null, false, (int) removed[0], removed[1]);
        }
        catch (IOException e) {
            return Removal.refused("Removed " + removed[0] + " file(s) of '" + name + "', then failed ("
                + e.getClass().getSimpleName() + "): one may be in use. Try again.");
        }
        finally {
            synchronized (LOCK) {
                REMOVING.remove(key);
            }
        }
    }

    /**
     * The exports {@code caller} may see, newest first: a player's own, or all of them, with whose each
     * is, for an endpoint caller.
     *
     * @param now the current time, passed in so a test can fix it
     */
    static JsonObject list(File root, String caller, String prefix, long now) {
        List<Object[]> found = new ArrayList<>();
        File[] entries = root.listFiles();
        if (entries != null) {
            for (File entry : entries) {
                if (!entry.getName().startsWith(prefix) || !isPlainFolder(entry)) {
                    continue;
                }
                String owner = ownerOf(entry);
                if (maySeeAndRemove(owner, caller)) {
                    found.add(new Object[] {entry, owner, entry.lastModified()});
                }
            }
        }
        found.sort((a, b) -> Long.compare((Long) b[2], (Long) a[2]));
        JsonArray rows = new JsonArray();
        for (Object[] each : found.subList(0, Math.min(MAX_LISTED, found.size()))) {
            File folder = (File) each[0];
            JsonObject row = new JsonObject();
            row.addProperty("name", folder.getName());
            row.addProperty("bytes", sizeOf(folder, 0));
            row.addProperty("ageSeconds", Math.max(0L, (now - (Long) each[2]) / 1000L));
            if (ENDPOINT.equals(caller) && each[1] != null) {
                row.addProperty("owner", (String) each[1]);
            }
            rows.add(row);
        }
        JsonObject json = new JsonObject();
        json.add("exports", rows);
        if (found.size() > rows.size()) {
            json.addProperty("more", found.size() - rows.size());
        }
        return json;
    }

    /** Who an export is recorded as made by, or null when that cannot be told for sure. */
    @Nullable
    static String ownerOf(File folder) {
        Path file = new File(folder, OWNER_FILE).toPath();
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_OWNER_BYTES) {
                return null;
            }
            JsonElement parsed = Json.parse(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
            String owner = parsed != null && parsed.isJsonObject()
                ? Json.getString(parsed.getAsJsonObject(), "owner", null) : null;
            return owner != null && (ENDPOINT.equals(owner) || PLAYER.matcher(owner).matches()) ? owner : null;
        }
        catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static void writeOwner(File folder, String owner) throws IOException {
        Files.write(new File(folder, OWNER_FILE).toPath(),
            Json.write(Json.obj("owner", owner)).getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW);
    }

    /** One key a folder: Windows takes two spellings of a name for the same one. */
    private static String key(File root, String name) {
        return root.getAbsolutePath() + File.separator + name.toLowerCase(Locale.ROOT);
    }

    /** Whether {@code folder} is a real folder right inside {@code root}. */
    private static boolean isDirectChild(File root, File folder) {
        try {
            return isPlainFolder(folder) && root.toPath().toRealPath().equals(folder.toPath().toRealPath().getParent());
        }
        catch (IOException e) {
            return false;
        }
    }

    /**
     * Whether a path is a folder and not a link to one. A Windows junction is no symbolic link to Java,
     * but a folder that is also "other".
     */
    private static boolean isPlainFolder(File file) {
        try {
            BasicFileAttributes attributes = Files.readAttributes(file.toPath(), BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
            return attributes.isDirectory() && !attributes.isSymbolicLink() && !attributes.isOther();
        }
        catch (IOException e) {
            return false;
        }
    }

    /** Empties a folder but for the owner file at its top. A link in it goes; what it points at does not. */
    private static void deleteInside(File folder, int depth, long[] removed) throws IOException {
        File[] entries = folder.listFiles();
        if (entries == null || depth > MAX_DEPTH) {
            throw new IOException("Could not read a folder of the export");
        }
        for (File entry : entries) {
            if (depth == 0 && OWNER_FILE.equals(entry.getName())) {
                continue;
            }
            if (isPlainFolder(entry)) {
                deleteInside(entry, depth + 1, removed);
                Files.delete(entry.toPath());
                continue;
            }
            long size = Files.isRegularFile(entry.toPath(), LinkOption.NOFOLLOW_LINKS) ? entry.length() : 0L;
            Files.delete(entry.toPath());
            removed[0]++;
            removed[1] += size;
        }
    }

    private static long sizeOf(File folder, int depth) {
        File[] entries = folder.listFiles();
        long total = 0L;
        if (entries == null || depth > MAX_DEPTH) {
            return total;
        }
        for (File entry : entries) {
            if (isPlainFolder(entry)) {
                total += sizeOf(entry, depth + 1);
            }
            else if (Files.isRegularFile(entry.toPath(), LinkOption.NOFOLLOW_LINKS)
                && !OWNER_FILE.equals(entry.getName())) {
                total += entry.length();
            }
        }
        return total;
    }
}
