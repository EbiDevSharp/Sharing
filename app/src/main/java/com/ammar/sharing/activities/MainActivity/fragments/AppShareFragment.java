package com.ammar.sharing.activities.MainActivity.fragments;

import android.animation.ObjectAnimator;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.LinearInterpolator;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.Fragment;

import com.ammar.sharing.R;
import com.ammar.sharing.activities.AddAppsAndFilesActivity.AddAppsAndFilesActivity;
import com.ammar.sharing.common.SharedInfo;
import com.ammar.sharing.models.User;
import com.ammar.sharing.network.Server;
import com.ammar.sharing.services.ServerService;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.jmdns.JmDNS;
import javax.jmdns.ServiceEvent;
import javax.jmdns.ServiceInfo;
import javax.jmdns.ServiceListener;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/** App-to-App LAN sharing via mDNS peer discovery (JmDNS) + direct HTTP upload (OkHttp). */
public class AppShareFragment extends Fragment {
    private static final String SERVICE_TYPE = "_sharing._tcp.local.";

    private static final class PeerDevice {
        final String name;
        final String host;
        final int port;
        final boolean https;

        PeerDevice(String name, String host, int port, boolean https) {
            this.name = name;
            this.host = host;
            this.port = port;
            this.https = https;
        }
    }

    private ImageView mAppIconIV;
    private Button mSendButton;
    private Button mReceiveButton;

    private final ExecutorService netExecutor = Executors.newCachedThreadPool();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private JmDNS jmDNS;
    private PeerDevice selectedPeer;

