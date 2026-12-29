package ru.miacomsoft.stepdor_android;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Android-версия Main.java: тот же экран, те же статусы и тот же протокол
 * обмена с прошивкой ArduinoStepControl (Bluetooth Classic SPP).
 */
public class MainActivity extends AppCompatActivity implements WindSensorManager.Listener {

    private static final double DEBUG_FORWARD_MPS = 3.0;
    private static final double DEBUG_STRAFE_MPS = 2.0;

    private World3DView world3d;
    private TextView lblRpm;
    private TextView lblKmh;
    private TextView lblDist;
    private TextView lblStatus;
    private TextView distanceBanner;
    private EditText inBlades;
    private EditText inDiam;
    private EditText inDeb;
    private EditText inPin;

    private WindSensorManager manager;
    private BluetoothAdapter bluetoothAdapter;
    private final Set<Integer> pressedDebugKeys = new HashSet<>();

    private final Handler distanceHandler = new Handler(Looper.getMainLooper());
    private double telemetryDistanceMeters = 0.0;
    private double lastTotalDistanceMeters = -1.0;
    private long nextKilometer = 1L;
    private boolean distanceBaselineReady = false;
    private boolean resyncDistanceBaseline = false;

    private final Runnable distanceTicker = new Runnable() {
        @Override
        public void run() {
            updateDistanceUi();
            distanceHandler.postDelayed(this, 100L);
        }
    };

    private final Runnable hideDistanceBannerRunnable = new Runnable() {
        @Override
        public void run() {
            if (distanceBanner == null) {
                return;
            }
            distanceBanner.animate().cancel();
            distanceBanner.animate()
                    .alpha(0f)
                    .setDuration(300L)
                    .withEndAction(() -> {
                        if (distanceBanner != null) {
                            distanceBanner.setVisibility(View.GONE);
                        }
                    })
                    .start();
        }
    };

    private final ActivityResultLauncher<String[]> permissionLauncher =
            registerForActivityResult(
                    new ActivityResultContracts.RequestMultiplePermissions(),
                    result -> {
                        if (hasRequiredPermissions()) {
                            onConnectClicked();
                        } else if (manager != null) {
                            manager.emitStatus(
                                    "Ошибка подключения: нет разрешения на Bluetooth "
                                            + "и поиск устройств",
                                    true);
                        }
                    });

    private final ActivityResultLauncher<Intent> bluetoothEnableLauncher =
            registerForActivityResult(
                    new ActivityResultContracts.StartActivityForResult(),
                    result -> {
                        if (result.getResultCode() == Activity.RESULT_OK) {
                            onConnectClicked();
                        } else if (manager != null) {
                            manager.emitStatus(
                                    "Ошибка подключения: Bluetooth выключен", true);
                        }
                    });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.enableEdgeToEdge(getWindow());
        applyCutoutMode();
        setContentView(R.layout.activity_main);
        applyWindowInsets();
        bindViews();

        // Не даём первому EditText сразу забрать фокус и открыть клавиатуру.
        findViewById(R.id.root).setFocusableInTouchMode(true);
        findViewById(R.id.root).requestFocus();

        BluetoothManager bluetoothManager =
                (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
        bluetoothAdapter = bluetoothManager != null ? bluetoothManager.getAdapter() : null;

        manager = new WindSensorManager(getApplicationContext(), this);

        Button btnConnect = findViewById(R.id.btnConnect);
        btnConnect.setOnClickListener(v -> onConnectClicked());
        btnConnect.setOnLongClickListener(v -> {
            if (manager.isSimulating()) {
                manager.disconnect();
            } else if (manager.isConnected() || manager.isBusy()) {
                manager.emitStatus(
                        manager.isBusy()
                                ? "Подключение уже выполняется..."
                                : "Сначала отключитесь от ESP32",
                        true);
            } else {
                manager.startSimulation();
            }
            return true;
        });
        findViewById(R.id.btnSave).setOnClickListener(v -> sendConfig(false));
        findViewById(R.id.btnReset).setOnClickListener(v -> sendConfig(true));

        WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        controller.setAppearanceLightStatusBars(false);
        controller.setAppearanceLightNavigationBars(false);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (world3d != null) {
            world3d.startAnimationLoop();
        }
        distanceHandler.removeCallbacks(distanceTicker);
        distanceHandler.post(distanceTicker);
    }

