package com.ammar.sharing.network.sessions;

import android.util.Log;

import com.ammar.sharing.common.utils.Utils;
import com.ammar.sharing.custom.io.ProgressManager;
import com.ammar.sharing.models.Sharable;
import com.ammar.sharing.models.SharableApp;
import com.ammar.sharing.models.User;
import com.ammar.sharing.network.Request;
import com.ammar.sharing.network.Response;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;

public class DownloadSession extends HTTPSession {
    public DownloadSession(User user) {
        super(user);
    }

    @Override
    public void GET(Request req, Response res) {
        String path = req.getPath();
        try {
            if (path.startsWith("/download/")) {
                String requestedUUID = path.substring("/download/".length());
                Sharable file = Sharable.getFileWithUUID(requestedUUID);
                if (!(file instanceof SharableApp)) {
                    long start = req.getStartRange();
                    if (start == -1) res.sendFileResponse(file, user);
                    else res.resumePausedFileResponse(file, start, user);
                } else {
                    SharableApp app = (SharableApp) file;
                    if (app.hasSplits()) {
                        Sharable[] appFiles = app.toShrablesArray();
                        res.sendApksFileResponse(app.getFileName(), appFiles, user);
                    } else {
                        long start = req.getStartRange();
                        if (start == -1) res.sendFileResponse(app, user);
                        else res.resumePausedFileResponse(app, start, user);
                    }
                }
            } else if (path.startsWith("/preview/")) {
                String requestedUUID = path.substring("/preview/".length());
                Sharable file = Sharable.getFileWithUUID(requestedUUID);
                long start = Math.max(0, req.getStartRange());
                res.sendPreviewResponse(file, start, user);
            } else if ("/download-zip".equals(path)) {
                Sharable[] all = Sharable.sharablesList.toArray(new Sharable[0]);
                res.sendZippedFilesResponse(all, "Sharing-All-Files.zip", user);
            } else if ("/available-downloads".equals(path)) {
                byte[] available = getFilesJson();
                res.setContentType("application/json");
                res.sendResponse(available);
            } else if ("/transfer-stats".equals(path)) {
                ProgressManager.AggregateStats stats = ProgressManager.getAggregateStats();
                JSONObject json = new JSONObject();
                json.put("totalFiles", stats.totalFiles);
                json.put("completedFiles", stats.completedFiles);
                json.put("activeFiles", stats.activeFiles);
                json.put("totalBytes", stats.totalBytes);
                json.put("transferredBytes", stats.transferredBytes);
                json.put("speedBytesPerSec", stats.combinedSpeedBytesPerSec);
                json.put("etaSeconds", stats.etaSeconds);
                res.setContentType("application/json");
                res.sendResponse(json.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (RuntimeException e) {
            Log.i("Sharing", "DownloadSession RuntimeException: " + e.getMessage());
            if ("FileNotHosted".equals(e.getMessage())) {
                res.setStatusCode(404);
                res.setHeader("Content-Type", "text/plain");
                res.sendResponse("File not hosted".getBytes(StandardCharsets.UTF_8));
            } else {
                Utils.showErrorDialog("DownloadSession.GET(). RuntimeException", e.getMessage() + "\n path: " + path);
            }
        } catch (JSONException e) {
            Utils.showErrorDialog("DownloadSession.GET(). JSONException:", e.getMessage() + ".\n path: " + path);
            res.setStatusCode(500);
            res.sendResponse();
        }
    }

    private byte[] getFilesJson() throws JSONException {
        JSONArray jsonArray = new JSONArray();
        for (Sharable i : Sharable.sharablesList) {
            JSONObject obj = i.getJSON();
            obj.put("mime", i.getMimeType());
            jsonArray.put(obj);
        }
        return jsonArray.toString().getBytes(StandardCharsets.UTF_8);
    }
}
