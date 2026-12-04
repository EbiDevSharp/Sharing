package com.ammar.sharing.custom.io;

import android.os.Bundle;
import android.os.SystemClock;

import com.ammar.sharing.common.Data;
import com.ammar.sharing.common.TransferHistoryStore;
import com.ammar.sharing.common.utils.Utils;
import com.ammar.sharing.models.Sharable;
import com.ammar.sharing.models.User;

import java.io.IOException;
import java.net.Socket;
import java.util.ArrayList;
import java.util.UUID;

public class ProgressManager {

    public static final class AggregateStats {
        public final int totalFiles;
        public final int completedFiles;
        public final int activeFiles;
        public final long totalBytes;
        public final long transferredBytes;
        public final long combinedSpeedBytesPerSec;
        public final long etaSeconds;

        public AggregateStats(int totalFiles, int completedFiles, int activeFiles,
                              long totalBytes, long transferredBytes,
                              long combinedSpeedBytesPerSec, long etaSeconds) {
            this.totalFiles = totalFiles;
            this.completedFiles = completedFiles;
            this.activeFiles = activeFiles;
            this.totalBytes = totalBytes;
            this.transferredBytes = transferredBytes;
            this.combinedSpeedBytesPerSec = combinedSpeedBytesPerSec;
            this.etaSeconds = etaSeconds;
        }
    }

    private final Sharable sharable;
    private final Socket socket;
    private String displayName = null;
    private final User user;

    public enum OP {DOWNLOAD, UPLOAD}

    private final OP op;

    private volatile long loaded;
    private volatile long total;
    private final long startTimeWall;
    private final long startTimeMono;
    private volatile long totalFinishTime = -1;

    private volatile int index;
    private final UUID uuid;
    private UUID fileUUID = null;

    private volatile double emaSpeedBytesPerSec = 0.0;
    private long previouslyLoaded = 0;
    private long lastSampleMono;

    private final Bundle progress_info = new Bundle();

    public static final ArrayList<ProgressManager> progresses = new ArrayList<>();

    private void setIndex(int index) {
        this.index = index;
        synchronized (progress_info) {
            this.progress_info.putInt("index", index);
        }
    }

    public int getIndex() {
        return index;
    }

    public static void removeProgress(int index) {
        synchronized (progresses) {
            if (index < 0 || index >= progresses.size()) return;
            for (int i = index + 1; i < progresses.size(); i++) {
                progresses.get(i).setIndex(progresses.get(i).index - 1);
            }
            progresses.remove(index);
        }
        Bundle b = new Bundle();
        b.putChar("action", 'R');
        b.putInt("index", index);
        Data.filesSendNotifier.forcePostValue(b);
    }

    public static AggregateStats getAggregateStats() {
        int totalFiles = 0;
        int completedFiles = 0;
        int activeFiles = 0;
        long totalBytes = 0;
        long transferredBytes = 0;
        long combinedSpeed = 0;

        synchronized (progresses) {
            for (ProgressManager pm : progresses) {
                totalFiles++;
                long pmTotal = Math.max(0, pm.getTotal());
                totalBytes += pmTotal;
                long pmLoaded = pm.getLoaded();
                if (pmLoaded == COMPLETED) {
                    completedFiles++;
                    transferredBytes += pmTotal;
                } else if (pmLoaded >= 0) {
                    activeFiles++;
                    transferredBytes += Math.min(pmLoaded, pmTotal > 0 ? pmTotal : pmLoaded);
                    combinedSpeed += pm.getSpeed();
                }
            }
        }
        long remaining = Math.max(0, totalBytes - transferredBytes);
        long eta = (combinedSpeed > 0 && remaining > 0) ? (remaining / combinedSpeed) : -1;
        return new AggregateStats(totalFiles, completedFiles, activeFiles, totalBytes, transferredBytes, combinedSpeed, eta);
    }

    public ProgressManager(Sharable sharable, Socket socket, long total, User user, OP opType) {
        this.uuid = UUID.randomUUID();
        this.sharable = sharable;
        this.socket = socket;
        this.total = total;
        this.user = user;
        this.op = opType;
        this.startTimeWall = System.currentTimeMillis();
        this.startTimeMono = SystemClock.elapsedRealtime();
        this.lastSampleMono = this.startTimeMono;

        synchronized (progresses) {
            progresses.add(this);
            index = progresses.size() - 1;
        }

        Bundle info_add = new Bundle();
        info_add.putChar("action", 'A');
        info_add.putInt("index", index);
        Data.filesSendNotifier.forcePostValue(info_add);

        synchronized (progress_info) {
            progress_info.putChar("action", 'P');
            progress_info.putInt("index", index);
        }
    }

