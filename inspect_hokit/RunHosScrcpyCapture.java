import com.huawei.hosscrcpy.api.HosRemoteConfig;
import com.huawei.hosscrcpy.api.HosRemoteDevice;
import com.huawei.hosscrcpy.api.ScreenCapCallback;

import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

public class RunHosScrcpyCapture {
    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("Usage: RunHosScrcpyCapture <sn> <output.h264> [seconds]");
            System.exit(2);
        }

        String sn = args[0];
        Path output = Path.of(args[1]);
        int seconds = args.length > 2 ? Integer.parseInt(args[2]) : 5;

        HosRemoteConfig config = new HosRemoteConfig(sn);
        config.setHdcPath("C:/Program Files/hdc/hdc.exe");
        HosRemoteDevice device = new HosRemoteDevice(config);

        CountDownLatch ready = new CountDownLatch(1);
        AtomicLong bytes = new AtomicLong();
        AtomicLong chunks = new AtomicLong();

        try (FileOutputStream out = new FileOutputStream(output.toFile())) {
            device.startCaptureScreen(new ScreenCapCallback() {
                @Override
                public void onException(Throwable throwable) {
                    throwable.printStackTrace(System.err);
                    ready.countDown();
                }

                @Override
                public void onData(ByteBuffer buffer) {
                    try {
                        byte[] data = new byte[buffer.remaining()];
                        buffer.get(data);
                        synchronized (out) {
                            out.write(data);
                        }
                        bytes.addAndGet(data.length);
                        chunks.incrementAndGet();
                        if (chunks.get() <= 5) {
                            System.out.printf("chunk=%d bytes=%d first=%s%n", chunks.get(), data.length, firstBytes(data));
                        }
                    } catch (Exception exc) {
                        exc.printStackTrace(System.err);
                    }
                }

                @Override
                public void onReady() {
                    System.out.println("ready");
                    ready.countDown();
                }
            });

            ready.await(10, TimeUnit.SECONDS);
            Thread.sleep(seconds * 1000L);
        } finally {
            device.stopCaptureScreen();
        }

        System.out.printf("done chunks=%d bytes=%d output=%s%n", chunks.get(), bytes.get(), output);
    }

    private static String firstBytes(byte[] bytes) {
        int limit = Math.min(bytes.length, 16);
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < limit; i++) {
            if (i > 0) {
                builder.append(' ');
            }
            builder.append(String.format("%02x", bytes[i] & 0xff));
        }
        return builder.toString();
    }
}
