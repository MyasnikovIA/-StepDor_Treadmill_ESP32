package ru.miacomsoft.step_dor;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Менеджер BLE-соединения.
 * Транспорт подменяемый: Win32BleGatt (реальный BLE) или SimulationTransport.
 * Запуск в режиме симуляции: -Dble.simulate=true
 */
public class BleManager {

    public static final String SERVICE_UUID   = "4fafc201-1fb5-459e-8fcc-c5c9c331914b";
    public static final String TELEMETRY_UUID = "beb5483e-36e1-4688-b7f5-ea07361b26a8";
    public static final String CONFIG_UUID    = "beb5483e-36e1-4688-b7f5-ea07361b26a9";
    public static final String DEVICE_PREFIX  = "Wind_Sensor";

    // ================== Интерфейсы ==================

    public interface BleListener {
        void onTelemetry(TelemetryData data);
        void onConfigLoaded(SensorConfig config);
        void onStatus(String text, boolean error);
    }

    public interface GattCallback {
        void onConnected(String deviceName);
        void onDisconnected(String reason);
        void onNotification(byte[] data);
        void onError(String message);
    }

    public interface GattTransport {
        void setCallback(GattCallback cb);
        void connect() throws Exception;
        void disconnect();
        boolean isConnected();
        String readConfig() throws Exception;
        void writeConfig(String command) throws Exception;
    }

    // ================== Поля ==================

    private final BleListener listener;
    private GattTransport transport;
    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final AtomicBoolean connecting = new AtomicBoolean(false);
    private volatile boolean simulating = false;

    public BleManager(BleListener listener) {
        this.listener = listener;
        emitStatus("Готово. Нажмите «ПОДКЛЮЧИТЬ BLE»", false);
    }

    // ================== Публичные методы ==================

    /** Если подключены — отключает; иначе запускает подключение в фоне. */
    public void connectOrToggle() {
        if (connected.get()) {
            disconnect();
            return;
        }
        if (connecting.get()) {
            emitStatus("Подключение уже выполняется...", false);
            return;
        }

        Thread t = new Thread(this::doConnect, "ble-connect");
        t.setDaemon(true);
        t.start();
    }

    /** Подключено ли устройство или запущена симуляция. */
    public boolean isConnected() {
        return connected.get();
    }

    /** Идёт ли сейчас поиск/подключение. */
    public boolean isBusy() {
        return connecting.get();
    }

    /** Работает ли виртуальный датчик. */
    public boolean isSimulating() {
        return simulating && connected.get();
    }

    /**
     * Запуск виртуального датчика без ESP32.
     * Аналог долгого нажатия на кнопку подключения в Android-версии.
     */
    public void startSimulation() {
        if (connected.get()) {
            emitStatus("Сначала отключитесь от ESP32", true);
            return;
        }
        if (!connecting.compareAndSet(false, true)) {
            emitStatus("Подключение уже выполняется...", false);
            return;
        }

        Thread t = new Thread(() -> {
            try {
                transport = new SimulationTransport();
                simulating = true;
                installCallbacks();
                transport.connect();
                connected.set(transport.isConnected());

                try {
                    SensorConfig cfg = SensorConfig.fromString(transport.readConfig());
                    if (listener != null) listener.onConfigLoaded(cfg);
                } catch (Exception e) {
                    emitStatus("Настройки не прочитаны: " + e.getMessage(), true);
                }
            } catch (Exception e) {
                connected.set(false);
                simulating = false;
                emitStatus("Ошибка симуляции: " + e.getMessage(), true);
            } finally {
                connecting.set(false);
            }
        }, "ble-sim-start");
        t.setDaemon(true);
        t.start();
    }

    /** Отправить настройки в ESP32 (в фоне). */
    public void writeConfig(SensorConfig cfg) {
        if (!connected.get() || transport == null) {
            emitStatus("Сначала подключитесь к ESP32", true);
            return;
        }
        Thread t = new Thread(() -> doWriteConfig(cfg), "ble-write");
        t.setDaemon(true);
        t.start();
    }

    /** Корректное завершение работы (вызывается при закрытии окна). */
    public void shutdown() {
        try {
            if (transport != null) transport.disconnect();
        } catch (Exception ignored) {}
        connected.set(false);
        simulating = false;
    }

    /** Публичная отправка статуса для Main/других классов. */
    public void emitStatus(String text, boolean error) {
        if (listener != null) listener.onStatus(text, error);
    }

    // ================== Внутренняя логика ==================
    private void doConnect() {
        if (!connecting.compareAndSet(false, true)) return;
        try {
            emitStatus("Поиск устройства " + DEVICE_PREFIX + "*...", false);

            boolean simulate = Boolean.getBoolean("ble.simulate");
            String backend = System.getProperty("ble.backend", "serial").toLowerCase();

            if (simulate) {
                transport = new SimulationTransport();
            } else if ("win32".equals(backend)) {
                transport = new Win32BleGatt();
            } else if ("powershell".equals(backend)) {
                transport = new PowerShellBleGatt();
            } else {
                // По умолчанию — Bluetooth Classic SPP (COM-порт) через jSerialComm
                transport = new SerialPortTransport();
            }

            simulating = transport instanceof SimulationTransport;
            installCallbacks();

            transport.connect();
            connected.set(transport.isConnected());

            try {
                String cfgText = transport.readConfig();
                SensorConfig cfg = SensorConfig.fromString(cfgText);
                if (listener != null) listener.onConfigLoaded(cfg);
            } catch (Exception e) {
                emitStatus("Настройки не прочитаны: " + e.getMessage(), true);
            }
        } catch (Exception e) {
            connected.set(false);
            simulating = false;
            emitStatus("Ошибка подключения: " + e.getMessage(), true);
        } finally {
            connecting.set(false);
        }
    }

