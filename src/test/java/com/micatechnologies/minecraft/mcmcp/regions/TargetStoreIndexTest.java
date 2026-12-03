package com.micatechnologies.minecraft.mcmcp.regions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

class TargetStoreIndexTest {

    private static File folder() throws IOException {
        File folder = Files.createTempDirectory("mcmcp-targets-index").toFile();
        folder.deleteOnExit();
        return folder;
    }

    private static BuildTarget one(int x) {
        BuildTarget target = new BuildTarget(0);
        target.put(x, 64, 0, "csm:brick");
        return target;
    }

    @Test
    void concurrentSavesThroughSeparateStoresOnOneFolderKeepEveryTarget() throws Exception {
        File folder = folder();
        int writers = 8;
        int each = 6;
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Void>> results = new ArrayList<>();
        for (int w = 0; w < writers; w++) {
            final int writer = w;
            results.add(pool.submit((Callable<Void>) () -> {
                start.await();
                for (int i = 0; i < each; i++) {
                    // A new store per call, as the tools make one: the lock cannot live in the instance.
                    new TargetStore(folder).save("lot" + writer + "/l" + i, one(i), true, 1000L + i);
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<Void> result : results) {
            result.get();
        }
        pool.shutdown();

        assertEquals(writers * each, new TargetStore(folder).list().size(),
            "no save may drop another's entry or fail on a shared temp file");
    }

    @Test
    void aDeletedIndexIsRebuiltFromTheLayerFiles() throws IOException {
        File folder = folder();
        TargetStore store = new TargetStore(folder);
        store.save("tower/structure", one(0), false, 100L);
        store.save("tower/life", one(1), false, 200L);
        assertTrue(new File(folder, "index.json").delete());
        assertTrue(new File(folder, "index.json.bak").delete() || !new File(folder, "index.json.bak").exists());

        List<TargetStore.Entry> listed = new TargetStore(folder).list();

        assertEquals(2, listed.size());
        assertNotNull(new TargetStore(folder).union("tower/*"));
    }

    @Test
    void anIndexThatLostEntriesGetsThemBackFromTheFilesBeforeTheNextSaveWritesIt() throws IOException {
        File folder = folder();
        TargetStore store = new TargetStore(folder);
        for (int i = 0; i < 5; i++) {
            store.save("b/l" + i, one(i), false, 10L + i);
        }
        // What the 2026-12-02 wipe left: an index naming only the last few.
        Files.write(new File(folder, "index.json").toPath(),
            "{\"b/l4\":{\"dimension\":0,\"created\":14,\"updated\":14,\"cells\":1,\"bytes\":10}}"
                .getBytes(StandardCharsets.UTF_8));

        new TargetStore(folder).save("b/l5", one(5), false, 99L);

        assertEquals(6, new TargetStore(folder).list().size());
    }

    @Test
    void aCorruptIndexFallsBackToTheBackupAndTheFiles() throws IOException {
        File folder = folder();
        TargetStore store = new TargetStore(folder);
        store.save("a/one", one(0), false, 1L);
        store.save("a/two", one(1), false, 2L);
        Files.write(new File(folder, "index.json").toPath(), "{not json".getBytes(StandardCharsets.UTF_8));

        assertEquals(2, new TargetStore(folder).list().size());
        new TargetStore(folder).save("a/three", one(2), false, 3L);
        assertEquals(3, new TargetStore(folder).list().size());
    }

    @Test
    void theLastGoodIndexIsKeptAsABackupWhenASaveReplacesIt() throws IOException {
        File folder = folder();
        TargetStore store = new TargetStore(folder);
        store.save("a/one", one(0), false, 1L);
        store.save("a/two", one(1), false, 2L);

        File backup = new File(folder, "index.json.bak");
        assertTrue(backup.isFile());
        String text = new String(Files.readAllBytes(backup.toPath()), StandardCharsets.UTF_8);
        assertTrue(text.contains("a/one") && !text.contains("a/two"), "the backup is the index before the save");
    }

    @Test
    void aSaveLeavesNoTemporaryFileBehind() throws IOException {
        File folder = folder();
        new TargetStore(folder).save("a/one", one(0), false, 1L);

        List<String> strays = new ArrayList<>();
        File[] files = folder.listFiles();
        for (File file : files) {
            if (file.getName().endsWith(".tmp")) {
                strays.add(file.getName());
            }
        }
        assertTrue(strays.isEmpty(), "left behind: " + strays);
    }

    @Test
    void aDeliberateDeleteMayShrinkTheIndex() throws IOException {
        File folder = folder();
        TargetStore store = new TargetStore(folder);
        store.save("a/one", one(0), false, 1L);
        store.save("a/two", one(1), false, 2L);

        assertEquals(1, store.delete("a/one").size());
        assertEquals(1, new TargetStore(folder).list().size());
    }

    @Test
    void aFailureIsDescribedByClassAndCauseNotOnlyByItsPath() {
        IOException failure = new IOException("./Alto/mcmcp-targets/index.json",
            new java.nio.file.AccessDeniedException("index.json.tmp"));

        String text = TargetStore.describeFailure(failure);

        assertEquals("IOException: ./Alto/mcmcp-targets/index.json, caused by AccessDeniedException: index.json.tmp",
            text);
    }
}