    @Override
    protected void onPause() {
        pressedDebugKeys.clear();
        if (world3d != null) {
            world3d.clearDebugInput();
        }
        if (world3d != null) {
            world3d.stopAnimationLoop();
        }
        distanceHandler.removeCallbacks(distanceTicker);
        distanceHandler.removeCallbacks(hideDistanceBannerRunnable);
        if (distanceBanner != null) {
            distanceBanner.animate().cancel();
            distanceBanner.setVisibility(View.GONE);
        }
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus) {
            pressedDebugKeys.clear();
            if (world3d != null) {
                world3d.clearDebugInput();
            }
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if (isDebugKey(code) && !(getCurrentFocus() instanceof EditText)) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                pressedDebugKeys.add(code);
                applyDebugKeys();
                return true;
            }
            if (event.getAction() == KeyEvent.ACTION_UP) {
                pressedDebugKeys.remove(code);
                applyDebugKeys();
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    protected void onDestroy() {
        if (manager != null) {
            manager.shutdown();
        }
        if (world3d != null) {
            world3d.stopAnimationLoop();
        }
        distanceHandler.removeCallbacks(distanceTicker);
        distanceHandler.removeCallbacks(hideDistanceBannerRunnable);
        super.onDestroy();
    }

    // ==================== Разметка ====================

    private void bindViews() {
        world3d = findViewById(R.id.world3d);
        lblRpm = findViewById(R.id.lblRpm);
        lblKmh = findViewById(R.id.lblKmh);
        lblDist = findViewById(R.id.lblDist);
        lblStatus = findViewById(R.id.lblStatus);
        distanceBanner = findViewById(R.id.distanceBanner);
        inBlades = findViewById(R.id.inBlades);
        inDiam = findViewById(R.id.inDiam);
        inDeb = findViewById(R.id.inDeb);
        inPin = findViewById(R.id.inPin);
    }

    private void applyCutoutMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WindowManager.LayoutParams params = getWindow().getAttributes();
            params.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(params);
        }
    }

    private void applyWindowInsets() {
        final android.view.View overlay = findViewById(R.id.overlay);
        ViewCompat.setOnApplyWindowInsetsListener(
                findViewById(R.id.root),
                (view, insets) -> {
                    Insets bars = insets.getInsets(
                            WindowInsetsCompat.Type.systemBars()
                                    | WindowInsetsCompat.Type.displayCutout());
                    Insets ime = insets.getInsets(WindowInsetsCompat.Type.ime());
                    overlay.setPadding(
                            bars.left,
                            bars.top,
                            bars.right,
                            Math.max(bars.bottom, ime.bottom));
                    return insets;
                });
    }

    // ==================== Подключение ====================

    private void onConnectClicked() {
        if (manager == null) {
            return;
        }
        if (manager.isConnected()) {
            manager.disconnect();
            return;
        }
        if (manager.isBusy()) {
            manager.emitStatus("Подключение уже выполняется...", false);
            return;
        }
        if (!hasRequiredPermissions()) {
            permissionLauncher.launch(requiredPermissions());
            return;
        }
        if (bluetoothAdapter == null) {
            manager.emitStatus("Ошибка подключения: Bluetooth не поддерживается", true);
            return;
        }

        boolean enabled;
        try {
            enabled = bluetoothAdapter.isEnabled();
        } catch (SecurityException e) {
            manager.emitStatus("Ошибка подключения: нет доступа к Bluetooth", true);
            return;
        }
        if (!enabled) {
            try {
                bluetoothEnableLauncher.launch(
                        new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE));
            } catch (RuntimeException e) {
                manager.emitStatus(
                        "Ошибка подключения: " + errorMessage(e), true);
            }
            return;
        }
        manager.connectOrToggle();
    }

    private String[] requiredPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return new String[]{
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_SCAN
            };
        }
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    private boolean hasRequiredPermissions() {
        for (String permission : requiredPermissions()) {
            if (ContextCompat.checkSelfPermission(this, permission)
                    != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return true;
    }

    // ==================== Настройки ====================

    private void sendConfig(boolean resetDistance) {
        if (manager == null) {
            return;
        }
        try {
            int blades = Integer.parseInt(inBlades.getText().toString().trim());
            float diameter = Float.parseFloat(
                    inDiam.getText().toString().trim().replace(',', '.'));
            int debounce = Integer.parseInt(inDeb.getText().toString().trim());
            int pin = Integer.parseInt(inPin.getText().toString().trim());

            SensorConfig config = new SensorConfig(
                    blades, diameter, debounce, pin, resetDistance);
            if (resetDistance && manager.isConnected()) {
                if (world3d != null) {
                    world3d.resetDebugDistance();
                }
                resyncDistanceBaseline = true;
            }
            manager.writeConfig(config);
        } catch (NumberFormatException e) {
            manager.emitStatus(
                    "Ошибка ввода параметров: " + e.getMessage(), true);
        }
    }

    // ==================== Колбэки менеджера ====================

    @Override
    public void onTelemetry(TelemetryData data) {
        lblRpm.setText(String.format(Locale.US, "%.1f", data.rpm));
        lblKmh.setText(String.format(Locale.US, "%.2f", data.speedKmh));
        world3d.setTargetSpeed(data.speedMs);
        if (Math.abs(data.distanceM - telemetryDistanceMeters) > 50.0) {
            resyncDistanceBaseline = true;
        }
        telemetryDistanceMeters = Math.max(0.0, data.distanceM);
    }

    @Override
    public void onConfigLoaded(SensorConfig config) {
        inBlades.setText(String.valueOf(config.bladesCount));
        inDiam.setText(String.format(Locale.US, "%.1f", config.diameterCm));
        inDeb.setText(String.valueOf(config.debounceUs));
        inPin.setText(String.valueOf(config.sensorPin));
    }

    @Override
    public void onStatus(String text, boolean error) {
        lblStatus.setText(text);
        lblStatus.setTextColor(ContextCompat.getColor(
                this, error ? R.color.error_red : R.color.status_yellow));
    }

    @Override
    public void onDeviceSelectionRequired(List<BluetoothDevice> devices) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        final List<BluetoothDevice> selectable = new ArrayList<>(devices);
        final CharSequence[] items = new CharSequence[selectable.size() + 1];
        for (int i = 0; i < selectable.size(); i++) {
            items[i] = deviceLabel(selectable.get(i));
        }
        items[selectable.size()] = getString(R.string.simulation_option);

        new AlertDialog.Builder(this)
                .setTitle(R.string.select_device_title)
                .setItems(items, (dialog, which) -> {
                    if (manager == null) {
                        return;
                    }
                    if (which == selectable.size()) {
                        manager.startSimulation();
                    } else {
                        manager.connectToDevice(selectable.get(which));
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private String deviceLabel(BluetoothDevice device) {
        String name = null;
        String address = null;
        try {
            name = device.getName();
        } catch (SecurityException ignored) {
        }
        try {
            address = device.getAddress();
        } catch (SecurityException ignored) {
        }
        if (name == null || name.isEmpty()) {
            name = getString(R.string.unknown_device);
        }
        return address == null ? name : name + " (" + address + ")";
    }

    private static String errorMessage(Exception error) {
        String text = error.getMessage();
        return text == null || text.isEmpty() ? error.getClass().getSimpleName() : text;
    }

    // ==================== Дистанция и баннер километров ====================

    private void updateDistanceUi() {
        if (world3d == null || lblDist == null) {
            return;
        }
        double total = telemetryDistanceMeters + world3d.getDebugDistanceMeters();
        if (!Double.isFinite(total) || total < 0.0) {
            total = 0.0;
        }
        lblDist.setText(String.format(Locale.US, "%.3f", total));

        if (!distanceBaselineReady || resyncDistanceBaseline) {
            resyncDistanceBaseline = false;
            distanceBaselineReady = true;
            nextKilometer = (long) Math.floor(total / 1000.0) + 1L;
        } else if (total + 0.5 < lastTotalDistanceMeters) {
            nextKilometer = (long) Math.floor(total / 1000.0) + 1L;
        } else if (total >= nextKilometer * 1000.0) {
            long crossed = (long) Math.floor(total / 1000.0);
            if (crossed >= 1L) {
                showDistanceBanner(crossed);
            }
            nextKilometer = crossed + 1L;
        }
        lastTotalDistanceMeters = total;
    }

    private void showDistanceBanner(long kilometer) {
        if (distanceBanner == null) {
            return;
        }
        distanceBanner.setText(getString(R.string.distance_banner, kilometer));
        distanceBanner.animate().cancel();
        distanceBanner.setVisibility(View.VISIBLE);
        distanceBanner.setAlpha(0f);
        distanceBanner.animate().alpha(1f).setDuration(180L).start();
        distanceHandler.removeCallbacks(hideDistanceBannerRunnable);
        distanceHandler.postDelayed(hideDistanceBannerRunnable, 3500L);
    }

    // ==================== Отладочное движение ====================

    private boolean isDebugKey(int code) {
        return code == KeyEvent.KEYCODE_DPAD_UP
                || code == KeyEvent.KEYCODE_W
                || code == KeyEvent.KEYCODE_DPAD_DOWN
                || code == KeyEvent.KEYCODE_S
                || code == KeyEvent.KEYCODE_DPAD_LEFT
                || code == KeyEvent.KEYCODE_A
                || code == KeyEvent.KEYCODE_DPAD_RIGHT
                || code == KeyEvent.KEYCODE_D;
    }

    private void applyDebugKeys() {
        if (world3d == null) {
            return;
        }
        boolean forward = pressedDebugKeys.contains(KeyEvent.KEYCODE_DPAD_UP)
                || pressedDebugKeys.contains(KeyEvent.KEYCODE_W);
        boolean backward = pressedDebugKeys.contains(KeyEvent.KEYCODE_DPAD_DOWN)
                || pressedDebugKeys.contains(KeyEvent.KEYCODE_S);
        boolean left = pressedDebugKeys.contains(KeyEvent.KEYCODE_DPAD_LEFT)
                || pressedDebugKeys.contains(KeyEvent.KEYCODE_A);
        boolean right = pressedDebugKeys.contains(KeyEvent.KEYCODE_DPAD_RIGHT)
                || pressedDebugKeys.contains(KeyEvent.KEYCODE_D);

        double forwardSpeed = (forward ? DEBUG_FORWARD_MPS : 0.0)
                - (backward ? DEBUG_FORWARD_MPS : 0.0);
        double strafeSpeed = (right ? DEBUG_STRAFE_MPS : 0.0)
                - (left ? DEBUG_STRAFE_MPS : 0.0);
        world3d.setDebugInput(forwardSpeed, strafeSpeed);
    }
}
