package ru.miacomsoft.stepdor_android;

import java.util.Locale;

/**
 * Пакет телеметрии от ESP32 (формат прошивки ArduinoStepControl):
 * RPM=..;SPD=..;KMH=..;DIST=..;PULSES=..
 *
 * Класс не зависит от Android API и полностью повторяет
 * ru.miacomsoft.step_dor.TelemetryData из Java-версии.
 */
public class TelemetryData {
    public double rpm = 0.0;
    public double speedMs = 0.0;
    public double speedKmh = 0.0;
    public double distanceM = 0.0;
    public long pulses = 0L;

    public TelemetryData() {
    }

    public TelemetryData(double rpm, double speedMs, double speedKmh,
                         double distanceM, long pulses) {
        this.rpm = rpm;
        this.speedMs = speedMs;
        this.speedKmh = speedKmh;
        this.distanceM = distanceM;
        this.pulses = pulses;
    }

    /** Разбор строки вида "RPM=12.3;SPD=0.045;KMH=0.16;DIST=1.234;PULSES=98". */
    public static TelemetryData parse(String text) {
        TelemetryData data = new TelemetryData();
        if (text == null || text.isEmpty()) {
            return data;
        }

        String[] parts = text.split(";");
        for (String part : parts) {
            int eq = part.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = part.substring(0, eq).trim();
            String value = part.substring(eq + 1).trim();
            try {
                switch (key) {
                    case "RPM":
                        data.rpm = Double.parseDouble(value);
                        break;
                    case "SPD":
                        data.speedMs = Double.parseDouble(value);
                        break;
                    case "KMH":
                        data.speedKmh = Double.parseDouble(value);
                        break;
                    case "DIST":
                        data.distanceM = Double.parseDouble(value);
                        break;
                    case "PULSES":
                        data.pulses = Long.parseLong(value);
                        break;
                    default:
                        // Неизвестное поле — пропускаем.
                        break;
                }
            } catch (NumberFormatException ignored) {
                // Битое поле — пропускаем, как и в Java-версии.
            }
        }
        return data;
    }

    @Override
    public String toString() {
        return String.format(Locale.US,
                "Telemetry{rpm=%.1f, speedMs=%.3f, speedKmh=%.2f, dist=%.3f, pulses=%d}",
                rpm, speedMs, speedKmh, distanceM, pulses);
    }
}