    public long getTotal() {
        return total;
    }

    public String getFileName() {
        return sharable.getFileName();
    }

    public String getDisplayName() {
        return displayName == null ? sharable.getName() : displayName;
    }

    public Sharable getSharable() {
        return sharable;
    }

    public String getFileType() {
        return Utils.getMimeType(sharable.getName());
    }

    public User getUser() {
        return user;
    }

    public long getLoaded() {
        return loaded;
    }

    public UUID getFileUUID() {
        return this.fileUUID;
    }

    public UUID getProgressUUID() {
        return this.uuid;
    }

    /** Smoothed bytes/sec using EMA over real monotonic elapsed time. */
    public long getSpeed() {
        return Math.round(emaSpeedBytesPerSec);
    }

    public long getEtaSeconds() {
        long spd = getSpeed();
        if (spd <= 0 || total <= 0 || loaded < 0) return -1;
        long remaining = Math.max(0, total - loaded);
        return remaining / spd;
    }

    public OP getOperation() {
        return op;
    }

    public void setLoaded(long n) {
        loaded = n;
        reportProgress();
    }

    public void accumulateLoaded(int bytesRead) {
        if (loaded >= 0 && bytesRead > 0) {
            loaded += bytesRead;
            reportProgress();
        }
    }

    public void setTotal(long n) {
        total = n;
    }

    public void setDisplayName(String name) {
        displayName = name;
    }

    public int getPercentage() {
        if (loaded == COMPLETED) return 100;
        if (loaded < 0 || total <= 0) return 0;
        int pct = (int) Math.round((loaded * 100.0) / total);
        return Math.max(0, Math.min(100, pct));
    }

    public long getTotalTime() {
        return totalFinishTime;
    }

    public void setFileUUID(UUID uuid) {
        this.fileUUID = uuid;
    }

    public void reportProgress() {
        long now = SystemClock.elapsedRealtime();
        long elapsedMs = now - lastSampleMono;
        if (elapsedMs >= 250) {
            long currentLoaded = loaded;
            if (currentLoaded >= 0) {
                long deltaBytes = Math.max(0, currentLoaded - previouslyLoaded);
                double instantBps = (deltaBytes * 1000.0) / elapsedMs;
                if (emaSpeedBytesPerSec <= 0.0) {
                    emaSpeedBytesPerSec = instantBps;
                } else {
                    // Alpha = 0.3 for responsive yet smooth speed reading
                    emaSpeedBytesPerSec = 0.3 * instantBps + 0.7 * emaSpeedBytesPerSec;
                }
                previouslyLoaded = currentLoaded;
            }
            lastSampleMono = now;
            Bundle snapshot;
            synchronized (progress_info) {
                snapshot = new Bundle(progress_info);
            }
            Data.filesSendNotifier.postValue(snapshot);
        }
    }

    public static final int COMPLETED = -1;
    public static final int STOPPED_BY_REMOTE = -2;
    public static final int STOPPED_BY_USER = -3;

    public void reportCompleted() {
        totalFinishTime = Math.max(1, System.currentTimeMillis() - startTimeWall);
        emaSpeedBytesPerSec = 0.0;
        loaded = COMPLETED;
        String peer = user != null ? user.getName() : "";
        String path = sharable != null ? sharable.getFilePath() : "";
        TransferHistoryStore.record(getDisplayName(), path, total, peer, op == OP.UPLOAD);
        Bundle snapshot;
        synchronized (progress_info) {
            snapshot = new Bundle(progress_info);
        }
        Data.filesSendNotifier.forcePostValue(snapshot);
    }

    public void reportStopped() {
        emaSpeedBytesPerSec = 0.0;
        loaded = STOPPED_BY_REMOTE;
        Bundle snapshot;
        synchronized (progress_info) {
            snapshot = new Bundle(progress_info);
        }
        Data.filesSendNotifier.forcePostValue(snapshot);
    }

    public void stop() {
        try {
            if (socket != null && !socket.isClosed()) {
                socket.close();
            }
        } catch (IOException ignore) {}
        emaSpeedBytesPerSec = 0.0;
        loaded = STOPPED_BY_REMOTE;
        Bundle snapshot;
        synchronized (progress_info) {
            snapshot = new Bundle(progress_info);
        }
        Data.filesSendNotifier.forcePostValue(snapshot);
    }
}
