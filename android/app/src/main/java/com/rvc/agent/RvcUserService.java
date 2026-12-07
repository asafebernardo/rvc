package com.rvc.agent;

import android.content.Context;
import android.os.Process;
import android.util.Log;

import androidx.annotation.Keep;

import java.lang.reflect.Method;

public class RvcUserService extends IRvcShell.Stub {
    private final VirtualSession session;

    public RvcUserService() {
        this(null);
    }

    @Keep
    public RvcUserService(Context context) {
        if (context == null) context = systemContext();
        session = new VirtualSession(context);
        Log.i("RVC", "serviço uid=" + Process.myUid());
    }

    @Override
    public void destroy() {
        try {
            session.close();
        } catch (Exception ignored) {
            // encerra mesmo se a tela já caiu
        }
        System.exit(0);
    }

    @Override
    public void exit() {
        destroy();
    }

    @Override
    public boolean prepare(int width, int height, int dpi) {
        return session.prepare(width, height, dpi);
    }

    @Override
    public boolean launch(String component) {
        return session.launch(component);
    }

    @Override
    public void touch(int action, float x, float y) {
        session.touch(action, x, y);
    }

    @Override
    public void key(int keyCode) {
        session.key(keyCode);
    }

    @Override
    public void text(String value) {
        session.text(value);
    }

    @Override
    public void requestKeyFrame() {
        session.requestKeyFrame();
    }

    @Override
    public void closeDisplay() {
        session.close();
    }

    @Override
    public void setCallback(IFrameCallback callback) {
        session.setCallback(callback);
    }

    @Override
    public int displayId() {
        return session.displayId();
    }

    @Override
    public int uid() {
        return Process.myUid();
    }

    private static Context systemContext() {
        try {
            Class<?> threadClass = Class.forName("android.app.ActivityThread");
            Object thread = threadClass.getMethod("currentActivityThread").invoke(null);
            if (thread == null) thread = threadClass.getMethod("systemMain").invoke(null);
            Method getter = threadClass.getMethod("getSystemContext");
            Context context = (Context) getter.invoke(thread);
            if (context == null) throw new IllegalStateException("contexto nulo");
            return context;
        } catch (RuntimeException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalStateException("Sem contexto de sistema", error);
        }
    }
}
