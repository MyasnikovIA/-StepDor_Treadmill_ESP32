package ru.miacomsoft.stepdor_android;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.core.content.ContextCompat;
import androidx.core.content.IntentCompat;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Android-аналог BleManager + SerialPortTransport из Java-версии.
 *
 * ESP32 по скетчу ArduinoStepControl поднимает Bluetooth Classic SPP
 * ("Wind_Sensor_ESP32_V2") и общается строками:
 *   телеметрия: RPM=..;SPD=..;KMH=..;DIST=..;PULSES=..
 *   настройки:  B=..;D=..;U=..;P=..
 *   чтение:     GETCFG
 *
 * Также сохранён режим симуляции (как -Dble.simulate=true в Java-версии).
 */
@SuppressLint("MissingPermission")
public class WindSensorManager {

    public static final String DEVICE_PREFIX = "Wind_Sensor";
    public static final UUID SPP_UUID =
            UUID.fromString("00001101-0000-1000-8000-00805f9b34fb");

    private static final String TAG = "WindSensor";
    private static final long CONFIG_TIMEOUT_MS = 3000L;
    private static final long DISCOVERY_TIMEOUT_MS = 15000L;
    // Системный диалог сопряжения на Android TV/телефоне может висеть долго,
    // пока пользователь не выберет «Сопрячь». Не обрываем его слишком рано.
    private static final long BOND_TIMEOUT_MS = 120000L;

    private static final int STATE_IDLE = 0;
    private static final int STATE_DISCOVERING = 1;
    private static final int STATE_CONNECTING = 2;
    private static final int STATE_CONNECTED = 3;
    private static final int STATE_SIMULATING = 4;

    public interface Listener {
        void onTelemetry(TelemetryData data);

        void onConfigLoaded(SensorConfig config);

        void onStatus(String text, boolean error);

        /**
         * Поиск не нашёл Wind_Sensor*. Приложение показывает ручной выбор
         * устройства (плюс пункт симуляции).
         */
        void onDeviceSelectionRequired(List<BluetoothDevice> devices);
    }

    private final Context appContext;
    private final Listener listener;
    private final BluetoothAdapter adapter;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicInteger state = new AtomicInteger(STATE_IDLE);

    // ===== Bluetooth-соединение =====
    private final Object socketLock = new Object();
    private final Object outputLock = new Object();
    private volatile BluetoothSocket socket;
    private volatile InputStream input;
    private volatile OutputStream output;

    // ===== Ожидание ответа на GETCFG / команду записи =====
    private final Object requestLock = new Object();
    private volatile CountDownLatch configLatch;
    private volatile String configResponse;

    // ===== Поиск устройств =====
    private final Object candidatesLock = new Object();
    private final Map<String, BluetoothDevice> candidates = new LinkedHashMap<>();
    private boolean discoveryReceiverRegistered;
    private boolean bondReceiverRegistered;
    private BluetoothDevice pendingBondDevice;
    private volatile boolean shuttingDown;

    // ===== Симуляция =====
    private final Object simLock = new Object();
    private int simBlades = 4;
    private volatile float simDiameterCm = 5.0f;
    private volatile int simDebounceUs = 2000;
    private volatile int simPin = 4;
    private double simPhase;
    private double simTotalPulses;
    private volatile ScheduledExecutorService simExecutor;

    private final Runnable discoveryTimeoutRunnable = new Runnable() {
        @Override
        public void run() {
            if (state.get() == STATE_DISCOVERING) {
                finishDiscovery(
                        true,
                        "Устройство " + DEVICE_PREFIX
                                + " не найдено. Выберите устройство вручную.",
                        true);
            }
        }
    };

    private final Runnable bondTimeoutRunnable = new Runnable() {
        @Override
        public void run() {
            if (state.get() == STATE_CONNECTING && pendingBondDevice != null) {
                failConnection("Таймаут сопряжения с "
                        + safeName(pendingBondDevice));
            }
        }
    };

