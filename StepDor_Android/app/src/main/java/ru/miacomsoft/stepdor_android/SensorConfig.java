package ru.miacomsoft.stepdor_android;

import java.util.Locale;

/**
 * Настройки ESP32-датчика.
 * Команда записи: B=4;D=5.0;U=2000;P=4;R=0
 */
public class SensorConfig {
    /** B — количество лопастей. */
    public int bladesCount = 4;
    /** D — диаметр крыльчатки, см. */
    public float diameterCm = 5.0f;
    /** U — антидребезг, мкс. */
    public int debounceUs = 2000;
    /** P — GPIO датчика. */
    public int sensorPin = 4;
    /** R — сброс дистанции (1). */
    public boolean resetDistance = false;

    public SensorConfig() {
    }

    public SensorConfig(int bladesCount, float diameterCm,
                        int debounceUs, int sensorPin, boolean resetDistance) {
        this.bladesCount = bladesCount;
        this.diameterCm = diameterCm;
        this.debounceUs = debounceUs;
        this.sensorPin = sensorPin;
        this.resetDistance = resetDistance;
    }

    /** Строка команды для записи в ESP32. */
    public String toCommandString() {
        return "B=" + bladesCount
                + ";D=" + String.format(Locale.US, "%.2f", diameterCm)
                + ";U=" + debounceUs
                + ";P=" + sensorPin
                + ";R=" + (resetDistance ? 1 : 0);
    }

    /** Разбор ответа/текущих настроек: "B=4;D=5.0;U=2000;P=4;" */
    public static SensorConfig fromString(String text) {
        SensorConfig config = new SensorConfig();
        if (text == null || text.isEmpty()) {
            return config;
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
                    case "B":
                        config.bladesCount = Integer.parseInt(value);
                        break;
                    case "D":
                        config.diameterCm = Float.parseFloat(value);
                        break;
                    case "U":
                        config.debounceUs = Integer.parseInt(value);
                        break;
                    case "P":
                        config.sensorPin = Integer.parseInt(value);
                        break;
                    case "R":
                        config.resetDistance = Integer.parseInt(value) == 1;
                        break;
                    default:
                        // Неизвестное поле — пропускаем.
                        break;
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return config;
    }

    @Override
    public String toString() {
        return toCommandString();
    }
}
