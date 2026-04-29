import com.huawei.hosscrcpy.api.HosRemoteConfig;
import com.huawei.hosscrcpy.api.HosRemoteDevice;
import com.huawei.hosscrcpy.api.ScreenCapCallback;
import com.huawei.hosscrcpy.api.Size;

import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JButton;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JTextField;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.WindowConstants;
import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.MouseListener;
import java.awt.event.MouseMotionListener;
import java.awt.event.MouseWheelEvent;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class HypiumStandalone {
    private static final String DEFAULT_HDC = "C:/Program Files/hdc/hdc.exe";
    private static final String SCRCPY_RESOURCE = "libscrcpy/libscrcpy_server_unix_6.5-20260313.z.so";
    private static final String DEVICE_SCRCPY_SERVER = "/data/local/tmp/libscreen_casting.z.so";

    public static void main(String[] args) throws Exception {
        configureJavaCppCache();
        if (args.length == 0) {
            SwingUtilities.invokeLater(() -> new ControlWindow().open());
            return;
        }
        Options options = Options.parse(args);
        Session session = new Session(options, null, null);
        Runtime.getRuntime().addShutdownHook(new Thread(session::stop, "hypium-cleanup"));
        session.start();
        session.awaitClosed();
    }

    private static void startCapture(Options options, StatusSink statusSink, WindowSink windowSink) throws Exception {
        HosRemoteConfig config = new HosRemoteConfig(options.sn);
        config.setHdcPath(options.hdcPath);
        config.setScale(options.scale);
        config.setFrameRate(options.frameRate);
        config.setBitRate(options.hosBitRate());
        config.setIFrameInterval(options.iframeInterval);
        report(statusSink, "[INFO] Capture params: " + config.getParams());

        MirrorWindow window = new MirrorWindow(new HosRemoteDevice(config), options);
        if (windowSink != null) {
            windowSink.setWindow(window);
        }
        AtomicLong chunks = new AtomicLong();
        AtomicLong bytes = new AtomicLong();

        cleanupUitestState(options.hdcPath);
        ensureScrcpyServer(options);
        report(statusSink, "[3/3] Opening standalone mirror window...");
        window.open();
        int attempt = 1;
        try {
            while (window.isOpen() && !Thread.currentThread().isInterrupted()) {
                HosRemoteDevice device = new HosRemoteDevice(config);
                window.setInputEnabled(false);
                window.setDevice(device);
                CountDownLatch streamEnded = new CountDownLatch(1);
                AtomicBoolean streamReady = new AtomicBoolean(false);

                report(statusSink, "[1/3] Starting HosRemoteDevice capture..." + (attempt > 1 ? " reconnect #" + attempt : ""));
                device.startCaptureScreen(new ScreenCapCallback() {
                    @Override
                    public void onReady() {
                        streamReady.set(true);
                        window.setInputEnabled(true);
                        report(statusSink, "[2/3] Device stream is ready.");
                    }

                    @Override
                    public void onData(ByteBuffer buffer) {
                        byte[] data = new byte[buffer.remaining()];
                        buffer.get(data);
                        if (data.length > 0) {
                            long chunkIndex = chunks.incrementAndGet();
                            long totalBytes = bytes.addAndGet(data.length);
                            if (chunkIndex <= 5) {
                                System.out.printf(
                                        "[H264] chunk=%d bytes=%d total=%d first=%s%n",
                                        chunkIndex,
                                        data.length,
                                        totalBytes,
                                        firstBytes(data)
                                );
                            }
                            window.decode(data);
                        }
                    }

                    @Override
                    public void onException(Throwable throwable) {
                        throwable.printStackTrace(System.err);
                        report(statusSink, "[WARN] Video channel closed: " + throwable.getMessage());
                        window.setInputEnabled(false);
                        streamEnded.countDown();
                    }
                });

                while (window.isOpen() && !Thread.currentThread().isInterrupted()) {
                    if (streamEnded.await(500, TimeUnit.MILLISECONDS)) {
                        break;
                    }
                }

                window.setInputEnabled(false);
                try {
                    device.stopCaptureScreen(false);
                } catch (Throwable ignored) {
                }

                if (!window.isOpen() || Thread.currentThread().isInterrupted()) {
                    break;
                }
                report(statusSink, streamReady.get()
                        ? "[INFO] Reconnecting video stream..."
                        : "[INFO] Retrying video stream...");
                Thread.sleep(2500);
                attempt++;
            }
        } finally {
            window.setInputEnabled(false);
            if (windowSink != null) {
                windowSink.setWindow(null);
            }
            cleanupUitestState(options.hdcPath);
        }
    }

    private static void ensureScrcpyServer(Options options) throws IOException, InterruptedException {
        Path cacheDir = Path.of("standalone", ".hypium-cache").toAbsolutePath();
        Files.createDirectories(cacheDir);
        Path localServer = cacheDir.resolve("libscreen_casting.z.so");
        try (InputStream input = HypiumStandalone.class.getClassLoader().getResourceAsStream(SCRCPY_RESOURCE)) {
            if (input == null) {
                throw new IOException("Missing scrcpy resource: " + SCRCPY_RESOURCE);
            }
            Files.copy(input, localServer, StandardCopyOption.REPLACE_EXISTING);
        }
        List<String> output = runCommand(
                options.hdcPath,
                "-t",
                options.sn,
                "file",
                "send",
                localServer.toString(),
                DEVICE_SCRCPY_SERVER
        );
        System.out.println("[INFO] Installed scrcpy server: " + String.join(" ", output));
    }

    private static void report(StatusSink statusSink, String message) {
        System.out.println(message);
        if (statusSink != null) {
            statusSink.setStatus(message);
        }
    }

    private interface StatusSink {
        void setStatus(String message);
    }

    private interface WindowSink {
        void setWindow(MirrorWindow window);
    }

    private static void configureJavaCppCache() throws IOException {
        if (System.getProperty("org.bytedeco.javacpp.cachedir") != null) {
            return;
        }
        Path cacheDir = Path.of("standalone", ".javacpp-cache").toAbsolutePath();
        Files.createDirectories(cacheDir);
        System.setProperty("org.bytedeco.javacpp.cachedir", cacheDir.toString());
    }

    private static void cleanupUitestState(String hdcPath) {
        try {
            List<String> psLines = runCommand(hdcPath, "shell", "ps -ef | grep -E 'uitest|screen_casting|scrcpy'");
            List<String> pids = new ArrayList<>();
            for (String line : psLines) {
                if (!line.contains("uitest start-daemon singleness") || line.contains("grep")) {
                    continue;
                }
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 2) {
                    pids.add(parts[1]);
                }
            }
            if (!pids.isEmpty()) {
                List<String> command = new ArrayList<>();
                command.add("shell");
                command.add("kill");
                command.add("-9");
                command.addAll(pids);
                runCommand(hdcPath, command.toArray(String[]::new));
                System.out.println("[CLEANUP] Killed stale uitest daemon processes: " + String.join(" ", pids));
            }

            List<String> fports = runCommand(hdcPath, "fport", "ls");
            for (String line : fports) {
                if (!line.contains("[Forward]")) {
                    continue;
                }
                if (!line.contains("localabstract:scrcpy_grpc_socket") && !line.contains("localabstract:uitest_socket")) {
                    continue;
                }
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 3) {
                    runCommand(hdcPath, "fport", "rm", parts[1], parts[2]);
                    System.out.println("[CLEANUP] Removed stale forward: " + parts[1] + " -> " + parts[2]);
                }
            }
        } catch (Exception exc) {
            System.err.println("[WARN] Cleanup failed: " + exc.getMessage());
        }
    }

    private static List<String> runCommand(String executable, String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add(executable);
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        process.waitFor();
        return output.lines().toList();
    }

    private static String firstBytes(byte[] data) {
        int limit = Math.min(data.length, 16);
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < limit; i++) {
            if (i > 0) {
                builder.append(' ');
            }
            builder.append(String.format("%02x", data[i] & 0xff));
        }
        return builder.toString();
    }

    private static final class Session {
        private final Options options;
        private final StatusSink statusSink;
        private final Runnable onClosed;
        private final CountDownLatch closed = new CountDownLatch(1);
        private volatile Thread worker;
        private volatile MirrorWindow window;

        Session(Options options, StatusSink statusSink, Runnable onClosed) {
            this.options = options;
            this.statusSink = statusSink;
            this.onClosed = onClosed;
        }

        void start() {
            worker = new Thread(() -> {
                try {
                    startCapture(options, statusSink, activeWindow -> window = activeWindow);
                } catch (Throwable exc) {
                    exc.printStackTrace(System.err);
                    report(statusSink, "[ERROR] " + exc.getMessage());
                } finally {
                    closed.countDown();
                    if (statusSink != null) {
                        statusSink.setStatus("[INFO] Disconnected");
                    }
                    if (onClosed != null) {
                        SwingUtilities.invokeLater(onClosed);
                    }
                }
            }, "hypium-session");
            worker.start();
        }

        void stop() {
            MirrorWindow activeWindow = window;
            if (activeWindow != null) {
                activeWindow.close();
            }
            cleanupUitestState(options.hdcPath);
            Thread current = worker;
            if (current != null) {
                current.interrupt();
            }
        }

        void awaitClosed() throws InterruptedException {
            closed.await();
        }
    }

    private static final class ControlWindow {
        private final JFrame frame = new JFrame("Hypium Mirror");
        private final JTextField hdcPath = new JTextField(resolveDefaultHdc(), 36);
        private final JPanel deviceCards = new JPanel();
        private final List<DeviceInfo> devices = new ArrayList<>();
        private final JSpinner scale = new JSpinner(new SpinnerNumberModel(1, 1, 4, 1));
        private final JSpinner frameRate = new JSpinner(new SpinnerNumberModel(120, 1, 120, 1));
        private final JSpinner bitRate = new JSpinner(new SpinnerNumberModel(30, 1, 200, 1));
        private final JSpinner iframeInterval = new JSpinner(new SpinnerNumberModel(2000, 1, 10000, 1));
        private final JSpinner maxWidth = new JSpinner(new SpinnerNumberModel(660, 240, 1320, 20));
        private final JSpinner wheelSpeed = new JSpinner(new SpinnerNumberModel(0.5, 0.1, 3.0, 0.1));
        private final JSpinner deviceWidth = new JSpinner(new SpinnerNumberModel(1320, 0, 10000, 1));
        private final JSpinner deviceHeight = new JSpinner(new SpinnerNumberModel(2120, 0, 10000, 1));
        private final JLabel status = new JLabel("Ready");
        private final JButton refresh = new JButton("刷新设备");
        private final JButton wireless = new JButton("无线连接");
        private final JButton connect = new JButton("连接");
        private final JButton disconnect = new JButton("断开");
        private final ExecutorService uiExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "hypium-control");
            thread.setDaemon(true);
            return thread;
        });
        private volatile Session session;
        private String selectedSn = "";
        private boolean closingControlWindow = false;

        void open() {
            configureDeviceCards();
            disconnect.setEnabled(false);
            styleButton(refresh, false);
            styleButton(wireless, false);
            styleButton(connect, true);
            styleButton(disconnect, false);
            refresh.addActionListener(event -> refreshDevices());
            wireless.addActionListener(event -> connectWireless());
            connect.addActionListener(event -> connect());
            disconnect.addActionListener(event -> disconnect());

            JPanel root = new JPanel(new BorderLayout(0, 16));
            root.setBackground(new Color(245, 247, 250));
            root.setBorder(BorderFactory.createEmptyBorder(18, 22, 16, 22));
            root.add(createHeader(), BorderLayout.NORTH);
            root.add(createContent(), BorderLayout.CENTER);

            frame.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
            frame.add(root, BorderLayout.CENTER);
            frame.add(createStatusBar(), BorderLayout.SOUTH);
            frame.addWindowListener(new java.awt.event.WindowAdapter() {
                @Override
                public void windowClosing(java.awt.event.WindowEvent event) {
                    closingControlWindow = true;
                }

                @Override
                public void windowClosed(java.awt.event.WindowEvent event) {
                    closingControlWindow = true;
                    disconnect();
                    uiExecutor.shutdownNow();
                }
            });
            frame.setMinimumSize(new Dimension(980, 640));
            frame.setSize(new Dimension(1080, 700));
            frame.setLocationRelativeTo(null);
            frame.setVisible(true);
            refreshDevices();
        }

        private void configureDeviceCards() {
            deviceCards.setLayout(new BoxLayout(deviceCards, BoxLayout.Y_AXIS));
            deviceCards.setBackground(new Color(245, 247, 250));
        }

        private JPanel createHeader() {
            JPanel header = new JPanel(new BorderLayout(16, 0));
            header.setOpaque(false);

            JLabel icon = new JLabel("▯");
            icon.setOpaque(true);
            icon.setBackground(new Color(16, 153, 86));
            icon.setForeground(Color.WHITE);
            icon.setHorizontalAlignment(JLabel.CENTER);
            icon.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 24));
            icon.setPreferredSize(new Dimension(44, 44));

            JPanel titleBlock = new JPanel(new GridBagLayout());
            titleBlock.setOpaque(false);
            addHeaderText(titleBlock, "设备投屏", 0, true);
            addHeaderText(titleBlock, "HarmonyOS 实时镜像与控制", 1, false);

            JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 12, 0));
            left.setOpaque(false);
            left.add(icon);
            left.add(titleBlock);
            header.add(left, BorderLayout.WEST);

            JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 4));
            actions.setOpaque(false);
            actions.add(wireless);
            actions.add(refresh);
            header.add(actions, BorderLayout.EAST);
            return header;
        }

        private void addHeaderText(JPanel panel, String text, int row, boolean title) {
            JLabel label = new JLabel(text);
            label.setFont(label.getFont().deriveFont(title ? Font.BOLD : Font.PLAIN, title ? 22.0f : 12.0f));
            label.setForeground(title ? new Color(18, 24, 38) : new Color(105, 114, 128));
            GridBagConstraints constraints = constraints(0, row);
            constraints.insets = new Insets(row == 0 ? 0 : 3, 0, 0, 0);
            panel.add(label, constraints);
        }

        private JPanel createContent() {
            JPanel content = new JPanel(new BorderLayout(18, 0));
            content.setOpaque(false);
            content.add(createDeviceSection(), BorderLayout.CENTER);
            content.add(createSettingsSection(), BorderLayout.EAST);
            return content;
        }

        private JPanel createDeviceSection() {
            JPanel section = cardPanel(new BorderLayout(0, 14));
            section.setPreferredSize(new Dimension(680, 520));

            JPanel title = new JPanel(new BorderLayout());
            title.setOpaque(false);
            JLabel heading = new JLabel("设备列表");
            heading.setFont(heading.getFont().deriveFont(Font.BOLD, 16.0f));
            heading.setForeground(new Color(18, 24, 38));
            title.add(heading, BorderLayout.WEST);
            section.add(title, BorderLayout.NORTH);

            JScrollPane scrollPane = new JScrollPane(deviceCards);
            scrollPane.setBorder(BorderFactory.createEmptyBorder());
            scrollPane.getViewport().setBackground(new Color(245, 247, 250));
            section.add(scrollPane, BorderLayout.CENTER);
            return section;
        }

        private JPanel createSettingsSection() {
            JPanel section = cardPanel(new GridBagLayout());
            section.setPreferredSize(new Dimension(310, 520));
            int row = 0;
            row = addSectionTitle(section, row, "投屏配置");
            row = addSettingRow(section, row, "HDC", hdcPath);
            row = addSettingRow(section, row, "Scale", scale);
            row = addSettingRow(section, row, "帧率", frameRate);
            row = addSettingRow(section, row, "码率(M)", bitRate);
            row = addSettingRow(section, row, "I帧间隔", iframeInterval);
            row = addSettingRow(section, row, "显示宽度", maxWidth);
            row = addSettingRow(section, row, "滚轮速度", wheelSpeed);
            row = addSettingRow(section, row, "设备宽", deviceWidth);
            row = addSettingRow(section, row, "设备高", deviceHeight);

            JPanel actions = new JPanel(new GridBagLayout());
            actions.setOpaque(false);
            GridBagConstraints connectConstraints = constraints(0, 0);
            connectConstraints.fill = GridBagConstraints.HORIZONTAL;
            connectConstraints.weightx = 1.0;
            actions.add(connect, connectConstraints);
            GridBagConstraints disconnectConstraints = constraints(0, 1);
            disconnectConstraints.fill = GridBagConstraints.HORIZONTAL;
            disconnectConstraints.weightx = 1.0;
            actions.add(disconnect, disconnectConstraints);

            GridBagConstraints actionConstraints = constraints(0, row);
            actionConstraints.fill = GridBagConstraints.HORIZONTAL;
            actionConstraints.weightx = 1.0;
            actionConstraints.insets = new Insets(18, 0, 0, 0);
            section.add(actions, actionConstraints);
            return section;
        }

        private JPanel createStatusBar() {
            JPanel bar = new JPanel(new BorderLayout());
            bar.setBackground(Color.WHITE);
            bar.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(1, 0, 0, 0, new Color(228, 231, 236)),
                    BorderFactory.createEmptyBorder(8, 22, 8, 22)
            ));
            status.setForeground(new Color(87, 97, 114));
            bar.add(status, BorderLayout.WEST);
            return bar;
        }

        private JPanel cardPanel(java.awt.LayoutManager layout) {
            JPanel panel = new JPanel(layout);
            panel.setBackground(Color.WHITE);
            panel.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createLineBorder(new Color(224, 228, 234)),
                    BorderFactory.createEmptyBorder(18, 20, 18, 20)
            ));
            return panel;
        }

        private int addSectionTitle(JPanel panel, int row, String text) {
            JLabel label = new JLabel(text);
            label.setFont(label.getFont().deriveFont(Font.BOLD, 16.0f));
            label.setForeground(new Color(18, 24, 38));
            GridBagConstraints constraints = constraints(0, row);
            constraints.fill = GridBagConstraints.HORIZONTAL;
            constraints.weightx = 1.0;
            constraints.insets = new Insets(0, 0, 12, 0);
            panel.add(label, constraints);
            return row + 1;
        }

        private int addSettingRow(JPanel panel, int row, String labelText, java.awt.Component value) {
            JLabel label = new JLabel(labelText);
            label.setForeground(new Color(85, 94, 110));
            GridBagConstraints labelConstraints = constraints(0, row);
            labelConstraints.insets = new Insets(7, 0, 3, 0);
            labelConstraints.fill = GridBagConstraints.HORIZONTAL;
            labelConstraints.weightx = 1.0;
            panel.add(label, labelConstraints);

            GridBagConstraints valueConstraints = constraints(0, row + 1);
            valueConstraints.insets = new Insets(0, 0, 7, 0);
            valueConstraints.fill = GridBagConstraints.HORIZONTAL;
            valueConstraints.weightx = 1.0;
            panel.add(value, valueConstraints);
            return row + 2;
        }

        private void styleButton(JButton button, boolean primary) {
            button.setFocusPainted(false);
            button.setFont(button.getFont().deriveFont(Font.BOLD, 12.0f));
            button.setBorder(BorderFactory.createEmptyBorder(8, 14, 8, 14));
            button.setBackground(primary ? new Color(22, 102, 255) : new Color(239, 242, 246));
            button.setForeground(primary ? Color.WHITE : new Color(34, 43, 57));
        }

        private int addRow(JPanel panel, int row, String label, java.awt.Component value, java.awt.Component extra) {
            panel.add(new JLabel(label), constraints(0, row));
            GridBagConstraints valueConstraints = constraints(1, row);
            valueConstraints.fill = GridBagConstraints.HORIZONTAL;
            valueConstraints.weightx = 1.0;
            panel.add(value, valueConstraints);
            if (extra != null) {
                panel.add(extra, constraints(2, row));
            }
            return row + 1;
        }

        private int addDeviceCards(JPanel panel, int row) {
            JScrollPane scrollPane = new JScrollPane(deviceCards);
            scrollPane.setBorder(BorderFactory.createEmptyBorder());
            scrollPane.setPreferredSize(new Dimension(760, 180));
            GridBagConstraints constraints = constraints(0, row);
            constraints.gridwidth = 3;
            constraints.fill = GridBagConstraints.BOTH;
            constraints.weightx = 1.0;
            panel.add(scrollPane, constraints);
            return row + 1;
        }

        private GridBagConstraints constraints(int x, int y) {
            GridBagConstraints constraints = new GridBagConstraints();
            constraints.gridx = x;
            constraints.gridy = y;
            constraints.insets = new Insets(4, 4, 4, 4);
            constraints.anchor = GridBagConstraints.WEST;
            return constraints;
        }

        private void refreshDevices() {
            setStatus("Refreshing devices...");
            refresh.setEnabled(false);
            uiExecutor.execute(() -> {
                try {
                    List<DeviceInfo> targets = listTargetInfos(currentHdcPath());
                    SwingUtilities.invokeLater(() -> {
                        setDeviceInfos(targets);
                        if (targets.isEmpty()) {
                            setStatus("No HDC device found");
                        } else {
                            setStatus("Found " + targets.size() + " device(s)");
                        }
                    });
                } catch (Exception exc) {
                    SwingUtilities.invokeLater(() -> setStatus("Refresh failed: " + exc.getMessage()));
                } finally {
                    SwingUtilities.invokeLater(() -> refresh.setEnabled(true));
                }
            });
        }

        private void connectWireless() {
            String target = JOptionPane.showInputDialog(
                    frame,
                    "输入无线设备地址，例如 192.168.2.19:8710",
                    "无线连接",
                    JOptionPane.PLAIN_MESSAGE
            );
            if (target == null || target.trim().isEmpty()) {
                return;
            }
            String address = target.trim();
            setStatus("Connecting " + address + " ...");
            wireless.setEnabled(false);
            uiExecutor.execute(() -> {
                try {
                    List<String> output = runCommand(currentHdcPath(), "tconn", address);
                    SwingUtilities.invokeLater(() -> {
                        setStatus(String.join(" ", output));
                        refreshDevices();
                    });
                } catch (Exception exc) {
                    SwingUtilities.invokeLater(() -> setStatus("Wireless connect failed: " + exc.getMessage()));
                } finally {
                    SwingUtilities.invokeLater(() -> wireless.setEnabled(true));
                }
            });
        }

        private void setDeviceInfos(List<DeviceInfo> infos) {
            devices.clear();
            devices.addAll(infos);
            if (infos.isEmpty()) {
                selectedSn = "";
            } else if (selectedSn.isBlank() || infos.stream().noneMatch(info -> info.sn.equals(selectedSn))) {
                selectedSn = infos.get(0).sn;
            }
            renderDeviceCards();
        }

        private void renderDeviceCards() {
            deviceCards.removeAll();
            for (int i = 0; i < devices.size(); i++) {
                DeviceInfo info = devices.get(i);
                deviceCards.add(createDeviceCard(info));
                if (i + 1 < devices.size()) {
                    deviceCards.add(javax.swing.Box.createVerticalStrut(12));
                }
            }
            deviceCards.revalidate();
            deviceCards.repaint();
        }

        private JPanel createDeviceCard(DeviceInfo info) {
            boolean selected = info.sn.equals(selectedSn);
            JPanel card = new JPanel(new BorderLayout(12, 0));
            card.setBackground(Color.WHITE);
            card.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(0, 0, 1, 0, selected ? new Color(22, 102, 255) : new Color(230, 234, 240)),
                    BorderFactory.createEmptyBorder(12, 14, 12, 14)
            ));
            card.setMaximumSize(new Dimension(Integer.MAX_VALUE, 76));
            card.setAlignmentX(java.awt.Component.LEFT_ALIGNMENT);

            JLabel icon = new JLabel("▯", JLabel.CENTER);
            icon.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 22));
            icon.setForeground(new Color(0, 102, 255));
            icon.setPreferredSize(new Dimension(42, 42));
            icon.setOpaque(true);
            icon.setBackground(new Color(235, 250, 246));
            card.add(icon, BorderLayout.WEST);

            JPanel details = new JPanel(new GridBagLayout());
            details.setOpaque(false);
            addListCell(details, 0, info.displayName(), info.sn, 170);
            addListCell(details, 1, info.type, "连接方式", 90);
            addListCell(details, 2, info.statusText(), "设备状态", 90);
            addListCell(details, 3, intValue(deviceWidth) + " × " + intValue(deviceHeight), "分辨率", 120);
            addListCell(details, 4, info.deviceNo, "设备编号", 90);
            card.add(details, BorderLayout.CENTER);

            boolean activeSession = session != null;
            boolean activeDevice = activeSession && info.sn.equals(selectedSn);
            JButton start = new JButton(activeDevice ? "投屏中" : "开始投屏");
            start.setEnabled(!activeSession);
            styleButton(start, true);
            start.setPreferredSize(new Dimension(92, 38));
            start.addActionListener(event -> {
                selectedSn = info.sn;
                renderDeviceCards();
                connect();
            });
            card.add(start, BorderLayout.EAST);

            MouseAdapter selector = new MouseAdapter() {
                @Override
                public void mouseClicked(MouseEvent event) {
                    selectedSn = info.sn;
                    renderDeviceCards();
                }
            };
            card.addMouseListener(selector);
            icon.addMouseListener(selector);
            details.addMouseListener(selector);
            return card;
        }

        private void addListCell(JPanel panel, int column, String main, String sub, int width) {
            JPanel cell = new JPanel(new GridBagLayout());
            cell.setOpaque(false);
            cell.setPreferredSize(new Dimension(width, 44));

            JLabel mainLabel = new JLabel(main);
            mainLabel.setFont(mainLabel.getFont().deriveFont(Font.BOLD, 13.0f));
            mainLabel.setForeground(new Color(18, 24, 38));
            GridBagConstraints mainConstraints = constraints(0, 0);
            mainConstraints.insets = new Insets(0, 0, 2, 0);
            mainConstraints.anchor = GridBagConstraints.WEST;
            cell.add(mainLabel, mainConstraints);

            JLabel subLabel = new JLabel(sub);
            subLabel.setFont(subLabel.getFont().deriveFont(Font.PLAIN, 11.0f));
            subLabel.setForeground(new Color(105, 114, 128));
            GridBagConstraints subConstraints = constraints(0, 1);
            subConstraints.anchor = GridBagConstraints.WEST;
            cell.add(subLabel, subConstraints);

            GridBagConstraints cellConstraints = constraints(column, 0);
            cellConstraints.insets = new Insets(0, 0, 0, 18);
            panel.add(cell, cellConstraints);
        }

        private void addDetail(JPanel panel, int x, int y, String text, boolean title) {
            JLabel label = new JLabel(text);
            label.setFont(label.getFont().deriveFont(title ? Font.BOLD : Font.PLAIN, title ? 16.0f : 12.0f));
            GridBagConstraints constraints = constraints(x, y);
            constraints.insets = new Insets(4, 8, 4, 28);
            panel.add(label, constraints);
        }

        private String badge(String text) {
            return "  " + text + "  ";
        }

        private void connect() {
            String sn = selectedDevice();
            if (sn.isBlank()) {
                setStatus("请选择设备");
                return;
            }
            Options options = new Options(
                    sn,
                    currentHdcPath(),
                    intValue(scale),
                    intValue(frameRate),
                    intValue(bitRate),
                    intValue(iframeInterval),
                    intValue(deviceWidth),
                    intValue(deviceHeight),
                    intValue(maxWidth),
                    doubleValue(wheelSpeed)
            );
            connect.setEnabled(false);
            disconnect.setEnabled(true);
            session = new Session(
                    options,
                    message -> SwingUtilities.invokeLater(() -> setStatus(message)),
                    this::onSessionClosed
            );
            session.start();
            frame.setState(JFrame.ICONIFIED);
            renderDeviceCards();
        }

        private void disconnect() {
            Session current = session;
            session = null;
            if (current != null) {
                current.stop();
            }
            connect.setEnabled(true);
            disconnect.setEnabled(false);
            setStatus("Disconnected");
            if (!closingControlWindow) {
                restoreControlWindow();
            }
            renderDeviceCards();
        }

        private void onSessionClosed() {
            session = null;
            connect.setEnabled(true);
            disconnect.setEnabled(false);
            if (!closingControlWindow) {
                restoreControlWindow();
            }
            renderDeviceCards();
        }

        private void restoreControlWindow() {
            frame.setVisible(true);
            frame.setState(JFrame.NORMAL);
            frame.toFront();
            frame.requestFocus();
        }

        private String currentHdcPath() {
            String value = hdcPath.getText().trim();
            return value.isEmpty() ? "hdc" : value;
        }

        private String selectedDevice() {
            return selectedSn;
        }

        private int intValue(JSpinner spinner) {
            return ((Number) spinner.getValue()).intValue();
        }

        private double doubleValue(JSpinner spinner) {
            return ((Number) spinner.getValue()).doubleValue();
        }

        private void setStatus(String message) {
            status.setText(message);
        }

        private static String resolveDefaultHdc() {
            return Files.isRegularFile(Path.of(DEFAULT_HDC)) ? DEFAULT_HDC : "hdc";
        }

        private static List<DeviceInfo> listTargetInfos(String hdcPath) throws IOException, InterruptedException {
            List<String> lines = runCommand(hdcPath, "list", "targets", "-v");
            List<DeviceInfo> targets = new ArrayList<>();
            for (String line : lines) {
                String value = line.trim();
                if (value.isEmpty()
                        || value.contains("Empty")
                        || value.toLowerCase().contains("target")) {
                    continue;
                }
                String[] parts = value.split("\\s+");
                if (parts.length < 1) {
                    continue;
                }
                String type = parts.length > 1 ? parts[1] : "HDC";
                if ("UART".equalsIgnoreCase(type)) {
                    continue;
                }
                String status = parts.length > 2 ? parts[2] : "OK";
                if (!isUsableDeviceStatus(status)) {
                    continue;
                }
                targets.add(new DeviceInfo(parts[0], type, status, "dev" + (targets.size() + 1)));
            }
            return targets;
        }

        private static boolean isUsableDeviceStatus(String status) {
            return "Connected".equalsIgnoreCase(status)
                    || "OK".equalsIgnoreCase(status)
                    || "Ready".equalsIgnoreCase(status);
        }
    }

    private static final class DeviceInfo {
        final String sn;
        final String type;
        final String status;
        final String deviceNo;

        DeviceInfo(String sn, String type, String status, String deviceNo) {
            this.sn = sn;
            this.type = type;
            this.status = status;
            this.deviceNo = deviceNo;
        }

        String displayName() {
            return "Harmony 设备";
        }

        String statusText() {
            return "Connected".equalsIgnoreCase(status) ? "OK" : status;
        }
    }

    private static final class MirrorWindow {
        private volatile HosRemoteDevice device;
        private final Options options;
        private final JFrame frame = new JFrame("Hypium Standalone Mirror");
        private final JLabel label;
        private final Object decoder;
        private final Method decodeMethod;
        private final Method getImageMethod;
        private final Timer frameSizeTimer;
        private final CountDownLatch closed = new CountDownLatch(1);
        private final ExecutorService inputExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "hypium-input");
            thread.setDaemon(true);
            return thread;
        });
        private volatile int videoWidth = 1;
        private volatile int videoHeight = 1;
        private volatile int cachedDeviceWidth;
        private volatile int cachedDeviceHeight;
        private boolean frameSized = false;
        private volatile boolean open = true;
        private volatile boolean inputEnabled = false;
        private final AtomicLong decodedFrames = new AtomicLong();
        private HosRemoteDevice gestureDevice;
        private boolean nativeGestureActive;

        MirrorWindow(HosRemoteDevice device, Options options) throws ReflectiveOperationException {
            this.device = device;
            this.options = options;
            Class<?> labelClass = Class.forName("com.huawei.hypium.utils.Ooo0oooo.O0OoOOo0");
            this.label = JLabel.class.cast(labelClass.getDeclaredConstructor().newInstance());
            labelClass.getMethod("o0O000Oo", boolean.class).invoke(label, true);
            this.getImageMethod = labelClass.getMethod("Oo0OOOOo");
            Class<?> decoderClass = Class.forName("com.huawei.hypium.utils.OoO00oo0.o0O000Oo");
            this.decoder = decoderClass.getDeclaredConstructor(labelClass).newInstance(label);
            this.decodeMethod = decoderClass.getMethod("o0O000Oo", byte[].class);
            this.frameSizeTimer = new Timer(100, event -> resizeToFirstFrame());
            this.cachedDeviceWidth = options.deviceWidth;
            this.cachedDeviceHeight = options.deviceHeight;
            removePluginMouseHandlers();
            label.setFocusable(true);
            frame.setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
            frame.setLayout(new BorderLayout());
            frame.add(label, BorderLayout.CENTER);
            frame.addWindowListener(new java.awt.event.WindowAdapter() {
                @Override
                public void windowClosed(java.awt.event.WindowEvent event) {
                    close();
                }
            });

            MouseAdapter mouse = new MouseAdapter() {
                @Override
                public void mousePressed(MouseEvent event) {
                    label.requestFocusInWindow();
                    int[] point = mapPoint(event.getX(), event.getY());
                    submitInput(() -> touchDown(point[0], point[1]));
                }

                @Override
                public void mouseDragged(MouseEvent event) {
                    int[] point = mapPoint(event.getX(), event.getY());
                    submitInput(() -> touchMove(point[0], point[1]));
                }

                @Override
                public void mouseReleased(MouseEvent event) {
                    int[] point = mapPoint(event.getX(), event.getY());
                    submitInput(() -> touchUp(point[0], point[1]));
                }

                @Override
                public void mouseWheelMoved(MouseWheelEvent event) {
                    int[] point = mapPoint(event.getX(), event.getY());
                    int deviceHeight = currentDeviceHeight();
                    int delta = Math.max(1, (int) Math.round(deviceHeight / 8.0 * options.wheelSpeed));
                    int direction = event.getWheelRotation() > 0 ? 1 : -1;
                    int startY = clamp(point[1] + direction * delta / 2, 0, deviceHeight - 1);
                    int endY = clamp(point[1] - direction * delta / 2, 0, deviceHeight - 1);
                    int x = point[0];
                    submitInput(() -> wheelSwipe(x, startY, endY));
                }
            };
            label.addMouseListener(mouse);
            label.addMouseMotionListener(mouse);
            label.addMouseWheelListener(mouse);
            label.addKeyListener(new KeyAdapter() {
                @Override
                public void keyTyped(KeyEvent event) {
                    if (event.isControlDown() || event.isAltDown() || event.isMetaDown()) {
                        return;
                    }
                    char typed = event.getKeyChar();
                    if (typed == KeyEvent.CHAR_UNDEFINED || Character.isISOControl(typed)) {
                        return;
                    }
                    submitInput(() -> sendText(String.valueOf(typed)));
                    event.consume();
                }

                @Override
                public void keyPressed(KeyEvent event) {
                    String keyEvent = keyEventName(event);
                    if (keyEvent == null) {
                        return;
                    }
                    submitInput(() -> sendKeyEvent(keyEvent));
                    event.consume();
                }
            });
        }

        void setDevice(HosRemoteDevice device) {
            this.device = device;
        }

        void setInputEnabled(boolean inputEnabled) {
            this.inputEnabled = inputEnabled;
            if (!inputEnabled) {
                nativeGestureActive = false;
                gestureDevice = null;
            }
        }

        void open() {
            SwingUtilities.invokeLater(() -> {
                int width = Math.max(240, options.maxWidth);
                int height = cachedDeviceWidth > 0 && cachedDeviceHeight > 0
                        ? Math.max(1, cachedDeviceHeight * width / cachedDeviceWidth)
                        : width * 16 / 9;
                label.setPreferredSize(new Dimension(width, height));
                frame.pack();
                frameSizeTimer.start();
                frame.setVisible(true);
                label.requestFocusInWindow();
            });
            if (cachedDeviceWidth <= 0 || cachedDeviceHeight <= 0) {
                Thread loader = new Thread(() -> {
                    try {
                        Size size = device.getScreenSize(false);
                        cachedDeviceWidth = size.width;
                        cachedDeviceHeight = size.height;
                        System.out.printf("[INFO] Device size: %dx%d%n", cachedDeviceWidth, cachedDeviceHeight);
                    } catch (Throwable exc) {
                        System.err.println("[WARN] Failed to query device size, using video size fallback: " + exc.getMessage());
                    }
                }, "hypium-device-size");
                loader.setDaemon(true);
                loader.start();
            }
        }

        void awaitClosed() throws InterruptedException {
            closed.await();
        }

        boolean isOpen() {
            return open;
        }

        void decode(byte[] data) {
            if (!open) {
                return;
            }
            try {
                decodeMethod.invoke(decoder, data);
            } catch (IllegalAccessException exc) {
                throw new IllegalStateException("Cannot access Hypium decoder", exc);
            } catch (InvocationTargetException exc) {
                Throwable cause = exc.getCause();
                if (cause instanceof RuntimeException runtimeException) {
                    throw runtimeException;
                }
                throw new IllegalStateException("Hypium decoder failed", cause);
            }
        }

        void close() {
            if (!open) {
                return;
            }
            open = false;
            frameSizeTimer.stop();
            inputExecutor.shutdownNow();
            Runnable disposeFrame = () -> {
                if (frame.isDisplayable()) {
                    frame.dispose();
                }
            };
            if (SwingUtilities.isEventDispatchThread()) {
                disposeFrame.run();
            } else {
                SwingUtilities.invokeLater(disposeFrame);
            }
            try {
                device.stopCaptureScreen();
            } catch (Throwable ignored) {
            }
            closed.countDown();
        }

        private void resizeToFirstFrame() {
            BufferedImage image = currentImage();
            if (image == null) {
                return;
            }
            videoWidth = image.getWidth();
            videoHeight = image.getHeight();
            long frameIndex = decodedFrames.incrementAndGet();
            if (frameIndex <= 5) {
                System.out.printf("[FRAME] index=%d size=%dx%d%n", frameIndex, image.getWidth(), image.getHeight());
            }
            if (!frameSized && options.maxWidth > 0) {
                int width = Math.min(options.maxWidth, image.getWidth());
                int height = Math.max(1, image.getHeight() * width / image.getWidth());
                label.setPreferredSize(new Dimension(width, height));
                frame.pack();
                frameSized = true;
            }
        }

        private BufferedImage currentImage() {
            try {
                return (BufferedImage) getImageMethod.invoke(label);
            } catch (IllegalAccessException exc) {
                throw new IllegalStateException("Cannot access Hypium label image", exc);
            } catch (InvocationTargetException exc) {
                Throwable cause = exc.getCause();
                if (cause instanceof RuntimeException runtimeException) {
                    throw runtimeException;
                }
                throw new IllegalStateException("Hypium label image lookup failed", cause);
            }
        }

        private int[] mapPoint(int x, int y) {
            int labelWidth = Math.max(1, label.getWidth());
            int labelHeight = Math.max(1, label.getHeight());
            int deviceWidth = currentDeviceWidth();
            int deviceHeight = currentDeviceHeight();

            int drawWidth = labelWidth;
            int drawHeight = labelHeight;
            int offsetX = 0;
            int offsetY = 0;
            if (videoWidth > 0 && videoHeight > 0) {
                double imageRatio = videoWidth * 1.0 / videoHeight;
                double labelRatio = labelWidth * 1.0 / labelHeight;
                if (labelRatio > imageRatio) {
                    drawHeight = labelHeight;
                    drawWidth = Math.max(1, (int) Math.round(drawHeight * imageRatio));
                    offsetX = (labelWidth - drawWidth) / 2;
                } else {
                    drawWidth = labelWidth;
                    drawHeight = Math.max(1, (int) Math.round(drawWidth / imageRatio));
                    offsetY = (labelHeight - drawHeight) / 2;
                }
            }

            int localX = clamp(x - offsetX, 0, drawWidth - 1);
            int localY = clamp(y - offsetY, 0, drawHeight - 1);
            int mappedX = clamp(localX * deviceWidth / drawWidth, 0, deviceWidth - 1);
            int mappedY = clamp(localY * deviceHeight / drawHeight, 0, deviceHeight - 1);
            return new int[]{mappedX, mappedY};
        }

        private int currentDeviceWidth() {
            return cachedDeviceWidth > 0 ? cachedDeviceWidth : videoWidth * options.scale;
        }

        private int currentDeviceHeight() {
            return cachedDeviceHeight > 0 ? cachedDeviceHeight : videoHeight * options.scale;
        }

        private void removePluginMouseHandlers() {
            for (MouseListener listener : label.getMouseListeners()) {
                label.removeMouseListener(listener);
            }
            for (MouseMotionListener listener : label.getMouseMotionListeners()) {
                label.removeMouseMotionListener(listener);
            }
            for (java.awt.event.MouseWheelListener listener : label.getMouseWheelListeners()) {
                label.removeMouseWheelListener(listener);
            }
        }

        private void submitInput(Runnable action) {
            inputExecutor.execute(() -> {
                try {
                    if (!inputEnabled) {
                        return;
                    }
                    action.run();
                } catch (Throwable exc) {
                    System.err.println("[WARN] Input event failed: " + exc.getMessage());
                }
            });
        }

        private void touchDown(int x, int y) {
            if (!inputEnabled) {
                return;
            }
            HosRemoteDevice active = currentDevice();
            gestureDevice = active;
            nativeGestureActive = isNativeInputReady(active);
            if (nativeGestureActive) {
                active.onTouchDown(x, y);
                if (!isNativeInputReady(active)) {
                    setInputEnabled(false);
                }
            }
        }

        private void touchMove(int x, int y) {
            if (!inputEnabled) {
                return;
            }
            HosRemoteDevice active = currentDevice();
            if (nativeGestureActive && active == gestureDevice) {
                active.onTouchMove(x, y);
                if (!isNativeInputReady(active)) {
                    setInputEnabled(false);
                }
            }
        }

        private void touchUp(int x, int y) {
            if (!inputEnabled) {
                return;
            }
            HosRemoteDevice active = currentDevice();
            if (nativeGestureActive && active == gestureDevice) {
                active.onTouchUp(x, y);
                active.requestIDRFrame();
                if (!isNativeInputReady(active)) {
                    setInputEnabled(false);
                }
            }
            nativeGestureActive = false;
            gestureDevice = null;
        }

        private void wheelSwipe(int x, int startY, int endY) {
            if (!inputEnabled) {
                return;
            }
            HosRemoteDevice active = currentDevice();
            if (isNativeInputReady(active)) {
                active.onTouchDown(x, startY);
                active.onTouchMove(x, endY);
                active.onTouchUp(x, endY);
                active.requestIDRFrame();
                if (isNativeInputReady(active)) {
                    return;
                }
            }
            setInputEnabled(false);
        }

        private HosRemoteDevice currentDevice() {
            return device;
        }

        private boolean isNativeInputReady(HosRemoteDevice active) {
            if (active == null) {
                return false;
            }
            try {
                Field serverField = HosRemoteDevice.class.getDeclaredField("H");
                serverField.setAccessible(true);
                Object server = serverField.get(active);
                if (server == null) {
                    return false;
                }
                Method readyMethod = server.getClass().getDeclaredMethod("b");
                readyMethod.setAccessible(true);
                return Boolean.TRUE.equals(readyMethod.invoke(server));
            } catch (ReflectiveOperationException | RuntimeException exc) {
                return true;
            }
        }

        private void sendText(String text) {
            try {
                runDeviceCommand("shell", "uitest", "uiInput", "text", text);
            } catch (Exception exc) {
                System.err.println("[WARN] Keyboard text input failed: " + exc.getMessage());
            }
        }

        private void sendKeyEvent(String keyEvent) {
            try {
                runDeviceCommand("shell", "uitest", "uiInput", "keyEvent", keyEvent);
            } catch (Exception exc) {
                System.err.println("[WARN] Keyboard key event failed: " + exc.getMessage());
            }
        }

        private void runDeviceCommand(String... args) throws IOException, InterruptedException {
            List<String> command = new ArrayList<>();
            command.add("-t");
            command.add(options.sn);
            command.addAll(List.of(args));
            runCommand(options.hdcPath, command.toArray(String[]::new));
        }

        private String keyEventName(KeyEvent event) {
            return switch (event.getKeyCode()) {
                case KeyEvent.VK_ESCAPE -> "Back";
                case KeyEvent.VK_ENTER -> "2054";
                case KeyEvent.VK_BACK_SPACE -> "2055";
                case KeyEvent.VK_TAB -> "2049";
                case KeyEvent.VK_DELETE -> "2071";
                case KeyEvent.VK_UP -> "2012";
                case KeyEvent.VK_DOWN -> "2013";
                case KeyEvent.VK_LEFT -> "2014";
                case KeyEvent.VK_RIGHT -> "2015";
                case KeyEvent.VK_HOME -> "2081";
                case KeyEvent.VK_END -> "2082";
                case KeyEvent.VK_PAGE_UP -> "2068";
                case KeyEvent.VK_PAGE_DOWN -> "2069";
                default -> null;
            };
        }

        private static int clamp(int value, int min, int max) {
            return Math.min(Math.max(value, min), max);
        }
    }

    private static final class Options {
        final String sn;
        final String hdcPath;
        final int scale;
        final int frameRate;
        final int bitRate;
        final int iframeInterval;
        final int deviceWidth;
        final int deviceHeight;
        final int maxWidth;
        final double wheelSpeed;

        private Options(
                String sn,
                String hdcPath,
                int scale,
                int frameRate,
                int bitRate,
                int iframeInterval,
                int deviceWidth,
                int deviceHeight,
                int maxWidth,
                double wheelSpeed
        ) {
            this.sn = sn;
            this.hdcPath = hdcPath;
            this.scale = scale;
            this.frameRate = frameRate;
            this.bitRate = bitRate;
            this.iframeInterval = iframeInterval;
            this.deviceWidth = deviceWidth;
            this.deviceHeight = deviceHeight;
            this.maxWidth = maxWidth;
            this.wheelSpeed = wheelSpeed;
        }

        int hosBitRate() {
            if (bitRate <= 0) {
                throw new IllegalArgumentException("--bit-rate must be positive");
            }
            if (bitRate >= 1_000_000) {
                return Math.max(1, (int) Math.round(bitRate / 1_048_576.0));
            }
            return bitRate;
        }

        static Options parse(String[] args) throws IOException {
            Map<String, String> values = new HashMap<>();
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                if (!arg.startsWith("--") || i + 1 >= args.length) {
                    throw new IllegalArgumentException(usage());
                }
                values.put(arg, args[++i]);
            }
            String sn = values.get("--sn");
            if (sn == null || sn.isBlank()) {
                throw new IllegalArgumentException(usage());
            }
            String hdc = values.getOrDefault("--hdc", DEFAULT_HDC);
            if (!Files.isRegularFile(Path.of(hdc))) {
                hdc = "hdc";
            }
            return new Options(
                    sn,
                    hdc,
                    parseInt(values, "--scale", 1),
                    parseInt(values, "--frame-rate", 120),
                    parseInt(values, "--bit-rate", 30),
                    parseInt(values, "--iframe-interval", 2000),
                    parseInt(values, "--device-width", 0),
                    parseInt(values, "--device-height", 0),
                    parseInt(values, "--max-width", 660),
                    parseDouble(values, "--wheel-speed", 0.5)
            );
        }

        private static int parseInt(Map<String, String> values, String key, int defaultValue) {
            String value = values.get(key);
            return value == null ? defaultValue : Integer.parseInt(value);
        }

        private static double parseDouble(Map<String, String> values, String key, double defaultValue) {
            String value = values.get(key);
            return value == null ? defaultValue : Double.parseDouble(value);
        }

        private static String usage() {
            return "Usage: HypiumStandalone --sn <device-sn> [--hdc path] [--scale 1] "
                    + "[--device-width 1320 --device-height 2120] [--max-width 660] "
                    + "[--frame-rate 120] [--bit-rate 30] [--iframe-interval 2000] [--wheel-speed 0.5]";
        }
    }
}
