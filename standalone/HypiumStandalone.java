import com.huawei.hosscrcpy.api.HosRemoteConfig;
import com.huawei.hosscrcpy.api.HosRemoteDevice;
import com.huawei.hosscrcpy.api.ScreenCapCallback;
import com.huawei.hosscrcpy.api.Size;

import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JButton;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.WindowConstants;
import javax.swing.table.DefaultTableModel;
import javax.swing.table.JTableHeader;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.MouseListener;
import java.awt.event.MouseMotionListener;
import java.awt.event.MouseWheelEvent;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class HypiumStandalone {
    private static final String DEFAULT_HDC = "C:/Program Files/hdc/hdc.exe";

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

    private static void startCapture(Options options, StatusSink statusSink) throws Exception {
        HosRemoteConfig config = new HosRemoteConfig(options.sn);
        config.setHdcPath(options.hdcPath);
        config.setScale(options.scale);
        config.setFrameRate(options.frameRate);
        config.setBitRate(options.hosBitRate());
        config.setIFrameInterval(options.iframeInterval);
        report(statusSink, "[INFO] Capture params: " + config.getParams());

        HosRemoteDevice device = new HosRemoteDevice(config);
        MirrorWindow window = new MirrorWindow(device, options);
        AtomicLong chunks = new AtomicLong();
        AtomicLong bytes = new AtomicLong();

        cleanupUitestState(options.hdcPath);

        report(statusSink, "[1/3] Starting HosRemoteDevice capture...");
        device.startCaptureScreen(new ScreenCapCallback() {
            @Override
            public void onReady() {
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
                report(statusSink, "[ERROR] " + throwable.getMessage());
                window.close();
            }
        });

        report(statusSink, "[3/3] Opening standalone mirror window...");
        window.open();
        window.awaitClosed();
        try {
            device.stopCaptureScreen();
        } catch (Throwable ignored) {
        }
        cleanupUitestState(options.hdcPath);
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

        Session(Options options, StatusSink statusSink, Runnable onClosed) {
            this.options = options;
            this.statusSink = statusSink;
            this.onClosed = onClosed;
        }

        void start() {
            worker = new Thread(() -> {
                try {
                    startCapture(options, statusSink);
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
        private final DeviceTableModel deviceModel = new DeviceTableModel();
        private final JTable devices = new JTable(deviceModel);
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
        private final JButton connect = new JButton("连接");
        private final JButton disconnect = new JButton("断开");
        private final ExecutorService uiExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "hypium-control");
            thread.setDaemon(true);
            return thread;
        });
        private volatile Session session;

        void open() {
            configureDeviceTable();
            disconnect.setEnabled(false);
            refresh.addActionListener(event -> refreshDevices());
            connect.addActionListener(event -> connect());
            disconnect.addActionListener(event -> disconnect());

            JPanel panel = new JPanel(new GridBagLayout());
            panel.setBorder(javax.swing.BorderFactory.createEmptyBorder(12, 12, 12, 12));
            int row = 0;
            row = addRow(panel, row, "HDC", hdcPath, refresh);
            row = addDeviceTable(panel, row);
            row = addRow(panel, row, "Scale", scale, null);
            row = addRow(panel, row, "帧率", frameRate, null);
            row = addRow(panel, row, "码率(M)", bitRate, null);
            row = addRow(panel, row, "I帧间隔", iframeInterval, null);
            row = addRow(panel, row, "显示宽度", maxWidth, null);
            row = addRow(panel, row, "滚轮速度", wheelSpeed, null);
            row = addRow(panel, row, "设备宽", deviceWidth, null);
            row = addRow(panel, row, "设备高", deviceHeight, null);

            JPanel actions = new JPanel();
            actions.add(connect);
            actions.add(disconnect);
            GridBagConstraints constraints = constraints(0, row);
            constraints.gridwidth = 3;
            panel.add(actions, constraints);

            frame.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
            frame.add(panel, BorderLayout.CENTER);
            frame.add(status, BorderLayout.SOUTH);
            frame.addWindowListener(new java.awt.event.WindowAdapter() {
                @Override
                public void windowClosed(java.awt.event.WindowEvent event) {
                    disconnect();
                    uiExecutor.shutdownNow();
                }
            });
            frame.pack();
            frame.setLocationRelativeTo(null);
            frame.setVisible(true);
            refreshDevices();
        }

        private void configureDeviceTable() {
            devices.setRowHeight(28);
            devices.setShowGrid(true);
            devices.setGridColor(new Color(42, 45, 48));
            devices.setBackground(new Color(25, 27, 29));
            devices.setForeground(Color.WHITE);
            devices.setSelectionBackground(new Color(47, 49, 54));
            devices.setSelectionForeground(Color.WHITE);
            JTableHeader header = devices.getTableHeader();
            header.setBackground(new Color(25, 27, 29));
            header.setForeground(Color.WHITE);
            devices.getColumnModel().getColumn(0).setPreferredWidth(44);
            devices.getColumnModel().getColumn(1).setPreferredWidth(170);
            devices.getColumnModel().getColumn(2).setPreferredWidth(120);
            devices.getColumnModel().getColumn(3).setPreferredWidth(120);
            devices.getColumnModel().getColumn(4).setPreferredWidth(120);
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

        private int addDeviceTable(JPanel panel, int row) {
            JScrollPane scrollPane = new JScrollPane(devices);
            scrollPane.setPreferredSize(new Dimension(640, 104));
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
                    List<String> targets = listTargets(currentHdcPath());
                    SwingUtilities.invokeLater(() -> {
                        deviceModel.setDevices(targets);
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
        }

        private void onSessionClosed() {
            session = null;
            connect.setEnabled(true);
            disconnect.setEnabled(false);
        }

        private String currentHdcPath() {
            String value = hdcPath.getText().trim();
            return value.isEmpty() ? "hdc" : value;
        }

        private String selectedDevice() {
            return deviceModel.selectedSn();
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

        private static List<String> listTargets(String hdcPath) throws IOException, InterruptedException {
            List<String> lines = runCommand(hdcPath, "list", "targets");
            List<String> targets = new ArrayList<>();
            for (String line : lines) {
                String value = line.trim();
                if (value.isEmpty()
                        || value.contains("Empty")
                        || value.toLowerCase().contains("target")) {
                    continue;
                }
                targets.add(value.split("\\s+")[0]);
            }
            return targets;
        }
    }

    private static final class DeviceTableModel extends DefaultTableModel {
        private static final String[] COLUMNS = {"", "SN号", "设备类型", "设备状态", "设备编号"};

        DeviceTableModel() {
            super(COLUMNS, 0);
        }

        void setDevices(List<String> sns) {
            setRowCount(0);
            for (int i = 0; i < sns.size(); i++) {
                addRow(new Object[]{i == 0, sns.get(i), "HDC", "OK", "dev" + (i + 1)});
            }
        }

        String selectedSn() {
            for (int row = 0; row < getRowCount(); row++) {
                if (Boolean.TRUE.equals(getValueAt(row, 0))) {
                    return String.valueOf(getValueAt(row, 1));
                }
            }
            return "";
        }

        @Override
        public boolean isCellEditable(int row, int column) {
            return column == 0;
        }

        @Override
        public Class<?> getColumnClass(int columnIndex) {
            return columnIndex == 0 ? Boolean.class : String.class;
        }

        @Override
        public void setValueAt(Object value, int row, int column) {
            if (column == 0 && Boolean.TRUE.equals(value)) {
                for (int i = 0; i < getRowCount(); i++) {
                    super.setValueAt(i == row, i, 0);
                }
                return;
            }
            super.setValueAt(value, row, column);
        }
    }

    private static final class MirrorWindow {
        private final HosRemoteDevice device;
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
        private final AtomicLong decodedFrames = new AtomicLong();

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
                    int[] point = mapPoint(event.getX(), event.getY());
                    submitInput(() -> device.onTouchDown(point[0], point[1]));
                }

                @Override
                public void mouseDragged(MouseEvent event) {
                    int[] point = mapPoint(event.getX(), event.getY());
                    submitInput(() -> device.onTouchMove(point[0], point[1]));
                }

            @Override
                public void mouseReleased(MouseEvent event) {
                    int[] point = mapPoint(event.getX(), event.getY());
                    submitInput(() -> {
                        device.onTouchUp(point[0], point[1]);
                        device.requestIDRFrame();
                    });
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
                    submitInput(() -> {
                        device.onTouchDown(x, startY);
                        device.onTouchMove(x, endY);
                        device.onTouchUp(x, endY);
                        device.requestIDRFrame();
                    });
                }
            };
            label.addMouseListener(mouse);
            label.addMouseMotionListener(mouse);
            label.addMouseWheelListener(mouse);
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
                    action.run();
                } catch (Throwable exc) {
                    System.err.println("[WARN] Input event failed: " + exc.getMessage());
                }
            });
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
