package app.sparenotes;

import android.app.Application;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;

public final class SpareNotesApplication extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        SpareNotesStore.prefs(this).edit().putBoolean(SpareNotesStore.BACKUP_RUNNING, false).apply();
        CliRunner.prepare(this);
        watchWifi();
    }

    private void watchWifi() {
        ConnectivityManager manager = getSystemService(ConnectivityManager.class);
        Network active = manager.getActiveNetwork();
        NetworkCapabilities capabilities = active == null ? null : manager.getNetworkCapabilities(active);
        if (capabilities == null
                || !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            BackupJobService.scheduleOnNextWifi(this);
        }

        NetworkRequest wifi = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build();
        manager.registerNetworkCallback(wifi, new ConnectivityManager.NetworkCallback() {
            @Override
            public void onLost(Network network) {
                BackupJobService.scheduleOnNextWifi(SpareNotesApplication.this);
            }
        });
    }
}
