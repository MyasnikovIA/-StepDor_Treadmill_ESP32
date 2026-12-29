package ru.miacomsoft.step_dor;

import com.fazecast.jSerialComm.SerialPort;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

public class SerialPortTransport implements BleManager.GattTransport {

    private BleManager.GattCallback callback;
    private SerialPort port;
    private OutputStream out;
    private InputStream  in;
    private Thread readerThread;
    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final AtomicBoolean closing   = new AtomicBoolean(false);
    private final Object writeLock = new Object();

    private final String portName;
    private final int    baudRate;

    private volatile CompletableFuture<String> configFuture;

    public SerialPortTransport() {
        JSerialCommBootstrap.init();
        this.portName = System.getProperty("ble.com", "").trim();
        this.baudRate = Integer.getInteger("ble.baud", 115200);
    }

    @Override
    public void setCallback(BleManager.GattCallback cb) {
        this.callback = cb;
    }

    @Override
    public void connect() throws Exception {
        JSerialCommBootstrap.init();
        if (JSerialCommBootstrap.getLoadedPath() == null) {
            throw new Exception(
                    "jSerialComm native DLL не подготовлена: " + JSerialCommBootstrap.getLastError()
            );
        }

        closing.set(false);
        connected.set(false);
        configFuture = new CompletableFuture<>();

        SerialPort chosen = null;

        if (portName.isEmpty()) {
            SerialPort[] ports = SerialPort.getCommPorts();
            StringBuilder available = new StringBuilder();

            SerialPort byWindSensor = null;
            SerialPort byEspSpp     = null;
            SerialPort byBluetooth  = null;

            for (SerialPort p : ports) {
                String desc = p.getPortDescription();
                String name = p.getSystemPortName();
                String dLow = desc == null ? "" : desc.toLowerCase(Locale.ROOT);

                available.append(name).append(" (")
                        .append(desc == null ? "?" : desc).append("); ");

                if (dLow.contains("wind_sensor")) {
                    byWindSensor = p;
                } else if ((dLow.contains("esp32") || dLow.contains("spp")) && byEspSpp == null) {
                    byEspSpp = p;
                } else if (dLow.contains("bluetooth") && byBluetooth == null) {
                    byBluetooth = p;
                }
            }

            // Приоритет: Wind_Sensor* → ESP32/SPP → первый Bluetooth-порт
            chosen = byWindSensor != null ? byWindSensor
                    : byEspSpp     != null ? byEspSpp
                    : byBluetooth;

            if (chosen == null) {
                throw new Exception(
                        "COM-порт ESP32 не найден.\n" +
                                "Доступные порты: " + (available.length() == 0 ? "(нет)" : available) +
                                "\nОбычно нужный порт называется ESP32SPP или Wind_Sensor.\n" +
                                "Запустите с ключом -Dble.com=COM<N>."
                );
            }
        } else {
            chosen = SerialPort.getCommPort(portName);
            if (chosen == null) {
                throw new Exception("COM-порт " + portName + " не найден");
            }
        }

        chosen.setBaudRate(baudRate);
        chosen.setNumDataBits(8);
        chosen.setNumStopBits(SerialPort.ONE_STOP_BIT);
        chosen.setParity(SerialPort.NO_PARITY);
        chosen.setFlowControl(SerialPort.FLOW_CONTROL_DISABLED);
        chosen.setComPortTimeouts(SerialPort.TIMEOUT_READ_BLOCKING, 0, 0);

        if (!chosen.openPort()) {
            int errCode = chosen.getLastErrorCode();
            throw new Exception(
                    "Не удалось открыть " + chosen.getSystemPortName() +
                            " (код ошибки " + errCode + ").\n" +
                            "Возможно, порт занят другим приложением или не сопряжён."
            );
        }

        this.port = chosen;
        this.out = chosen.getOutputStream();
        this.in  = chosen.getInputStream();
        connected.set(true);

        System.out.println("[SERIAL] Открыт " + chosen.getSystemPortName()
                + " @ " + baudRate
                + " (" + chosen.getPortDescription() + ")");

        readerThread = new Thread(this::readLoop, "serial-reader-" + chosen.getSystemPortName());
        readerThread.setDaemon(true);
        readerThread.start();

        if (callback != null) {
            callback.onConnected("Wind_Sensor (" + chosen.getSystemPortName() + ")");
        }
    }

    @Override
    public void disconnect() {
        closing.set(true);
        connected.set(false);
        CompletableFuture<String> f = configFuture;
        if (f != null && !f.isDone()) {
            f.completeExceptionally(new IOException("Отключено"));
        }
        try {
            if (port != null && port.isOpen()) port.closePort();
        } catch (Exception ignored) {}
        port = null;
        out = null;
        in  = null;
        if (callback != null) callback.onDisconnected("manual");
    }

    @Override
    public boolean isConnected() {
        return connected.get() && port != null && port.isOpen();
    }

    @Override
    public String readConfig() throws Exception {
        ensureOpen();
        CompletableFuture<String> f = new CompletableFuture<>();
        configFuture = f;
        send("GETCFG\n");
        try {
            return f.get(3, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new Exception("Таймаут чтения настроек. Проверьте прошивку ESP32 (ответ на GETCFG).");
        }
    }

    @Override
    public void writeConfig(String command) throws Exception {
        ensureOpen();
        CompletableFuture<String> f = new CompletableFuture<>();
        configFuture = f;
        send(command + "\n");
        try {
            f.get(3, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new Exception("Таймаут ответа на запись настроек");
        }
    }

    private void ensureOpen() throws IOException {
        if (port == null || !port.isOpen() || !connected.get()) {
            throw new IOException("COM-порт не открыт");
        }
    }

    private void send(String s) throws IOException {
        synchronized (writeLock) {
            if (out == null) throw new IOException("Порт не открыт");
            out.write(s.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
    }

    private void readLoop() {
        byte[] buf = new byte[256];
        StringBuilder sb = new StringBuilder();
        try {
            while (!closing.get() && port != null && port.isOpen()) {
                int n = in.read(buf);
                if (n < 0) break;
                for (int i = 0; i < n; i++) {
                    char c = (char) (buf[i] & 0xFF);
                    if (c == '\n' || c == '\r') {
                        String line = sb.toString().trim();
                        sb.setLength(0);
                        if (!line.isEmpty()) handleLine(line);
                    } else {
                        sb.append(c);
                    }
                }
            }
        } catch (IOException e) {
            if (!closing.get() && callback != null) {
                callback.onError("serial read: " + e.getMessage());
            }
        } finally {
            connected.set(false);
            if (!closing.get() && callback != null) {
                callback.onDisconnected("port closed");
            }
        }
    }

    private void handleLine(String line) {
        if (line.startsWith("RPM=")) {
            if (callback != null) {
                callback.onNotification(line.getBytes(StandardCharsets.UTF_8));
            }
        } else if (line.startsWith("B=") || line.startsWith("OK")) {
            CompletableFuture<String> f = configFuture;
            if (f != null && !f.isDone()) {
                f.complete(line);
            }
        } else {
            System.out.println("[SERIAL] " + line);
        }
    }
}