package app.sparenotes;

import android.content.Context;
import android.database.Cursor;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.provider.DocumentsContract;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class BackupRunner {
    private static final String REMOTE_PARENT = "/my-files";
    private static final String REMOTE_NAME = "SpareNotes";
    private static final String REMOTE_PATH = REMOTE_PARENT + "/" + REMOTE_NAME;
    static final long BATCH_BYTES = 128L * 1024L * 1024L;
    static final int BATCH_FILES = 100;
    static final long MAX_FILE_BYTES = 512L * 1024L * 1024L;
    static final int MAX_DOCUMENTS = 10_000;
    static final int MAX_DEPTH = 64;
    private static final Pattern TRANSFERRED_ITEMS = Pattern.compile("\\\"transferredItems\\\"\\s*:\\s*(\\d+)");
    private static final Pattern SKIPPED_ITEMS = Pattern.compile("\\\"skippedItems\\\"\\s*:\\s*(\\d+)");
    private static final Pattern FAILED_ITEMS = Pattern.compile("\\\"failedItems\\\"\\s*:\\s*(\\d+)");
    private static final Pattern FAILURE_ERROR = Pattern.compile(
            "\\\"error\\\"\\s*:\\s*\\\"((?:\\\\.|[^\\\"\\\\])*)\\\"");

    private final Context context;
    private final BooleanSupplier stopped;
    private final Consumer<String> progress;
    private boolean remoteReady;

    BackupRunner(Context context, BooleanSupplier stopped, Consumer<String> progress) {
        this.context = context;
        this.stopped = stopped;
        this.progress = progress;
    }

    boolean run() {
        Set<String> sources = SpareNotesStore.sources(context);
        if (sources.isEmpty()) return true;
        if (!CliRunner.connected(context)) {
            status("Connect Proton Drive to start backup");
            return true;
        }
        if (!onWifi()) {
            status("Waiting for Wi-Fi");
            return true;
        }

        File staging = new File(context.getCacheDir(), "backup-staging");
        deleteRecursively(staging);
        if (!staging.mkdirs()) {
            status("Backup failed: cannot create staging folder");
            return false;
        }
        status("Counting files…");

        Counts counts = new Counts();
        try {
            counts.totalFiles = countFiles(sources);
            status(counts.progress());
            for (String sourceValue : sources) {
                checkStopped();
                Uri sourceTree = Uri.parse(sourceValue);
                Doc sourceRoot = readDocument(rootDocument(sourceTree));
                if (sourceRoot == null) {
                    counts.failed++;
                    counts.problem = "Source folder unavailable. Remove and add it again.";
                    continue;
                }
                File stageRoot = safeStageChild(staging, staging, sourceRoot.name);
                Batch batch = new Batch(staging, stageRoot, counts);
                stageFolder(sourceTree, sourceRoot.id, stageRoot, "", batch,
                        new HashSet<>(), 0);
                flush(batch);
            }

            status(counts.summary());
            return counts.failed == 0;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            status("Backup stopped");
            return false;
        } catch (Exception error) {
            status("Backup failed: " + failureMessage(error));
            return false;
        } finally {
            deleteRecursively(staging);
        }
    }

    private int countFiles(Set<String> sources) throws Exception {
        Counts counts = new Counts();
        Set<String> rootNames = new HashSet<>();
        for (String sourceValue : sources) {
            checkStopped();
            Uri sourceTree = Uri.parse(sourceValue);
            Doc sourceRoot = readDocument(rootDocument(sourceTree));
            if (sourceRoot != null) {
                requireUniqueDocumentName(rootNames, sourceRoot.name);
                countFolder(sourceTree, sourceRoot.id, counts, new HashSet<>(), 0);
            }
        }
        return counts.totalFiles;
    }

    private void countFolder(Uri sourceTree, String sourceFolderId, Counts counts,
                             Set<String> ancestors, int depth) throws Exception {
        enterFolder(ancestors, sourceFolderId, depth);
        Set<String> usedNames = new HashSet<>();
        try {
            for (Doc child : children(sourceTree, sourceFolderId)) {
                checkStopped();
                if (++counts.documents > MAX_DOCUMENTS) {
                    throw new SecurityException("Backup contains too many documents");
                }
                requireUniqueDocumentName(usedNames, child.name);
                if (child.directory()) {
                    countFolder(sourceTree, child.id, counts, ancestors, depth + 1);
                } else {
                    counts.totalFiles++;
                }
            }
        } finally {
            ancestors.remove(sourceFolderId);
        }
    }

    private void stageFolder(Uri sourceTree, String sourceFolderId,
                             File stageFolder, String relativePath, Batch batch,
                             Set<String> ancestors, int depth) throws Exception {
        enterFolder(ancestors, sourceFolderId, depth);
        Set<String> usedNames = new HashSet<>();
        try {
            for (Doc child : children(sourceTree, sourceFolderId)) {
                checkStopped();
                if (++batch.counts.documents > MAX_DOCUMENTS) {
                    throw new SecurityException("Backup contains too many documents");
                }
                requireUniqueDocumentName(usedNames, child.name);
                String path = relativePath.isEmpty() ? child.name : relativePath + "/" + child.name;
                if (child.directory()) {
                    stageFolder(sourceTree, child.id,
                            safeStageChild(batch.staging, stageFolder, child.name), path, batch,
                            ancestors, depth + 1);
                    continue;
                }
                if (child.size > MAX_FILE_BYTES) throw new IOException("File exceeds 512 MiB limit: " + path);
                if (!stageFolder.exists() && !stageFolder.mkdirs()) {
                    throw new IllegalStateException("Cannot stage " + path);
                }
                File target = safeStageChild(batch.staging, stageFolder, child.name);
                try (InputStream input = context.getContentResolver().openInputStream(documentUri(sourceTree, child.id));
                     FileOutputStream output = new FileOutputStream(target)) {
                    if (input == null) throw new IllegalStateException("Cannot read " + path);
                    copy(input, output, stopped);
                }
                batch.files++;
                batch.bytes += target.length();
                if (shouldFlush(batch.bytes, batch.files)) flush(batch);
            }
        } finally {
            ancestors.remove(sourceFolderId);
        }
    }

    static void enterFolder(Set<String> ancestors, String documentId, int depth) {
        if (documentId == null || depth > MAX_DEPTH) {
            throw new SecurityException("Backup folder nesting is unsafe");
        }
        if (!ancestors.add(documentId)) throw new SecurityException("Backup folder cycle detected");
    }

    static void copy(InputStream input, OutputStream output,
                     BooleanSupplier stopped) throws IOException, InterruptedException {
        byte[] buffer = new byte[64 * 1024];
        long bytes = 0;
        int read;
        while ((read = input.read(buffer)) != -1) {
            if (stopped.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Backup stopped");
            }
            bytes += read;
            if (bytes > MAX_FILE_BYTES) throw new IOException("File exceeds 512 MiB limit");
            output.write(buffer, 0, read);
        }
    }

    private void flush(Batch batch) throws Exception {
        if (batch.files == 0) return;
        checkStopped();
        ensureRemoteFolder();
        status(batch.counts.progress());
        CliRunner.Result upload = CliRunner.authenticated(context,
                "filesystem", "upload",
                "--json",
                "--file-conflict-strategy", "replace",
                "--folder-conflict-strategy", "merge",
                "--skip-thumbnails",
                batch.root.getAbsolutePath(), REMOTE_PATH);
        checkStopped();
        if (!upload.success()) throw new IOException(uploadFailure(upload.output));

        int remotelySkipped = remotelySkipped(
                upload.output, transferCandidates(batch.root, batch.files));
        batch.counts.uploaded += batch.files - remotelySkipped;
        batch.counts.skipped += remotelySkipped;
        batch.files = 0;
        batch.bytes = 0;
        deleteRecursively(batch.root);
        status(batch.counts.progress());
    }

    static boolean shouldFlush(long bytes, int files) {
        return bytes >= BATCH_BYTES || files >= BATCH_FILES;
    }

    static int transferCandidates(File root, int files) throws IOException {
        return files + stagedDirectories(root);
    }

    private static int stagedDirectories(File directory) throws IOException {
        File[] children = directory.listFiles();
        if (children == null) throw new IOException("Cannot inspect staged folder");
        int directories = 1;
        for (File child : children) {
            if (child.isDirectory()) directories += stagedDirectories(child);
        }
        return directories;
    }

    static int remotelySkipped(String summary, int candidates) throws IOException {
        String value = summary == null ? "" : summary;
        int transferred = transferCount(value, TRANSFERRED_ITEMS);
        int skipped = transferCount(value, SKIPPED_ITEMS);
        int failed = transferCount(value, FAILED_ITEMS);
        if (failed != 0) throw new IOException("Proton reported " + failed + " failed item(s)");
        if ((long) transferred + skipped != candidates) {
            throw new IOException("Incomplete Proton transfer summary");
        }
        return skipped;
    }

    private static int transferCount(String summary, Pattern pattern) throws IOException {
        Matcher match = pattern.matcher(summary);
        if (!match.find()) throw new IOException("Invalid Proton transfer summary");
        try {
            return Integer.parseInt(match.group(1));
        } catch (NumberFormatException error) {
            throw new IOException("Invalid Proton transfer summary", error);
        }
    }

    static String uploadFailure(String output) {
        Matcher match = FAILURE_ERROR.matcher(output == null ? "" : output);
        if (!match.find()) return lastLine(output);
        return match.group(1)
                .replace("\\n", " ")
                .replace("\\r", " ")
                .replace("\\t", " ")
                .replace("\\\"", "\"")
                .replace("\\\\", "\\");
    }

    static int remainingFiles(int total, int uploaded, int skipped) {
        return Math.max(0, total - uploaded - skipped);
    }

    static String failureMessage(Exception error) {
        String message = error.getMessage() == null
                ? error.getClass().getSimpleName() : error.getMessage();
        String lower = message.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("unauthorized") || lower.contains("not authenticated")
                || lower.contains("not logged in") || lower.contains("authentication required")
                || lower.contains("invalid refresh token") || lower.contains("401")) {
            return "Proton session expired. Disconnect and reconnect Proton Drive.";
        }
        if (lower.contains("networkerror") || lower.contains("fetch failed")
                || lower.contains("timed out") || lower.contains("connection refused")
                || lower.contains("unable to resolve host")) {
            return "Proton Drive unavailable. Check Wi-Fi and try again.";
        }
        if (lower.contains("folder is unavailable") || lower.startsWith("cannot read")) {
            return "Source folder unavailable. Remove and add it again.";
        }
        if (error instanceof SecurityException
                && !message.startsWith("Backup ") && !message.startsWith("Unsafe ")
                && !message.startsWith("Staging ") && !message.startsWith("Document ")) {
            return "Source folder permission lost. Remove and add it again.";
        }
        return message;
    }

    private void ensureRemoteFolder() throws IOException {
        if (remoteReady) return;
        CliRunner.Result info = CliRunner.authenticated(context, "filesystem", "info", REMOTE_PATH);
        if (info.success()) {
            remoteReady = true;
            return;
        }
        CliRunner.Result create = CliRunner.authenticated(context,
                "filesystem", "create-folder", REMOTE_PARENT, REMOTE_NAME);
        if (!create.success()) throw new IOException(lastLine(create.output));
        remoteReady = true;
    }

    private List<Doc> children(Uri tree, String parentId) {
        List<Doc> result = new ArrayList<>();
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId);
        String[] projection = {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
        };
        try (Cursor cursor = context.getContentResolver().query(children, projection, null, null, null)) {
            if (cursor == null) throw new IllegalStateException("Folder is unavailable");
            while (cursor.moveToNext()) {
                if (result.size() >= MAX_DOCUMENTS) {
                    throw new SecurityException("Folder contains too many documents");
                }
                result.add(new Doc(cursor.getString(0), cursor.getString(1), cursor.getString(2),
                        cursor.isNull(3) ? 0 : cursor.getLong(3),
                        cursor.isNull(4) ? 0 : cursor.getLong(4)));
            }
        }
        return result;
    }

    private Doc readDocument(Uri document) {
        String[] projection = {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
        };
        try (Cursor cursor = context.getContentResolver().query(document, projection, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                return new Doc(cursor.getString(0), cursor.getString(1), cursor.getString(2),
                        cursor.isNull(3) ? 0 : cursor.getLong(3),
                        cursor.isNull(4) ? 0 : cursor.getLong(4));
            }
        } catch (SecurityException error) {
            throw error;
        } catch (RuntimeException ignored) {}
        return null;
    }

    private Uri rootDocument(Uri tree) {
        return DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
    }

    private Uri documentUri(Uri tree, String id) {
        return DocumentsContract.buildDocumentUriUsingTree(tree, id);
    }

    static void requireUniqueDocumentName(Set<String> usedNames, String name) {
        if (!usedNames.add(name)) {
            throw new SecurityException("Backup folder contains duplicate document names: " + name);
        }
    }

    static File safeStageChild(File stagingRoot, File parent, String name) throws IOException {
        if (name == null || name.isEmpty() || name.equals(".") || name.equals("..")
                || name.indexOf('/') >= 0 || name.indexOf('\0') >= 0) {
            throw new SecurityException("Unsafe document name");
        }
        File root = stagingRoot.getCanonicalFile();
        File canonicalParent = parent.getCanonicalFile();
        if (!canonicalParent.toPath().startsWith(root.toPath())) {
            throw new SecurityException("Staging path escaped backup folder");
        }
        File child = new File(canonicalParent, name).getCanonicalFile();
        if (!canonicalParent.equals(child.getParentFile())) {
            throw new SecurityException("Document name escaped its folder");
        }
        return child;
    }

    private boolean onWifi() {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        Network network = manager.getActiveNetwork();
        NetworkCapabilities capabilities = network == null ? null : manager.getNetworkCapabilities(network);
        return capabilities != null && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
    }

    private void checkStopped() throws InterruptedException {
        if (stopped.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("Backup stopped");
        }
    }

    private void status(String value) {
        SpareNotesStore.prefs(context).edit()
                .putString(SpareNotesStore.LAST_STATUS, value)
                .putLong(SpareNotesStore.LAST_RUN, System.currentTimeMillis())
                .apply();
        progress.accept(value);
    }

    private static String lastLine(String value) {
        if (value == null || value.trim().isEmpty()) return "Proton Drive command failed";
        String[] lines = value.trim().split("\\R");
        return lines[lines.length - 1];
    }

    private void deleteRecursively(File file) {
        if (!file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteRecursively(child);
        file.delete();
    }

    private static final class Batch {
        final File staging;
        final File root;
        final Counts counts;
        int files;
        long bytes;

        Batch(File staging, File root, Counts counts) {
            this.staging = staging;
            this.root = root;
            this.counts = counts;
        }
    }

    private static final class Doc {
        final String id;
        final String name;
        final String mime;
        final long size;
        final long modified;

        Doc(String id, String name, String mime, long size, long modified) {
            this.id = id;
            this.name = name == null ? "unnamed" : name;
            this.mime = mime;
            this.size = size;
            this.modified = modified;
        }

        boolean directory() {
            return DocumentsContract.Document.MIME_TYPE_DIR.equals(mime);
        }
    }

    private static final class Counts {
        int uploaded;
        int skipped;
        int failed;
        int documents;
        int totalFiles;
        String problem;

        String progress() {
            return uploaded + " uploaded, "
                    + remainingFiles(totalFiles, uploaded, skipped) + " left";
        }

        String summary() {
            return uploaded + " uploaded, " + skipped + " unchanged"
                    + (failed == 0 ? "" : ", " + failed + " failed")
                    + (problem == null ? "" : ". " + problem);
        }
    }
}
