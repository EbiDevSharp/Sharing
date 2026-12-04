package com.ammar.sharing.services;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import com.ammar.sharing.R;
import com.ammar.sharing.activities.MainActivity.MainActivity;
import com.ammar.sharing.common.Consts;
import com.ammar.sharing.common.Data;
import com.ammar.sharing.common.utils.Utils;
import com.ammar.sharing.custom.io.ProgressManager;
import com.ammar.sharing.models.Sharable;
import com.ammar.sharing.models.SharableApp;
import com.ammar.sharing.models.User;
import com.ammar.sharing.network.Server;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.Locale;

public class ServerService extends Service {
    private static final int FOREGROUND_NOTIFICATION_ID = 1;
    private static final long IDLE_CHECK_INTERVAL_MS = 60_000L;

    private Server server;
    private volatile long lastActivityMono = SystemClock.elapsedRealtime();
    private final Handler idleHandler = new Handler(Looper.getMainLooper());
    private final Runnable idleChecker = new Runnable() {
        @Override
        public void run() {
            if (server != null && server.isRunning()) {
                int autoStopMinutes = Utils.getSettings().getInt(Consts.PREF_FIELD_AUTO_STOP_MINUTES, 0);
                if (autoStopMinutes > 0) {
                    ProgressManager.AggregateStats stats = ProgressManager.getAggregateStats();
                    long idleMs = SystemClock.elapsedRealtime() - lastActivityMono;
                    if (stats.activeFiles == 0 && idleMs >= autoStopMinutes * 60_000L) {
                        Log.i("Sharing", "Auto-stopping idle server after " + autoStopMinutes + " min");
                        toggleServer();
                        return;
                    }
                }
                idleHandler.postDelayed(this, IDLE_CHECK_INTERVAL_MS);
            }
        }
    };

    public static final String ACTION_MULTIPLE_ACTIONS = "ACTION_MULTIPLE_ACTIONS";
    public static final String ACTION_TOGGLE_SERVER = "ACTION_TOGGLE_SERVER";
    public static final String ACTION_STOP_SERVICE_IF_SERVER_OFF = "ACTION_STOP_SERVICE_IF_SERVER_OFF";
    public static final String ACTION_GET_SERVER_STATUS = "ACTION_GET_SERVER_STATUS";
    public static final String ACTION_RESTART_SERVER = "ACTION_RESTART_SERVER";
    public static final String ACTION_UPDATE_NOTIFICATION_TEXT = "ACTION_UPDATE_NOTIFICATION_TEXT";
    public static final String ACTION_ADD_FILES_PATHS = "ACTION_ADD_FILES_PATHS";
    public static final String ACTION_ADD_APPS_PACKAGES_NAMES = "ACTION_ADD_APPS_PACKAGES_NAMES";
    public static final String ACTION_ADD_URIS = "ACTION_ADD_URIS";
    public static final String ACTION_REMOVE_DOWNLOAD = "ACTION_REMOVE_DOWNLOAD";
    public static final String ACTION_STOP_APP_PROCESS_IF_SERVER_DOWN = "ACTION_STOP_APP_PROCESS_IF_SERVER_DOWN";

    public static final String EXTRA_FILES_PATHS = "EXTRA_FILES_PATHS";
    public static final String EXTRA_APPS_PACKAGES = "EXTRA_APPS_PACKAGES";
    public static final String EXTRA_URIS = "EXTRA_URIS";
    public static final String EXTRA_DOWNLOAD_UUID = "EXTRA_DOWNLOAD_UUID";
    public static final String EXTRA_ACTIONS = "EXTRA_ACTIONS";

    public void touchActivity() {
        lastActivityMono = SystemClock.elapsedRealtime();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        server = new Server(this);
    }

