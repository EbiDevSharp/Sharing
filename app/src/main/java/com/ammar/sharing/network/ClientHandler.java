package com.ammar.sharing.network;

import android.graphics.Bitmap;
import android.util.Log;

import androidx.core.content.res.ResourcesCompat;

import com.ammar.sharing.R;
import com.ammar.sharing.common.Consts;
import com.ammar.sharing.common.utils.SecurityUtils;
import com.ammar.sharing.common.utils.Utils;
import com.ammar.sharing.models.User;
import com.ammar.sharing.network.exceptions.NotImplementedException;
import com.ammar.sharing.network.sessions.HTTPSession;
import com.ammar.sharing.network.sessions.MainSession;
import com.ammar.sharing.network.websocket.WebSocket;
import com.ammar.sharing.network.websocket.sessions.WebSocketSession;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

public class ClientHandler implements Runnable {
    public static final int timeout = 15000;

    final Server server;
    private final Socket clientSocket;

    public ClientHandler(Server server, Socket clientSocket) {
        this.clientSocket = clientSocket;
        this.server = server;
    }

    @Override
    public void run() {
        Request request = new Request(clientSocket);
        try {
            boolean upgradeToWebSocket = false;
            while (request.readSocket()) {
                server.service.touchActivity();
                if (isWebSocketUpgradeRequest(request)) {
                    upgradeToWebSocket = true;
                    break;
                } else {
                    handleNormalRequest(request);
                }
            }
            if (upgradeToWebSocket) {
                handleWebsocketUpgrade(request);
            }
        } catch (NotImplementedException e) {
            Response response = new Response(clientSocket);
            response.setStatusCode(501);
            response.setContentType("text/plain");
            response.sendResponse(("" + e.getMessage()).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            Log.e("Sharing", "ClientHandler.run() error: " + e.getMessage(), e);
            try {
                Response errRes = new Response(clientSocket);
                errRes.setStatusCode(500);
                errRes.setContentType("text/plain");
                errRes.sendResponse(("Server error: " + e.getMessage()).getBytes(StandardCharsets.UTF_8));
            } catch (Exception ignored) {}
        } finally {
            try {
                clientSocket.close();
            } catch (IOException ignored) {}
        }
    }

    private User resolveUser(Request request) {
        String userAgent = request.getHeader("User-Agent");
        String clientId = request.getHeader("X-Client-Id");
        String clientName = request.getHeader("X-Client-Name");
        User user = User.RegisterUser(Utils.getSettings(), clientSocket, userAgent, clientId, clientName);
        String headerPin = request.getHeader("X-Sharing-Pin");
        String expectedPin = Utils.getSettings().getString(Consts.PREF_FIELD_PIN_CODE, "").trim();
        if (!expectedPin.isEmpty() && expectedPin.equals(headerPin != null ? headerPin.trim() : "")) {
            user.setPinVerified(true);
        }
        return user;
    }

    private boolean isPinProtectedPath(String path) {
        return path.startsWith("/download/")
                || path.startsWith("/preview/")
                || "/download-zip".equals(path)
                || "/available-downloads".equals(path)
                || path.startsWith("/upload/")
                || "/clipboard".equals(path)
                || "/get-all-messages".equals(path);
    }

    private void handleNormalRequest(Request request) throws IllegalAccessException, InstantiationException, InvocationTargetException, NoSuchMethodException {
        Response response = new Response(clientSocket);
        response.setHeader("Cache-Control", "no-cache, no-store, must-revalidate");
        response.setHeader("Pragma", "no-cache");
        response.setHeader("Expires", "0");

        response.setHeader("Connection", request.isKeepAlive() ? "keep-alive" : "close");
        response.setHeader("Keep-Alive", request.isKeepAlive()
                ? String.format(Locale.ENGLISH, "timeout=%d", timeout / 1000)
                : "close");

        User user = resolveUser(request);
        if (user.isBlocked()) {
            startSession(new BlockedSession(user), request, response);
            return;
        }

        String expectedPin = Utils.getSettings().getString(Consts.PREF_FIELD_PIN_CODE, "").trim();
        if (!expectedPin.isEmpty() && !user.isPinVerified() && isPinProtectedPath(request.getPath())) {
            response.setStatusCode(401);
            response.setContentType("application/json");
            response.sendResponse("{\"error\":\"pin_required\"}".getBytes(StandardCharsets.UTF_8));
            return;
        }

        Class<? extends HTTPSession> sessionClass = getSessionFromPath(request.getPath());
        HTTPSession session = sessionClass.getDeclaredConstructor(User.class).newInstance(user);
        startSession(session, request, response);
    }

    private void handleWebsocketUpgrade(Request request) throws IllegalAccessException, InstantiationException, InvocationTargetException, NoSuchMethodException {
        try {
            User user = resolveUser(request);
            if (!user.isBlocked()) {
                String path = request.getPath();
                Class<? extends WebSocketSession> wsSessionClass = getWebsocketSessionFromPath(path);
                if (wsSessionClass == null) {
                    Response response = new Response(request.getClientSocket());
                    response.setStatusCode(404);
                    response.sendResponse();
                    return;
                }

                WebSocketSession session = wsSessionClass.getDeclaredConstructor(User.class).newInstance(user);

                clientSocket.setSoTimeout(0);
                String wsKey = request.getHeader("Sec-WebSocket-Key").trim();
                String wsKeyPlusGUID = wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
                String wsAccept = SecurityUtils.textToSha1Base64(wsKeyPlusGUID);
                Response response = new Response(request.getClientSocket());
                response.setHeader("Upgrade", "websocket");
                response.setHeader("Connection", "Upgrade");
                response.setHeader("Sec-WebSocket-Accept", wsAccept);
                response.setStatusCode(101);
                response.sendResponse();

                WebSocket ws = new WebSocket(clientSocket, session);
                user.addWebsocket(path, ws);
                ws.run();
            } else {
                Response response = new Response(request.getClientSocket());
                response.setStatusCode(403);
                response.sendResponse();
            }
        } catch (SocketException e) {
            Log.d("Sharing", "WebSocket closed: " + e.getMessage());
        }
    }

    private boolean isWebSocketUpgradeRequest(Request req) throws NotImplementedException {
        String connection = req.getHeader("connection");
        if (connection == null) return false;
        String[] connectionValues = connection.split(",");
        boolean isConnectionUpgrade = false;
        for (String i : connectionValues) {
            if ("Upgrade".equalsIgnoreCase(i.trim())) isConnectionUpgrade = true;
        }
        String upgrade = req.getHeader("upgrade");
        boolean isWebSocketUpgrade = "websocket".equalsIgnoreCase(upgrade != null ? upgrade.trim() : "");
        if (!isWebSocketUpgrade && isConnectionUpgrade) {
            throw new NotImplementedException("Only supports websocket upgrade");
        }
        return isConnectionUpgrade && isWebSocketUpgrade;
    }

    private void startSession(HTTPSession session, Request req, Response res) {
        if ("GET".equals(req.getMethod())) {
            session.GET(req, res);
        } else if ("POST".equals(req.getMethod())) {
            session.POST(req, res);
        }
    }

    private Class<? extends HTTPSession> getSessionFromPath(String path) {
        for (Server.CompiledRoute route : server.compiledRoutes) {
            if (route.pattern.matcher(path).matches()) {
                return route.sessionClass;
            }
        }
        return MainSession.class;
    }

    private Class<? extends WebSocketSession> getWebsocketSessionFromPath(String path) {
        return server.wsPathsMap.get(path);
    }

    private static class BlockedSession extends HTTPSession {
        public BlockedSession(User user) {
            super(user);
        }

        @Override
        public void GET(Request req, Response res) {
            try {
                if ("/favicon.ico".equals(req.getPath())) {
                    Bitmap favBM = Utils.drawableToBitmap(ResourcesCompat.getDrawable(Utils.getRes(), R.mipmap.ic_launcher_round, null));
                    res.sendBitmapResponse(favBM);
                } else if ("/common/almarai_regular.ttf".equals(req.getPath())) {
                    res.setContentType("font/ttf");
                    res.sendResponse(Utils.readRawRes(R.raw.almarai_regular));
                } else if (!"/blocked.html".equals(req.getPath())) {
                    res.setStatusCode(302);
                    res.setHeader("Content-Length", "0");
                    res.setHeader("Location", "/blocked.html");
                    res.sendResponse();
                } else {
                    res.setStatusCode(403);
                    res.setHeader("Content-Type", "text/html");
                    res.sendResponse("You're blocked or awaiting host approval.".getBytes(StandardCharsets.UTF_8));
                    res.close();
                }
            } catch (IOException e) {
                Log.e("Sharing", "BlockedSession IOException: " + e.getMessage());
            }
        }
    }
}
