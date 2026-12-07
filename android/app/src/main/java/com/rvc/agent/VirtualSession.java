package com.rvc.agent;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.input.InputManager;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Tela virtual isolada. Não espelha a tela física: o app escolhido é desenhado
 * só na superfície codificada. Conteúdo com FLAG_SECURE continua protegido.
 */
final class VirtualSession {
    private static final String TAG = "RVC";
    private static final Pattern COMPONENT = Pattern.compile(
            "^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+/\\.?[a-zA-Z_][a-zA-Z0-9_$]*(\\.[a-zA-Z_][a-zA-Z0-9_$]*)*$");

    private static final int FLAG_PUBLIC = 1;
    private static final int FLAG_PRESENTATION = 1 << 1;
    private static final int FLAG_OWN_CONTENT_ONLY = 1 << 3;
    private static final int FLAG_SUPPORTS_TOUCH = 1 << 6;
    private static final int FLAG_ROTATES_WITH_CONTENT = 1 << 7;
    private static final int FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 << 8;
    private static final int FLAG_SHOW_DECORATIONS = 1 << 9;
    private static final int FLAG_TRUSTED = 1 << 10;
    private static final int FLAG_OWN_DISPLAY_GROUP = 1 << 11;
    private static final int FLAG_ALWAYS_UNLOCKED = 1 << 12;
    private static final int FLAG_OWN_FOCUS = 1 << 14;
    private static final int FLAG_BASE = FLAG_PUBLIC | FLAG_PRESENTATION | FLAG_OWN_CONTENT_ONLY
            | FLAG_SUPPORTS_TOUCH | FLAG_ROTATES_WITH_CONTENT | FLAG_DESTROY_CONTENT_ON_REMOVAL;

    private final Context context;
    private final Object lock = new Object();
    private final ArrayBlockingQueue<Frame> queue = new ArrayBlockingQueue<>(6);

    private IFrameCallback callback;
    private MediaCodec codec;
    private Surface surface;
    private VirtualDisplay display;
    private Thread encoderThread;
    private Thread senderThread;
    private volatile boolean running;
    private int width;
    private int height;
    private int dpi;
    private int displayId = -1;
    private long downTime;
    private InputManager inputManager;
    private Method injectMethod;
    private boolean injectBroken;
    private boolean reportedInject;

    VirtualSession(Context context) {
        this.context = context;
    }

    void setCallback(IFrameCallback callback) {
        this.callback = callback;
    }

    int displayId() {
        synchronized (lock) {
            return displayId;
        }
    }

    boolean prepare(int width, int height, int dpi) {
        close();
        synchronized (lock) {
            if (width < 160 || height < 160 || width > 1920 || height > 1920 || (width % 2) != 0 || (height % 2) != 0) {
                failLater("Tamanho de tela inválido");
                return false;
            }
            this.width = width;
            this.height = height;
            this.dpi = dpi;
            try {
                codec = createEncoder(width, height);
                surface = codec.createInputSurface();
                DisplayManager manager = context.getSystemService(DisplayManager.class);
                if (manager == null) throw new IllegalStateException("DisplayManager indisponível");
                display = createDisplay(manager, surface);
                displayId = display.getDisplay().getDisplayId();
                codec.start();
                running = true;
                queue.clear();
                encoderThread = new Thread(this::pump, "rvc-enc");
                senderThread = new Thread(this::sendLoop, "rvc-send");
                encoderThread.start();
                senderThread.start();
                return true;
            } catch (Exception error) {
                releaseLocked();
                failLater(messageOf(error));
                return false;
            }
        }
    }

    boolean launch(String component) {
        int id;
        synchronized (lock) {
            id = displayId;
        }
        if (id <= 0) {
            fail("A tela separada não está pronta.");
            return false;
        }
        if (component == null || !COMPONENT.matcher(component).matches()) {
            fail("Aplicativo inválido.");
            return false;
        }
        String output = exec(List.of(
                "/system/bin/am", "start",
                "--display", Integer.toString(id),
                "-n", component,
                "-f", "0x10000000"));
        if (output != null) {
            fail(output);
            return false;
        }
        return true;
    }

