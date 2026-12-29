package ru.miacomsoft.step_dor;

import org.json.JSONObject;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * BLE GATT-транспорт на Windows 11 через PowerShell + WinRT.
 * Java запускает powershell.exe с ble_worker.ps1 и общается с ним
 * JSON-строками по stdin/stdout.
 */
public class PowerShellBleGatt implements BleManager.GattTransport {

    private BleManager.GattCallback callback;
    private Process process;
    private BufferedWriter toProcess;
    private Thread readerThread;
    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final AtomicBoolean terminated = new AtomicBoolean(false);
    private final Object sendLock = new Object();

    private String scriptPath;
    private volatile CompletableFuture<String> configFuture;

    public PowerShellBleGatt() {
        this.scriptPath = System.getProperty("ble.script", "ble_worker.ps1");
    }

    @Override
    public void setCallback(BleManager.GattCallback cb) {
        this.callback = cb;
    }

    // ==================== Жизненный цикл ====================

    @Override
    public void connect() throws Exception {
        File scriptFile = new File(scriptPath);
        if (!scriptFile.exists()) {
            throw new Exception("ble_worker.ps1 не найден: " + scriptFile.getAbsolutePath()
                    + "\nПоложите скрипт в корень проекта или укажите -Dble.script=<путь>");
        }

        terminated.set(false);
        connected.set(false);
        configFuture = new CompletableFuture<>();

        ProcessBuilder pb = new ProcessBuilder(
                "powershell.exe",
                "-NoProfile",
                "-ExecutionPolicy", "Bypass",
                "-File", scriptFile.getAbsolutePath()
        );
        pb.redirectErrorStream(true); // stderr → stdout, чтобы читать в одном потоке
        pb.directory(scriptFile.getParentFile());

        process = pb.start();
        toProcess = new BufferedWriter(
                new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));

        readerThread = new Thread(this::readLoop, "ps-ble-reader");
        readerThread.setDaemon(true);
        readerThread.start();

        // Ждём "connected" или "error"
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline && !connected.get() && !terminated.get()) {
            Thread.sleep(100);
        }
        if (!connected.get()) {
            throw new Exception(terminated.get()
                    ? "PowerShell воркер завершился с ошибкой (см. консоль)"
                    : "Таймаут ожидания подключения (30 с)");
        }
    }

    @Override
    public void disconnect() {
        terminated.set(true);
        try { send(new JSONObject().put("cmd", "quit").toString()); } catch (Exception ignored) {}
        connected.set(false);

        if (process != null) {
            try {
                if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
            }
            process = null;
        }
        if (callback != null) callback.onDisconnected("manual");
    }

    @Override
    public boolean isConnected() {
        return connected.get();
    }

    // ==================== Конфиг ====================

    @Override
    public String readConfig() throws Exception {
        CompletableFuture<String> f = configFuture;
        if (f == null || f.isDone()) {
            f = new CompletableFuture<>();
            configFuture = f;
        }
        try {
            send(new JSONObject().put("cmd", "readConfig").toString());
            return f.get(5, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new Exception("Таймаут чтения конфигурации");
        }
    }

    @Override
    public void writeConfig(String command) throws Exception {
        CompletableFuture<String> f = new CompletableFuture<>();
        configFuture = f;
        send(new JSONObject().put("cmd", "writeConfig").put("text", command).toString());
        try {
            f.get(5, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new Exception("Таймаут ответа после записи настроек");
        }
    }

    // ==================== Внутреннее ====================

    private void send(String jsonLine) throws IOException {
        synchronized (sendLock) {
            if (toProcess == null) throw new IOException("Процесс не запущен");
            toProcess.write(jsonLine);
            toProcess.write('\n');
            toProcess.flush();
        }
    }

    private void readLoop() {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;
                if (!line.startsWith("{")) {
                    System.out.println("[PS] " + line);
                    continue;
                }
                handleEvent(line);
            }
        } catch (Exception e) {
            if (!terminated.get() && callback != null) {
                callback.onError("PS reader: " + e.getMessage());
            }
        } finally {
            terminated.set(true);
        }
    }

    private void handleEvent(String json) {
        try {
            JSONObject o = new JSONObject(json);
            String type = o.optString("type", "");
            switch (type) {
                case "connected" -> {
                    connected.set(true);
                    if (callback != null) callback.onConnected(o.optString("name", "?"));
                }
                case "disconnected" -> {
                    connected.set(false);
                    if (callback != null) callback.onDisconnected(o.optString("text", ""));
                }
                case "notify" -> {
                    String text = o.optString("text", "");
                    if (callback != null && !text.isEmpty()) {
                        callback.onNotification(text.getBytes(StandardCharsets.UTF_8));
                    }
                }
                case "config" -> {
                    String text = o.optString("text", "");
                    CompletableFuture<String> f = configFuture;
                    if (f != null && !f.isDone()) f.complete(text);
                }
                case "error" -> {
                    System.err.println("[PS] error: " + o.optString("text", ""));
                    terminated.set(true);
                    CompletableFuture<String> f = configFuture;
                    if (f != null && !f.isDone()) f.completeExceptionally(new Exception(o.optString("text", "error")));
                    if (callback != null) callback.onError(o.optString("text", "error"));
                }
                case "log" -> System.out.println("[PS] " + o.optString("text", ""));
                default -> System.out.println("[PS] event: " + json);
            }
        } catch (Exception e) {
            System.out.println("[PS] bad JSON: " + json + " (" + e.getMessage() + ")");
        }
    }
}