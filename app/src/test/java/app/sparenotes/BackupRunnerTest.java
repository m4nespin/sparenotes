package app.sparenotes;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

public final class BackupRunnerTest {
    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void stageChildStaysInsideParent() throws Exception {
        File root = temporary.newFolder("staging");
        File parent = new File(root, "folder");

        assertEquals(new File(parent, "note.pdf").getCanonicalFile(),
                BackupRunner.safeStageChild(root, parent, "note.pdf"));
    }

    @Test
    public void stageChildRejectsTraversalName() throws Exception {
        File root = temporary.newFolder("staging");

        assertThrows(SecurityException.class,
                () -> BackupRunner.safeStageChild(root, root, ".."));
    }

    @Test
    public void stageChildRejectsEscapedParent() throws Exception {
        File root = temporary.newFolder("staging");
        File outside = temporary.newFolder("outside");

        assertThrows(SecurityException.class,
                () -> BackupRunner.safeStageChild(root, outside, "session.json"));
    }

    @Test
    public void rejectsDuplicateDocumentNamesBeforeStaging() {
        Set<String> names = new HashSet<>();
        BackupRunner.requireUniqueDocumentName(names, "note.pdf");
        assertThrows(SecurityException.class,
                () -> BackupRunner.requireUniqueDocumentName(names, "note.pdf"));
    }

    @Test
    public void batchFlushesAtEitherLimit() {
        assertFalse(BackupRunner.shouldFlush(BackupRunner.BATCH_BYTES - 1, BackupRunner.BATCH_FILES - 1));
        assertTrue(BackupRunner.shouldFlush(BackupRunner.BATCH_BYTES, 1));
        assertTrue(BackupRunner.shouldFlush(1, BackupRunner.BATCH_FILES));
    }

    @Test
    public void readsRemoteSkipsFromTransferSummary() throws Exception {
        assertEquals(7, BackupRunner.remotelySkipped(
                "{\"transferredItems\":2,\"skippedItems\":7,\"failedItems\":0}", 9));
    }

    @Test
    public void transferSummaryCandidatesIncludeStagedDirectories() throws Exception {
        File root = temporary.newFolder("batch-root");
        assertTrue(new File(root, "nested/deeper").mkdirs());
        int candidates = BackupRunner.transferCandidates(root, 3);

        assertEquals(6, candidates);
        assertEquals(2, BackupRunner.remotelySkipped(
                "{\"transferredItems\":4,\"skippedItems\":2,\"failedItems\":0}", candidates));
    }

    @Test
    public void rejectsFailedOrIncompleteTransferSummary() throws Exception {
        assertThrows(IOException.class, () -> BackupRunner.remotelySkipped(
                "{\"transferredItems\":8,\"skippedItems\":0,\"failedItems\":1}", 9));
        assertThrows(IOException.class, () -> BackupRunner.remotelySkipped(
                "{\"transferredItems\":8,\"skippedItems\":0,\"failedItems\":0}", 9));
    }

    @Test
    public void copiesFileContentForRemoteReconciliation() throws Exception {
        ByteArrayOutputStream copy = new ByteArrayOutputStream();
        BackupRunner.copy(new ByteArrayInputStream(
                "note content".getBytes(StandardCharsets.UTF_8)), copy);

        assertEquals("note content", copy.toString(StandardCharsets.UTF_8.name()));
    }

    @Test
    public void interruptedCopyStops() {
        Thread.currentThread().interrupt();
        try {
            assertThrows(InterruptedException.class, () -> BackupRunner.copy(
                    new ByteArrayInputStream(new byte[]{1}), new ByteArrayOutputStream()));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    public void rejectsFolderCyclesAndUnsafeDepth() {
        Set<String> ancestors = new HashSet<>();
        BackupRunner.enterFolder(ancestors, "root", 0);
        assertThrows(SecurityException.class,
                () -> BackupRunner.enterFolder(ancestors, "root", 1));
        assertThrows(SecurityException.class,
                () -> BackupRunner.enterFolder(new HashSet<>(), "deep", BackupRunner.MAX_DEPTH + 1));
    }

    @Test
    public void fingerprintNeedsModificationTime() {
        assertEquals("10:20", BackupRunner.fingerprint(10, 20));
        assertEquals(null, BackupRunner.fingerprint(10, 0));
    }

    @Test
    public void deletedPathsOnlyCoverRootsThatStillListFiles() {
        Set<String> uploaded = Set.of("Notes/a.note", "Notes/sub/b.note", "Notes/c.note",
                "Removed/d.note", "Empty/e.note");
        Set<String> seen = Set.of("Notes/a.note");

        assertEquals(Set.of("Notes/sub/b.note", "Notes/c.note"),
                new HashSet<>(BackupRunner.deletedPaths(uploaded, seen)));
        assertTrue(BackupRunner.deletedPaths(uploaded, Set.of()).isEmpty());
    }

    @Test
    public void manifestRoundTripsUnusualNames() throws Exception {
        File file = new File(temporary.getRoot(), "manifest.properties");
        java.util.Properties manifest = new java.util.Properties();
        manifest.setProperty("Note = 1:2/ä #x\nline.note", "10:20");
        BackupRunner.saveManifest(manifest, file);

        assertEquals(manifest, BackupRunner.loadManifest(file));
    }

    @Test
    public void missingOrCorruptManifestIsEmpty() throws Exception {
        File file = new File(temporary.getRoot(), "manifest.properties");
        assertTrue(BackupRunner.loadManifest(file).isEmpty());

        java.nio.file.Files.write(file.toPath(), "bad=\\u12".getBytes(StandardCharsets.ISO_8859_1));
        assertTrue(BackupRunner.loadManifest(file).isEmpty());
    }

}