    private final ActivityResultLauncher<Intent> pickerLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null && selectedPeer != null) {
                    sendSelectionToPeer(selectedPeer, result.getData());
                }
            });

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.activity_main_appshare, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        mAppIconIV = view.findViewById(R.id.IV_SharingAppIcon);
        mSendButton = view.findViewById(R.id.B_Send);
        mReceiveButton = view.findViewById(R.id.B_Receive);

        ObjectAnimator appIconObjAnimator = ObjectAnimator.ofFloat(mAppIconIV, "rotation", 0f, 360f);
        appIconObjAnimator.setInterpolator(new LinearInterpolator());
        appIconObjAnimator.setRepeatMode(ObjectAnimator.RESTART);
        appIconObjAnimator.setRepeatCount(ObjectAnimator.INFINITE);
        appIconObjAnimator.setDuration(60 * 1000);
        appIconObjAnimator.start();

        mSendButton.setOnClickListener(v -> discoverPeersAndPick());
        mReceiveButton.setOnClickListener(v -> startReceiveBroadcast());
    }

    private void startReceiveBroadcast() {
        if (!SharedInfo.sIsWebServerOn) {
            Intent intent = new Intent(requireContext(), ServerService.class);
            intent.setAction(ServerService.ACTION_TOGGLE_SERVER);
            requireContext().startService(intent);
        }
        netExecutor.execute(() -> {
            try {
                String ip = ServerService.getIpAddress();
                if (ip == null) return;
                if (jmDNS != null) {
                    jmDNS.unregisterAllServices();
                    jmDNS.close();
                }
                jmDNS = JmDNS.create(InetAddress.getByName(ip), "SharingHost");
                Map<String, String> props = new HashMap<>();
                props.put("https", String.valueOf(Server.IS_HTTPS));
                props.put("name", User.getHostProfileName());
                ServiceInfo info = ServiceInfo.create(SERVICE_TYPE, User.getHostProfileName(), Server.PORT_NUMBER, 0, 0, props);
                jmDNS.registerService(info);
                mainHandler.post(() -> {
                    if (isAdded()) {
                        Toast.makeText(requireContext(), R.string.svr_running, Toast.LENGTH_SHORT).show();
                    }
                });
            } catch (IOException e) {
                Log.e("Sharing", "mDNS advertise failed: " + e.getMessage());
            }
        });
    }

    private void discoverPeersAndPick() {
        Toast.makeText(requireContext(), R.string.app2app_discovering, Toast.LENGTH_SHORT).show();
        netExecutor.execute(() -> {
            List<PeerDevice> found = new ArrayList<>();
            JmDNS browser = null;
            try {
                String ip = ServerService.getIpAddress();
                if (ip == null) return;
                browser = JmDNS.create(InetAddress.getByName(ip), "SharingBrowser");
                browser.addServiceListener(SERVICE_TYPE, new ServiceListener() {
                    @Override public void serviceAdded(ServiceEvent event) {}
                    @Override public void serviceRemoved(ServiceEvent event) {}
                    @Override
                    public void serviceResolved(ServiceEvent event) {
                        ServiceInfo info = event.getInfo();
                        if (info.getInet4Addresses().length == 0) return;
                        String host = info.getInet4Addresses()[0].getHostAddress();
                        if (host != null && host.equals(ip)) return;
                        String name = info.getPropertyString("name");
                        if (name == null || name.isEmpty()) name = info.getName();
                        boolean https = "true".equalsIgnoreCase(info.getPropertyString("https"));
                        synchronized (found) {
                            found.add(new PeerDevice(name, host, info.getPort(), https));
                        }
                    }
                });
                Thread.sleep(2500);
            } catch (Exception e) {
                Log.e("Sharing", "mDNS discovery error: " + e.getMessage());
            } finally {
                if (browser != null) {
                    try { browser.close(); } catch (IOException ignored) {}
                }
            }

            mainHandler.post(() -> {
                if (!isAdded()) return;
                if (found.isEmpty()) {
                    Toast.makeText(requireContext(), R.string.app2app_no_devices, Toast.LENGTH_LONG).show();
                    return;
                }
                String[] labels = new String[found.size()];
                for (int i = 0; i < found.size(); i++) {
                    labels[i] = found.get(i).name + " (" + found.get(i).host + ":" + found.get(i).port + ")";
                }
                new AlertDialog.Builder(requireContext())
                        .setTitle(R.string.app_share)
                        .setItems(labels, (d, which) -> {
                            selectedPeer = found.get(which);
                            pickerLauncher.launch(new Intent(requireContext(), AddAppsAndFilesActivity.class));
                        })
                        .setNegativeButton(R.string.back, null)
                        .show();
            });
        });
    }

    private void sendSelectionToPeer(PeerDevice peer, Intent data) {
        List<File> filesToSend = new ArrayList<>();
        ArrayList<String> paths = data.getStringArrayListExtra(AddAppsAndFilesActivity.EXTRA_FILES_PATHS);
        if (paths != null) {
            for (String p : paths) {
                File f = new File(p);
                if (f.exists() && f.isFile()) filesToSend.add(f);
            }
        }
        ArrayList<String> pkgs = data.getStringArrayListExtra(AddAppsAndFilesActivity.EXTRA_PACKAGES_NAMES);
        if (pkgs != null && isAdded()) {
            for (String pkg : pkgs) {
                try {
                    ApplicationInfo ai = requireContext().getPackageManager().getApplicationInfo(pkg, 0);
                    if (ai.sourceDir != null) filesToSend.add(new File(ai.sourceDir));
                } catch (Exception ignored) {}
            }
        }
        if (filesToSend.isEmpty()) return;

        netExecutor.execute(() -> {
            OkHttpClient client = new OkHttpClient();
            int sent = 0;
            String scheme = peer.https ? "https" : "http";
            for (File f : filesToSend) {
                try {
                    String encoded = URLEncoder.encode(f.getName(), StandardCharsets.UTF_8.name()).replace("+", "%20");
                    String url = scheme + "://" + peer.host + ":" + peer.port + "/upload/" + encoded;
                    RequestBody body = RequestBody.create(f, MediaType.parse("application/octet-stream"));
                    Request req = new Request.Builder()
                            .url(url)
                            .header("X-Client-Name", User.getHostProfileName())
                            .post(body)
                            .build();
                    try (Response resp = client.newCall(req).execute()) {
                        if (resp.isSuccessful()) sent++;
                    }
                } catch (Exception e) {
                    Log.e("Sharing", "App-to-App send failed: " + e.getMessage());
                }
            }
            final int totalSent = sent;
            mainHandler.post(() -> {
                if (isAdded()) {
                    Toast.makeText(requireContext(),
                            getString(R.string.app2app_send_success, totalSent, peer.name),
                            Toast.LENGTH_LONG).show();
                }
            });
        });
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        netExecutor.execute(() -> {
            if (jmDNS != null) {
                try {
                    jmDNS.unregisterAllServices();
                    jmDNS.close();
                } catch (IOException ignored) {}
                jmDNS = null;
            }
        });
    }
}