    private final BroadcastReceiver discoveryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            handleDiscoveryBroadcast(intent);
        }
    };

    private final BroadcastReceiver bondReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            handleBondBroadcast(intent);
        }
    };

    public WindSensorManager(Context context, Listener listener) {
        this.appContext = context.getApplicationContext();
        this.listener = listener;
        BluetoothManager bluetoothManager =
                (BluetoothManager) this.appContext.getSystemService(Context.BLUETOOTH_SERVICE);
        this.adapter = bluetoothManager != null ? bluetoothManager.getAdapter() : null;
        emitStatus("Готово. Нажмите «ПОДКЛЮЧИТЬ BLE»", false);
    }

    // ================== Публичные методы ==================

    public boolean isConnected() {
        int current = state.get();
        return current == STATE_CONNECTED || current == STATE_SIMULATING;
    }

    public boolean isBusy() {
        int current = state.get();
        return current == STATE_DISCOVERING || current == STATE_CONNECTING;
    }

    public boolean isSimulating() {
        return state.get() == STATE_SIMULATING;
    }

    /**
     * Если подключены — отключает, иначе запускает поиск и подключение.
     * Разрешения на Bluetooth должны быть запрошены Activity до вызова.
     */
    public void connectOrToggle() {
        int current = state.get();
        if (current == STATE_CONNECTED || current == STATE_SIMULATING) {
            disconnect();
            return;
        }
        if (current != STATE_IDLE) {
            emitStatus("Подключение уже выполняется...", false);
            return;
        }
        if (adapter == null) {
            emitStatus("Ошибка подключения: Bluetooth не поддерживается", true);
            return;
        }
        try {
            if (!adapter.isEnabled()) {
                emitStatus("Ошибка подключения: Bluetooth выключен", true);
                return;
            }
        } catch (SecurityException e) {
            emitStatus("Ошибка подключения: нет доступа к Bluetooth", true);
            return;
        }

        emitStatus("Поиск устройства " + DEVICE_PREFIX + "*...", false);

        BluetoothDevice paired = findBondedWindSensor();
        if (paired != null) {
            if (state.compareAndSet(STATE_IDLE, STATE_CONNECTING)) {
                startPairOrConnect(paired);
            }
            return;
        }

        if (!state.compareAndSet(STATE_IDLE, STATE_DISCOVERING)) {
            return;
        }
        startDiscovery();
    }

    /** Подключение к устройству, выбранному пользователем вручную. */
    public void connectToDevice(BluetoothDevice device) {
        if (device == null) {
            return;
        }
        if (state.get() != STATE_IDLE) {
            emitStatus("Подключение уже выполняется...", false);
            return;
        }
        if (adapter == null) {
            emitStatus("Ошибка подключения: Bluetooth не поддерживается", true);
            return;
        }
        try {
            if (!adapter.isEnabled()) {
                emitStatus("Ошибка подключения: Bluetooth выключен", true);
                return;
            }
        } catch (SecurityException e) {
            emitStatus("Ошибка подключения: нет доступа к Bluetooth", true);
            return;
        }
        if (!state.compareAndSet(STATE_IDLE, STATE_CONNECTING)) {
            return;
        }
        startPairOrConnect(device);
    }

    /** Включить симуляцию без ESP32 (аналог -Dble.simulate=true). */
    public void startSimulation() {
        if (!state.compareAndSet(STATE_IDLE, STATE_SIMULATING)) {
            if (state.get() != STATE_CONNECTED && state.get() != STATE_SIMULATING) {
                emitStatus("Подключение уже выполняется...", false);
            }
            return;
        }
        synchronized (simLock) {
            simBlades = 4;
            simDiameterCm = 5.0f;
            simDebounceUs = 2000;
            simPin = 4;
            simPhase = 0.0;
            simTotalPulses = 0.0;
        }

        final ThreadFactory factory = new ThreadFactory() {
            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, "wind-sim");
                thread.setDaemon(true);
                return thread;
            }
        };
        final ScheduledExecutorService executor =
                Executors.newSingleThreadScheduledExecutor(factory);
        simExecutor = executor;
        try {
            executor.scheduleAtFixedRate(new Runnable() {
                @Override
                public void run() {
                    simulationFrame();
                }
            }, 250L, 250L, TimeUnit.MILLISECONDS);
        } catch (RuntimeException e) {
            stopSimulation();
            state.set(STATE_IDLE);
            emitStatus("Ошибка подключения: " + message(e), true);
            return;
        }

        dispatchConnectedStatus("Wind_Sensor_SIM");
        dispatchConfigLoaded(SensorConfig.fromString(simulationConfigString()));
    }

    /** Отправить настройки в ESP32 (в фоне). */
    public void writeConfig(final SensorConfig config) {
        if (!isConnected()) {
            emitStatus("Сначала подключитесь к ESP32", true);
            return;
        }
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                doWriteConfig(config);
            }
        }, "wind-write");
        thread.setDaemon(true);
        thread.start();
    }

    /** Отключиться / остановить поиск / остановить симуляцию. */
    public void disconnect() {
        int previous = state.getAndSet(STATE_IDLE);
        if (previous == STATE_IDLE) {
            return;
        }
        if (previous == STATE_DISCOVERING) {
            cleanupDiscovery();
        }
        if (previous == STATE_CONNECTING) {
            cleanupBonding();
        }
        if (previous == STATE_SIMULATING) {
            stopSimulation();
        }
        closeCurrentTransport();
        failPendingRequest();
        emitStatus("Отключено", false);
    }

    /** Корректное завершение работы (в onDestroy). */
    public void shutdown() {
        shuttingDown = true;
        mainHandler.removeCallbacks(discoveryTimeoutRunnable);
        mainHandler.removeCallbacks(bondTimeoutRunnable);
        state.set(STATE_IDLE);
        cleanupDiscovery();
        cleanupBonding();
        stopSimulation();
        closeCurrentTransport();
        failPendingRequest();
    }

    /** Публичная отправка статуса (используется Activity для ошибок ввода). */
    public void emitStatus(final String text, final boolean error) {
        if (shuttingDown) {
            return;
        }
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (!shuttingDown && listener != null) {
                    listener.onStatus(text, error);
                }
            }
        });
    }

    // ================== Поиск и сопряжение ==================

    private void startDiscovery() {
        synchronized (candidatesLock) {
            candidates.clear();
        }
        addBondedCandidates();

        cancelAdapterDiscovery();
        IntentFilter filter = new IntentFilter();
        filter.addAction(BluetoothDevice.ACTION_FOUND);
        filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        try {
            ContextCompat.registerReceiver(
                    appContext, discoveryReceiver, filter, ContextCompat.RECEIVER_EXPORTED);
            discoveryReceiverRegistered = true;
        } catch (RuntimeException e) {
            failDiscovery("Ошибка подключения: " + message(e), false);
            return;
        }

        mainHandler.removeCallbacks(discoveryTimeoutRunnable);
        mainHandler.postDelayed(discoveryTimeoutRunnable, DISCOVERY_TIMEOUT_MS);

        boolean started;
        try {
            started = adapter.startDiscovery();
        } catch (SecurityException e) {
            failDiscovery("Ошибка подключения: нет разрешения на поиск устройств", false);
            return;
        } catch (RuntimeException e) {
            failDiscovery("Ошибка подключения: " + message(e), false);
            return;
        }
        if (!started) {
            failDiscovery(
                    "Ошибка подключения: не удалось запустить поиск Bluetooth", true);
        }
    }

    private void handleDiscoveryBroadcast(Intent intent) {
        String action = intent.getAction();
        if (BluetoothDevice.ACTION_FOUND.equals(action)) {
            BluetoothDevice device = IntentCompat.getParcelableExtra(
                    intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
            if (device == null) {
                return;
            }
            addCandidate(device);
            if (state.get() == STATE_DISCOVERING && matches(deviceName(device))) {
                cleanupDiscovery();
                if (state.compareAndSet(STATE_DISCOVERING, STATE_CONNECTING)) {
                    startPairOrConnect(device);
                }
            }
        } else if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(action)) {
            if (state.get() == STATE_DISCOVERING) {
                finishDiscovery(
                        true,
                        "Устройство " + DEVICE_PREFIX
                                + " не найдено. Выберите устройство вручную.",
                        true);
            }
        } else if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
            int btState = intent.getIntExtra(
                    BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
            if (btState == BluetoothAdapter.STATE_OFF
                    && state.get() == STATE_DISCOVERING) {
                finishDiscovery(false, "Отключено: Bluetooth выключен", true);
            }
        }
    }

    private void finishDiscovery(boolean showChooser, String statusText, boolean error) {
        cleanupDiscovery();
        if (!state.compareAndSet(STATE_DISCOVERING, STATE_IDLE)) {
            return;
        }
        emitStatus(statusText, error);
        if (showChooser) {
            dispatchSelectionRequired();
        }
    }

    private void failDiscovery(String statusText, boolean showChooser) {
        cleanupDiscovery();
        if (!state.compareAndSet(STATE_DISCOVERING, STATE_IDLE)) {
            return;
        }
        emitStatus(statusText, true);
        if (showChooser) {
            dispatchSelectionRequired();
        }
    }

    private void cleanupDiscovery() {
        mainHandler.removeCallbacks(discoveryTimeoutRunnable);
        cancelAdapterDiscovery();
        if (discoveryReceiverRegistered) {
            try {
                appContext.unregisterReceiver(discoveryReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            discoveryReceiverRegistered = false;
        }
    }

    private void cancelAdapterDiscovery() {
        if (adapter == null) {
            return;
        }
        try {
            adapter.cancelDiscovery();
        } catch (RuntimeException ignored) {
        }
    }

    private void addBondedCandidates() {
        if (adapter == null) {
            return;
        }
        try {
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice device : bonded) {
                    addCandidate(device);
                }
            }
        } catch (SecurityException ignored) {
        }
    }

    private void addCandidate(BluetoothDevice device) {
        String address = addressOf(device);
        if (address == null) {
            return;
        }
        synchronized (candidatesLock) {
            if (!candidates.containsKey(address)) {
                candidates.put(address, device);
            }
        }
    }

    private BluetoothDevice findBondedWindSensor() {
        if (adapter == null) {
            return null;
        }
        try {
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded == null) {
                return null;
            }
            for (BluetoothDevice device : bonded) {
                if (matches(deviceName(device))) {
                    return device;
                }
            }
        } catch (SecurityException ignored) {
        }
        return null;
    }

    private void startPairOrConnect(final BluetoothDevice device) {
        boolean bonded;
        try {
            bonded = device.getBondState() == BluetoothDevice.BOND_BONDED;
        } catch (SecurityException e) {
            failConnection("нет доступа к Bluetooth");
            return;
        }
        if (bonded) {
            startConnectThread(device);
        } else {
            startBonding(device);
        }
    }

    private void startBonding(final BluetoothDevice device) {
        pendingBondDevice = device;

        IntentFilter filter = new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        try {
            ContextCompat.registerReceiver(
                    appContext, bondReceiver, filter, ContextCompat.RECEIVER_EXPORTED);
            bondReceiverRegistered = true;
        } catch (RuntimeException e) {
            failConnection("не удалось начать сопряжение: " + message(e));
            return;
        }

        mainHandler.removeCallbacks(bondTimeoutRunnable);
        mainHandler.postDelayed(bondTimeoutRunnable, BOND_TIMEOUT_MS);
        emitStatus("Сопряжение с " + safeName(device) + "...", false);

        boolean started = false;
        try {
            started = device.createBond();
        } catch (SecurityException e) {
            failConnection("нет доступа к Bluetooth");
            return;
        } catch (RuntimeException e) {
            failConnection(message(e));
            return;
        }

        if (started) {
            return;
        }

        // createBond() возвращает false и тогда, когда устройство уже успело
        // стать сопряжённым. Проверяем состояние ещё раз.
        boolean alreadyBonded = false;
        try {
            alreadyBonded = device.getBondState() == BluetoothDevice.BOND_BONDED;
        } catch (SecurityException ignored) {
        }
        if (alreadyBonded) {
            cleanupBonding();
            startConnectThread(device);
        } else {
            failConnection("Не удалось начать сопряжение с " + safeName(device));
        }
    }

    private void handleBondBroadcast(Intent intent) {
        if (!BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(intent.getAction())) {
            return;
        }
        BluetoothDevice device = IntentCompat.getParcelableExtra(
                intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
        int newState = intent.getIntExtra(
                BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE);
        BluetoothDevice pending = pendingBondDevice;
        if (pending == null || device == null || !sameDevice(pending, device)) {
            return;
        }

        if (newState == BluetoothDevice.BOND_BONDED) {
            cleanupBonding();
            if (state.get() == STATE_CONNECTING) {
                startConnectThread(device);
            }
        } else if (newState == BluetoothDevice.BOND_NONE) {
            failConnection("Не удалось сопрячься с " + safeName(device));
        }
    }

    private void cleanupBonding() {
        mainHandler.removeCallbacks(bondTimeoutRunnable);
        pendingBondDevice = null;
        if (bondReceiverRegistered) {
            try {
                appContext.unregisterReceiver(bondReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            bondReceiverRegistered = false;
        }
    }

    private void failConnection(String reason) {
        if (state.compareAndSet(STATE_CONNECTING, STATE_IDLE)) {
            cleanupBonding();
            emitStatus("Ошибка подключения: " + reason, true);
        }
    }

    private static boolean sameDevice(BluetoothDevice first, BluetoothDevice second) {
        try {
            String firstAddress = first.getAddress();
            String secondAddress = second.getAddress();
            return firstAddress != null
                    && secondAddress != null
                    && firstAddress.equalsIgnoreCase(secondAddress);
        } catch (SecurityException e) {
            return first.equals(second);
        }
    }

    // ================== Bluetooth SPP ==================

    private void startConnectThread(final BluetoothDevice device) {
        emitStatus("Подключение: " + safeName(device) + "...", false);
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                connectSocket(device);
            }
        }, "wind-connect");
        thread.setDaemon(true);
        thread.start();
    }

    private void connectSocket(BluetoothDevice device) {
        BluetoothSocket newSocket = null;
        try {
            cancelAdapterDiscovery();
            if (state.get() != STATE_CONNECTING) {
                throw new IOException("Отключено");
            }
            newSocket = device.createRfcommSocketToServiceRecord(SPP_UUID);
            synchronized (socketLock) {
                socket = newSocket;
            }
            if (state.get() != STATE_CONNECTING) {
                throw new IOException("Отключено");
            }
            newSocket.connect();
            if (state.get() != STATE_CONNECTING) {
                throw new IOException("Отключено");
            }

            InputStream newInput = newSocket.getInputStream();
            OutputStream newOutput = newSocket.getOutputStream();
            synchronized (socketLock) {
                input = newInput;
                output = newOutput;
            }

            if (!state.compareAndSet(STATE_CONNECTING, STATE_CONNECTED)) {
                throw new IOException("Отключено");
            }

            dispatchConnectedStatus(safeName(device));
            startReaderThread(newInput);

            // После подключения, как и в Java-версии, сразу читаем настройки.
            try {
                String response = readConfigCommand();
                if (state.get() == STATE_CONNECTED) {
                    dispatchConfigLoaded(SensorConfig.fromString(response));
                }
            } catch (Exception e) {
                if (!shuttingDown && state.get() == STATE_CONNECTED) {
                    emitStatus("Настройки не прочитаны: " + message(e), true);
                }
            }
        } catch (Exception e) {
            closeSocketQuietly(newSocket);
            if (state.compareAndSet(STATE_CONNECTING, STATE_IDLE)) {
                emitStatus("Ошибка подключения: " + message(e), true);
            }
        }
    }

    private void startReaderThread(final InputStream stream) {
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                readLoop(stream);
            }
        }, "wind-reader");
        thread.setDaemon(true);
        thread.start();
    }

    private void readLoop(InputStream stream) {
        byte[] buffer = new byte[256];
        StringBuilder lineBuffer = new StringBuilder();
        String reason = null;
        try {
            while (state.get() == STATE_CONNECTED) {
                int read = stream.read(buffer);
                if (read < 0) {
                    reason = "соединение закрыто";
                    break;
                }
                for (int i = 0; i < read; i++) {
                    char ch = (char) (buffer[i] & 0xFF);
                    if (ch == '\n' || ch == '\r') {
                        String line = lineBuffer.toString().trim();
                        lineBuffer.setLength(0);
                        if (!line.isEmpty()) {
                            handleLine(line);
                        }
                    } else {
                        lineBuffer.append(ch);
                    }
                }
            }
        } catch (IOException e) {
            if (state.get() == STATE_CONNECTED) {
                reason = message(e);
            }
        } catch (RuntimeException e) {
            if (state.get() == STATE_CONNECTED) {
                reason = message(e);
            }
        } finally {
            if (state.compareAndSet(STATE_CONNECTED, STATE_IDLE)) {
                closeCurrentTransport();
                failPendingRequest();
                emitStatus("Отключено"
                        + (reason != null && !reason.isEmpty() ? ": " + reason : ""), true);
            }
        }
    }

    private void handleLine(String line) {
        if (line.startsWith("RPM=")) {
            if (state.get() == STATE_CONNECTED) {
                dispatchTelemetry(TelemetryData.parse(line));
            }
        } else if (line.startsWith("B=") || line.startsWith("OK")) {
            configResponse = line;
            CountDownLatch latch = configLatch;
            if (latch != null) {
                latch.countDown();
            }
        } else {
            Log.d(TAG, "RX: " + line);
        }
    }

    private void sendLineCommand(String line) throws IOException {
        OutputStream currentOutput = output;
        if (state.get() != STATE_CONNECTED || currentOutput == null) {
            throw new IOException("Bluetooth-соединение не открыто");
        }
        synchronized (outputLock) {
            currentOutput.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            currentOutput.flush();
        }
    }

    private String readConfigCommand() throws Exception {
        if (state.get() == STATE_SIMULATING) {
            return simulationConfigString();
        }
        return requestConfigResponse(
                "GETCFG",
                "Таймаут чтения настроек. Проверьте прошивку ESP32 (ответ на GETCFG).");
    }

    private void writeConfigCommand(String command) throws Exception {
        if (state.get() == STATE_SIMULATING) {
            applySimulationConfig(SensorConfig.fromString(command));
            return;
        }
        requestConfigResponse(command, "Таймаут ответа на запись настроек");
    }

    private String requestConfigResponse(String command, String timeoutMessage)
            throws Exception {
        synchronized (requestLock) {
            if (state.get() != STATE_CONNECTED) {
                throw new IOException("Bluetooth-соединение не открыто");
            }
            CountDownLatch latch = new CountDownLatch(1);
            configResponse = null;
            configLatch = latch;
            try {
                sendLineCommand(command);
                boolean received;
                try {
                    received = latch.await(CONFIG_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new Exception("Прервано", e);
                }
                if (!received) {
                    throw new Exception(timeoutMessage);
                }
                String response = configResponse;
                if (response == null) {
                    throw new IOException("Отключено");
                }
                return response;
            } finally {
                if (configLatch == latch) {
                    configLatch = null;
                }
            }
        }
    }

    private void doWriteConfig(SensorConfig config) {
        String command = config.toCommandString();
        try {
            writeConfigCommand(command);
            emitStatus("Настройки отправлены: " + command, false);

            // Перечитываем ответ: ESP32 возвращает нормализованные значения.
            try {
                String response = readConfigCommand();
                dispatchConfigLoaded(SensorConfig.fromString(response));
            } catch (Exception ignored) {
            }
        } catch (Exception e) {
            emitStatus("Ошибка записи настроек: " + message(e), true);
        }
    }

    private void failPendingRequest() {
        CountDownLatch latch = configLatch;
        configResponse = null;
        if (latch != null) {
            latch.countDown();
        }
    }

    private void closeCurrentTransport() {
        InputStream inLocal;
        OutputStream outLocal;
        BluetoothSocket socketLocal;
        synchronized (socketLock) {
            inLocal = input;
            outLocal = output;
            socketLocal = socket;
            input = null;
            output = null;
            socket = null;
        }
        closeQuietly(inLocal);
        closeQuietly(outLocal);
        closeQuietly(socketLocal);
    }

    private void closeSocketQuietly(BluetoothSocket socketToClose) {
        if (socketToClose == null) {
            return;
        }
        closeQuietly(socketToClose);
        synchronized (socketLock) {
            if (socket == socketToClose) {
                socket = null;
                input = null;
                output = null;
            }
        }
    }

    private static void closeQuietly(InputStream stream) {
        if (stream != null) {
            try {
                stream.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void closeQuietly(OutputStream stream) {
        if (stream != null) {
            try {
                stream.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void closeQuietly(BluetoothSocket socketToClose) {
        if (socketToClose != null) {
            try {
                socketToClose.close();
            } catch (IOException ignored) {
            }
        }
    }

    // ================== Симуляция ==================

    private void simulationFrame() {
        if (state.get() != STATE_SIMULATING) {
            return;
        }
        try {
            double phase;
            double totalPulses;
            int blades;
            float diameterCm;
            synchronized (simLock) {
                simPhase += 0.15;
                phase = simPhase;
                blades = simBlades;
                diameterCm = simDiameterCm;
            }

            double speedMs = 1.25 + 1.25 * Math.sin(phase);
            if (speedMs < 0) {
                speedMs = 0;
            }
            double circumferenceM = Math.PI * diameterCm / 100.0;
            double rpm = (speedMs / circumferenceM) * 60.0;
            double pulsesPerSec = rpm / 60.0 * blades;

            synchronized (simLock) {
                simTotalPulses += pulsesPerSec * 0.25;
                totalPulses = simTotalPulses;
            }

            double distanceM = totalPulses / blades * circumferenceM;
            double kmh = speedMs * 3.6;
            String message = String.format(Locale.US,
                    "RPM=%.1f;SPD=%.3f;KMH=%.2f;DIST=%.3f;PULSES=%d",
                    rpm, speedMs, kmh, distanceM, (long) totalPulses);
            dispatchTelemetry(TelemetryData.parse(message));
        } catch (RuntimeException e) {
            emitStatus("Ошибка симуляции: " + message(e), true);
        }
    }

    private void applySimulationConfig(SensorConfig config) {
        synchronized (simLock) {
            simBlades = config.bladesCount;
            simDiameterCm = config.diameterCm;
            simDebounceUs = config.debounceUs;
            simPin = config.sensorPin;
            if (config.resetDistance) {
                simTotalPulses = 0.0;
            }
        }
    }

    private String simulationConfigString() {
        int blades;
        float diameterCm;
        int debounceUs;
        int pin;
        synchronized (simLock) {
            blades = simBlades;
            diameterCm = simDiameterCm;
            debounceUs = simDebounceUs;
            pin = simPin;
        }
        return "B=" + blades
                + ";D=" + diameterCm
                + ";U=" + debounceUs
                + ";P=" + pin + ";";
    }

    private void stopSimulation() {
        ScheduledExecutorService executor = simExecutor;
        simExecutor = null;
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    // ================== Вспомогательные ==================

    private void dispatchTelemetry(final TelemetryData data) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (!shuttingDown && listener != null) {
                    listener.onTelemetry(data);
                }
            }
        });
    }

    private void dispatchConfigLoaded(final SensorConfig config) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (!shuttingDown && listener != null) {
                    listener.onConfigLoaded(config);
                }
            }
        });
    }

    private void dispatchConnectedStatus(final String deviceName) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (!shuttingDown && listener != null && isConnected()) {
                    listener.onStatus("Подключено: " + deviceName, false);
                }
            }
        });
    }

    private void dispatchSelectionRequired() {
        final List<BluetoothDevice> snapshot;
        synchronized (candidatesLock) {
            snapshot = new ArrayList<>(candidates.values());
        }
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (!shuttingDown && listener != null) {
                    listener.onDeviceSelectionRequired(snapshot);
                }
            }
        });
    }

    private static boolean matches(String name) {
        return name != null
                && name.regionMatches(true, 0, DEVICE_PREFIX, 0, DEVICE_PREFIX.length());
    }

    private static String deviceName(BluetoothDevice device) {
        try {
            return device.getName();
        } catch (SecurityException e) {
            return null;
        }
    }

    private static String addressOf(BluetoothDevice device) {
        try {
            return device.getAddress();
        } catch (SecurityException e) {
            return null;
        }
    }

    private static String safeName(BluetoothDevice device) {
        String name = deviceName(device);
        if (name != null && !name.isEmpty()) {
            return name;
        }
        String address = addressOf(device);
        return address != null ? address : "Bluetooth-устройство";
    }

    private static String message(Exception error) {
        String text = error.getMessage();
        return text == null || text.isEmpty() ? error.getClass().getSimpleName() : text;
    }
}