    @Override
    public void onDestroy() {
        idleHandler.removeCallbacks(idleChecker);
        if (server != null && server.isRunning()) {
            User.closeAllSockets();
            server.Stop();
        }
        super.onDestroy();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            return START_STICKY;
        }
        String actionReceived = intent.getAction();
        String action = actionReceived != null ? actionReceived : "";
        if (ServerService.ACTION_MULTIPLE_ACTIONS.equals(action)) {
            ArrayList<String> actions = intent.getStringArrayListExtra(ServerService.EXTRA_ACTIONS);
            if (actions != null) {
                for (String i : actions) {
                    if (i != null) performAction(i, intent);
                }
            }
        } else {
            performAction(action, intent);
        }
        return START_STICKY;
    }

    public void performAction(@NonNull String action, Intent intent) {
        switch (action) {
            case ServerService.ACTION_TOGGLE_SERVER:
                toggleServer();
                break;
            case ServerService.ACTION_STOP_SERVICE_IF_SERVER_OFF:
                if (!server.isRunning()) {
                    stopSelf();
                }
                break;
            case ServerService.ACTION_GET_SERVER_STATUS:
                Data.serverStatusObserver.postValue(server.isRunning());
                break;
            case ServerService.ACTION_RESTART_SERVER:
                restartServer();
                Toast.makeText(this, getResources().getString(R.string.server_port_changed, Server.PORT_NUMBER), Toast.LENGTH_SHORT).show();
                break;
            case ServerService.ACTION_UPDATE_NOTIFICATION_TEXT:
                startForeground(FOREGROUND_NOTIFICATION_ID, buildNotification(this));
                break;
            case ServerService.ACTION_ADD_FILES_PATHS: {
                ArrayList<String> filePaths = intent.getStringArrayListExtra(ServerService.EXTRA_FILES_PATHS);
                if (filePaths == null || filePaths.isEmpty()) break;
                for (String i : filePaths) {
                    Sharable.sharablesList.add(new Sharable(i));
                }
                touchActivity();
                Bundle fb = new Bundle();
                fb.putChar("action", 'A');
                Data.downloadsListNotifier.postValue(fb);
                break;
            }
            case ServerService.ACTION_ADD_APPS_PACKAGES_NAMES: {
                ArrayList<String> packagesName = intent.getStringArrayListExtra(ServerService.EXTRA_APPS_PACKAGES);
                if (packagesName != null) {
                    for (String i : packagesName) {
                        try {
                            Sharable.sharablesList.add(new SharableApp(this, i));
                        } catch (PackageManager.NameNotFoundException e) {
                            Log.w("Sharing", "App package not found: " + i);
                        }
                    }
                }
                touchActivity();
                Bundle ab = new Bundle();
                ab.putChar("action", 'A');
                Data.downloadsListNotifier.postValue(ab);
                break;
            }
            case ServerService.ACTION_ADD_URIS: {
                ArrayList<Uri> uris = intent.getParcelableArrayListExtra(ServerService.EXTRA_URIS);
                if (uris == null || uris.isEmpty()) break;
                for (Uri i : uris) {
                    Sharable.sharablesList.add(new Sharable(getContentResolver(), i));
                }
                touchActivity();
                Bundle ub = new Bundle();
                ub.putChar("action", 'A');
                Data.downloadsListNotifier.postValue(ub);
                break;
            }
            case ServerService.ACTION_REMOVE_DOWNLOAD: {
                String uuid = intent.getStringExtra(ServerService.EXTRA_DOWNLOAD_UUID);
                if (uuid == null) break;
                int foundIndex = -1;
                for (int idx = 0; idx < Sharable.sharablesList.size(); idx++) {
                    if (Sharable.sharablesList.get(idx).getUUID().toString().equals(uuid)) {
                        Sharable.sharablesList.remove(idx);
                        foundIndex = idx;
                        break;
                    }
                }
                if (foundIndex >= 0) {
                    Bundle removeInfo = new Bundle();
                    removeInfo.putChar("action", 'R');
                    removeInfo.putInt("index", foundIndex);
                    Data.downloadsListNotifier.forcePostValue(removeInfo);
                }
                break;
            }
            case ServerService.ACTION_STOP_APP_PROCESS_IF_SERVER_DOWN:
                if (!server.isRunning()) {
                    Log.d("Sharing", "Stopping App process");
                    android.os.Process.killProcess(android.os.Process.myPid());
                }
                break;
            default:
                break;
        }
    }

    private void toggleServer() {
        if (server.isRunning()) {
            idleHandler.removeCallbacks(idleChecker);
            User.closeAllSockets();
            server.Stop();
        } else {
            server.Start();
            if (server.isRunning()) {
                touchActivity();
                idleHandler.removeCallbacks(idleChecker);
                idleHandler.postDelayed(idleChecker, IDLE_CHECK_INTERVAL_MS);
            }
        }
        toggleForegroundAndReportToActivity();
    }

    private void restartServer() {
        if (server.isRunning()) {
            User.closeAllSockets();
            server.Stop();
            server.Start();
            touchActivity();
        }
        toggleForegroundAndReportToActivity();
    }

    private boolean isRunningFirstTime = true;

    private void toggleForegroundAndReportToActivity() {
        boolean isServerRunning = server.isRunning();
        if (isServerRunning && isRunningFirstTime) {
            startForeground(FOREGROUND_NOTIFICATION_ID, buildNotification(this));
            isRunningFirstTime = false;
        } else if (isServerRunning) {
            Notification notification = buildNotification(this);
            NotificationManager notificationManager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (notificationManager != null) {
                notificationManager.notify(FOREGROUND_NOTIFICATION_ID, notification);
            }
        } else {
            stopForegroundAndNotification();
            isRunningFirstTime = true;
        }
        Data.serverStatusObserver.postValue(isServerRunning);
    }

    public Notification buildNotification(Context context) {
        String address = ServerService.getIpAddress();
        if (address == null) address = "localhost";
        NotificationCompat.Builder builder = new NotificationCompat.Builder(context, Consts.SERVER_NOTIFICATION_CHANNEL_ID)
                .setContentTitle(getResources().getString(R.string.svr_running))
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setOngoing(true);

        Intent intent = new Intent(this, MainActivity.class);
        PendingIntent pendingIntent = PendingIntent.getActivity(this, 1, intent, PendingIntent.FLAG_IMMUTABLE);
        builder.setContentIntent(pendingIntent);

        return new NotificationCompat.BigTextStyle(builder)
                .bigText(getResources().getString(R.string.svr_notification_message, address, String.format(Locale.ENGLISH, "%d", Server.PORT_NUMBER)))
                .build();
    }

    public static String getIpAddress() {
        String fallback = null;
        try {
            for (Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces(); en.hasMoreElements(); ) {
                NetworkInterface network = en.nextElement();
                String name = network.getName().toLowerCase(Locale.ROOT);
                if (!network.isUp() || network.isLoopback() || name.startsWith("tun") || name.startsWith("wg")
                        || name.startsWith("ppp") || name.startsWith("rmnet") || name.startsWith("ccmni")) continue;
                for (Enumeration<InetAddress> addresses = network.getInetAddresses(); addresses.hasMoreElements(); ) {
                    InetAddress address = addresses.nextElement();
                    if (!(address instanceof Inet4Address) || address.isLoopbackAddress() || address.isLinkLocalAddress()) continue;
                    boolean lanInterface = name.startsWith("wlan") || name.startsWith("swlan") || name.startsWith("ap") || name.startsWith("eth");
                    if (lanInterface) return address.getHostAddress();
                    if (address.isSiteLocalAddress()) fallback = address.getHostAddress();
                }
            }
        } catch (SocketException ex) {
            Log.e("Sharing", "Unable to enumerate LAN interfaces", ex);
        }
        return fallback;
    }

    private void stopForegroundAndNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
    }

    public Server getServer() {
        return server;
    }
}
