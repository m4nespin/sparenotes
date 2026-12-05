package app.sparenotes;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.HashSet;
import java.util.Collections;
import java.util.Set;

final class SpareNotesStore {
    private static final String PREFS = "sparenotes";
    private static final String SOURCES = "sources";
    static final String LAST_STATUS = "last_status";
    static final String LAST_RUN = "last_run";
    static final String BACKUP_RUNNING = "backup_running";
    static final String LAST_FULL_RECONCILE = "last_full_reconcile";

    private SpareNotesStore() {}

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static Set<String> sources(Context context) {
        return new HashSet<>(prefs(context).getStringSet(SOURCES, Collections.emptySet()));
    }

    static void addSource(Context context, String uri) {
        Set<String> sources = sources(context);
        sources.add(uri);
        prefs(context).edit().putStringSet(SOURCES, sources).apply();
    }

    static void removeSource(Context context, String uri) {
        Set<String> sources = sources(context);
        sources.remove(uri);
        prefs(context).edit().putStringSet(SOURCES, sources).apply();
    }

}
