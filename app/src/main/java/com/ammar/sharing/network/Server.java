package com.ammar.sharing.network;

import android.util.Log;

import com.ammar.sharing.common.utils.Utils;
import com.ammar.sharing.network.sessions.AppConfigSession;
import com.ammar.sharing.network.sessions.CLISession;
import com.ammar.sharing.network.sessions.DownloadSession;
import com.ammar.sharing.network.sessions.HTTPSession;
import com.ammar.sharing.network.sessions.MessagesSession;
import com.ammar.sharing.network.sessions.NoJSSession;
import com.ammar.sharing.network.sessions.RedirectSession;
import com.ammar.sharing.network.sessions.SharedAssetsSession;
import com.ammar.sharing.network.sessions.UploadSession;
import com.ammar.sharing.network.sessions.UserSession;
import com.ammar.sharing.network.websocket.sessions.MainWSSession;
import com.ammar.sharing.network.websocket.sessions.MessagesWSSession;
import com.ammar.sharing.network.websocket.sessions.WebRTCSignallingSession;
import com.ammar.sharing.network.websocket.sessions.WebSocketSession;
import com.ammar.sharing.services.ServerService;

import org.intellij.lang.annotations.RegExp;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import javax.net.ssl.SSLServerSocket;

public class Server {

    public static final class CompiledRoute {
        public final Pattern pattern;
        public final Class<? extends HTTPSession> sessionClass;

        CompiledRoute(Pattern pattern, Class<? extends HTTPSession> sessionClass) {
            this.pattern = pattern;
            this.sessionClass = sessionClass;
        }
    }

    public static int PORT_NUMBER;
    public static boolean IS_HTTPS;
    private static final int SOCKET_BUFFER_BYTES = 256 * 1024;

    private ServerSocket serverSocket;
    private SSLServerSocket sslServerSocket;
    private final SSLServerSocketManager sslServerSocketManager;
    private Thread serverThread;

    private volatile boolean running = false;
    final ServerService service;

    final List<CompiledRoute> compiledRoutes = new ArrayList<>();
    final HashMap<String, Class<? extends WebSocketSession>> wsPathsMap = new HashMap<>();
    private ExecutorService threadPool;

    public Server(ServerService service) {
        this.service = service;
        handleSessionsData();
        this.sslServerSocketManager = SSLServerSocketManager.getInstance();
        this.threadPool = createExecutor();
    }

    private static ExecutorService createExecutor() {
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                4,
                32,
                60L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(128),
                new ThreadPoolExecutor.CallerRunsPolicy()
        );
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    public synchronized void Start() {
        if (running) return;
        if (threadPool == null || threadPool.isShutdown()) {
            threadPool = createExecutor();
        }
        try {
            if (Server.IS_HTTPS) {
                sslServerSocket = sslServerSocketManager.generateSSLServerSocket();
                serverThread = new Thread(this::AcceptSSL, "Sharing-AcceptSSL");
                serverThread.start();
            } else {
                serverSocket = new ServerSocket(Server.PORT_NUMBER);
                serverThread = new Thread(this::Accept, "Sharing-Accept");
                serverThread.start();
            }
            running = true;
            service.touchActivity();
        } catch (IOException e) {
            running = false;
            Utils.showErrorDialog("Server.Start(). Exception: ", e.getMessage());
        }
    }

