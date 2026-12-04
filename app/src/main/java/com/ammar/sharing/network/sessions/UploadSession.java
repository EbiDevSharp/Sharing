package com.ammar.sharing.network.sessions;

import android.util.Log;

import com.ammar.sharing.common.Consts;
import com.ammar.sharing.common.utils.Utils;
import com.ammar.sharing.custom.io.ProgressManager;
import com.ammar.sharing.models.Sharable;
import com.ammar.sharing.models.User;
import com.ammar.sharing.network.Request;
import com.ammar.sharing.network.Response;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class UploadSession extends HTTPSession {
    private static final int BUFFER_SIZE = Response.TRANSFER_BUFFER_SIZE;
    private static final Pattern CONTENT_RANGE_PATTERN =
            Pattern.compile("bytes\\s+(\\d+)-(\\d+)/(\\d+)");

    /** Active resumable upload trackers keyed by client+uploadId. */
    private static final Map<String, ProgressManager> RESUMABLE_PROGRESS = new ConcurrentHashMap<>();

    public UploadSession(User user) {
        super(user);
    }

    private static String sanitizeFileName(String raw) {
        if (raw == null) return null;
        String normalized = raw.replace('\\', '/');
        if (normalized.contains("..") || normalized.contains("/")) {
            return null;
        }
        String clean = new File(normalized).getName().trim();
        if (clean.isEmpty() || ".".equals(clean) || "..".equals(clean)) {
            return null;
        }
        return clean;
    }

    private boolean isDirWritable(File dir) {
        if (dir == null) return false;
        if (!dir.exists() && !dir.mkdirs()) return false;
        try {
            File probe = new File(dir, ".sharing_write_test");
            if (probe.createNewFile() || probe.exists()) {
                //noinspection ResultOfMethodCallIgnored
                probe.delete();
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private File resolveUploadDir(String fileName) throws IOException {
        String customDir = Utils.getSettings().getString(Consts.PREF_FIELD_CUSTOM_UPLOAD_DIR, "");
        if (customDir != null && !customDir.trim().isEmpty()) {
            File custom = new File(customDir.trim());
            if (isDirWritable(custom)) return custom;
        }
        try {
            File uploadDir = Utils.getUploadDir(fileName);
            if (isDirWritable(uploadDir)) return uploadDir;
        } catch (Throwable ignored) {}
        File appDl = Utils.getAppCtx().getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS);
        if (appDl != null) {
            File fallback = new File(appDl, "Sharing");
            if (isDirWritable(fallback)) return fallback;
        }
        File internal = new File(Utils.getAppCtx().getFilesDir(), "Sharing");
        if (!internal.exists()) internal.mkdirs();
        return internal;
    }

    @Override
    public void POST(Request req, Response res) {
        boolean uploadDisabled = Utils.getSettings().getBoolean(Consts.PREF_FIELD_IS_UPLOAD_DISABLED, false);
        try {
            String path = req.getPath();
            if (!path.startsWith("/upload/")) {
                res.setStatusCode(404);
                res.sendResponse();
                return;
            }
            if (uploadDisabled) {
                res.setStatusCode(423);
                res.sendResponse();
                return;
            }

            String decoded = URLDecoder.decode(path.substring(8), "UTF-8");
            String fileName = sanitizeFileName(decoded);
            if (fileName == null) {
                res.setStatusCode(400);
                res.sendResponse("Invalid file name".getBytes(StandardCharsets.UTF_8));
                return;
            }

            String contentLengthHeader = req.getHeader("Content-Length");
            if (contentLengthHeader == null) {
                res.setStatusCode(411);
                res.sendResponse("Missing Content-Length".getBytes(StandardCharsets.UTF_8));
                return;
            }
            long contentLength;
            try {
                contentLength = Long.parseLong(contentLengthHeader.trim());
                if (contentLength < 0) throw new NumberFormatException("negative");
            } catch (NumberFormatException e) {
                res.setStatusCode(400);
                res.sendResponse("Invalid Content-Length".getBytes(StandardCharsets.UTF_8));
                return;
            }

            String contentRange = req.getHeader("Content-Range");
            int statusCode;
            if (contentRange == null) {
                statusCode = storeWholeFile(req, fileName, contentLength);
                res.setStatusCode(statusCode);
                res.sendResponse();
                req.getClientSocket().close();
            } else {
                statusCode = storeChunkedFile(req, res, fileName, contentLength, contentRange);
                res.setStatusCode(statusCode);
                if (statusCode == 200 || statusCode == 206) {
                    JSONObject body = new JSONObject();
                    try {
                        body.put("ok", true);
                        body.put("status", statusCode);
                    } catch (JSONException ignored) {}
                    res.setContentType("application/json");
                    res.sendResponse(body.toString().getBytes(StandardCharsets.UTF_8));
                } else {
                    res.sendResponse();
                }
            }
        } catch (UnsupportedEncodingException e) {
            res.setStatusCode(400);
            res.sendResponse();
        } catch (IOException e) {
            Log.e("Sharing", "UploadSession.POST IOException: " + e.getMessage());
            res.setStatusCode(500);
            res.sendResponse();
        }
    }

    private int storeWholeFile(Request request, String fullFileName, long size) throws IOException {
        InputStream in = request.getClientInput();
        File uploadDir = resolveUploadDir(fullFileName);
        File uploadFile = Utils.createNewFile(uploadDir, fullFileName);
        ProgressManager progressManager = new ProgressManager(
                new Sharable(uploadFile.getPath()),
                request.getClientSocket(),
                size,
                user,
                ProgressManager.OP.UPLOAD
        );
        progressManager.setDisplayName(uploadFile.getName());

        boolean completed = false;
        try (FileOutputStream out = new FileOutputStream(uploadFile)) {
            long totalBytesRead = 0;
            byte[] buffer = new byte[BUFFER_SIZE];
            while (totalBytesRead < size) {
                int toRead = (int) Math.min(buffer.length, size - totalBytesRead);
                int bytesRead = in.read(buffer, 0, toRead);
                if (bytesRead == -1) {
                    // Client disconnected prematurely — break cleanly to prevent infinite loop!
                    progressManager.reportStopped();
                    return 499;
                }
                out.write(buffer, 0, bytesRead);
                totalBytesRead += bytesRead;
                progressManager.setLoaded(totalBytesRead);
            }
            out.flush();
            completed = true;
            progressManager.reportCompleted();
            return 200;
        } catch (IOException e) {
            Log.e("Sharing", "UploadSession.storeWholeFile error: " + e.getMessage());
            progressManager.reportStopped();
            return 500;
        } finally {
            if (!completed && uploadFile.exists()) {
                // Clean up incomplete upload file
                //noinspection ResultOfMethodCallIgnored
                uploadFile.delete();
            }
        }
    }

    /** Resumable chunked upload handler supporting Content-Range: bytes start-end/total */
    private int storeChunkedFile(Request request, Response res, String fullFileName, long chunkLength, String rangeHeader) throws IOException {
        Matcher m = CONTENT_RANGE_PATTERN.matcher(rangeHeader.trim());
        if (!m.matches()) {
            return 400;
        }
        long start = Long.parseLong(m.group(1));
        long end = Long.parseLong(m.group(2));
        long total = Long.parseLong(m.group(3));
        if (start > end || end >= total || (end - start + 1) != chunkLength) {
            return 416;
        }

        String uploadId = request.getHeader("X-Upload-Id");
        if (uploadId == null || uploadId.trim().isEmpty()) {
            uploadId = fullFileName + "_" + total;
        }
        String safeUploadKey = (user.getIp() + "_" + uploadId).replaceAll("[^a-zA-Z0-9._-]", "_");

        File uploadDir = resolveUploadDir(fullFileName);
        File partFile = new File(uploadDir, "." + safeUploadKey + ".part");

        ProgressManager progressManager = RESUMABLE_PROGRESS.get(safeUploadKey);
        if (progressManager == null) {
            progressManager = new ProgressManager(
                    new Sharable(partFile.getPath()),
                    request.getClientSocket(),
                    total,
                    user,
                    ProgressManager.OP.UPLOAD
            );
            progressManager.setDisplayName(fullFileName);
            RESUMABLE_PROGRESS.put(safeUploadKey, progressManager);
        }

        InputStream in = request.getClientInput();
        try (RandomAccessFile raf = new RandomAccessFile(partFile, "rw")) {
            raf.seek(start);
            long remaining = chunkLength;
            byte[] buffer = new byte[BUFFER_SIZE];
            while (remaining > 0) {
                int bytesRead = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (bytesRead == -1) {
                    progressManager.reportStopped();
                    return 400;
                }
                raf.write(buffer, 0, bytesRead);
                remaining -= bytesRead;
                progressManager.setLoaded(end + 1 - remaining);
            }
        } catch (IOException e) {
            Log.e("Sharing", "UploadSession.storeChunkedFile error: " + e.getMessage());
            progressManager.reportStopped();
            return 500;
        }

        if (end + 1 >= total) {
            File finalFile = Utils.createNewFile(uploadDir, fullFileName);
            //noinspection ResultOfMethodCallIgnored
            if (finalFile.exists()) finalFile.delete();
            if (!partFile.renameTo(finalFile)) {
                return 500;
            }
            RESUMABLE_PROGRESS.remove(safeUploadKey);
            progressManager.reportCompleted();
            return 200;
        }
        return 206;
    }
}
