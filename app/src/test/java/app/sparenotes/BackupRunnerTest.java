package app.sparenotes;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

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

        try {
            BackupRunner.safeStageChild(root, root, "..");
            fail("Expected traversal name to be rejected");
        } catch (SecurityException expected) {
            // Expected.
        }
    }

    @Test
    public void stageChildRejectsEscapedParent() throws Exception {
        File root = temporary.newFolder("staging");
        File outside = temporary.newFolder("outside");

        try {
            BackupRunner.safeStageChild(root, outside, "session.json");
            fail("Expected escaped parent to be rejected");
        } catch (SecurityException expected) {
            // Expected.
        }
    }

    @Test
    public void rejectsDuplicateDocumentNamesBeforeStaging() {
        Set<String> names = new HashSet<>();
        BackupRunner.requireUniqueDocumentName(names, "note.pdf");
        try {
            BackupRunner.requireUniqueDocumentName(names, "note.pdf");
            fail("Expected duplicate document name to be rejected");
        } catch (SecurityException expected) {
            // Expected.
        }
    }

    @Test
    public void sourceRootNameIsNotChanged() throws Exception {
        File staging = temporary.newFolder("source-root");

        assertEquals("Notes", BackupRunner.safeStageChild(staging, staging, "Notes").getName());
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
        try {
            BackupRunner.remotelySkipped(
                    "{\"transferredItems\":8,\"skippedItems\":0,\"failedItems\":1}", 9);
            fail("Expected failed transfer summary to be rejected");
        } catch (IOException expected) {}

        try {
            BackupRunner.remotelySkipped(
                    "{\"transferredItems\":8,\"skippedItems\":0,\"failedItems\":0}", 9);
            fail("Expected incomplete transfer summary to be rejected");
        } catch (IOException expected) {}
    }

    @Test
    public void reportsFirstUploadFailureInsteadOfSummaryCount() {
        assertEquals("NetworkError: fetch failed", BackupRunner.uploadFailure(
                "{\"failedItems\":12,\"failures\":[{\"name\":\"note.pdf\","
                        + "\"error\":\"NetworkError: fetch failed\"}]}\n"
                        + "12 item(s) failed to upload"));
    }

    @Test
    public void remainingFilesExcludeUploadsAndSkips() {
        assertEquals(5, BackupRunner.remainingFiles(12, 4, 3));
        assertEquals(0, BackupRunner.remainingFiles(12, 13, 0));
    }

    @Test
    public void copiesFileContentForRemoteReconciliation() throws Exception {
        ByteArrayOutputStream copy = new ByteArrayOutputStream();
        BackupRunner.copy(new ByteArrayInputStream(
                "note content".getBytes(StandardCharsets.UTF_8)), copy, () -> false);

        assertEquals("note content", copy.toString(StandardCharsets.UTF_8.name()));
    }

    @Test
    public void rejectsFolderCyclesAndUnsafeDepth() {
        Set<String> ancestors = new HashSet<>();
        BackupRunner.enterFolder(ancestors, "root", 0);
        try {
            BackupRunner.enterFolder(ancestors, "root", 1);
            fail("Expected folder cycle to be rejected");
        } catch (SecurityException expected) {
            // Expected.
        }

        try {
            BackupRunner.enterFolder(new HashSet<>(), "deep", BackupRunner.MAX_DEPTH + 1);
            fail("Expected unsafe nesting to be rejected");
        } catch (SecurityException expected) {
            // Expected.
        }
    }

    @Test
    public void turnsCommonFailuresIntoRecoveryInstructions() {
        assertEquals("Proton session expired. Disconnect and reconnect Proton Drive.",
                BackupRunner.failureMessage(new IOException("401 Unauthorized")));
        assertEquals("Proton Drive unavailable. Check Wi-Fi and try again.",
                BackupRunner.failureMessage(new IOException("NetworkError: fetch failed")));
        assertEquals("Source folder permission lost. Remove and add it again.",
                BackupRunner.failureMessage(new SecurityException("Permission Denial")));
        assertEquals("File exceeds 512 MiB limit: archive.zip",
                BackupRunner.failureMessage(new IOException("File exceeds 512 MiB limit: archive.zip")));
    }
}
