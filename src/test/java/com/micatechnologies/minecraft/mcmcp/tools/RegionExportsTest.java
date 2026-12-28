package com.micatechnologies.minecraft.mcmcp.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.anvil.UploadPieces;
import com.micatechnologies.minecraft.mcmcp.mcp.OutputFiles;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Whose a region export is, and who may add to, see and remove it. */
class RegionExportsTest {

    private static final String ANN = RegionExports.caller(true, "aaaaaaaa-0000-0000-0000-000000000001");
    private static final String BOB = RegionExports.caller(true, "bbbbbbbb-0000-0000-0000-000000000002");
    private static final String OPERATOR = RegionExports.caller(false, null);

    private File root;

    @BeforeEach
    void folder() throws IOException {
        root = new File(Files.createTempDirectory("mcmcp-exports").toFile(), "export");
    }

    private File export(String name, String caller) throws IOException {
        try (RegionExports.Claim claim = RegionExports.open(root, name, caller, null)) {
            assertNull(claim.refusal, claim.refusal);
            write(new File(claim.folder, "region/r.0.0.mca"), 100);
            write(new File(claim.folder, "manifest.json"), 20);
            return claim.folder;
        }
    }

    private static void write(File file, int bytes) throws IOException {
        file.getParentFile().mkdirs();
        Files.write(file.toPath(), new byte[bytes]);
    }

    private RegionExports.Removal remove(String name, String caller) {
        return RegionExports.remove(root, name, caller, job -> false);
    }

    private List<String> listed(String caller) {
        List<String> names = new ArrayList<>();
        JsonArray rows = RegionExports.list(root, caller, "", System.currentTimeMillis()).getAsJsonArray("exports");
        for (JsonElement row : rows) {
            names.add(row.getAsJsonObject().get("name").getAsString());
        }
        java.util.Collections.sort(names);
        return names;
    }

    @Test
    void aPlayerRemovesTheirOwnExportWhole() throws IOException {
        File folder = export("west", ANN);
        RegionExports.Removal removal = remove("west", ANN);
        assertNull(removal.refusal, removal.refusal);
        assertEquals(2, removal.files);
        assertEquals(120L, removal.bytes);
        assertFalse(folder.exists());
        assertTrue(root.isDirectory());
    }

    @Test
    void aPlayerIsToldTheSameOfAnothersExportAsOfOneThatDoesNotExist() throws IOException {
        File folder = export("west", ANN);
        RegionExports.Removal others = remove("west", BOB);
        assertTrue(others.notFound);
        assertTrue(new File(folder, "region/r.0.0.mca").isFile());
        assertEquals(remove("east", BOB).refusal.replace("east", "west"), others.refusal);
    }

    @Test
    void aListingNamesOnlyThePlayersOwnExportsAndAnOperatorSeesAll() throws IOException {
        export("anns", ANN);
        export("bobs", BOB);
        new File(root, "old").mkdirs();
        assertEquals(java.util.Collections.singletonList("anns"), listed(ANN));
        assertEquals(java.util.Collections.singletonList("bobs"), listed(BOB));
        assertEquals(java.util.Arrays.asList("anns", "bobs", "old"), listed(OPERATOR));
        JsonObject own = RegionExports.list(root, ANN, "an", 0L).getAsJsonArray("exports").get(0).getAsJsonObject();
        assertEquals(120L, own.get("bytes").getAsLong(), "the owner file is not part of the export");
        assertFalse(own.has("owner"));
        assertEquals(0, RegionExports.list(root, ANN, "bobs", 0L).getAsJsonArray("exports").size());
    }

    @Test
    void anExportWithNoRecordedOwnerIsRemovedOnlyByAnOperator() throws IOException {
        write(new File(root, "old/manifest.json"), 10);
        assertTrue(remove("old", ANN).notFound);
        assertTrue(new File(root, "old/manifest.json").isFile());
        assertNull(remove("old", OPERATOR).refusal);
        assertFalse(new File(root, "old").exists());
    }

    @Test
    void anOwnerFileThatCannotBeReadGivesTheExportToNoPlayer() throws IOException {
        File folder = export("west", ANN);
        for (String text : new String[] {"", "{", "[]", "{\"owner\":\"\"}", "{\"owner\":\"Ann\"}", "{\"owner\":{}}"}) {
            Files.write(new File(folder, RegionExports.OWNER_FILE).toPath(), text.getBytes(StandardCharsets.UTF_8));
            assertNull(RegionExports.ownerOf(folder), text);
            assertTrue(remove("west", ANN).notFound, text);
        }
    }

    @Test
    void aSecondCallerNeitherAddsToNorTakesOverAnExportOfTheSameName() throws IOException {
        File folder = export("west", ANN);
        for (String other : new String[] {BOB, OPERATOR}) {
            try (RegionExports.Claim claim = RegionExports.open(root, "west", other, null)) {
                assertNotNull(claim.refusal);
                assertNull(claim.folder);
            }
        }
        assertEquals(ANN, RegionExports.ownerOf(folder));
        // The owner still adds to it, as another agent of the same player does.
        assertEquals(folder, export("west", ANN));
    }

