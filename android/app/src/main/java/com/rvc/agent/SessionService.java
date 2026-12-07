package com.rvc.agent;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.pm.ServiceInfo;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import androidx.core.app.NotificationCompat;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;
import rikka.shizuku.Shizuku;

public class SessionService extends Service {
    public static final String ACTION_START = "com.rvc.agent.START";
    public static final String ACTION_STOP = "com.rvc.agent.STOP";
    public static final String EXTRA_URL = "url";

    private static final String CHANNEL = "rvc-session";
    private static final int NOTIFICATION_ID = 7;
    private static final int STREAM_WIDTH = 720;
    private static final int STREAM_HEIGHT = 1280;
    private static final int STREAM_DPI = 320;
    private static final Pattern PACKAGE_NAME = Pattern.compile(
            "^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$");

    public interface Listener {
        void onRunning(boolean active, String pin);
        void onStatus(String message);
    }

    public final class LocalBinder extends Binder {
        SessionService getService() {
            return SessionService.this;
        }
    }

    private final IBinder binder = new LocalBinder();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final IFrameCallback.Stub frames = new IFrameCallback.Stub() {
        @Override
        public void onFrame(byte[] data, int flags) {
            sendFrame(data, flags);
        }

        @Override
        public void onError(String message) {
            String text = message == null || message.trim().isEmpty() ? "Erro no celular." : message;
            publish(text);
            sendJson(json("t", "error", "message", text));
        }
    };

    private final ServiceConnectionHolder shellConnection = new ServiceConnectionHolder();
    private final WebSocketListener sockets = new SocketListener();

    private OkHttpClient http;
    private Shizuku.UserServiceArgs userServiceArgs;
    private IRvcShell shell;
    private WebSocket socket;
    private PowerManager.WakeLock wakeLock;
    private Listener listener;
    private String pin;
    private String currentUrl;
    private String status = "Pronto.";
    private String streamingLabel = "";
    private volatile boolean sessionActive;
    private volatile boolean connecting;
    private volatile boolean foregroundStarted;
    private volatile boolean needKey;
    private int reconnectToken;
    private int bindToken;
    private boolean binding;
    private long lastKeyRequest;

