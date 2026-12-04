package com.ammar.sharing.network;

import android.graphics.Bitmap;
import android.util.Log;

import com.ammar.sharing.custom.io.ProgressManager;
import com.ammar.sharing.custom.io.ProgressOutputStream;
import com.ammar.sharing.models.Sharable;
import com.ammar.sharing.models.SharableApp;
import com.ammar.sharing.models.User;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public class Response {
    /** 128 KiB streaming buffer for high LAN throughput. */
    public static final int TRANSFER_BUFFER_SIZE = 128 * 1024;
    private final Socket clientSocket;
    private int statusCode;
    private final Map<String, String> headers = new TreeMap<>();

    public Response(Socket clientSocket) {
        this.clientSocket = clientSocket;
        this.statusCode = 200;
    }

    public void sendFileResponse(Sharable file, User user) {
        sendFileResponse(file, true, user);
    }

    public void sendFileResponse(Sharable file, boolean progress, User user) {
        ProgressManager progressManager = null;
        if (progress) {
            progressManager = new ProgressManager(file, clientSocket, file.getSize(), user, ProgressManager.OP.DOWNLOAD);
            progressManager.setDisplayName(file.getName());
            progressManager.setFileUUID(file.getUUID());
        }

        try {
            OutputStream rawOut = new BufferedOutputStream(clientSocket.getOutputStream(), TRANSFER_BUFFER_SIZE);
            OutputStream out = progress ? new ProgressOutputStream(rawOut, progressManager) : rawOut;

            long size = file.getSize();
            setHeader("Content-Length", String.valueOf(size));
            setHeader("Content-Disposition", String.format("attachment; filename=\"%s\"", sanitizeDispositionName(file.getFileName())));
            setHeader("Content-Type", file.getMimeType());
            setHeader("Accept-Ranges", "bytes");
            writeHeaders(rawOut);

            try (InputStream input = file.openInputStream()) {
                byte[] buffer = new byte[TRANSFER_BUFFER_SIZE];
                int bytesRead;
                while ((bytesRead = input.read(buffer)) != -1) {
                    out.write(buffer, 0, bytesRead);
                }
                out.flush();
            }

            if (progress) {
                progressManager.reportCompleted();
            }
        } catch (IOException e) {
            if (progress) {
                progressManager.reportStopped();
            }
            Log.e("Sharing", "sendFileResponse error: " + e.getMessage());
        }
    }

    /** Inline preview response with HTTP 206 range support for in-browser image/video/audio/PDF playback. */
    public void sendPreviewResponse(Sharable file, long startRange, User user) {
        long size = file.getSize();
        long start = Math.max(0, startRange);
        if (start >= size && size > 0) {
            setStatusCode(416);
            setHeader("Content-Range", "bytes */" + size);
            sendResponse();
            return;
        }
        try (InputStream input = file.openInputStream()) {
            if (start > 0) {
                long skipped = skipFully(input, start);
                if (skipped != start) {
                    setStatusCode(416);
                    sendResponse();
                    return;
                }
                setStatusCode(206);
                setHeader("Content-Range", String.format(Locale.ENGLISH, "bytes %d-%d/%d", start, size - 1, size));
            }
            OutputStream out = new BufferedOutputStream(clientSocket.getOutputStream(), TRANSFER_BUFFER_SIZE);
            setHeader("Content-Length", String.valueOf(Math.max(0, size - start)));
            setHeader("Content-Disposition", String.format("inline; filename=\"%s\"", sanitizeDispositionName(file.getFileName())));
            setHeader("Content-Type", file.getMimeType());
            setHeader("Accept-Ranges", "bytes");
            writeHeaders(out);

            byte[] buffer = new byte[TRANSFER_BUFFER_SIZE];
            int bytesRead;
            while ((bytesRead = input.read(buffer)) != -1) {
                out.write(buffer, 0, bytesRead);
            }
            out.flush();
        } catch (IOException e) {
            Log.e("Sharing", "sendPreviewResponse error: " + e.getMessage());
        }
    }

    public void resumePausedFileResponse(Sharable file, long start, User user) {
        ProgressManager progressManager = null;
        synchronized (ProgressManager.progresses) {
            for (ProgressManager i : ProgressManager.progresses) {
                if (file.getUUID().equals(i.getFileUUID())) {
                    progressManager = i;
                    break;
                }
            }
        }
        if (progressManager == null) {
            progressManager = new ProgressManager(file, clientSocket, file.getSize(), user, ProgressManager.OP.DOWNLOAD);
            progressManager.setDisplayName(file.getName());
            progressManager.setFileUUID(file.getUUID());
        }
        try (InputStream input = file.openInputStream()) {
            long n = skipFully(input, start);
            if (n != start) {
                setStatusCode(416);
                sendResponse();
                return;
            }
            setStatusCode(206);
            setHeader("Content-Length", String.valueOf(file.getSize() - start));
            setHeader("Content-Disposition", String.format("attachment; filename=\"%s\"", sanitizeDispositionName(file.getFileName())));
            setHeader("Content-Type", file.getMimeType());
            setHeader("Accept-Ranges", "bytes");
            setHeader("Content-Range", String.format(Locale.ENGLISH, "bytes %d-%d/%d", start, file.getSize() - 1, file.getSize()));

            OutputStream rawOut = new BufferedOutputStream(clientSocket.getOutputStream(), TRANSFER_BUFFER_SIZE);
            writeHeaders(rawOut);
            OutputStream out = new ProgressOutputStream(rawOut, progressManager);
            progressManager.setLoaded(start);

            byte[] buffer = new byte[TRANSFER_BUFFER_SIZE];
            int bytesRead;
            while ((bytesRead = input.read(buffer)) != -1) {
                out.write(buffer, 0, bytesRead);
            }
            out.flush();
            progressManager.reportCompleted();
        } catch (IOException e) {
            progressManager.reportStopped();
            Log.e("Sharing", "resumePausedFileResponse error: " + e.getMessage());
        }
    }

    public void sendZippedFilesResponse(Sharable[] files, String filename, User user) {
        if (files == null || files.length == 0) {
            setStatusCode(404);
            sendResponse("No files to zip".getBytes(StandardCharsets.UTF_8));
            return;
        }
        long totalSize = 0;
        for (Sharable sharable : files) {
            if (sharable instanceof SharableApp && ((SharableApp) sharable).hasSplits()) {
                for (Sharable j : ((SharableApp) sharable).getSplits()) {
                    totalSize += j.getSize();
                }
            }
            totalSize += sharable.getSize();
        }

        ProgressManager progressManager = new ProgressManager(files[0], clientSocket, totalSize, user, ProgressManager.OP.DOWNLOAD);
        progressManager.setFileUUID(files[0].getUUID());
        progressManager.setDisplayName(filename);
        try {
            OutputStream out = new BufferedOutputStream(clientSocket.getOutputStream(), TRANSFER_BUFFER_SIZE);
            ByteArrayOutputStream bout = new ByteArrayOutputStream(TRANSFER_BUFFER_SIZE);
            ZipOutputStream zout = new ZipOutputStream(bout);

            setHeader("Content-Type", "application/zip");
            setHeader("Content-Disposition", String.format("attachment; filename=\"%s\"", sanitizeDispositionName(filename)));
            setHeader("Transfer-Encoding", "chunked");
            setHeader("Accept-Ranges", "none");

            writeHeaders(out);
            zout.setMethod(ZipOutputStream.DEFLATED);
            zout.setLevel(1); // Fast compression for LAN speed

            ArrayList<String> sentFilesNames = new ArrayList<>(files.length);
            for (Sharable sharable : files) {
                String fullFileName = sharable.getFileName();
                int extIndex = fullFileName.lastIndexOf('.');
                String fileNameNoExt = extIndex < 0 ? fullFileName : fullFileName.substring(0, extIndex);
                String fileExtension = extIndex < 0 ? "" : fullFileName.substring(extIndex);
                int dup = 0;
                while (sentFilesNames.contains(fullFileName)) {
                    dup++;
                    fullFileName = String.format(Locale.ENGLISH, "%s (%d)%s", fileNameNoExt, dup, fileExtension);
                }

                ZipEntry zipEntry = new ZipEntry(fullFileName);
                zout.putNextEntry(zipEntry);

                if (sharable instanceof SharableApp app && app.hasSplits()) {
                    Sharable[] appApkFiles = app.toShrablesArray();
                    ZipOutputStream apksZout = new ZipOutputStream(zout);
                    apksZout.setLevel(1);
                    for (Sharable apk : appApkFiles) {
                        apksZout.putNextEntry(new ZipEntry(apk.getFileName()));
                        writeFileZippedToSocket(apk, out, apksZout, bout, progressManager);
                        apksZout.closeEntry();
                    }
                    apksZout.finish();
                } else {
                    writeFileZippedToSocket(sharable, out, zout, bout, progressManager);
                }
                zout.closeEntry();
                sentFilesNames.add(fullFileName);
            }

            zout.finish();
            if (bout.size() > 0) {
                out.write(String.format(Locale.ENGLISH, "%X\r\n", bout.size()).getBytes(StandardCharsets.US_ASCII));
                out.write(bout.toByteArray());
                out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
            }
            out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();

            progressManager.reportCompleted();
        } catch (IOException e) {
            progressManager.reportStopped();
            Log.e("Sharing", "sendZippedFilesResponse error: " + e.getMessage());
        }
    }

    public void sendApksFileResponse(String apksFileName, Sharable[] files, User user) {
        if (files == null || files.length == 0) {
            setStatusCode(404);
            sendResponse();
            return;
        }
        long totalSize = 0;
        for (Sharable i : files) {
            totalSize += i.getSize();
        }

        ProgressManager progressManager = new ProgressManager(files[0], clientSocket, totalSize, user, ProgressManager.OP.DOWNLOAD);
        progressManager.setFileUUID(files[0].getUUID());
        progressManager.setDisplayName(files[0].getName());
        try {
            OutputStream out = new BufferedOutputStream(clientSocket.getOutputStream(), TRANSFER_BUFFER_SIZE);
            ByteArrayOutputStream bout = new ByteArrayOutputStream(TRANSFER_BUFFER_SIZE);
            ZipOutputStream zout = new ZipOutputStream(bout);

            setHeader("Content-Type", "application/octet-stream");
            setHeader("Content-Disposition", String.format(Locale.ENGLISH, "attachment; filename=\"%s\"", sanitizeDispositionName(apksFileName)));
            setHeader("Transfer-Encoding", "chunked");
            setHeader("Accept-Ranges", "none");

            writeHeaders(out);
            zout.setMethod(ZipOutputStream.DEFLATED);
            zout.setLevel(1);

            byte[] buffer = new byte[TRANSFER_BUFFER_SIZE];
            for (Sharable i : files) {
                zout.putNextEntry(new ZipEntry(i.getFileName()));
                try (FileInputStream fin = new FileInputStream(i.getFilePath())) {
                    int bytesRead;
                    while ((bytesRead = fin.read(buffer)) != -1) {
                        zout.write(buffer, 0, bytesRead);
                        if (bout.size() > 0) {
                            byte[] buf = bout.toByteArray();
                            out.write(String.format(Locale.ENGLISH, "%X\r\n", buf.length).getBytes(StandardCharsets.US_ASCII));
                            out.write(buf);
                            out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                            bout.reset();
                        }
                        progressManager.accumulateLoaded(bytesRead);
                    }
                }
                zout.closeEntry();
            }

            zout.finish();
            if (bout.size() > 0) {
                out.write(String.format(Locale.ENGLISH, "%X\r\n", bout.size()).getBytes(StandardCharsets.US_ASCII));
                out.write(bout.toByteArray());
                out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
            }
            out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();

            progressManager.reportCompleted();
        } catch (IOException e) {
            progressManager.reportStopped();
            Log.e("Sharing", "sendApksFileResponse error: " + e.getMessage());
        }
    }

    private static void writeFileZippedToSocket(Sharable file, OutputStream clientOut, ZipOutputStream zout, ByteArrayOutputStream bout, ProgressManager progressManager) throws IOException {
        try (InputStream fin = file.openInputStream()) {
            byte[] buffer = new byte[TRANSFER_BUFFER_SIZE];
            int bytesRead;
            while ((bytesRead = fin.read(buffer)) != -1) {
                zout.write(buffer, 0, bytesRead);
                if (bout.size() > 0) {
                    byte[] buf = bout.toByteArray();
                    clientOut.write(String.format(Locale.ENGLISH, "%X\r\n", buf.length).getBytes(StandardCharsets.US_ASCII));
                    clientOut.write(buf);
                    clientOut.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                    bout.reset();
                }
                progressManager.accumulateLoaded(bytesRead);
            }
        }
    }

    private static long skipFully(InputStream in, long bytes) throws IOException {
        long remaining = bytes;
        while (remaining > 0) {
            long skipped = in.skip(remaining);
            if (skipped <= 0) {
                if (in.read() == -1) break;
                remaining--;
            } else {
                remaining -= skipped;
            }
        }
        return bytes - remaining;
    }

    private static String sanitizeDispositionName(String name) {
        if (name == null) return "file";
        return name.replace("\"", "'").replace("\r", "").replace("\n", "");
    }

    public void sendResponse(byte[] content) {
        try {
            OutputStream out = clientSocket.getOutputStream();
            setHeader("Content-Length", String.valueOf(content.length));
            writeHeaders(out);
            out.write(content);
            out.flush();
        } catch (IOException e) {
            Log.e("Sharing", "Response.sendResponse(byte[]) " + e.getMessage());
        }
    }

    public void sendResponse() {
        try {
            OutputStream out = clientSocket.getOutputStream();
            writeHeaders(out);
            out.flush();
        } catch (IOException e) {
            Log.e("Sharing", "Response.sendResponse() " + e.getMessage());
        }
    }

    public void sendBitmapResponse(Bitmap bitmap) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(8192);
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, buffer);
        setContentType("image/png");
        sendResponse(buffer.toByteArray());
    }

    public void setHeader(String key, String value) {
        headers.put(key, value);
    }

    public void setContentType(String contentType) {
        setHeader("Content-Type", contentType);
    }

    private void writeTopHeader(OutputStream out, int statusCode) throws IOException {
        String readableStatus;
        switch (statusCode) {
            case 101: readableStatus = "Switching Protocols"; break;
            case 200: readableStatus = "OK"; break;
            case 206: readableStatus = "Partial Content"; break;
            case 302: readableStatus = "Found"; break;
            case 400: readableStatus = "Bad Request"; break;
            case 401: readableStatus = "Unauthorized"; break;
            case 403: readableStatus = "Forbidden"; break;
            case 404: readableStatus = "Not Found"; break;
            case 411: readableStatus = "Length Required"; break;
            case 416: readableStatus = "Range Not Satisfiable"; break;
            case 423: readableStatus = "Locked"; break;
            case 500: readableStatus = "Internal Server Error"; break;
            case 501: readableStatus = "Not Implemented"; break;
            default: readableStatus = "Status"; break;
        }
        byte[] buffer = String.format(Locale.ENGLISH, "HTTP/1.1 %d %s\r\n", statusCode, readableStatus).getBytes(StandardCharsets.US_ASCII);
        out.write(buffer);
    }

    private void writeHeaders(OutputStream out) throws IOException {
        writeTopHeader(out, statusCode);
        for (Map.Entry<String, String> i : headers.entrySet()) {
            byte[] header = String.format(Locale.ENGLISH, "%s: %s\r\n", i.getKey(), i.getValue()).getBytes(StandardCharsets.UTF_8);
            out.write(header);
        }
        out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
    }

    public void setStatusCode(int statusCode) {
        this.statusCode = statusCode;
    }

    public void close() throws IOException {
        clientSocket.close();
    }
}