    @Test
    void aPlayerDoesNotTakeOverAnUnownedExportByExportingIntoIt() throws IOException {
        write(new File(root, "old/manifest.json"), 10);
        try (RegionExports.Claim claim = RegionExports.open(root, "old", ANN, null)) {
            assertNotNull(claim.refusal);
        }
        export("old", OPERATOR);
        assertNull(RegionExports.ownerOf(new File(root, "old")), "adding to it does not claim it");
    }

    @Test
    void ownershipIsReadFromDiskSoItOutlivesARestart() throws IOException {
        File folder = export("west", ANN);
        String saved = new String(Files.readAllBytes(new File(folder, RegionExports.OWNER_FILE).toPath()),
            StandardCharsets.UTF_8);
        assertEquals("{\"owner\":\"" + ANN + "\"}", saved);
        assertEquals(ANN, RegionExports.ownerOf(folder));
    }

    @Test
    void noNameACallerMayGiveIsTheOwnerFiles() {
        assertNotNull(UploadPieces.nameRefusal("name", RegionExports.OWNER_FILE));
    }

    @Test
    void aCompanionCallerWithNoIdIsNeverTakenForTheOperator() {
        assertThrows(IllegalArgumentException.class, () -> RegionExports.caller(true, null));
        assertThrows(IllegalArgumentException.class, () -> RegionExports.caller(true, ""));
        assertThrows(IllegalArgumentException.class, () -> RegionExports.caller(true, "../x"));
    }

    @Test
    void anExportBeingWrittenIsNotRemovedUntilEveryCallWritingItEnds() throws IOException {
        export("west", ANN);
        RegionExports.Claim first = RegionExports.open(root, "west", ANN, null);
        RegionExports.Claim second = RegionExports.open(root, "west", ANN, null);
        assertNotNull(remove("west", ANN).refusal);
        first.close();
        first.close();
        assertNotNull(remove("west", ANN).refusal, "closing one twice does not let go of the other");
        second.close();
        assertNull(remove("west", ANN).refusal);
    }

    @Test
    void aJobsExportIsNotRemovedBetweenTwoOfItsParts() throws IOException {
        try (RegionExports.Claim claim = RegionExports.open(root, "west", ANN, "j1")) {
            assertNull(claim.refusal);
        }
        RegionExports.Removal removal = RegionExports.remove(root, "west", ANN, "j1"::equals);
        assertNotNull(removal.refusal);
        assertFalse(removal.notFound);
        assertTrue(new File(root, "west").isDirectory());
        assertNull(remove("west", ANN).refusal, "the job has ended");
    }

    @Test
    void aNameThatIsAPathIsRefused() throws IOException {
        File outside = new File(root.getParentFile(), "outside");
        write(new File(outside, "keep.txt"), 5);
        root.mkdirs();
        for (String name : new String[] {null, "", ".", "..", "../outside", "a/b", "a\\b", "nul", ".x"}) {
            assertNotNull(remove(name, OPERATOR).refusal, name);
        }
        assertTrue(new File(outside, "keep.txt").isFile());
    }

    /** A symbolic link, or on Windows, where making one takes a privilege, a junction. */
    private static boolean link(File link, File target) throws IOException {
        try {
            Files.createSymbolicLink(link.toPath(), target.toPath());
            return true;
        }
        catch (IOException | UnsupportedOperationException e) {
            if (File.separatorChar != '\\') {
                return false;
            }
        }
        try {
            return new ProcessBuilder("cmd", "/c", "mklink", "/J", link.getPath(), target.getPath())
                .redirectErrorStream(true).redirectOutput(new File(link.getParentFile().getParentFile(), "mklink.log"))
                .start().waitFor() == 0;
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Test
    void aLinkIsNeverFollowedOutOfTheExports() throws IOException {
        File outside = new File(root.getParentFile(), "outside");
        write(new File(outside, "keep.txt"), 5);
        File folder = export("west", ANN);
        Assumptions.assumeTrue(link(new File(root, "link"), outside) && link(new File(folder, "inner"), outside),
            "this machine lets no test make a link");
        assertNotNull(remove("link", OPERATOR).refusal);
        assertFalse(listed(OPERATOR).contains("link"));
        assertNull(remove("west", ANN).refusal);
        assertFalse(folder.exists());
        assertTrue(new File(outside, "keep.txt").isFile());
    }

    @Test
    void aRemovedExportsFilesCanNoLongerBeFetchedUnderTheSameName() throws IOException {
        String path = new File(export("west", ANN), "manifest.json").getCanonicalPath();
        OutputFiles.issue(path, ANN);
        assertTrue(OutputFiles.mayRead(path, ANN));
        assertNull(remove("west", ANN).refusal);
        export("west", BOB);
        assertFalse(OutputFiles.mayRead(path, ANN));
    }
}
