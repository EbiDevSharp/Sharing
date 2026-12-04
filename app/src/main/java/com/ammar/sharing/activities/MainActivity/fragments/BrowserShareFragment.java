package com.ammar.sharing.activities.MainActivity.fragments;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.app.NotificationCompat;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.ammar.sharing.R;
import com.ammar.sharing.activities.AddAppsAndFilesActivity.AddAppsAndFilesActivity;
import com.ammar.sharing.activities.MainActivity.MainActivity;
import com.ammar.sharing.activities.MainActivity.adaptersR.ShareAdapter.ShareAdapter;
import com.ammar.sharing.common.Consts;
import com.ammar.sharing.common.Data;
import com.ammar.sharing.common.utils.Utils;
import com.ammar.sharing.custom.io.ProgressManager;
import com.ammar.sharing.custom.ui.RoundDialog;
import com.ammar.sharing.services.ServerService;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

public class BrowserShareFragment extends Fragment {
    private View v;
    private RecyclerView filesSendRV;
    private ShareAdapter adapter;
    private TextView aggregateStatsTV;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable httpsDialogRunnable = this::showHTTPSDialogIfNotShownBefore;
    private final HashMap<UUID, Notification> notificationsMap = new HashMap<>();

    @Override
    public void onResume() {
        super.onResume();
        if (adapter != null) adapter.notifyDataSetChanged();
        updateAggregateBanner();
    }

    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup container,
                             Bundle savedInstanceState) {
        v = inflater.inflate(R.layout.activity_main_browsershare, container, false);
        initItems();
        initObservers();
        mainHandler.postDelayed(httpsDialogRunnable, 1000);
        return v;
    }

    @Override
    public void onDestroyView() {
        mainHandler.removeCallbacks(httpsDialogRunnable);
        super.onDestroyView();
    }

    private void initItems() {
        filesSendRV = v.findViewById(R.id.RV_FilesSend);
        adapter = new ShareAdapter(this);
        filesSendRV.setAdapter(adapter);
        filesSendRV.setLayoutManager(new LinearLayoutManager(getContext()));
        filesSendRV.setItemAnimator(null);
        filesSendRV.setHasFixedSize(true);

        // Programmatic aggregate transfer stats strip (files count, total size, speed, ETA)
        if (v instanceof ViewGroup rootGroup) {
            aggregateStatsTV = new TextView(requireContext());
            aggregateStatsTV.setTextSize(12);
            aggregateStatsTV.setTextColor(getResources().getColor(R.color.ui_cyan));
            int padH = (int) Utils.dpToPx(16);
            int padV = (int) Utils.dpToPx(6);
            aggregateStatsTV.setPadding(padH, padV, padH, padV);
            aggregateStatsTV.setVisibility(View.GONE);
            if (rootGroup instanceof LinearLayout) {
                rootGroup.addView(aggregateStatsTV, 0);
            }
        }
    }

    private void updateAggregateBanner() {
        if (aggregateStatsTV == null || !isAdded()) return;
        ProgressManager.AggregateStats s = ProgressManager.getAggregateStats();
        if (s.totalFiles == 0) {
            aggregateStatsTV.setVisibility(View.GONE);
            return;
        }
        String transferred = Utils.getFormattedSize(s.transferredBytes);
        String total = Utils.getFormattedSize(s.totalBytes);
        String speed = Utils.getFormattedSize(s.combinedSpeedBytesPerSec) + "/s";
        String eta = s.etaSeconds >= 0 ? (" · ETA " + Utils.getFormattedTime(s.etaSeconds * 1000L)) : "";
        String summary = getString(R.string.aggregate_progress_summary, s.completedFiles, s.totalFiles, transferred, total, speed) + eta;
        aggregateStatsTV.setText(summary);
        aggregateStatsTV.setVisibility(View.VISIBLE);
    }

    private void initObservers() {
        Data.filesSendNotifier.observe(getViewLifecycleOwner(), info -> {
            if (info == null || !isAdded()) return;
            char action = info.getChar("action");
            int rawIndex = info.getInt("index");
            int adapterIndex = rawIndex + 1; // index 0 is HeaderViewHolder
            switch (action) {
                case 'P':
                    adapter.notifyItemChanged(adapterIndex);
                    updateNotificationProgress(rawIndex);
                    break;
                case 'R':
                    adapter.notifyItemRemoved(adapterIndex);
                    break;
                case 'A':
                    adapter.notifyItemInserted(adapterIndex);
                    buildProgressNotification(rawIndex);
                    break;
            }
            updateAggregateBanner();
        });
    }

    public ActivityResultLauncher<Intent> launcher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), (result) -> {
        if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null && isAdded()) {
            Intent data = result.getData();
            Intent intent = new Intent(requireContext(), ServerService.class);
            intent.setAction(ServerService.ACTION_MULTIPLE_ACTIONS);
            ArrayList<String> actions = new ArrayList<>();
            if (data.getBooleanExtra(AddAppsAndFilesActivity.EXTRA_URIS_SHARED, false)) {
                ArrayList<Uri> uris = data.getParcelableArrayListExtra(AddAppsAndFilesActivity.EXTRA_URIS);
                actions.add(ServerService.ACTION_ADD_URIS);
                intent.putExtra(ServerService.EXTRA_URIS, uris);
            }
            if (data.getBooleanExtra(AddAppsAndFilesActivity.EXTRA_APPS_SHARED, false)) {
                ArrayList<String> selectedApps = data.getStringArrayListExtra(AddAppsAndFilesActivity.EXTRA_PACKAGES_NAMES);
                actions.add(ServerService.ACTION_ADD_APPS_PACKAGES_NAMES);
                intent.putExtra(ServerService.EXTRA_APPS_PACKAGES, selectedApps);
            }
            if (data.getBooleanExtra(AddAppsAndFilesActivity.EXTRA_FILE_PATHS_SHARED, false)) {
                ArrayList<String> selectedFilePaths = data.getStringArrayListExtra(AddAppsAndFilesActivity.EXTRA_FILES_PATHS);
                actions.add(ServerService.ACTION_ADD_FILES_PATHS);
                intent.putExtra(ServerService.EXTRA_FILES_PATHS, selectedFilePaths);
            }
            intent.putExtra(ServerService.EXTRA_ACTIONS, actions);
            requireContext().startService(intent);
        }
    });

    private ProgressManager getProgressSafe(int idx) {
        synchronized (ProgressManager.progresses) {
            if (idx < 0 || idx >= ProgressManager.progresses.size()) return null;
            return ProgressManager.progresses.get(idx);
        }
    }

    private void buildProgressNotification(int progressIndex) {
        ProgressManager manager = getProgressSafe(progressIndex);
        if (manager == null || !isAdded() || notificationsMap.containsKey(manager.getProgressUUID())) return;

        boolean isDownload = manager.getOperation() == ProgressManager.OP.DOWNLOAD;
        String username = manager.getUser().getName();
        boolean isIndeterminate = manager.getTotal() == -1;

        Intent intent = new Intent(requireContext(), MainActivity.class);
        PendingIntent pendingIntent = PendingIntent.getActivity(requireContext(), 0, intent, PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new NotificationCompat.Builder(requireContext(), Consts.PROGRESS_NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(isDownload ? R.drawable.icon_upload : R.drawable.icon_download)
                .setContentTitle(getString(isDownload ? R.string.notif_sending : R.string.notif_receiving, manager.getDisplayName()))
                .setStyle(new NotificationCompat.BigTextStyle().bigText(
                        getString(isDownload ? R.string.notif_sending_to : R.string.notif_receiving_from, username)))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setProgress(100, 0, isIndeterminate)
                .setContentIntent(pendingIntent)
                .setGroup(Consts.PROGRESS_NOTIFICATION_GROUP)
                .build();

        notificationsMap.put(manager.getProgressUUID(), notification);
    }

    private void updateNotificationProgress(int progressIndex) {
        ProgressManager manager = getProgressSafe(progressIndex);
        if (manager == null || !isAdded() || !notificationsMap.containsKey(manager.getProgressUUID())) return;

        if (manager.getLoaded() == ProgressManager.COMPLETED) {
            notificationProgressCompleted(progressIndex, true);
            return;
        } else if (manager.getLoaded() == ProgressManager.STOPPED_BY_REMOTE || manager.getLoaded() == ProgressManager.STOPPED_BY_USER) {
            notificationProgressCompleted(progressIndex, false);
            return;
        }
        boolean isDownload = manager.getOperation() == ProgressManager.OP.DOWNLOAD;
        boolean isDeterminate = manager.getTotal() != -1;
        String username = manager.getUser().getName();

        String loaded = Utils.getFormattedSize(manager.getLoaded());
        String total = Utils.getFormattedSize(manager.getTotal());
        String bytesPerSecond = Utils.getFormattedSize(manager.getSpeed());

        String speed = !isDeterminate
                ? String.format(Locale.ENGLISH, "%s (%s/s)", loaded, bytesPerSecond)
                : String.format(Locale.ENGLISH, "%s / %s (%s/s)", loaded, total, bytesPerSecond);

        String prefix = getString(isDownload ? R.string.notif_sending_to : R.string.notif_receiving_from, username);
        String body = isDeterminate
                ? String.format(Locale.ENGLISH, "%s · %d%% · %s", prefix, manager.getPercentage(), speed)
                : prefix + " · " + speed;

        Notification notification = new NotificationCompat.Builder(requireContext(), Objects.requireNonNull(notificationsMap.get(manager.getProgressUUID())))
                .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                .setProgress(100, isDeterminate ? manager.getPercentage() : 0, !isDeterminate)
                .build();

        NotificationManager notificationManager = (NotificationManager) requireContext().getSystemService(Context.NOTIFICATION_SERVICE);
        if (notificationManager != null) {
            notificationManager.notify(manager.getProgressUUID().hashCode(), notification);
        }
    }

    private void notificationProgressCompleted(int progressIndex, boolean success) {
        ProgressManager manager = getProgressSafe(progressIndex);
        if (manager == null || !isAdded() || !notificationsMap.containsKey(manager.getProgressUUID())) return;

        boolean isDownload = manager.getOperation() == ProgressManager.OP.DOWNLOAD;
        String username = manager.getUser().getName();
        String title = getString(success ? R.string.notif_transfer_done : R.string.notif_transfer_failed, manager.getDisplayName());
        String body = success
                ? getString(isDownload ? R.string.notif_sent_in : R.string.notif_received_in, username, Utils.getFormattedTime(manager.getTotalTime()))
                : getString(isDownload ? R.string.notif_failed_send : R.string.notif_failed_receive, username);

        Notification notification = new NotificationCompat.Builder(requireContext(), Objects.requireNonNull(notificationsMap.get(manager.getProgressUUID())))
                .setContentTitle(title)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                .setOngoing(false)
                .setProgress(0, 0, false)
                .build();
        NotificationManager notificationManager = (NotificationManager) requireContext().getSystemService(Context.NOTIFICATION_SERVICE);
        if (notificationManager != null) {
            notificationManager.notify(manager.getProgressUUID().hashCode(), notification);
        }
        notificationsMap.remove(manager.getProgressUUID());
    }

    private static boolean httpsDialogShown = false;

    private void showHTTPSDialogIfNotShownBefore() {
        if (!isAdded() || getContext() == null) return;
        SharedPreferences appInfoPref = requireContext().getSharedPreferences(Consts.PREF_APP_INFO, Context.MODE_PRIVATE);
        SharedPreferences settingsPref = requireContext().getSharedPreferences(Consts.PREF_SETTINGS, Context.MODE_PRIVATE);
        final boolean httpsDialogShownBefore = appInfoPref.getBoolean(Consts.PREF_FIELD_HTTPS_DIALOG_SHOWN, true);
        if (!httpsDialogShownBefore && !httpsDialogShown) {
            RoundDialog enableHTTPSDialog = new RoundDialog(requireContext());
            enableHTTPSDialog.setView(R.layout.dialog_enable_https);
            enableHTTPSDialog.setCornerRadius((int) Utils.dpToPx(18));
            enableHTTPSDialog.getInternalAlertDialog().setCanceledOnTouchOutside(false);
            View enableHTTPSDialogLayout = enableHTTPSDialog.getView();

            enableHTTPSDialog.getInternalAlertDialog().setOnDismissListener((d) ->
                    appInfoPref.edit().putBoolean(Consts.PREF_FIELD_HTTPS_DIALOG_SHOWN, true).apply());

            enableHTTPSDialogLayout.findViewById(R.id.B_EncryptionYESButton).setOnClickListener((v) -> {
                if (!settingsPref.edit().putBoolean(Consts.PREF_FIELD_IS_HTTPS, true).commit()) {
                    Log.e("Sharing", "Failed to change IS_HTTPS value");
                }
                enableHTTPSDialog.dismiss();
            });
            enableHTTPSDialogLayout.findViewById(R.id.B_EncryptionNOButton).setOnClickListener((v) -> {
                if (!settingsPref.edit().putBoolean(Consts.PREF_FIELD_IS_HTTPS, false).commit()) {
                    Log.e("Sharing", "Failed to change IS_HTTPS value");
                }
                enableHTTPSDialog.dismiss();
            });

            enableHTTPSDialog.setBackgroundColor(getResources().getColor(MainActivity.sDarkMode ? R.color.dialogColorDark : R.color.dialogColorLight));
            enableHTTPSDialog.show();
            httpsDialogShown = true;
        }
    }
}
