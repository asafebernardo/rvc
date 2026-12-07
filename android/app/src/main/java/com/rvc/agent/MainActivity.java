package com.rvc.agent;

import android.Manifest;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.AppCompatEditText;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.button.MaterialButton;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

import rikka.shizuku.Shizuku;

public class MainActivity extends AppCompatActivity implements SessionService.Listener, AppAdapter.ChangeListener {
    private static final String SHIZUKU = "moe.shizuku.privileged.api";
    private static final int SHIZUKU_REQUEST = 1;
    private static final Pattern HOST = Pattern.compile("^[A-Za-z0-9.-]{1,253}$");

    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private final Shizuku.OnRequestPermissionResultListener permissionListener =
            (requestCode, grantResult) -> {
                if (requestCode == SHIZUKU_REQUEST) runOnUiThread(this::refreshShizuku);
            };
    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((SessionService.LocalBinder) binder).getService();
            service.setListener(MainActivity.this);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            service = null;
        }
    };

    private final ActivityResultLauncher<String> notifications =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                if (granted) startSession();
                else showNeedNotification();
            });

    private AppAdapter adapter;
    private TextView shizukuStatus;
    private TextView statusView;
    private TextView pinCaption;
    private TextView pinView;
    private AppCompatEditText addressView;
    private MaterialButton shizukuButton;
    private MaterialButton sessionButton;
    private SessionService service;
    private boolean bound;
    private boolean sessionRunning;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        shizukuStatus = findViewById(R.id.shizukuStatus);
        statusView = findViewById(R.id.status);
        pinCaption = findViewById(R.id.pinCaption);
        pinView = findViewById(R.id.pin);
        addressView = findViewById(R.id.address);
        shizukuButton = findViewById(R.id.shizukuButton);
        sessionButton = findViewById(R.id.sessionButton);
        AppCompatEditText filterView = findViewById(R.id.filter);
        RecyclerView list = findViewById(R.id.apps);
        adapter = new AppAdapter(this);
        list.setLayoutManager(new LinearLayoutManager(this));
        list.setAdapter(adapter);

        addressView.setText(prefs().getString("server", ""));
        addressView.addTextChangedListener(new SimpleWatcher(this::refreshButtons));
        filterView.addTextChangedListener(new SimpleWatcher(() -> adapter.filter(textOf(filterView))));
        shizukuButton.setOnClickListener(v -> onShizukuButton());
        sessionButton.setOnClickListener(v -> {
            if (sessionRunning) stopSession();
            else startSession();
        });
        findViewById(R.id.helpButton).setOnClickListener(v -> showHelp(false));
        findViewById(R.id.batteryButton).setOnClickListener(v -> openBatterySettings());

        Shizuku.addRequestPermissionResultListener(permissionListener);
        statusView.setText(R.string.loading_apps);
        loader.execute(() -> {
            var apps = AppCatalog.load(getApplicationContext());
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                adapter.setApps(apps);
                if (!sessionRunning && statusView.getText().toString().equals(getString(R.string.loading_apps))) {
                    statusView.setText(R.string.pick_apps);
                }
            });
        });
        if (!prefs().getBoolean("seenHelp", false)) showHelp(true);
        refreshShizuku();
    }

    @Override
    protected void onStart() {
        super.onStart();
        refreshShizuku();
        tryBind();
    }

    @Override
    protected void onStop() {
        if (bound) {
            if (service != null) service.setListener(null);
            unbindService(connection);
            bound = false;
            service = null;
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        Shizuku.removeRequestPermissionResultListener(permissionListener);
        loader.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onAllowedChanged() {
        if (service != null) service.refreshApps();
    }

    @Override
    public void onRunning(boolean active, String pin) {
        sessionRunning = active;
        pinCaption.setVisibility(active ? View.VISIBLE : View.GONE);
        pinView.setVisibility(active ? View.VISIBLE : View.GONE);
        pinView.setText(pin == null ? "" : pin);
        addressView.setEnabled(!active);
        refreshButtons();
    }

    @Override
    public void onStatus(String message) {
        statusView.setText(message);
    }

    private void showNeedNotification() {
        if (statusView != null) statusView.setText(R.string.need_notification);
    }

    private void startSession() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS);
            return;
        }
        if (!shizukuReady()) {
            statusView.setText(R.string.shizuku_needed);
            refreshShizuku();
            return;
        }
        String url;
        try {
            url = websocketUrl(textOf(addressView));
        } catch (IllegalArgumentException error) {
            statusView.setText(error.getMessage());
            return;
        }
        prefs().edit().putString("server", textOf(addressView).trim()).apply();
        Intent intent = new Intent(this, SessionService.class);
        intent.setAction(SessionService.ACTION_START);
        intent.putExtra(SessionService.EXTRA_URL, url);
        startForegroundService(intent);
        sessionButton.setEnabled(false);
        addressView.postDelayed(() -> {
            tryBind();
            if (!sessionRunning) refreshButtons();
        }, 400);
    }

    private void stopSession() {
        Intent intent = new Intent(this, SessionService.class);
        intent.setAction(SessionService.ACTION_STOP);
        startService(intent);
    }

    private void tryBind() {
        if (bound) return;
        bound = bindService(new Intent(this, SessionService.class), connection, 0);
    }

    private void onShizukuButton() {
        if (!shizukuInstalled()) {
            openShizukuInstall();
            return;
        }
        if (!shizukuRunning()) {
            Intent launch = getPackageManager().getLaunchIntentForPackage(SHIZUKU);
            if (launch != null) startActivity(launch);
            return;
        }
        try {
            Shizuku.requestPermission(SHIZUKU_REQUEST);
        } catch (Exception error) {
            statusView.setText(R.string.shizuku_needed);
        }
    }

    private void refreshShizuku() {
        if (!shizukuInstalled()) {
            shizukuStatus.setText(R.string.shizuku_missing);
            shizukuButton.setText(R.string.install_shizuku);
        } else if (!shizukuRunning()) {
            shizukuStatus.setText(R.string.shizuku_stopped);
            shizukuButton.setText(R.string.open_shizuku);
        } else if (!shizukuPermitted()) {
            shizukuStatus.setText(R.string.shizuku_unauthorized);
            shizukuButton.setText(R.string.allow_shizuku);
        } else {
            shizukuStatus.setText(R.string.shizuku_ready);
            shizukuButton.setText(R.string.shizuku_ready);
        }
        refreshButtons();
    }

    private void refreshButtons() {
        if (sessionRunning) {
            sessionButton.setText(R.string.stop_session);
            sessionButton.setEnabled(true);
            return;
        }
        sessionButton.setText(R.string.start_session);
        sessionButton.setEnabled(shizukuReady() && !textOf(addressView).trim().isEmpty());
    }

    private boolean shizukuReady() {
        return shizukuInstalled() && shizukuRunning() && shizukuPermitted();
    }

    private boolean shizukuInstalled() {
        try {
            getPackageManager().getPackageInfo(SHIZUKU, 0);
            return true;
        } catch (PackageManager.NameNotFoundException error) {
            return false;
        }
    }

    private boolean shizukuRunning() {
        try {
            return Shizuku.pingBinder();
        } catch (Exception error) {
            return false;
        }
    }

    private boolean shizukuPermitted() {
        try {
            return !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Exception error) {
            return false;
        }
    }

    private void openShizukuInstall() {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + SHIZUKU)));
        } catch (ActivityNotFoundException error) {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/")));
        }
    }

    private void openBatterySettings() {
        try {
            Intent intent = new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Exception error) {
            try {
                startActivity(new Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored) {
                statusView.setText(R.string.battery_unavailable);
            }
        }
    }

    private void showHelp(boolean firstRun) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.help_title)
                .setMessage(R.string.help)
                .setPositiveButton(R.string.got_it, (dialog, which) ->
                        prefs().edit().putBoolean("seenHelp", true).apply())
                .setCancelable(!firstRun)
                .show();
    }

    private static String websocketUrl(String raw) {
        String value = raw.trim();
        if (value.startsWith("ws://")) value = value.substring(5);
        else if (value.startsWith("http://")) value = value.substring(7);
        int slash = value.indexOf('/');
        if (slash >= 0) value = value.substring(0, slash);
        int colon = value.lastIndexOf(':');
        String host;
        int port;
        if (colon < 0) {
            host = value;
            port = 8787;
        } else {
            host = value.substring(0, colon);
            try {
                port = Integer.parseInt(value.substring(colon + 1));
            } catch (NumberFormatException error) {
                throw new IllegalArgumentException("Porta inválida.");
            }
        }
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Porta inválida.");
        if (!HOST.matcher(host).matches()) throw new IllegalArgumentException("Endereço inválido.");
        return "ws://" + host + ":" + port + "/agent";
    }

    private static String textOf(AppCompatEditText field) {
        return field.getText() == null ? "" : field.getText().toString();
    }

    private SharedPreferences prefs() {
        return getSharedPreferences("rvc", MODE_PRIVATE);
    }

    private static final class SimpleWatcher implements TextWatcher {
        private final Runnable after;

        SimpleWatcher(Runnable after) {
            this.after = after;
        }

        @Override
        public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

        @Override
        public void onTextChanged(CharSequence s, int start, int before, int count) {}

        @Override
        public void afterTextChanged(Editable s) {
            after.run();
        }
    }
}
