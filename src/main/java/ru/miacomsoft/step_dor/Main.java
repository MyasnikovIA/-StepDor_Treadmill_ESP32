package ru.miacomsoft.step_dor;

import javax.swing.*;
import javax.swing.text.JTextComponent;
import java.awt.*;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.event.WindowFocusListener;
import java.beans.PropertyChangeListener;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

public class Main extends JFrame {

    // Цветовая схема как в Android-версии
    private static final Color BG_COLOR       = new Color(0x000500);
    private static final Color FG_COLOR       = new Color(0x00FF00);
    private static final Color VAL_COLOR      = new Color(0x88FF88);
    private static final Color PANEL_BG       = new Color(0, 20, 0, 200);
    private static final Color BTN_BG         = new Color(0x003311);
    private static final Color BTN_BG_PRESSED = new Color(0x005522);
    private static final Color INPUT_BG       = new Color(0x000100);
    private static final Color INPUT_BORDER   = new Color(0x00AA00);
    private static final Color STATUS_COLOR   = new Color(0xFFFF00);
    private static final Color ERROR_COLOR    = new Color(0xFF5555);
    private static final Color DEBUG_HINT     = new Color(0, 255, 0, 179);

    private static final Font MONO      = monoFont(Font.PLAIN, 12);
    private static final Font MONO_BOLD = monoFont(Font.BOLD, 12);
    private static final Font MONO_BANNER = monoFont(Font.BOLD, 24);
    private static final Font MONO_HINT = monoFont(Font.PLAIN, 10);

    private static final int HUD_WIDTH   = 250;
    private static final int CFG_WIDTH   = 285;
    private static final int PANEL_MARGIN = 15;
    private static final int PANEL_PADDING_X = 12;
    private static final int PANEL_PADDING_Y = 10;
    private static final int HUD_INNER_WIDTH = HUD_WIDTH - PANEL_PADDING_X * 2;
    private static final int CFG_INNER_WIDTH = CFG_WIDTH - PANEL_PADDING_X * 2;

    private static final double DEBUG_FORWARD_MPS = 3.0;
    private static final double DEBUG_STRAFE_MPS = 2.0;
    private static final int LONG_PRESS_MS = 650;

    // HUD - телеметрия
    private final JLabel   lblRpm    = new JLabel("0.0");
    private final JLabel   lblKmh    = new JLabel("0.00");
    private final JLabel   lblDist   = new JLabel("0.000");
    private final FlatButton btnConnect = new FlatButton("ПОДКЛЮЧИТЬ BLE");
    private final WrapLabel  lblStatus  = new WrapLabel(HUD_INNER_WIDTH);

    // HUD - настройки
    private final JTextField inBlades = new JTextField("4");
    private final JTextField inDiam   = new JTextField("5.0");
    private final JTextField inDeb    = new JTextField("2000");
    private final JTextField inPin    = new JTextField("4");
    private final FlatButton btnSave  = new FlatButton("СОХРАНИТЬ В ESP32");
    private final FlatButton btnReset = new FlatButton("СБРОСИТЬ ДИСТАНЦИЮ");

    private final JLabel debugHint = new JLabel("ОТЛАДКА: WASD / СТРЕЛКИ / ТЯНИТЕ МЫШЬЮ");
    private final BannerLabel distanceBanner = new BannerLabel();

    // Компоненты логики
    private World3DPanel world3D;
    private BleManager   bleManager;
    private OverlayPanel hudPanel;
    private OverlayPanel cfgPanel;
    private JLayeredPane layered;

    // Дистанция и баннер километров
    private double telemetryDistanceMeters = 0.0;
    private double lastTotalDistanceMeters = -1.0;
    private long nextKilometer = 1L;
    private boolean distanceBaselineReady = false;
    private boolean resyncDistanceBaseline = false;
    private long bannerStartNanos;
    private final Timer distanceTimer = new Timer(100, e -> updateDistanceUi());
    private final Timer bannerTimer = new Timer(16, e -> tickBannerAnimation());

