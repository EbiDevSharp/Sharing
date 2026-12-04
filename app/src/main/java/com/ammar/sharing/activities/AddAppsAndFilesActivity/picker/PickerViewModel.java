package com.ammar.sharing.activities.AddAppsAndFilesActivity.picker;

import android.app.Application;
import android.content.ContentUris;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.webkit.MimeTypeMap;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.AndroidViewModel;
import androidx.lifecycle.MutableLiveData;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Owns picker selection, storage roots (Internal + SD Card), and real-time FileObserver updates. */
public class PickerViewModel extends AndroidViewModel {
  public static final class StorageRoot {
    public final String label;
    public final File directory;
    public final boolean removable;

    public StorageRoot(String label, File directory, boolean removable) {
      this.label = label;
      this.directory = directory;
      this.removable = removable;
    }
  }

  public final MutableLiveData<List<PickerItem>> items = new MutableLiveData<>(new ArrayList<>());
  public final MutableLiveData<Boolean> loading = new MutableLiveData<>(false);
  public final MutableLiveData<Boolean> failed = new MutableLiveData<>(false);
  public final LinkedHashMap<String, PickerItem> selected = new LinkedHashMap<>();
  public final MutableLiveData<Integer> selectionCount = new MutableLiveData<>(0);
  public int tab = -1;
  public File rootDirectory = Environment.getExternalStorageDirectory();
  public File folder = Environment.getExternalStorageDirectory();
  public String query = "";
  private final ExecutorService worker = Executors.newSingleThreadExecutor();
  private final Handler main = new Handler(Looper.getMainLooper());
  private int generation;
  private volatile boolean cleared;
  @Nullable private FileObserver folderObserver;
  private final Runnable debouncedReload = () -> {
    if (!cleared && tab == 0 && folder != null) {
      load(0, folder);
    }
  };

  public PickerViewModel(@NonNull Application app) {
    super(app);
  }

  public List<StorageRoot> getStorageRoots(String internalLabel, String sdLabel) {
    List<StorageRoot> roots = new ArrayList<>();
    File primary = Environment.getExternalStorageDirectory();
    roots.add(new StorageRoot(internalLabel, primary, false));

    File[] externalAppDirs = ContextCompat.getExternalFilesDirs(getApplication(), null);
    int sdIndex = 1;
    if (externalAppDirs != null) {
      for (int i = 1; i < externalAppDirs.length; i++) {
        File appDir = externalAppDirs[i];
        if (appDir == null) continue;
        String path = appDir.getAbsolutePath();
        int androidIdx = path.indexOf("/Android/");
        File root = androidIdx > 0 ? new File(path.substring(0, androidIdx)) : appDir;
        if (root.exists() && root.canRead() && !root.equals(primary)) {
          String name = sdIndex == 1 ? sdLabel : (sdLabel + " " + sdIndex);
          roots.add(new StorageRoot(name, root, true));
          sdIndex++;
        }
      }
    }
    return roots;
  }

  private void watchFolder(@Nullable File target) {
    stopWatching();
    if (target == null || !target.isDirectory()) return;
    int mask = FileObserver.CREATE | FileObserver.DELETE | FileObserver.MOVED_FROM | FileObserver.MOVED_TO;
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      folderObserver = new FileObserver(target, mask) {
        @Override
        public void onEvent(int event, @Nullable String path) {
          if (path != null && !path.startsWith(".")) {
            main.removeCallbacks(debouncedReload);
            main.postDelayed(debouncedReload, 250);
          }
        }
      };
    } else {
      //noinspection deprecation
      folderObserver = new FileObserver(target.getAbsolutePath(), mask) {
        @Override
        public void onEvent(int event, @Nullable String path) {
          if (path != null && !path.startsWith(".")) {
            main.removeCallbacks(debouncedReload);
            main.postDelayed(debouncedReload, 250);
          }
        }
      };
    }
    folderObserver.startWatching();
  }

  private void stopWatching() {
    main.removeCallbacks(debouncedReload);
    if (folderObserver != null) {
      folderObserver.stopWatching();
      folderObserver = null;
    }
  }

  public void toggle(PickerItem item) {
    if (selected.remove(item.id) == null) selected.put(item.id, item);
    selectionCount.setValue(selected.size());
  }

  public void select(PickerItem item) {
    selected.put(item.id, item);
    selectionCount.setValue(selected.size());
  }

  public void load(int nextTab, File nextFolder) {
    tab = nextTab;
    folder = nextFolder;
    if (nextTab == 0) watchFolder(nextFolder);
    else stopWatching();

    int request = ++generation;
    items.setValue(new ArrayList<>());
    loading.setValue(true);
    failed.setValue(false);
    worker.execute(
        () -> {
          List<PickerItem> result = new ArrayList<>();
          boolean error = false;
          try {
            if (nextTab == 0) {
              File[] files = nextFolder.listFiles();
              if (files == null) error = true;
              else
                for (File f : files) {
                  if (f.getName().startsWith(".")) continue;
                  String ext = extension(f.getName());
                  String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                  try {
                    android.system.StructStat stat = android.system.Os.stat(f.getAbsolutePath());
                    result.add(
                        new PickerItem(
                            f.getAbsolutePath(),
                            f.getName(),
                            mime,
                            f.getAbsolutePath(),
                            null,
                            Uri.fromFile(f),
                            stat.st_size,
                            stat.st_mtime * 1000,
                            android.system.OsConstants.S_ISDIR(stat.st_mode),
                            false));
                  } catch (android.system.ErrnoException ignored) {
                  }
                }
            } else {
              Uri collection =
                  nextTab == 2
                      ? MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                      : nextTab == 3
                          ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                          : MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
              String[] projection = {
                "_id", "_display_name", "_size", "date_modified", "mime_type", "_data"
              };
              try (Cursor c =
                  getApplication()
                      .getContentResolver()
                      .query(collection, projection, null, null, null)) {
                if (c != null)
                  while (c.moveToNext()) {
                    Uri uri = ContentUris.withAppendedId(collection, c.getLong(0));
                    String mediaPath = c.getString(5);
                    result.add(
                        new PickerItem(
                            mediaPath == null ? uri.toString() : mediaPath,
                            c.getString(1),
                            c.getString(4),
                            mediaPath,
                            null,
                            uri,
                            c.getLong(2),
                            c.getLong(3) * 1000,
                            false,
                            false));
                  }
              }
            }
          } catch (RuntimeException e) {
            error = true;
          }
          final boolean finalError = error;
          main.post(
              () -> {
                if (!cleared && request == generation) {
                  items.setValue(result);
                  failed.setValue(finalError);
                  loading.setValue(false);
                }
              });
        });
  }

  public void waitForApps() {
    stopWatching();
    ++generation;
    tab = 1;
    items.setValue(new ArrayList<>());
    loading.setValue(true);
    failed.setValue(false);
  }

  public void showApps(List<PickerItem> apps) {
    stopWatching();
    ++generation;
    tab = 1;
    items.setValue(apps);
    loading.setValue(false);
    failed.setValue(false);
  }

  public static String extension(String name) {
    int dot = name.lastIndexOf('.');
    return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
  }

  @Override
  protected void onCleared() {
    cleared = true;
    stopWatching();
    worker.shutdownNow();
  }
}