    public synchronized void Stop() {
        running = false;
        try {
            if (sslServerSocket != null && !sslServerSocket.isClosed()) {
                sslServerSocket.close();
            }
            if (serverSocket != null && !serverSocket.isClosed()) {
                serverSocket.close();
            }
        } catch (IOException e) {
            Utils.showErrorDialog("Server.Stop(). Exception: ", e.getMessage());
        } finally {
            if (serverThread != null) {
                try {
                    serverThread.join(2000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                serverThread = null;
            }
            if (threadPool != null && !threadPool.isShutdown()) {
                threadPool.shutdownNow();
            }
        }
    }

    public void addPath(@RegExp String pathPattern, Class<? extends HTTPSession> sessionClass) {
        compiledRoutes.add(new CompiledRoute(Pattern.compile(pathPattern), sessionClass));
    }

    public void addPaths(Collection<String> paths, Class<? extends HTTPSession> sessionClass) {
        for (@RegExp String i : paths) {
            addPath(i, sessionClass);
        }
    }

    public void addWebsocketPath(String path, Class<? extends WebSocketSession> wsSessionClass) {
        wsPathsMap.put(path, wsSessionClass);
    }

    private void Accept() {
        try {
            while (serverSocket != null && !serverSocket.isClosed()) {
                Socket clientSocket = serverSocket.accept();
                handleAcceptedClient(clientSocket);
            }
        } catch (SocketException ignored) {
        } catch (IOException e) {
            Utils.showErrorDialog("IOException", "Server.Accept(). IOException: " + e.getMessage());
        }
    }

    private void AcceptSSL() {
        try {
            while (sslServerSocket != null && !sslServerSocket.isClosed()) {
                Socket clientSocket = sslServerSocket.accept();
                handleAcceptedClient(clientSocket);
            }
        } catch (SocketException ignored) {
        } catch (IOException e) {
            Utils.showErrorDialog("IOException", "Server.AcceptSSL(). IOException: " + e.getMessage());
        }
    }

    private void handleAcceptedClient(Socket clientSocket) throws SocketException {
        service.touchActivity();
        clientSocket.setKeepAlive(true);
        clientSocket.setTcpNoDelay(true);
        try {
            clientSocket.setSendBufferSize(SOCKET_BUFFER_BYTES);
            clientSocket.setReceiveBufferSize(SOCKET_BUFFER_BYTES);
        } catch (SocketException e) {
            Log.d("Sharing", "Socket buffer resize skipped: " + e.getMessage());
        }
        clientSocket.setSoTimeout(ClientHandler.timeout);
        ClientHandler clientHandler = new ClientHandler(this, clientSocket);
        if (threadPool != null && !threadPool.isShutdown()) {
            threadPool.submit(clientHandler);
        }
    }

    public boolean isRunning() {
        return running;
    }

    void handleSessionsData() {
        this.addPath("/no-JS", NoJSSession.class);

        // Downloads, inline preview, streaming ZIP, aggregate transfer stats
        this.addPath("/download/(.*)", DownloadSession.class);
        this.addPath("/preview/(.*)", DownloadSession.class);
        this.addPath("/download-zip", DownloadSession.class);
        this.addPath("/available-downloads", DownloadSession.class);
        this.addPath("/transfer-stats", DownloadSession.class);

        // UploadSession (whole + resumable chunked)
        this.addPath("/upload/(.*)", UploadSession.class);

        // UserSession
        this.addPath("/get-user-info", UserSession.class);
        this.addPath("/update-user-name", UserSession.class);

        // CLI Session
        this.addPath("/ls", CLISession.class);
        this.addPath("/dl/(.*)", CLISession.class);
        this.addPath("/da", CLISession.class);

        // Shared Assets (icons + bundled Persian font)
        this.addPath("/get-icon/(.*)", SharedAssetsSession.class);
        this.addPath("/favicon.ico", SharedAssetsSession.class);
        this.addPath("/shared/almarai_regular.ttf", SharedAssetsSession.class);
        this.addPath("/shared/vazirmatn.ttf", SharedAssetsSession.class);

        // MessagesSession
        this.addPath("/get-all-messages", MessagesSession.class);

        // AppConfigSession (config, PIN verify, quick clipboard sync)
        this.addPath("/check-upload-allowed", AppConfigSession.class);
        this.addPath("/get-app-config", AppConfigSession.class);
        this.addPath("/pin-verify", AppConfigSession.class);
        this.addPath("/clipboard", AppConfigSession.class);

        this.addPaths(RedirectSession.redirectMap.keySet(), RedirectSession.class);
        this.addWebsocketPath(MainWSSession.path, MainWSSession.class);
        this.addWebsocketPath(MessagesWSSession.path, MessagesWSSession.class);
        this.addWebsocketPath(WebRTCSignallingSession.path, WebRTCSignallingSession.class);
    }
}