    @Override
    public void onCreate() {
        super.onCreate();
        http = new OkHttpClient.Builder()
                .pingInterval(15, java.util.concurrent.TimeUnit.SECONDS)
                .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS)
                .writeTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                .build();
        createChannel();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            String saved = prefs().getString("lastUrl", null);
            if (saved == null) {
                stopSelf();
                return START_NOT_STICKY;
            }
            begin(saved);
            return START_STICKY;
        }
        if (ACTION_STOP.equals(intent.getAction())) {
            end();
            return START_NOT_STICKY;
        }
        String url = intent.getStringExtra(EXTRA_URL);
        if (url == null || url.isEmpty()) {
            end();
            return START_NOT_STICKY;
        }
        begin(url);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        sessionActive = false;
        reconnectToken++;
        closeSocket();
        unbindShell();
        releaseWake();
        if (http != null) {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
        super.onDestroy();
    }

    void setListener(Listener listener) {
        this.listener = listener;
        if (listener == null) return;
        Listener current = listener;
        main.post(() -> {
            if (this.listener != current) return;
            current.onRunning(sessionActive, pin);
            current.onStatus(status);
        });
    }

    void refreshApps() {
        sendJson(appsMessage());
    }

    private void begin(String url) {
        sessionActive = true;
        currentUrl = url;
        prefs().edit().putString("lastUrl", url).apply();
        if (pin == null) pin = String.format(java.util.Locale.US, "%06d", ThreadLocalRandom.current().nextInt(1_000_000));
        acquireWake();
        foregroundStarted = true;
        startInForeground(buildNotification("Conectando…"));
        dispatchRunning();
        publish("Conectando ao Shizuku…");
        bindShell();
    }

    private void end() {
        sessionActive = false;
        reconnectToken++;
        bindToken++;
        currentUrl = null;
        pin = null;
        streamingLabel = "";
        prefs().edit().remove("lastUrl").apply();
        closeSocket();
        unbindShell();
        releaseWake();
        dispatchRunning();
        publish("Sessão encerrada.");
        if (foregroundStarted) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            foregroundStarted = false;
        }
        stopSelf();
    }

    private void bindShell() {
        if (!sessionActive) return;
        if (shell != null) {
            connectSocket();
            return;
        }
        if (binding) return;
        binding = true;
        int token = ++bindToken;
        userServiceArgs = new Shizuku.UserServiceArgs(new ComponentName(this, RvcUserService.class))
                .daemon(false)
                .processNameSuffix("rvc")
                .debuggable(BuildConfig.DEBUG)
                .version((int) (System.currentTimeMillis() / 1000L));
        try {
            Shizuku.bindUserService(userServiceArgs, shellConnection);
        } catch (RuntimeException error) {
            binding = false;
            publish("Não foi possível usar o Shizuku. Abra o Shizuku e autorize o RVC.");
            return;
        }
        main.postDelayed(() -> {
            if (token == bindToken && sessionActive && shell == null) {
                publish("O Shizuku não abriu o serviço. Confira se ele está em execução e se o RVC foi autorizado.");
            }
        }, 8000);
    }

    private void unbindShell() {
        binding = false;
        IRvcShell current = shell;
        shell = null;
        if (current != null) {
            try {
                current.closeDisplay();
            } catch (Exception ignored) {
                // o processo privilegiado já pode ter saído
            }
        }
        if (userServiceArgs != null) {
            try {
                Shizuku.unbindUserService(userServiceArgs, shellConnection, true);
            } catch (RuntimeException ignored) {
                // Shizuku ausente
            }
            userServiceArgs = null;
        }
    }

    private void connectSocket() {
        if (!sessionActive || connecting || socket != null || currentUrl == null || http == null) return;
        connecting = true;
        publish("Ligando ao computador…");
        Request request = new Request.Builder().url(currentUrl).build();
        http.newWebSocket(request, sockets);
    }

    private void closeSocket() {
        connecting = false;
        WebSocket current = socket;
        socket = null;
        if (current != null) current.close(1000, "stop");
    }

    private void scheduleReconnect() {
        if (!sessionActive) return;
        int token = ++reconnectToken;
        main.postDelayed(() -> {
            if (token != reconnectToken || !sessionActive) return;
            connectSocket();
        }, 3000);
    }

    private void sendHello() {
        try {
            JSONObject hello = new JSONObject();
            hello.put("t", "hello");
            hello.put("pin", pin);
            hello.put("device", Build.MANUFACTURER + " " + Build.MODEL);
            hello.put("apps", AppCatalog.allowedJson(this));
            sendJson(hello);
        } catch (JSONException ignored) {
            publish("Falha ao montar a sessão.");
        }
    }

    private JSONObject appsMessage() {
        JSONObject message = new JSONObject();
        try {
            message.put("t", "apps");
            message.put("apps", AppCatalog.allowedJson(this));
        } catch (JSONException ignored) {
            // lista vazia
        }
        return message;
    }

    private void handleCommand(JSONObject command) {
        IRvcShell current = shell;
        if (!sessionActive || current == null) return;
        String type = command.optString("t");
        try {
            switch (type) {
                case "start" -> startApp(current, command.optString("package"));
                case "stop" -> stopApp(current);
                case "touch" -> touch(current, command);
                case "key" -> press(current, command.optInt("code", -1));
                case "text" -> current.text(command.optString("value"));
                case "keyframe" -> current.requestKeyFrame();
                default -> {
                    // comando desconhecido fica no controlador
                }
            }
        } catch (Exception error) {
            publish("A ligação com o Shizuku caiu.");
        }
    }

    private void startApp(IRvcShell current, String packageName) throws Exception {
        if (!PACKAGE_NAME.matcher(packageName).matches() || !AllowedApps.isAllowed(this, packageName)) {
            publish("Esse app não está autorizado no celular.");
            sendJson(json("t", "error", "message", "Esse app não está autorizado no celular."));
            return;
        }
        Intent launch = getPackageManager().getLaunchIntentForPackage(packageName);
        if (launch == null || launch.getComponent() == null) {
            publish("Esse app não pode ser aberto.");
            sendJson(json("t", "error", "message", "Esse app não pode ser aberto."));
            return;
        }
        if (current.displayId() > 0) current.closeDisplay();
        JSONObject video = new JSONObject();
        video.put("t", "video");
        video.put("w", STREAM_WIDTH);
        video.put("h", STREAM_HEIGHT);
        sendJson(video);
        if (!current.prepare(STREAM_WIDTH, STREAM_HEIGHT, STREAM_DPI)) return;
        String component = launch.getComponent().flattenToShortString();
        if (!current.launch(component)) return;
        String label = labelFor(packageName);
        streamingLabel = label;
        sendJson(state(true, packageName, label));
        publish("Transmitindo " + label + ". A tela do celular continua livre.");
        main.postDelayed(() -> {
            try {
                if (shell != null && sessionActive) shell.requestKeyFrame();
            } catch (Exception ignored) {
                // o próximo quadro periódico cobre a falha
            }
        }, 500);
    }

    private void stopApp(IRvcShell current) throws Exception {
        current.closeDisplay();
        streamingLabel = "";
        sendJson(state(false, "", ""));
        publish("App remoto fechado. A sessão continua.");
    }

    private void touch(IRvcShell current, JSONObject command) throws Exception {
        int action = command.optInt("a", -1);
        double x = command.optDouble("x", -1);
        double y = command.optDouble("y", -1);
        if (action < 0 || action > 2 || x < 0 || x > 1 || y < 0 || y > 1) return;
        current.touch(action, (float) x, (float) y);
    }

    private void press(IRvcShell current, int code) throws Exception {
        if (!KeyPolicy.allowed(code)) return;
        current.key(code);
    }

    private void sendFrame(byte[] data, int flags) {
        WebSocket current = socket;
        if (current == null || data == null || data.length == 0) return;
        boolean important = importantFrame(data, flags);
        if (needKey && !important) return;
        if (current.queueSize() > 750_000 && !important) {
            needKey = true;
            requestKeySoon();
            return;
        }
        byte[] packet = new byte[data.length + 1];
        packet[0] = 1;
        System.arraycopy(data, 0, packet, 1, data.length);
        if (!current.send(ByteString.of(packet))) needKey = true;
        else if ((flags & android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) needKey = false;
    }

    private static boolean importantFrame(byte[] data, int flags) {
        if ((flags & android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) return true;
        if ((flags & android.media.MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) return true;
        int limit = Math.min(data.length - 4, 160);
        for (int i = 0; i < limit; i++) {
            if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                int nal = data[i + 3] & 0x1f;
                if (nal == 5 || nal == 7 || nal == 8) return true;
            }
        }
        return false;
    }

    private void requestKeySoon() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastKeyRequest < 500) return;
        lastKeyRequest = now;
        try {
            if (shell != null) shell.requestKeyFrame();
        } catch (Exception ignored) {
            // sem quadro novo até a ligação voltar
        }
    }

    private void sendJson(JSONObject message) {
        WebSocket current = socket;
        if (current == null || message == null) return;
        current.send(message.toString());
    }

    private JSONObject state(boolean streaming, String packageName, String label) throws JSONException {
        JSONObject message = new JSONObject();
        message.put("t", "state");
        message.put("streaming", streaming);
        message.put("package", packageName);
        message.put("label", label);
        return message;
    }

    private JSONObject json(String k1, Object v1, String k2, Object v2) {
        JSONObject message = new JSONObject();
        try {
            message.put(k1, v1);
            message.put(k2, v2);
        } catch (JSONException ignored) {
            // chaves fixas
        }
        return message;
    }

    private String labelFor(String packageName) {
        for (AppCatalog.Entry entry : AppCatalog.load(this)) {
            if (entry.packageName.equals(packageName)) return entry.label;
        }
        return packageName;
    }

    private void publish(String message) {
        status = message;
        String shortText = message.length() > 90 ? message.substring(0, 90) : message;
        if (foregroundStarted) startInForeground(buildNotification(streamingLabel.isEmpty() ? shortText : "Transmitindo " + streamingLabel));
        Listener current = listener;
        main.post(() -> {
            if (listener == current && current != null) current.onStatus(message);
        });
    }

    private void dispatchRunning() {
        Listener current = listener;
        String currentPin = pin;
        boolean active = sessionActive;
        main.post(() -> {
            if (listener == current && current != null) current.onRunning(active, currentPin);
        });
    }

    private void acquireWake() {
        if (wakeLock != null && wakeLock.isHeld()) return;
        PowerManager power = getSystemService(PowerManager.class);
        if (power == null) return;
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rvc:session");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire(3L * 60L * 60L * 1000L);
    }

    private void releaseWake() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        wakeLock = null;
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openIntent = PendingIntent.getActivity(
                this, 1, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Intent stop = new Intent(this, SessionService.class);
        stop.setAction(ACTION_STOP);
        PendingIntent stopIntent = PendingIntent.getService(
                this, 2, stop, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat)
                .setColor(0xFF3DDC97)
                .setContentTitle("RVC")
                .setContentText(text)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setContentIntent(openIntent)
                .addAction(R.drawable.ic_stat, "Parar", stopIntent)
                .build();
    }

    private void startInForeground(Notification notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void createChannel() {
        NotificationChannel channel = new NotificationChannel(
                CHANNEL, "Sessão remota", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Mostra quando um aplicativo autorizado está sendo transmitido.");
        channel.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) manager.createNotificationChannel(channel);
    }

    private SharedPreferences prefs() {
        return getSharedPreferences("rvc", MODE_PRIVATE);
    }

    private final class ServiceConnectionHolder implements android.content.ServiceConnection {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            binding = false;
            shell = IRvcShell.Stub.asInterface(service);
            try {
                service.linkToDeath(() -> main.post(() -> {
                    shell = null;
                    if (sessionActive) publish("O Shizuku parou. A sessão foi interrompida.");
                }), 0);
                shell.setCallback(frames);
                int uid = shell.uid();
                if (uid != 0 && uid != 2000) {
                    publish("O serviço não está com permissão de shell (uid " + uid + "). Inicie o Shizuku pela depuração sem fio.");
                    return;
                }
                connectSocket();
            } catch (Exception error) {
                publish("Falha ao falar com o Shizuku.");
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            shell = null;
            binding = false;
            if (sessionActive) publish("O serviço do Shizuku caiu.");
        }
    }

    private final class SocketListener extends WebSocketListener {
        @Override
        public void onOpen(WebSocket webSocket, Response response) {
            connecting = false;
            socket = webSocket;
            reconnectToken++;
            publish("Conectado. O PIN desta sessão está na tela do RVC.");
            sendHello();
        }

        @Override
        public void onMessage(WebSocket webSocket, String text) {
            if (webSocket != socket) return;
            try {
                handleCommand(new JSONObject(text));
            } catch (JSONException error) {
                publish("Mensagem inválida do computador.");
            }
        }

        @Override
        public void onClosing(WebSocket webSocket, int code, String reason) {
            webSocket.close(code, null);
        }

        @Override
        public void onClosed(WebSocket webSocket, int code, String reason) {
            if (socket != null && socket != webSocket) return;
            socket = null;
            connecting = false;
            if (sessionActive) {
                publish("Sem ligação com o computador. Tentando de novo…");
                scheduleReconnect();
            }
        }

        @Override
        public void onFailure(WebSocket webSocket, Throwable error, Response response) {
            if (socket != null && socket != webSocket) return;
            socket = null;
            connecting = false;
            if (!sessionActive) return;
            String detail = error.getMessage() == null ? "sem rota" : error.getMessage();
            publish("Sem ligação com o computador: " + detail);
            scheduleReconnect();
        }
    }
}
