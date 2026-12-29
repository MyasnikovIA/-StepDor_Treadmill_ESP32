package ru.miacomsoft.step_dor;

import javax.swing.*;
import javax.swing.border.LineBorder;
import java.awt.*;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.util.Locale;

public class Main extends JFrame {

    // Цветовая схема как в веб-версии
    private static final Color BG_COLOR     = new Color(0x000500);
    private static final Color FG_COLOR     = new Color(0x00FF00);
    private static final Color VAL_COLOR    = new Color(0x88FF88);
    private static final Color PANEL_BG     = new Color(0, 20, 0, 200);
    private static final Color BTN_BG       = new Color(0x003311);
    private static final Color INPUT_BG     = new Color(0x000100);
    private static final Color STATUS_COLOR = new Color(0xFFFF00);
    private static final Color ERROR_COLOR  = new Color(0xFF5555);

    private static final Font MONO      = new Font(Font.MONOSPACED, Font.PLAIN, 13);
    private static final Font MONO_BOLD = new Font(Font.MONOSPACED, Font.BOLD, 13);

    // HUD - телеметрия
    private final JLabel  lblRpm     = new JLabel("0.0");
    private final JLabel  lblSpd     = new JLabel("0.000");
    private final JLabel  lblKmh     = new JLabel("0.00");
    private final JLabel  lblDist    = new JLabel("0.000");
    private final JLabel  lblPulses  = new JLabel("0");
    private final JButton btnConnect = new JButton("ПОДКЛЮЧИТЬ BLE");
    private final JLabel  lblStatus  = new JLabel("Проверка окружения...");

    // HUD - настройки
    private final JTextField inBlades = new JTextField("4", 6);
    private final JTextField inDiam   = new JTextField("5.0", 6);
    private final JTextField inDeb    = new JTextField("2000", 6);
    private final JTextField inPin    = new JTextField("4", 6);
    private final JButton btnSave     = new JButton("СОХРАНИТЬ В ESP32");
    private final JButton btnReset    = new JButton("СБРОСИТЬ ДИСТАНЦИЮ");

    // Компоненты логики
    private World3DPanel world3D;
    private BleManager   bleManager;

