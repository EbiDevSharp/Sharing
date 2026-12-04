package com.ammar.sharing.network.sessions;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.ammar.sharing.R;
import com.ammar.sharing.activities.MainActivity.MainActivity;
import com.ammar.sharing.common.Consts;
import com.ammar.sharing.common.utils.StreamUtils;
import com.ammar.sharing.common.utils.Utils;
import com.ammar.sharing.models.User;
import com.ammar.sharing.network.Request;
import com.ammar.sharing.network.Response;
import com.ammar.sharing.network.exceptions.BadRequestException;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class AppConfigSession extends HTTPSession {
    public AppConfigSession(User user) {
        super(user);
    }

    @Override
    public void GET(Request req, Response res) {
        String path = req.getPath();
        try {
            boolean uploadDisabled = Utils.getSettings().getBoolean(Consts.PREF_FIELD_IS_UPLOAD_DISABLED, false);
            res.setContentType("application/json");
            if ("/check-upload-allowed".equals(path)) {
                JSONObject uploadAllowedJson = new JSONObject();
                uploadAllowedJson.put("allowed", !uploadDisabled);
                res.sendResponse(uploadAllowedJson.toString().getBytes(StandardCharsets.UTF_8));
            } else if ("/get-app-config".equals(path)) {
                JSONObject appConfigJson = new JSONObject();
                boolean isDark = MainActivity.sDarkMode;
                String pin = Utils.getSettings().getString(Consts.PREF_FIELD_PIN_CODE, "");
                boolean pinRequired = pin != null && !pin.trim().isEmpty();
                appConfigJson.put("uiMode", isDark ? "dark" : "light");
                appConfigJson.put("dir", Utils.getRes().getString(R.string.dir));
                appConfigJson.put("language", Utils.getRes().getString(R.string.lang));
                appConfigJson.put("browserIP", user.getIp());
                appConfigJson.put("hostName", User.getHostProfileName());
                appConfigJson.put("pinRequired", pinRequired);
                appConfigJson.put("pinVerified", !pinRequired || user.isPinVerified());
                appConfigJson.put("hotspotSsid", Utils.getSettings().getString(Consts.PREF_FIELD_HOTSPOT_SSID, ""));
                appConfigJson.put("hotspotPass", Utils.getSettings().getString(Consts.PREF_FIELD_HOTSPOT_PASS, ""));
                String streamStatus = !StreamUtils.isStreamingOn
                        ? User.StreamStatus.SERVICE_OFF.toString()
                        : user.mStreamStatus.toString();
                appConfigJson.put("stream-status", streamStatus);
                res.sendResponse(appConfigJson.toString().getBytes(StandardCharsets.UTF_8));
            } else if ("/clipboard".equals(path)) {
                String text = readDeviceClipboard();
                JSONObject obj = new JSONObject();
                obj.put("text", text == null ? "" : text);
                res.sendResponse(obj.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (JSONException e) {
            res.setStatusCode(400);
            res.sendResponse();
        }
    }

    @Override
    public void POST(Request req, Response res) {
        String path = req.getPath();
        res.setContentType("application/json");
        try {
            if ("/pin-verify".equals(path)) {
                JSONObject body = new JSONObject(req.getBody());
                String entered = body.optString("pin", "").trim();
                String expected = Utils.getSettings().getString(Consts.PREF_FIELD_PIN_CODE, "").trim();
                boolean ok = expected.isEmpty() || expected.equals(entered);
                if (ok) user.setPinVerified(true);
                JSONObject out = new JSONObject();
                out.put("verified", ok);
                res.setStatusCode(ok ? 200 : 401);
                res.sendResponse(out.toString().getBytes(StandardCharsets.UTF_8));
            } else if ("/clipboard".equals(path)) {
                JSONObject body = new JSONObject(req.getBody());
                String text = body.optString("text", "");
                writeDeviceClipboard(text);
                JSONObject out = new JSONObject();
                out.put("ok", true);
                res.sendResponse(out.toString().getBytes(StandardCharsets.UTF_8));
            } else {
                res.setStatusCode(404);
                res.sendResponse();
            }
        } catch (BadRequestException | JSONException e) {
            res.setStatusCode(400);
            res.sendResponse();
        } catch (IOException e) {
            res.setStatusCode(500);
            res.sendResponse();
        }
    }

    private static String readDeviceClipboard() {
        AtomicReference<String> ref = new AtomicReference<>("");
        CountDownLatch latch = new CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                Context ctx = Utils.getAppCtx();
                ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip() != null && cm.getPrimaryClip().getItemCount() > 0) {
                    CharSequence cs = cm.getPrimaryClip().getItemAt(0).coerceToText(ctx);
                    if (cs != null) ref.set(cs.toString());
                }
            } catch (RuntimeException ignored) {}
            latch.countDown();
        });
        try { latch.await(800, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
        return ref.get();
    }

    private static void writeDeviceClipboard(String text) {
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                Context ctx = Utils.getAppCtx();
                ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("Sharing", text));
                }
            } catch (RuntimeException ignored) {}
        });
    }
}