    private void installCallbacks() {
        transport.setCallback(new GattCallback() {
            @Override
            public void onConnected(String deviceName) {
                connected.set(true);
                simulating = transport instanceof SimulationTransport;
                emitStatus("Подключено: " + deviceName, false);
            }
            @Override
            public void onDisconnected(String reason) {
                connected.set(false);
                simulating = false;
                emitStatus("Отключено" + (reason != null && !reason.isEmpty() ? ": " + reason : ""), true);
            }
            @Override
            public void onNotification(byte[] data) {
                TelemetryData td = TelemetryData.parse(new String(data, StandardCharsets.UTF_8));
                if (listener != null) listener.onTelemetry(td);
            }
            @Override
            public void onError(String message) {
                emitStatus("Ошибка BLE: " + message, true);
            }
        });
    }

    private void doWriteConfig(SensorConfig cfg) {
        try {
            String cmd = cfg.toCommandString();
            transport.writeConfig(cmd);
            emitStatus("Настройки отправлены: " + cmd, false);

            // Перечитать ответ (ESP32 возвращает нормализованные значения)
            try {
                String resp = transport.readConfig();
                SensorConfig updated = SensorConfig.fromString(resp);
                if (listener != null) listener.onConfigLoaded(updated);
            } catch (Exception ignored) {}
        } catch (Exception e) {
            emitStatus("Ошибка записи настроек: " + e.getMessage(), true);
        }
    }

    public void disconnect() {
        try {
            if (transport != null) transport.disconnect();
        } catch (Exception ignored) {}
        connected.set(false);
        simulating = false;
        emitStatus("Отключено", false);
    }

    // ================== Симуляция (без железа) ==================

    /**
     * Виртуальный транспорт: раз в 250 мс генерирует телеметрию
     * с плавно меняющейся скоростью, имитируя вращение крыльчатки.
     * Включается флагом JVM: -Dble.simulate=true
     */
    private static class SimulationTransport implements GattTransport {

        private GattCallback cb;
        private ScheduledExecutorService exec;
        private volatile boolean connected = false;

        private int blades = 4;
        private float diameterCm = 5.0f;
        private int debounceUs = 2000;
        private int pin = 4;

        private double phase = 0.0;
        private double totalPulses = 0.0;

        @Override
        public void setCallback(GattCallback cb) {
            this.cb = cb;
        }

        @Override
        public void connect() throws Exception {
            connected = true;
            if (cb != null) cb.onConnected("Wind_Sensor_SIM");

            exec = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "ble-sim");
                t.setDaemon(true);
                return t;
            });

            exec.scheduleAtFixedRate(this::emitFrame, 250, 250, TimeUnit.MILLISECONDS);
        }

        private void emitFrame() {
            if (!connected) return;
            try {
                // Плавно меняющаяся скорость 0..2.5 м/с
                phase += 0.15;
                double speedMs = 1.25 + 1.25 * Math.sin(phase);
                if (speedMs < 0) speedMs = 0;

                double circumferenceM = Math.PI * diameterCm / 100.0;
                double rpm = (speedMs / circumferenceM) * 60.0;
                double pulsesPerSec = rpm / 60.0 * blades;
                totalPulses += pulsesPerSec * 0.25;

                double distanceM = totalPulses / blades * circumferenceM;
                double kmh = speedMs * 3.6;

                String msg = String.format(java.util.Locale.US,
                        "RPM=%.1f;SPD=%.3f;KMH=%.2f;DIST=%.3f;PULSES=%d",
                        rpm, speedMs, kmh, distanceM, (long) totalPulses);

                if (cb != null) cb.onNotification(msg.getBytes(StandardCharsets.UTF_8));
            } catch (Exception e) {
                if (cb != null) cb.onError(e.getMessage());
            }
        }

        @Override
        public void disconnect() {
            connected = false;
            if (exec != null) {
                exec.shutdownNow();
                exec = null;
            }
            if (cb != null) cb.onDisconnected("simulation stopped");
        }

        @Override
        public boolean isConnected() {
            return connected;
        }

        @Override
        public String readConfig() {
            return "B=" + blades + ";D=" + diameterCm + ";U=" + debounceUs + ";P=" + pin + ";";
        }

        @Override
        public void writeConfig(String command) {
            SensorConfig c = SensorConfig.fromString(command);
            this.blades = c.bladesCount;
            this.diameterCm = c.diameterCm;
            this.debounceUs = c.debounceUs;
            this.pin = c.sensorPin;
            if (c.resetDistance) totalPulses = 0.0;
        }
    }
}