    public Main() {
        super("BLE Wind Sensor 3D (Java)");
        setDefaultCloseOperation(EXIT_ON_CLOSE);
        setSize(1280, 760);
        setMinimumSize(new Dimension(900, 600));
        setLocationRelativeTo(null);

        world3D = new World3DPanel();
        world3D.setName("world");

        // Оверлейный слой: 3D-мир внизу, панели поверх
        JLayeredPane layered = new JLayeredPane() {
            @Override
            public void doLayout() {
                super.doLayout();
                int w = getWidth();
                int h = getHeight();
                for (Component c : getComponents()) {
                    if (!(c instanceof JPanel p)) continue;
                    String name = p.getName(); // может быть null — обрабатываем безопасно
                    if ("world".equals(name)) {
                        p.setBounds(0, 0, w, h);
                    } else if ("hud".equals(name)) {
                        Dimension pref = p.getPreferredSize();
                        p.setBounds(15, 15, Math.max(260, pref.width), pref.height);
                    } else if ("cfg".equals(name)) {
                        Dimension pref = p.getPreferredSize();
                        p.setBounds(w - pref.width - 15, 15, pref.width, pref.height);
                    }
                }
            }
        };
        layered.setBackground(BG_COLOR);
        layered.setOpaque(true);

        // Нижний слой — 3D-мир
        layered.add(world3D, Integer.valueOf(0));

        // Верхний слой — HUD-панели
        JPanel hudPanel = createHudPanel();
        hudPanel.setName("hud");
        layered.add(hudPanel, Integer.valueOf(1));

        JPanel cfgPanel = createCfgPanel();
        cfgPanel.setName("cfg");
        layered.add(cfgPanel, Integer.valueOf(1));

        // Пересчёт раскладки при изменении размера окна
        addComponentListener(new java.awt.event.ComponentAdapter() {
            @Override
            public void componentResized(java.awt.event.ComponentEvent e) {
                layered.revalidate();
                layered.repaint();
            }
        });

        setContentPane(layered);

        // Инициализация BLE-менеджера
        bleManager = new BleManager(new BleManager.BleListener() {
            @Override
            public void onTelemetry(TelemetryData data) {
                SwingUtilities.invokeLater(() -> updateTelemetryUI(data));
            }

            @Override
            public void onConfigLoaded(SensorConfig cfg) {
                SwingUtilities.invokeLater(() -> fillConfigUI(cfg));
            }

            @Override
            public void onStatus(String text, boolean error) {
                SwingUtilities.invokeLater(() -> {
                    lblStatus.setText("<html>" + text.replace("\n", "<br>") + "</html>");
                    lblStatus.setForeground(error ? ERROR_COLOR : STATUS_COLOR);
                });
            }
        });

        // Если bootstrap не смог подготовить DLL — сразу показываем предупреждение
        if (JSerialCommBootstrap.getLoadedPath() == null) {
            String err = JSerialCommBootstrap.getLastError();
            bleManager.emitStatus(
                    "Внимание: нативная DLL jSerialComm не подготовлена.\n" +
                            (err != null ? err : "Причина неизвестна.") + "\n" +
                            "Подключение к COM-порту работать не будет.", true);
        }

        // Обработчики кнопок
        btnConnect.addActionListener(e -> bleManager.connectOrToggle());
        btnSave.addActionListener(e -> sendConfig(0));
        btnReset.addActionListener(e -> sendConfig(1));

        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                if (bleManager != null) bleManager.shutdown();
                if (world3D != null) world3D.shutdown();
            }
        });
    }

    // ==================== HUD / панели ====================

    private JPanel createHudPanel() {
        JPanel p = new JPanel();
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        p.setBackground(PANEL_BG);
        p.setBorder(BorderFactory.createCompoundBorder(
                new LineBorder(FG_COLOR, 1),
                BorderFactory.createEmptyBorder(10, 12, 10, 12)
        ));

        p.add(header("=== TELEMETRY ==="));
        p.add(row("RPM: ", lblRpm));
        p.add(row("Speed: ", lblSpd, " m/s"));
        p.add(row("Speed: ", lblKmh, " km/h"));
        p.add(row("Distance: ", lblDist, " m"));
        p.add(row("Pulses: ", lblPulses));

        styleButton(btnConnect);
        btnConnect.setAlignmentX(Component.LEFT_ALIGNMENT);
        btnConnect.setMaximumSize(new Dimension(Integer.MAX_VALUE, 32));
        p.add(Box.createVerticalStrut(6));
        p.add(btnConnect);
        p.add(Box.createVerticalStrut(6));

        lblStatus.setFont(MONO);
        lblStatus.setForeground(STATUS_COLOR);
        lblStatus.setAlignmentX(Component.LEFT_ALIGNMENT);
        p.add(lblStatus);

        return p;
    }

    private JPanel createCfgPanel() {
        JPanel p = new JPanel();
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        p.setBackground(PANEL_BG);
        p.setBorder(BorderFactory.createCompoundBorder(
                new LineBorder(FG_COLOR, 1),
                BorderFactory.createEmptyBorder(10, 12, 10, 12)
        ));

        p.add(header("=== НАСТРОЙКИ ==="));
        p.add(cfgRow("Лопастей: ", inBlades));
        p.add(cfgRow("Диаметр (см): ", inDiam));
        p.add(cfgRow("Антидребезг (мкс): ", inDeb));
        p.add(cfgRow("Пин датчика (GPIO): ", inPin));

        styleButton(btnSave);
        styleButton(btnReset);
        btnSave.setAlignmentX(Component.LEFT_ALIGNMENT);
        btnReset.setAlignmentX(Component.LEFT_ALIGNMENT);
        btnSave.setMaximumSize(new Dimension(Integer.MAX_VALUE, 32));
        btnReset.setMaximumSize(new Dimension(Integer.MAX_VALUE, 32));
        p.add(Box.createVerticalStrut(6));
        p.add(btnSave);
        p.add(Box.createVerticalStrut(4));
        p.add(btnReset);

        return p;
    }

    private JLabel header(String text) {
        JLabel l = new JLabel(text);
        l.setFont(MONO_BOLD);
        l.setForeground(FG_COLOR);
        l.setAlignmentX(Component.LEFT_ALIGNMENT);
        return l;
    }

    private JPanel row(String title, JLabel value, String suffix) {
        JPanel r = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 1));
        r.setOpaque(false);
        r.setAlignmentX(Component.LEFT_ALIGNMENT);
        JLabel t = new JLabel(title);
        t.setFont(MONO);
        t.setForeground(FG_COLOR);
        value.setFont(MONO_BOLD);
        value.setForeground(VAL_COLOR);
        r.add(t);
        r.add(value);
        if (suffix != null) {
            JLabel s = new JLabel(suffix);
            s.setFont(MONO);
            s.setForeground(FG_COLOR);
            r.add(s);
        }
        r.setMaximumSize(new Dimension(Integer.MAX_VALUE, 22));
        return r;
    }

    private JPanel row(String title, JLabel value) {
        return row(title, value, null);
    }

    private JPanel cfgRow(String title, JTextField field) {
        JPanel r = new JPanel(new BorderLayout(8, 0));
        r.setOpaque(false);
        r.setAlignmentX(Component.LEFT_ALIGNMENT);
        r.setMaximumSize(new Dimension(Integer.MAX_VALUE, 28));
        JLabel t = new JLabel(title);
        t.setFont(MONO);
        t.setForeground(FG_COLOR);
        field.setFont(MONO);
        field.setBackground(INPUT_BG);
        field.setForeground(FG_COLOR);
        field.setCaretColor(FG_COLOR);
        field.setBorder(BorderFactory.createLineBorder(new Color(0x00AA00)));
        r.add(t, BorderLayout.WEST);
        r.add(field, BorderLayout.EAST);
        return r;
    }

    private void styleButton(JButton b) {
        b.setFont(MONO);
        b.setBackground(BTN_BG);
        b.setForeground(FG_COLOR);
        b.setFocusPainted(false);
        b.setBorder(BorderFactory.createLineBorder(FG_COLOR));
        b.setOpaque(true);
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
    }

    // ==================== Обновление UI ====================

    private void updateTelemetryUI(TelemetryData d) {
        lblRpm.setText(String.format(Locale.US, "%.1f", d.rpm));
        lblSpd.setText(String.format(Locale.US, "%.3f", d.speedMs));
        lblKmh.setText(String.format(Locale.US, "%.2f", d.speedKmh));
        lblDist.setText(String.format(Locale.US, "%.3f", d.distanceM));
        lblPulses.setText(String.valueOf(d.pulses));

        world3D.setTargetSpeed(d.speedMs);
    }

    private void fillConfigUI(SensorConfig cfg) {
        inBlades.setText(String.valueOf(cfg.bladesCount));
        inDiam.setText(String.format(Locale.US, "%.1f", cfg.diameterCm));
        inDeb.setText(String.valueOf(cfg.debounceUs));
        inPin.setText(String.valueOf(cfg.sensorPin));
    }

    private void sendConfig(int resetFlag) {
        try {
            int blades = Integer.parseInt(inBlades.getText().trim());
            float diam = Float.parseFloat(inDiam.getText().trim().replace(',', '.'));
            int deb    = Integer.parseInt(inDeb.getText().trim());
            int pin    = Integer.parseInt(inPin.getText().trim());

            SensorConfig cfg = new SensorConfig(blades, diam, deb, pin, resetFlag == 1);
            bleManager.writeConfig(cfg);
        } catch (NumberFormatException ex) {
            bleManager.emitStatus("Ошибка ввода параметров: " + ex.getMessage(), true);
        }
    }

    // ==================== Точка входа ====================

    public static void main(String[] args) {
        Locale.setDefault(Locale.US);

        // КРИТИЧНО: подготовить нативную DLL jSerialComm ДО создания Swing-компонентов
        // и ДО первого обращения к классу com.fazecast.jSerialComm.SerialPort.
        JSerialCommBootstrap.init();

        SwingUtilities.invokeLater(() -> {
            try {
                UIManager.setLookAndFeel(UIManager.getCrossPlatformLookAndFeelClassName());
            } catch (Exception ignored) {}
            new Main().setVisible(true);
        });
    }
}