package com.ammar.sharing.network.sessions;

import android.graphics.Bitmap;

import androidx.core.content.res.ResourcesCompat;

import com.ammar.sharing.R;
import com.ammar.sharing.common.utils.Utils;
import com.ammar.sharing.models.Sharable;
import com.ammar.sharing.models.User;
import com.ammar.sharing.network.Request;
import com.ammar.sharing.network.Response;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

public class SharedAssetsSession extends HTTPSession {
    public SharedAssetsSession(User user) {
        super(user);
    }

    @Override
    public void GET(Request req, Response res) {
        String path = req.getPath();
        if (path.startsWith("/get-icon/")) {
            String requestedUUID = path.substring(10);
            Sharable file = Sharable.getFileWithUUID(requestedUUID);
            res.sendBitmapResponse(file.getBitmapIcon());
        } else if ("/favicon.ico".equals(path)) {
            Bitmap favBM = Utils.drawableToBitmap(ResourcesCompat.getDrawable(Utils.getRes(), R.mipmap.ic_launcher_round, null));
            res.sendBitmapResponse(favBM);
        } else if ("/shared/almarai_regular.ttf".equals(path)) {
            try {
                res.setContentType("font/ttf");
                res.sendResponse(Utils.readRawRes(R.raw.almarai_regular));
            } catch (IOException e) {
                Utils.showErrorDialog("SharedAssetsSession.GET(). IOException.", e.getMessage());
            }
        } else if ("/shared/vazirmatn.ttf".equals(path)) {
            try (InputStream in = Utils.getRes().openRawResource(R.font.vazirmatn);
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                res.setContentType("font/ttf");
                res.setHeader("Cache-Control", "public, max-age=86400");
                res.sendResponse(out.toByteArray());
            } catch (IOException e) {
                res.setStatusCode(404);
                res.sendResponse();
            }
        }
    }
}
