package com.ammar.sharing.models;

import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;

import androidx.annotation.Nullable;

import com.ammar.sharing.common.Consts;
import com.ammar.sharing.common.Data;
import com.ammar.sharing.common.enums.OS;
import com.ammar.sharing.common.utils.Utils;
import com.ammar.sharing.custom.lambda.MyConsumer;
import com.ammar.sharing.network.websocket.WebSocket;
import com.ammar.sharing.network.websocket.sessions.WebSocketSession;

import java.io.IOException;
import java.net.Socket;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedList;

public class User {
    public static final ArrayList<User> users = new ArrayList<>();

    private final int id;
    public final LinkedList<Socket> sockets = new LinkedList<>();
    private final HashMap<String, WebSocket> wsMap = new HashMap<>();

    private final SocketAddress address;
    private boolean _isBlocked = false;
    private boolean _isPinVerified = false;
    private String clientId = null;
    private String name;

    public enum StreamStatus {
        SERVICE_OFF,
        DISALLOWED,
        ALLOWED
    }
    public StreamStatus mStreamStatus = StreamStatus.DISALLOWED;
    private static int numUsers = 0;

    private User(Socket socket, String userAgent, @Nullable String clientId, @Nullable String preferredName) {
        this.address = socket.getRemoteSocketAddress();
        this.sockets.add(socket);
        this.id = numUsers++;
        this.clientId = (clientId != null && !clientId.trim().isEmpty()) ? clientId.trim() : null;
        if (preferredName != null && !preferredName.trim().isEmpty()) {
            this.name = preferredName.trim();
        } else {
            this.name = "User-" + getId();
        }
        if (userAgent != null) {
            if (userAgent.contains("Windows")) {
                this.OS = com.ammar.sharing.common.enums.OS.WINDOWS;
            } else if (userAgent.contains("Android")) {
                this.OS = com.ammar.sharing.common.enums.OS.ANDROID;
            } else if (userAgent.contains("Linux")) {
                this.OS = com.ammar.sharing.common.enums.OS.LINUX;
            } else this.OS = com.ammar.sharing.common.enums.OS.UNKNOWN;
        } else {
            this.OS = com.ammar.sharing.common.enums.OS.UNKNOWN;
        }
    }

    public static String getHostProfileName() {
        try {
            String saved = Utils.getSettings().getString(Consts.PREF_FIELD_PROFILE_NAME, "");
            if (saved != null && !saved.trim().isEmpty()) {
                return saved.trim();
            }
        } catch (RuntimeException ignored) {}
        String model = Build.MODEL;
        return (model != null && !model.trim().isEmpty()) ? model.trim() : "My Phone";
    }

    public static User RegisterUser(SharedPreferences prefs, Socket socket, String agent) {
        return RegisterUser(prefs, socket, agent, null, null);
    }

    public static synchronized User RegisterUser(SharedPreferences prefs, Socket socket, String agent,
                                                 @Nullable String clientId, @Nullable String preferredName) {
        User registered = null;
        if (clientId != null && !clientId.trim().isEmpty()) {
            for (User u : users) {
                if (clientId.trim().equals(u.clientId)) {
                    registered = u;
                    break;
                }
            }
        }
        if (registered == null) {
            registered = getUserBySockAddr(socket.getRemoteSocketAddress());
        }
        if (registered != null) {
            if (!registered.socketExists(socket)) {
                registered.addSocket(socket);
            }
            if (clientId != null && !clientId.trim().isEmpty() && registered.clientId == null) {
                registered.clientId = clientId.trim();
            }
            if (preferredName != null && !preferredName.trim().isEmpty()
                    && !preferredName.trim().equals(registered.name)) {
                registered.setName(preferredName.trim());
            }
            return registered;
        } else {
            User newUser = new User(socket, agent, clientId, preferredName);
            User.users.add(newUser);
            boolean blockByDefault = prefs.getBoolean(Consts.PREF_FIELD_ARE_USERS_BLOCKED, false)
                    || prefs.getBoolean(Consts.PREF_FIELD_REQUIRE_APPROVAL, false);
            newUser.block(blockByDefault);

            Bundle bundle = new Bundle();
            bundle.putChar("action", 'A');
            bundle.putInt("index", newUser.getId());
            Data.usersListObserver.forcePostValue(bundle);
            return newUser;
        }
    }

    private boolean socketExists(Socket s) {
        return sockets.contains(s);
    }

    @Nullable
    public static synchronized User getUserBySockAddr(SocketAddress targetAddr) {
        if (targetAddr == null) return null;
        String targetIp = targetAddr.toString();
        int colon = targetIp.lastIndexOf(":");
        if (colon > 1) targetIp = targetIp.substring(1, colon);
        for (User i : users) {
            String ip = i.getAddress().toString();
            int c = ip.lastIndexOf(":");
            if (c > 1) ip = ip.substring(1, c);
            if (ip.equals(targetIp)) {
                return i;
            }
        }
        return null;
    }

    public static synchronized void closeAllSockets() {
        for (User user : users) {
            Iterator<Socket> iterator = user.sockets.iterator();
            while (iterator.hasNext()) {
                Socket i = iterator.next();
                try {
                    i.close();
                } catch (IOException ignore) {}
                iterator.remove();
            }
        }
    }

    public void addSocket(Socket s) {
        sockets.add(s);
    }

    public void setName(String name) {
        if (name == null || name.trim().isEmpty()) return;
        this.name = name.trim();

        Bundle bundle = new Bundle();
        bundle.putChar("action", 'C');
        bundle.putInt("index", getId());
        Data.usersListObserver.forcePostValue(bundle);
    }

    public void block(boolean b) {
        this._isBlocked = b;
    }

    public boolean isPinVerified() {
        return _isPinVerified;
    }

    public void setPinVerified(boolean verified) {
        this._isPinVerified = verified;
    }

    @Nullable
    public String getClientId() {
        return clientId;
    }

    public int getId() {
        return id;
    }

    public SocketAddress getAddress() {
        return address;
    }

    public String getIp() {
        String ip = address.toString();
        int colon = ip.lastIndexOf(":");
        return colon > 1 ? ip.substring(1, colon) : ip;
    }

    private final OS OS;

    public OS getOS() {
        return OS;
    }

    public boolean isBlocked() {
        return this._isBlocked;
    }

    public String getName() {
        return name;
    }

    public void addWebsocket(String path, WebSocket ws) {
        wsMap.put(path, ws);
    }

    public boolean isWebSocketConnected(String path) {
        WebSocket ws = wsMap.get(path);
        return ws != null && ws.isNotClosed();
    }

    public WebSocket getWebSocket(String path) {
        return wsMap.get(path);
    }

    public void sendWebSocketMessage(String wsPath, String message) {
        WebSocket ws = wsMap.get(wsPath);
        if (ws == null || !ws.isNotClosed()) return;
        ws.sendText(message);
    }

    public void sendWebSocketMessage(String wsPath, byte[] message) {
        WebSocket ws = wsMap.get(wsPath);
        if (ws == null || !ws.isNotClosed()) return;
        ws.sendBinary(message);
    }

    public void setOnWebSocketMessage(String wsPath, MyConsumer<String> onMessage) {
        WebSocket ws = wsMap.get(wsPath);
        if (ws == null) return;
        WebSocketSession session = ws.getSession();
        session.setOnStringMessageListener(onMessage);
    }
}