    // Долгое нажатие на кнопку подключения (аналог Android long-click)
    private boolean longPressTriggered = false;
    private final Timer longPressTimer = new Timer(LONG_PRESS_MS, e -> handleLongPress());

    // Отладочные клавиши
    private final Set<Integer> pressedDebugKeys = new HashSet<>();
    private final KeyEventDispatcher debugKeyDispatcher = this::dispatchDebugKey;
    private final PropertyChangeListener focusOwnerListener = evt -> {
        if (evt.getNewValue() instanceof JTextComponent) {
            clearDebugKeys();
        }
    };

    public Main() {
        super("BLE Wind Sensor 3D");
        setDefaultCloseOperation(EXIT_ON_CLOSE);
        setSize(1280, 760);
        setMinimumSize(new Dimension(900, 600));
        setLocationRelativeTo(null);

        world3D = new World3DPanel();
        world3D.setName("world");

        layered = new JLayeredPane() {
            @Override
            public void doLayout() {
                super.doLayout();
                int w = getWidth();
                int h = getHeight();
                for (Component c : getComponents()) {
                    if (!(c instanceof JComponent component)) continue;
                    String name = component.getName();
                    if ("world".equals(name)) {
                        component.setBounds(0, 0, w, h);
                    } else if ("hud".equals(name)) {
                        Dimension pref = component.getPreferredSize();
                        component.setBounds(PANEL_MARGIN, PANEL_MARGIN,
                                HUD_WIDTH, pref.height);
                    } else if ("cfg".equals(name)) {
                        Dimension pref = component.getPreferredSize();
                        component.setBounds(w - CFG_WIDTH - PANEL_MARGIN, PANEL_MARGIN,
                                CFG_WIDTH, pref.height);
                    } else if ("hint".equals(name)) {
                        Dimension pref = component.getPreferredSize();
                        component.setBounds((w - pref.width) / 2,
                                h - pref.height - 8, pref.width, pref.height);
                    } else if ("banner".equals(name)) {
                        Dimension pref = component.getPreferredSize();
                        component.setBounds((w - pref.width) / 2,
                                24, pref.width, pref.height);
                    }
                }
            }
        };
        layered.setBackground(BG_COLOR);
        layered.setOpaque(true);

        layered.add(world3D, Integer.valueOf(0));

        hudPanel = createHudPanel();
        hudPanel.setName("hud");
        layered.add(hudPanel, Integer.valueOf(1));

        cfgPanel = createCfgPanel();
        cfgPanel.setName("cfg");
        layered.add(cfgPanel, Integer.valueOf(1));

        debugHint.setName("hint");
        debugHint.setFont(MONO_HINT);
        debugHint.setForeground(DEBUG_HINT);
        debugHint.setOpaque(false);
        layered.add(debugHint, Integer.valueOf(2));

        distanceBanner.setName("banner");
        distanceBanner.setVisible(false);
        layered.add(distanceBanner, Integer.valueOf(2));

        addComponentListener(new java.awt.event.ComponentAdapter() {
            @Override
            public void componentResized(java.awt.event.ComponentEvent e) {
                layered.revalidate();
                layered.repaint();
            }
        });

        setContentPane(layered);

        // Инициализация менеджера подключения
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
                SwingUtilities.invokeLater(() -> setStatus(text, error));
            }
        });

        if (JSerialCommBootstrap.getLoadedPath() == null) {
            String err = JSerialCommBootstrap.getLastError();
            bleManager.emitStatus(
                    "Внимание: нативная DLL jSerialComm не подготовлена.\n" +
                            (err != null ? err : "Причина неизвестна.") + "\n" +
                            "Подключение к COM-порту работать не будет.", true);
        }

        // Обработчики кнопок
        btnConnect.addActionListener(e -> {
            if (longPressTriggered) {
                longPressTriggered = false;
                return;
            }
            bleManager.connectOrToggle();
        });
        btnConnect.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent e) {
                if (SwingUtilities.isLeftMouseButton(e)) {
                    longPressTriggered = false;
                    longPressTimer.restart();
                }
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                longPressTimer.stop();
            }
        });
        btnSave.addActionListener(e -> sendConfig(false));
        btnReset.addActionListener(e -> sendConfig(true));

        installDebugKeyHandling();

        distanceTimer.setCoalesce(true);
        distanceTimer.start();
        bannerTimer.setCoalesce(true);

        addWindowFocusListener(new WindowFocusListener() {
            @Override
            public void windowGainedFocus(WindowEvent e) {
            }

            @Override
            public void windowLostFocus(WindowEvent e) {
                clearDebugKeys();
            }
        });

        addWindowListener(new WindowAdapter() {
            @Override
            public void windowOpened(WindowEvent e) {
                world3D.requestFocusInWindow();
            }

            @Override
            public void windowClosing(WindowEvent e) {
                shutdown();
            }
        });
    }

    private static Font monoFont(int style, int size) {
        Font f = new Font("Consolas", style, size);
        if (f.canDisplay('А')) return f;
        return new Font(Font.MONOSPACED, style, size);
    }

    // ==================== HUD / панели ====================

    private OverlayPanel createHudPanel() {
        OverlayPanel p = new OverlayPanel(HUD_WIDTH);
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        p.setBackground(PANEL_BG);
        p.setBorder(BorderFactory.createEmptyBorder(
                PANEL_PADDING_Y, PANEL_PADDING_X, PANEL_PADDING_Y, PANEL_PADDING_X));

        p.add(header("=== TELEMETRY ==="));
        p.add(dataRow("RPM: ", lblRpm, null));
        p.add(dataRow("Speed: ", lblKmh, " km/h"));
        p.add(dataRow("Distance: ", lblDist, " m"));

        addVerticalStrut(p, 6);
        btnConnect.setAlignmentX(Component.LEFT_ALIGNMENT);
        btnConnect.setPreferredSize(new Dimension(HUD_INNER_WIDTH, 32));
        btnConnect.setMaximumSize(new Dimension(Integer.MAX_VALUE, 32));
        p.add(btnConnect);
        addVerticalStrut(p, 6);

        lblStatus.setAlignmentX(Component.LEFT_ALIGNMENT);
        p.add(lblStatus);

        return p;
    }

    private OverlayPanel createCfgPanel() {
        OverlayPanel p = new OverlayPanel(CFG_WIDTH);
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        p.setBackground(PANEL_BG);
        p.setBorder(BorderFactory.createEmptyBorder(
                PANEL_PADDING_Y, PANEL_PADDING_X, PANEL_PADDING_Y, PANEL_PADDING_X));

        p.add(header("=== НАСТРОЙКИ ==="));
        p.add(cfgRow("Лопастей: ", inBlades));
        p.add(cfgRow("Диаметр (см): ", inDiam));
        p.add(cfgRow("Антидребезг (мкс): ", inDeb));
        p.add(cfgRow("Пин датчика (GPIO): ", inPin));

        addVerticalStrut(p, 6);
        styleConfigButton(btnSave);
        p.add(btnSave);
        addVerticalStrut(p, 4);
        styleConfigButton(btnReset);
        p.add(btnReset);

        return p;
    }

    private void styleConfigButton(FlatButton button) {
        button.setAlignmentX(Component.LEFT_ALIGNMENT);
        button.setPreferredSize(new Dimension(CFG_INNER_WIDTH, 32));
        button.setMaximumSize(new Dimension(Integer.MAX_VALUE, 32));
    }

    private static void addVerticalStrut(JPanel panel, int height) {
        panel.add(Box.createVerticalStrut(height));
    }

    private JLabel header(String text) {
        JLabel l = new JLabel(text);
        l.setFont(MONO_BOLD);
        l.setForeground(FG_COLOR);
        l.setAlignmentX(Component.LEFT_ALIGNMENT);
        return l;
    }

    private JPanel dataRow(String title, JLabel value, String suffix) {
        JPanel row = new JPanel();
        row.setLayout(new BoxLayout(row, BoxLayout.X_AXIS));
        row.setOpaque(false);
        row.setAlignmentX(Component.LEFT_ALIGNMENT);
        row.setPreferredSize(new Dimension(0, 22));
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 22));

        JLabel label = new JLabel(title);
        label.setFont(MONO);
        label.setForeground(FG_COLOR);
        label.setAlignmentY(Component.CENTER_ALIGNMENT);
        row.add(label);

        value.setFont(MONO_BOLD);
        value.setForeground(VAL_COLOR);
        value.setAlignmentY(Component.CENTER_ALIGNMENT);
        row.add(Box.createHorizontalStrut(4));
        row.add(value);

        if (suffix != null) {
            JLabel suffixLabel = new JLabel(suffix);
            suffixLabel.setFont(MONO);
            suffixLabel.setForeground(FG_COLOR);
            suffixLabel.setAlignmentY(Component.CENTER_ALIGNMENT);
            row.add(Box.createHorizontalStrut(4));
            row.add(suffixLabel);
        }

        return row;
    }

    private JPanel cfgRow(String title, JTextField field) {
        JPanel row = new JPanel(new BorderLayout(8, 0));
        row.setOpaque(false);
        row.setAlignmentX(Component.LEFT_ALIGNMENT);
        row.setPreferredSize(new Dimension(0, 28));
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 28));

        JLabel label = new JLabel(title);
        label.setFont(MONO);
        label.setForeground(FG_COLOR);
        row.add(label, BorderLayout.WEST);

        styleInput(field);
        row.add(field, BorderLayout.EAST);
        return row;
    }

    private void styleInput(JTextField field) {
        field.setFont(MONO);
        field.setBackground(INPUT_BG);
        field.setForeground(FG_COLOR);
        field.setCaretColor(FG_COLOR);
        field.setBorder(BorderFactory.createLineBorder(INPUT_BORDER));
        field.setPreferredSize(new Dimension(72, 28));
        field.setMinimumSize(new Dimension(72, 28));
        field.setMaximumSize(new Dimension(72, 28));
        field.setHorizontalAlignment(JTextField.LEFT);
        field.setMargin(new Insets(0, 4, 0, 4));
        field.setOpaque(true);
    }

    // ==================== Обновление UI ====================

    private void updateTelemetryUI(TelemetryData d) {
        lblRpm.setText(String.format(Locale.US, "%.1f", d.rpm));
        lblKmh.setText(String.format(Locale.US, "%.2f", d.speedKmh));
        world3D.setTargetSpeed(d.speedMs);

        if (Math.abs(d.distanceM - telemetryDistanceMeters) > 50.0) {
            resyncDistanceBaseline = true;
        }
        telemetryDistanceMeters = Math.max(0.0, d.distanceM);
    }

    private void fillConfigUI(SensorConfig cfg) {
        inBlades.setText(String.valueOf(cfg.bladesCount));
        inDiam.setText(String.format(Locale.US, "%.1f", cfg.diameterCm));
        inDeb.setText(String.valueOf(cfg.debounceUs));
        inPin.setText(String.valueOf(cfg.sensorPin));
    }

    private void setStatus(String text, boolean error) {
        lblStatus.setStatusText(text, error ? ERROR_COLOR : STATUS_COLOR);
        if (hudPanel != null) hudPanel.revalidate();
        if (layered != null) {
            layered.revalidate();
            layered.repaint();
        }
    }

    private void sendConfig(boolean resetDistance) {
        try {
            int blades = Integer.parseInt(inBlades.getText().trim());
            float diameter = Float.parseFloat(
                    inDiam.getText().trim().replace(',', '.'));
            int debounce = Integer.parseInt(inDeb.getText().trim());
            int pin = Integer.parseInt(inPin.getText().trim());

            SensorConfig cfg = new SensorConfig(
                    blades, diameter, debounce, pin, resetDistance);
            if (resetDistance && bleManager.isConnected()) {
                world3D.resetDebugDistance();
                resyncDistanceBaseline = true;
            }
            bleManager.writeConfig(cfg);
        } catch (NumberFormatException e) {
            bleManager.emitStatus(
                    "Ошибка ввода параметров: " + e.getMessage(), true);
        }
    }

    // ==================== Дистанция и баннер километров ====================

    private void updateDistanceUi() {
        if (world3D == null || lblDist == null) return;

        double total = telemetryDistanceMeters + world3D.getDebugDistanceMeters();
        if (!Double.isFinite(total) || total < 0.0) total = 0.0;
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
        distanceBanner.setBannerText(String.format(
                Locale.US, "ПРОЙДЕНО: %d КМ", kilometer));
        distanceBanner.setAlpha(0f);
        distanceBanner.setVisible(true);
        bannerStartNanos = System.nanoTime();
        if (layered != null) layered.revalidate();
        bannerTimer.restart();
    }

    private void tickBannerAnimation() {
        double elapsedMs = (System.nanoTime() - bannerStartNanos) / 1_000_000.0;
        float alpha;
        if (elapsedMs < 180.0) {
            alpha = (float) (elapsedMs / 180.0);
        } else if (elapsedMs < 3500.0) {
            alpha = 1f;
        } else if (elapsedMs < 3800.0) {
            alpha = (float) (1.0 - (elapsedMs - 3500.0) / 300.0);
        } else {
            bannerTimer.stop();
            distanceBanner.setAlpha(0f);
            distanceBanner.setVisible(false);
            return;
        }
        distanceBanner.setAlpha(Math.max(0f, Math.min(1f, alpha)));
    }

    // ==================== Долгое нажатие ====================

    private void handleLongPress() {
        longPressTriggered = true;
        if (bleManager.isSimulating()) {
            bleManager.disconnect();
            return;
        }
        if (bleManager.isConnected() || bleManager.isBusy()) {
            bleManager.emitStatus(
                    bleManager.isBusy()
                            ? "Подключение уже выполняется..."
                            : "Сначала отключитесь от ESP32",
                    true);
            return;
        }
        bleManager.startSimulation();
    }

    // ==================== Отладочное управление ====================

    private void installDebugKeyHandling() {
        KeyboardFocusManager.getCurrentKeyboardFocusManager()
                .addKeyEventDispatcher(debugKeyDispatcher);
        KeyboardFocusManager.getCurrentKeyboardFocusManager()
                .addPropertyChangeListener("focusOwner", focusOwnerListener);
    }

    private void removeDebugKeyHandling() {
        KeyboardFocusManager.getCurrentKeyboardFocusManager()
                .removeKeyEventDispatcher(debugKeyDispatcher);
        KeyboardFocusManager.getCurrentKeyboardFocusManager()
                .removePropertyChangeListener("focusOwner", focusOwnerListener);
    }

    private boolean dispatchDebugKey(KeyEvent event) {
        int code = event.getKeyCode();
        if (!isDebugKey(code)) return false;
        Component focusOwner =
                KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
        if (focusOwner instanceof JTextComponent) return false;

        if (event.getID() == KeyEvent.KEY_PRESSED) {
            pressedDebugKeys.add(code);
            applyDebugKeys();
            return true;
        }
        if (event.getID() == KeyEvent.KEY_RELEASED) {
            pressedDebugKeys.remove(code);
            applyDebugKeys();
            return true;
        }
        return false;
    }

    private boolean isDebugKey(int code) {
        return code == KeyEvent.VK_UP || code == KeyEvent.VK_W
                || code == KeyEvent.VK_DOWN || code == KeyEvent.VK_S
                || code == KeyEvent.VK_LEFT || code == KeyEvent.VK_A
                || code == KeyEvent.VK_RIGHT || code == KeyEvent.VK_D;
    }

    private void applyDebugKeys() {
        if (world3D == null) return;
        boolean forward = pressedDebugKeys.contains(KeyEvent.VK_UP)
                || pressedDebugKeys.contains(KeyEvent.VK_W);
        boolean backward = pressedDebugKeys.contains(KeyEvent.VK_DOWN)
                || pressedDebugKeys.contains(KeyEvent.VK_S);
        boolean left = pressedDebugKeys.contains(KeyEvent.VK_LEFT)
                || pressedDebugKeys.contains(KeyEvent.VK_A);
        boolean right = pressedDebugKeys.contains(KeyEvent.VK_RIGHT)
                || pressedDebugKeys.contains(KeyEvent.VK_D);

        double forwardSpeed = (forward ? DEBUG_FORWARD_MPS : 0.0)
                - (backward ? DEBUG_FORWARD_MPS : 0.0);
        double strafeSpeed = (right ? DEBUG_STRAFE_MPS : 0.0)
                - (left ? DEBUG_STRAFE_MPS : 0.0);
        world3D.setDebugInput(forwardSpeed, strafeSpeed);
    }

    private void clearDebugKeys() {
        pressedDebugKeys.clear();
        if (world3D != null) {
            world3D.clearDebugInput();
        }
    }

    private void shutdown() {
        distanceTimer.stop();
        bannerTimer.stop();
        longPressTimer.stop();
        removeDebugKeyHandling();
        clearDebugKeys();
        if (bleManager != null) bleManager.shutdown();
        if (world3D != null) world3D.shutdown();
    }

    // ==================== Вспомогательные UI-классы ====================

    /** Полупрозрачная панель с терминальной рамкой и фиксированной шириной. */
    private static final class OverlayPanel extends JPanel {
        private final int fixedWidth;

        OverlayPanel(int fixedWidth) {
            this.fixedWidth = fixedWidth;
            setOpaque(false);
        }

        @Override
        public Dimension getPreferredSize() {
            Dimension d = super.getPreferredSize();
            return new Dimension(fixedWidth, d.height);
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            Graphics2D g2 = (Graphics2D) g.create();
            g2.setColor(getBackground());
            g2.fillRect(0, 0, w, h);
            g2.setColor(FG_COLOR);
            g2.setStroke(new BasicStroke(1f));
            g2.drawRect(0, 0, w - 1, h - 1);
            g2.dispose();
        }
    }

    /** Плоская кнопка в терминальном стиле Android-приложения. */
    private static final class FlatButton extends JButton {
        FlatButton(String text) {
            super(text);
            setFont(MONO);
            setForeground(FG_COLOR);
            setFocusPainted(false);
            setFocusable(false);
            setContentAreaFilled(false);
            setBorderPainted(false);
            setOpaque(false);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        }

        @Override
        protected void paintComponent(Graphics g) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING,
                    RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(getModel().isPressed() ? BTN_BG_PRESSED : BTN_BG);
            g2.fillRect(0, 0, w, h);
            g2.setColor(FG_COLOR);
            g2.setStroke(new BasicStroke(1f));
            g2.drawRect(0, 0, w - 1, h - 1);

            String text = getText();
            if (text != null) {
                g2.setFont(getFont());
                g2.setColor(FG_COLOR);
                FontMetrics fm = g2.getFontMetrics();
                int x = (w - fm.stringWidth(text)) / 2;
                int y = (h - fm.getHeight()) / 2 + fm.getAscent();
                g2.drawString(text, x, y);
            }
            g2.dispose();
        }
    }

    /** Текстовый блок с переносом слов (аналог TextView с wrap_content). */
    private static final class WrapLabel extends JComponent {
        private final int maxWidth;
        private final java.util.List<String> lines = new java.util.ArrayList<>();
        private String text = "";
        private Color color = STATUS_COLOR;

        WrapLabel(int maxWidth) {
            this.maxWidth = maxWidth;
            setFont(MONO);
            setForeground(color);
            setOpaque(false);
            setFocusable(false);
        }

        void setStatusText(String text, Color color) {
            this.text = text == null ? "" : text;
            this.color = color == null ? STATUS_COLOR : color;
            setForeground(this.color);
            rebuildLines();
            revalidate();
            repaint();
        }

        private void rebuildLines() {
            lines.clear();
            FontMetrics fm = getFontMetrics(getFont());
            String[] paragraphs = this.text.split("\n", -1);
            for (String paragraph : paragraphs) {
                if (paragraph.isEmpty()) {
                    lines.add("");
                    continue;
                }
                String[] words = paragraph.split(" ");
                StringBuilder line = new StringBuilder();
                for (String word : words) {
                    String candidate = line.length() == 0
                            ? word : line + " " + word;
                    if (fm.stringWidth(candidate) <= maxWidth) {
                        line.setLength(0);
                        line.append(candidate);
                        continue;
                    }
                    if (line.length() > 0) {
                        lines.add(line.toString());
                        line.setLength(0);
                    }
                    if (fm.stringWidth(word) <= maxWidth) {
                        line.append(word);
                    } else {
                        breakWord(word, fm);
                    }
                }
                if (line.length() > 0) {
                    lines.add(line.toString());
                }
            }
            if (lines.isEmpty()) lines.add("");
        }

        private void breakWord(String word, FontMetrics fm) {
            StringBuilder chunk = new StringBuilder();
            for (int i = 0; i < word.length(); i++) {
                char ch = word.charAt(i);
                String candidate = chunk.toString() + ch;
                if (fm.stringWidth(candidate) > maxWidth && chunk.length() > 0) {
                    lines.add(chunk.toString());
                    chunk.setLength(0);
                }
                chunk.append(ch);
            }
            if (chunk.length() > 0) {
                lines.add(chunk.toString());
            }
        }

        @Override
        public Dimension getPreferredSize() {
            FontMetrics fm = getFontMetrics(getFont());
            return new Dimension(maxWidth, Math.max(1, lines.size()) * fm.getHeight());
        }

        @Override
        public Dimension getMaximumSize() {
            return new Dimension(maxWidth, getPreferredSize().height);
        }

        @Override
        protected void paintComponent(Graphics g) {
            if (lines.isEmpty()) return;
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                    RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g2.setFont(getFont());
            g2.setColor(getForeground());
            FontMetrics fm = g2.getFontMetrics();
            int y = fm.getAscent();
            for (String line : lines) {
                g2.drawString(line, 0, y);
                y += fm.getHeight();
            }
            g2.dispose();
        }
    }

    /** Баннер «ПРОЙДЕНО: N КМ» с плавным появлением и исчезновением. */
    private static final class BannerLabel extends JComponent {
        private String text = "";
        private float alpha = 1f;

        BannerLabel() {
            setFont(MONO_BANNER);
            setOpaque(false);
            setFocusable(false);
            setVisible(false);
        }

        void setBannerText(String text) {
            this.text = text == null ? "" : text;
            revalidate();
            repaint();
        }

        void setAlpha(float alpha) {
            this.alpha = Math.max(0f, Math.min(1f, alpha));
            repaint();
        }

        @Override
        public Dimension getPreferredSize() {
            FontMetrics fm = getFontMetrics(getFont());
            int w = fm.stringWidth(text) + 56;
            int h = fm.getHeight() + 20;
            return new Dimension(w, h);
        }

        @Override
        protected void paintComponent(Graphics g) {
            if (text.isEmpty() || alpha <= 0f) return;
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            Graphics2D g2 = (Graphics2D) g.create();
            g2.setComposite(AlphaComposite.getInstance(
                    AlphaComposite.SRC_OVER, alpha));
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING,
                    RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                    RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

            g2.setColor(PANEL_BG);
            g2.fillRect(0, 0, w, h);
            g2.setColor(FG_COLOR);
            g2.setStroke(new BasicStroke(2f));
            g2.drawRect(1, 1, w - 3, h - 3);

            g2.setFont(getFont());
            FontMetrics fm = g2.getFontMetrics();
            int x = (w - fm.stringWidth(text)) / 2;
            int y = (h - fm.getHeight()) / 2 + fm.getAscent();
            g2.setColor(FG_COLOR);
            g2.drawString(text, x, y);
            g2.dispose();
        }
    }

    // ==================== Точка входа ====================

    public static void main(String[] args) {
        Locale.setDefault(Locale.US);

        // КРИТИЧНО: подготовить нативную DLL jSerialComm до создания Swing-компонентов
        // и до первого обращения к классу com.fazecast.jSerialComm.SerialPort.
        JSerialCommBootstrap.init();

        SwingUtilities.invokeLater(() -> {
            try {
                UIManager.setLookAndFeel(
                        UIManager.getCrossPlatformLookAndFeelClassName());
            } catch (Exception ignored) {
            }
            new Main().setVisible(true);
        });
    }
}