    void touch(int action, float x, float y) {
        if (action != MotionEvent.ACTION_DOWN && action != MotionEvent.ACTION_MOVE && action != MotionEvent.ACTION_UP) {
            return;
        }
        int id;
        int frameWidth;
        int frameHeight;
        synchronized (lock) {
            id = displayId;
            frameWidth = width;
            frameHeight = height;
        }
        if (id <= 0 || frameWidth <= 1 || frameHeight <= 1) return;
        long now = SystemClock.uptimeMillis();
        if (action == MotionEvent.ACTION_DOWN) {
            downTime = now;
        }
        if (downTime == 0) return;
        float px = Math.max(0, Math.min(frameWidth - 1, x * frameWidth));
        float py = Math.max(0, Math.min(frameHeight - 1, y * frameHeight));
        MotionEvent event = MotionEvent.obtain(downTime, now, action, px, py, 0);
        event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        if (!assignDisplay(event, id)) {
            event.recycle();
            reportInjectOnce();
            return;
        }
        inject(event);
        event.recycle();
        if (action == MotionEvent.ACTION_UP) downTime = 0;
    }

    void key(int keyCode) {
        if (!KeyPolicy.allowed(keyCode)) return;
        int id;
        synchronized (lock) {
            id = displayId;
        }
        if (id <= 0) return;
        long now = SystemClock.uptimeMillis();
        KeyEvent down = keyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, id);
        KeyEvent up = keyEvent(now, now + 10, KeyEvent.ACTION_UP, keyCode, id);
        if (down == null || up == null) {
            reportInjectOnce();
            return;
        }
        inject(down);
        inject(up);
    }

    void text(String value) {
        if (value == null || value.isEmpty()) return;
        if (value.length() > 500) value = value.substring(0, 500);
        int id;
        synchronized (lock) {
            id = displayId;
        }
        if (id <= 0) {
            fail("Abra um app na tela remota antes de enviar texto.");
            return;
        }
        try {
            ClipboardManager clipboard = context.getSystemService(ClipboardManager.class);
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText("rvc", value));
                key(KeyEvent.KEYCODE_PASTE);
                return;
            }
        } catch (RuntimeException error) {
            Log.w(TAG, "clipboard", error);
        }
        if (!typeAscii(id, value)) {
            fail("Não consegui enviar esse texto. Toque no campo e use o teclado do computador.");
        }
    }

    void requestKeyFrame() {
        MediaCodec current;
        synchronized (lock) {
            current = codec;
        }
        if (current == null) return;
        try {
            Bundle params = new Bundle();
            params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            current.setParameters(params);
        } catch (RuntimeException error) {
            Log.w(TAG, "keyframe", error);
        }
    }

    void close() {
        Thread encoder;
        Thread sender;
        synchronized (lock) {
            running = false;
            encoder = encoderThread;
            sender = senderThread;
            encoderThread = null;
            senderThread = null;
        }
        join(encoder);
        join(sender);
        synchronized (lock) {
            releaseLocked();
            queue.clear();
            downTime = 0;
        }
    }

    private void pump() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            MediaCodec current;
            synchronized (lock) {
                current = codec;
            }
            if (current == null) return;
            int id;
            try {
                id = current.dequeueOutputBuffer(info, 10_000);
            } catch (IllegalStateException error) {
                return;
            }
            if (id == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || id == MediaCodec.INFO_TRY_AGAIN_LATER || id < 0) {
                continue;
            }
            try {
                if (info.size > 0) {
                    java.nio.ByteBuffer buffer = current.getOutputBuffer(id);
                    if (buffer != null) {
                        byte[] data = new byte[info.size];
                        buffer.position(info.offset);
                        buffer.limit(info.offset + info.size);
                        buffer.get(data);
                        offer(new Frame(data, info.flags));
                    }
                }
            } catch (RuntimeException error) {
                Log.w(TAG, "frame", error);
            } finally {
                try {
                    current.releaseOutputBuffer(id, false);
                } catch (RuntimeException ignored) {
                    return;
                }
            }
        }
    }

    private void offer(Frame frame) {
        if (queue.offer(frame)) return;
        boolean important = (frame.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                || (frame.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
        if (!important) return;
        queue.clear();
        queue.offer(frame);
    }

    private void sendLoop() {
        while (running || !queue.isEmpty()) {
            try {
                Frame frame = queue.poll(100, TimeUnit.MILLISECONDS);
                if (frame == null) continue;
                IFrameCallback current = callback;
                if (current == null) continue;
                current.onFrame(frame.data, frame.flags);
            } catch (InterruptedException error) {
                return;
            } catch (Exception error) {
                Log.w(TAG, "envio", error);
            }
        }
    }

    private VirtualDisplay createDisplay(DisplayManager manager, Surface target) {
        SecurityException denied = null;
        RuntimeException last = null;
        for (int flags : flagSets()) {
            try {
                VirtualDisplay created = manager.createVirtualDisplay(
                        "rvc", width, height, dpi, target, flags);
                if (created != null && created.getDisplay() != null && created.getDisplay().getDisplayId() > 0) {
                    Log.i(TAG, "tela virtual id=" + created.getDisplay().getDisplayId());
                    return created;
                }
                if (created != null) created.release();
            } catch (SecurityException error) {
                denied = error;
                Log.w(TAG, "permissão da tela: " + error.getMessage());
                if (isPermissionDenial(error.getMessage())) break;
            } catch (RuntimeException error) {
                last = error;
                Log.w(TAG, "tela", error);
            }
        }
        if (denied != null) throw new IllegalStateException(friendly(denied.getMessage()));
        String detail = last == null || last.getMessage() == null ? "sem retorno" : last.getMessage();
        throw new IllegalStateException(friendly(detail));
    }

    private static int[] flagSets() {
        return new int[] {
                FLAG_BASE | FLAG_SHOW_DECORATIONS | FLAG_TRUSTED | FLAG_OWN_DISPLAY_GROUP
                        | FLAG_ALWAYS_UNLOCKED | FLAG_OWN_FOCUS,
                FLAG_BASE | FLAG_SHOW_DECORATIONS | FLAG_TRUSTED | FLAG_OWN_DISPLAY_GROUP,
                FLAG_BASE | FLAG_TRUSTED | FLAG_OWN_DISPLAY_GROUP,
                FLAG_BASE | FLAG_TRUSTED
        };
    }

    private static boolean isPermissionDenial(String message) {
        String text = message == null ? "" : message;
        return text.contains("ADD_TRUSTED_DISPLAY")
                || text.contains("trusted virtual display")
                || text.contains("CAPTURE_VIDEO_OUTPUT")
                || text.contains("CAPTURE_SECURE");
    }

    private static String friendly(String reason) {
        if (isPermissionDenial(reason)) {
            return "Este Android não deixa abrir um app numa tela separada. Isso é comum no Android 15. "
                    + "O esperado é Android 11, 12, 13, 14 ou 16. O RVC não transmite a tela inteira no lugar.";
        }
        String text = reason == null ? "" : reason;
        if (text.length() > 180) text = text.substring(0, 180);
        return "Não criei a tela separada: " + text;
    }

    private MediaCodec createEncoder(int frameWidth, int frameHeight) throws IOException {
        Exception last = null;
        for (boolean extras : new boolean[] {true, false}) {
            MediaCodec created = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            try {
                created.configure(videoFormat(frameWidth, frameHeight, extras), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                return created;
            } catch (RuntimeException error) {
                created.release();
                last = error;
            }
        }
        String detail = last == null || last.getMessage() == null ? "sem encoder" : last.getMessage();
        throw new IOException(detail, last);
    }

    private static MediaFormat videoFormat(int frameWidth, int frameHeight, boolean extras) {
        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, frameWidth, frameHeight);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, 2_000_000);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
        if (extras) {
            format.setInteger(MediaFormat.KEY_PRIORITY, 0);
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
            format.setInteger("prepend-sps-pps-to-idr-frames", 1);
        }
        return format;
    }

    private void releaseLocked() {
        running = false;
        displayId = -1;
        if (display != null) {
            try {
                display.release();
            } catch (RuntimeException ignored) {
                // a tela já pode ter sido removida
            }
            display = null;
        }
        if (codec != null) {
            try {
                codec.stop();
            } catch (RuntimeException ignored) {
                // encoder já parado
            }
            try {
                codec.release();
            } catch (RuntimeException ignored) {
                // encoder já liberado
            }
            codec = null;
        }
        if (surface != null) {
            surface.release();
            surface = null;
        }
    }

    private boolean typeAscii(int id, String value) {
        StringBuilder encoded = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == ' ') encoded.append("%s");
            else if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '.' || c == ',' || c == '-' || c == '_' || c == '@') encoded.append(c);
            else return false;
        }
        return exec(List.of("/system/bin/input", "-d", Integer.toString(id), "text", encoded.toString())) == null;
    }

    private void inject(InputEvent event) {
        if (injectBroken || !ensureInject()) {
            reportInjectOnce();
            return;
        }
        try {
            injectMethod.invoke(inputManager, event, 0);
        } catch (InvocationTargetException error) {
            if (error.getCause() instanceof SecurityException) injectBroken = true;
            reportInjectOnce();
        } catch (RuntimeException | IllegalAccessException error) {
            reportInjectOnce();
        }
    }

    private boolean ensureInject() {
        if (injectMethod != null && inputManager != null) return true;
        try {
            Method getInstance = InputManager.class.getDeclaredMethod("getInstance");
            inputManager = (InputManager) getInstance.invoke(null);
        } catch (ReflectiveOperationException error) {
            inputManager = context.getSystemService(InputManager.class);
        }
        if (inputManager == null) return false;
        try {
            injectMethod = InputManager.class.getMethod("injectInputEvent", InputEvent.class, int.class);
            return true;
        } catch (NoSuchMethodException error) {
            return false;
        }
    }

    private void reportInjectOnce() {
        if (reportedInject) return;
        reportedInject = true;
        fail("O Android recusou o toque na tela separada.");
    }

    private static KeyEvent keyEvent(long down, long when, int action, int code, int id) {
        KeyEvent event = new KeyEvent(
                down, when, action, code, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
        if (!assignDisplay(event, id)) return null;
        return event;
    }

    private static Method displayMethod;

    private static boolean assignDisplay(InputEvent event, int id) {
        try {
            if (displayMethod == null) {
                try {
                    displayMethod = InputEvent.class.getMethod("setDisplayId", int.class);
                } catch (NoSuchMethodException missing) {
                    displayMethod = InputEvent.class.getDeclaredMethod("setDisplayId", int.class);
                    displayMethod.setAccessible(true);
                }
            }
            displayMethod.invoke(event, id);
            return true;
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "display do evento", error);
            return false;
        }
    }

    private String exec(List<String> command) {
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectErrorStream(true);
            builder.directory(new File("/"));
            Process started = builder.start();
            process = started;
            ByteArrayOutputStream captured = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> drain(started.getInputStream(), captured), "rvc-cmd");
            reader.start();
            boolean finished = process.waitFor(12, TimeUnit.SECONDS);
            reader.join(1000);
            String output = new String(captured.toByteArray(), StandardCharsets.UTF_8).trim();
            if (!finished) {
                process.destroyForcibly();
                return shorten(output.isEmpty() ? "O Android demorou para abrir o app." : output);
            }
            if (process.exitValue() != 0 || output.contains("Exception") || output.contains("Error")
                    || output.contains("Permission Denial")) {
                return shorten(output.isEmpty() ? "Não foi possível abrir o app." : output);
            }
            return null;
        } catch (Exception error) {
            return shorten(error.getMessage() == null ? "Falha ao abrir o app." : error.getMessage());
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
        }
    }

    private static void drain(InputStream input, ByteArrayOutputStream captured) {
        byte[] buffer = new byte[1024];
        try {
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (captured.size() < 4096) {
                    captured.write(buffer, 0, Math.min(read, 4096 - captured.size()));
                }
            }
        } catch (IOException ignored) {
            // o processo encerrou a saída
        }
    }

    private static String shorten(String value) {
        String text = value == null ? "" : value.replace('\n', ' ').trim();
        if (text.length() > 240) return text.substring(0, 240);
        return text;
    }

    private static String messageOf(Exception error) {
        if (error instanceof IllegalStateException && error.getMessage() != null) return error.getMessage();
        String text = error.getMessage() == null ? "Falha ao preparar o vídeo." : error.getMessage();
        return friendly(text);
    }

    private void failLater(String message) {
        IFrameCallback current = callback;
        if (current == null) return;
        new Thread(() -> fail(message), "rvc-fail").start();
    }

    private void fail(String message) {
        Log.e(TAG, message);
        IFrameCallback current = callback;
        if (current == null) return;
        try {
            current.onError(message);
        } catch (Exception error) {
            Log.w(TAG, "callback", error);
        }
    }

    private static void join(Thread thread) {
        if (thread == null) return;
        try {
            thread.join(800);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class Frame {
        final byte[] data;
        final int flags;

        Frame(byte[] data, int flags) {
            this.data = data;
            this.flags = flags;
        }
    }
}
