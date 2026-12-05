package app.sparenotes;

import android.content.Context;
import android.database.Cursor;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.provider.DocumentsContract;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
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
    // Unchanged files skip Proton reconciliation, so a weekly full pass still repairs missing cloud copies.
    static final long FULL_RECONCILE_MS = 7L * 24L * 60L * 60L * 1000L;
    private static final String MANIFEST = "backup-manifest.properties";
    private static final Pattern TRANSFERRED_ITEMS = Pattern.compile("\\\"transferredItems\\\"\\s*:\\s*(\\d+)");
    private static final Pattern SKIPPED_ITEMS = Pattern.compile("\\\"skippedItems\\\"\\s*:\\s*(\\d+)");
    private static final Pattern FAILED_ITEMS = Pattern.compile("\\\"failedItems\\\"\\s*:\\s*(\\d+)");
    private static final String[] DOCUMENT_PROJECTION = {
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
    };

    private final Context context;
    private final Consumer<String> progress;
    private boolean remoteReady;
    private Properties manifest = new Properties();
    private final Set<String> seen = new HashSet<>();
    private boolean fullReconcile;

    BackupRunner(Context context, Consumer<String> progress) {
        this.context = context;
        this.progress = progress;
    }

    void run() {
        Set<String> sources = SpareNotesStore.sources(context);
        if (sources.isEmpty()) return;
        if (!SessionVault.connected(context)) {
            status("Connect Proton Drive to start backup");
            return;
        }
        if (!onWifi()) {
            status("Waiting for Wi-Fi");
            return;
        }

        File staging = null;
        Counts counts = new Counts();
        Set<String> rootNames = new HashSet<>();
        long now = System.currentTimeMillis();
        long lastFull = SpareNotesStore.prefs(context).getLong(SpareNotesStore.LAST_FULL_RECONCILE, 0);
        fullReconcile = now < lastFull || now - lastFull >= FULL_RECONCILE_MS;
        // Loaded even on a full pass: it is the record of which cloud files SpareNotes may trash.
        manifest = loadManifest(manifestFile(context));
        try {
            staging = Files.createTempDirectory(context.getCacheDir().toPath(), "backup-staging-").toFile();
            status("Counting files…");
            counts.totalFiles = countFiles(sources);
            status(counts.progress());
            for (String sourceValue : sources) {
                checkStopped();
                Uri sourceTree = Uri.parse(sourceValue);
                Doc sourceRoot = readDocument(DocumentsContract.buildDocumentUriUsingTree(
                        sourceTree, DocumentsContract.getTreeDocumentId(sourceTree)));
                if (sourceRoot == null) {
                    counts.failed++;
                    counts.problem = "Source folder unavailable. Remove and add it again.";
                    continue;
                }
                requireUniqueDocumentName(rootNames, sourceRoot.name);
                File stageRoot = safeStageChild(staging, staging, sourceRoot.name);
                Batch batch = new Batch(staging, stageRoot, sourceRoot.name, counts);
                stageFolder(sourceTree, sourceRoot.id, stageRoot, "", batch,
                        new HashSet<>(), 0);
                flush(batch);
            }

            if (counts.failed == 0) {
                trashDeleted(counts);
                manifest.keySet().retainAll(seen);
                saveManifest(manifest, manifestFile(context));
                if (fullReconcile) {
                    SpareNotesStore.prefs(context).edit()
                            .putLong(SpareNotesStore.LAST_FULL_RECONCILE, now).apply();
                }
            }
            status(counts.summary());
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            status("Backup stopped");
        } catch (Exception error) {
            String message = error.getMessage();
            status("Backup failed: " + (message == null || message.trim().isEmpty()
                    ? error.getClass().getSimpleName() : lastLine(message)));
        } finally {
            if (staging != null) deleteRecursively(staging);
        }
    }

    private int countFiles(Set<String> sources) throws Exception {
        Counts counts = new Counts();
        Set<String> rootNames = new HashSet<>();
        for (String sourceValue : sources) {
            checkStopped();
            Uri sourceTree = Uri.parse(sourceValue);
            Doc sourceRoot = readDocument(DocumentsContract.buildDocumentUriUsingTree(
                    sourceTree, DocumentsContract.getTreeDocumentId(sourceTree)));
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
                String key = batch.rootName + "/" + path;
                String fingerprint = fingerprint(child.size, child.modified);
                seen.add(key);
                if (!fullReconcile && fingerprint != null && fingerprint.equals(manifest.getProperty(key))) {
                    batch.counts.skipped++;
                    continue;
                }
                if (!stageFolder.exists() && !stageFolder.mkdirs()) {
                    throw new IllegalStateException("Cannot stage " + path);
                }
                File target = safeStageChild(batch.staging, stageFolder, child.name);
                try (InputStream input = context.getContentResolver().openInputStream(
                        DocumentsContract.buildDocumentUriUsingTree(sourceTree, child.id));
                     FileOutputStream output = new FileOutputStream(target)) {
                    if (input == null) throw new IllegalStateException("Cannot read " + path);
                    copy(input, output);
                }
                batch.files++;
                batch.bytes += target.length();
                if (fingerprint != null) batch.uploaded.put(key, fingerprint);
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

    static void copy(InputStream input, OutputStream output) throws IOException, InterruptedException {
        byte[] buffer = new byte[64 * 1024];
        long bytes = 0;
        int read;
        while ((read = input.read(buffer)) != -1) {
            if (Thread.currentThread().isInterrupted()) {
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
        if (!upload.success()) throw new IOException(lastLine(upload.output()));

        int remotelySkipped = remotelySkipped(
                upload.output(), transferCandidates(batch.root, batch.files));
        batch.counts.uploaded += batch.files - remotelySkipped;
        batch.counts.skipped += remotelySkipped;
        batch.files = 0;
        batch.bytes = 0;
        batch.uploaded.forEach(manifest::setProperty);
        batch.uploaded.clear();
        saveManifest(manifest, manifestFile(context));
        deleteRecursively(batch.root);
        status(batch.counts.progress());
    }

    private void trashDeleted(Counts counts) throws IOException, InterruptedException {
        for (String key : deletedPaths(manifest.stringPropertyNames(), seen)) {
            checkStopped();
            String remote = REMOTE_PATH + "/" + key;
            status("Moving deleted files to Proton trash…");
            CliRunner.Result trash = CliRunner.authenticated(context, "filesystem", "trash", remote);
            if (trash.success()) {
                counts.trashed++;
            } else if (CliRunner.authenticated(context, "filesystem", "info", remote).success()) {
                throw new IOException(lastLine(trash.output()));
            }
            // Trashed, or already gone from the cloud: stop tracking it either way.
            manifest.remove(key);
        }
    }

    /**
     * Uploaded files that are gone locally. Only roots that still listed at least one file this
     * run qualify, so a removed source or an empty or unmounted folder never trashes cloud files.
     */
    static List<String> deletedPaths(Set<String> uploaded, Set<String> seen) {
        Set<String> liveRoots = new HashSet<>();
        for (String key : seen) liveRoots.add(key.substring(0, key.indexOf('/')));
        List<String> deleted = new ArrayList<>();
        for (String key : uploaded) {
            int slash = key.indexOf('/');
            if (!seen.contains(key) && slash > 0 && liveRoots.contains(key.substring(0, slash))) {
                deleted.add(key);
            }
        }
        return deleted;
    }

    /** Returns null when the provider gives no modification time, so the file is always reconciled. */
    static String fingerprint(long size, long modified) {
        return modified <= 0 ? null : size + ":" + modified;
    }

    private static File manifestFile(Context context) {
        return new File(context.getNoBackupFilesDir(), MANIFEST);
    }

    static Properties loadManifest(File file) {
        Properties manifest = new Properties();
        try (InputStream input = new FileInputStream(file)) {
            manifest.load(input);
        } catch (IOException | IllegalArgumentException error) {
            manifest.clear();
        }
        return manifest;
    }

    static void saveManifest(Properties manifest, File file) throws IOException {
        File temporary = new File(file.getPath() + ".tmp");
        try (OutputStream output = new FileOutputStream(temporary)) {
            manifest.store(output, null);
        }
        Files.move(temporary.toPath(), file.toPath(),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** Forgets what was uploaded, so the next run reconciles every file. */
    static void forgetUploads(Context context) {
        manifestFile(context).delete();
        SpareNotesStore.prefs(context).edit().remove(SpareNotesStore.LAST_FULL_RECONCILE).apply();
    }

    static boolean shouldFlush(long bytes, int files) {
        return bytes >= BATCH_BYTES || files >= BATCH_FILES;
    }

    static int transferCandidates(File root, int files) throws IOException {
        try (var paths = Files.walk(root.toPath())) {
            return files + (int) paths.filter(Files::isDirectory).count();
        }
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

    private void ensureRemoteFolder() throws IOException {
        if (remoteReady) return;
        CliRunner.Result info = CliRunner.authenticated(context, "filesystem", "info", REMOTE_PATH);
        if (info.success()) {
            remoteReady = true;
            return;
        }
        CliRunner.Result create = CliRunner.authenticated(context,
                "filesystem", "create-folder", REMOTE_PARENT, REMOTE_NAME);
        if (!create.success()) throw new IOException(lastLine(create.output()));
        remoteReady = true;
    }

    private List<Doc> children(Uri tree, String parentId) {
        List<Doc> result = new ArrayList<>();
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId);
        try (Cursor cursor = context.getContentResolver().query(
                children, DOCUMENT_PROJECTION, null, null, null)) {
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
        try (Cursor cursor = context.getContentResolver().query(
                document, DOCUMENT_PROJECTION, null, null, null)) {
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
        if (Thread.currentThread().isInterrupted()) {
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
        final String rootName;
        final Counts counts;
        final Map<String, String> uploaded = new HashMap<>();
        int files;
        long bytes;

        Batch(File staging, File root, String rootName, Counts counts) {
            this.staging = staging;
            this.root = root;
            this.rootName = rootName;
            this.counts = counts;
        }
    }

    private record Doc(String id, String name, String mime, long size, long modified) {
        Doc {
            if (name == null) name = "unnamed";
        }

        boolean directory() {
            return DocumentsContract.Document.MIME_TYPE_DIR.equals(mime);
        }
    }

    private static final class Counts {
        int uploaded;
        int skipped;
        int trashed;
        int failed;
        int documents;
        int totalFiles;
        String problem;

        String progress() {
            return uploaded + " uploaded, "
                    + Math.max(0, totalFiles - uploaded - skipped) + " left";
        }

        String summary() {
            return uploaded + " uploaded, " + skipped + " unchanged"
                    + (trashed == 0 ? "" : ", " + trashed + " moved to trash")
                    + (failed == 0 ? "" : ", " + failed + " failed")
                    + (problem == null ? "" : ". " + problem);
        }
    }
}
