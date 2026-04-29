import com.google.protobuf.ByteString;
import com.huawei.hosscrcpy.protocol.Scrcpy;
import com.huawei.hosscrcpy.protocol.ScrcpyServiceGrpc;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.nio.file.Files;
import java.nio.file.Path;

public class ProbeScrcpyGrpc {
    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 36956;
        int maxMessages = args.length > 1 ? Integer.parseInt(args[1]) : 8;
        Path output = args.length > 2 ? Path.of(args[2]) : null;

        ManagedChannel channel = ManagedChannelBuilder
                .forAddress("127.0.0.1", port)
                .usePlaintext()
                .maxInboundMessageSize(64 * 1024 * 1024)
                .build();

        try {
            ScrcpyServiceGrpc.c stub = ScrcpyServiceGrpc.a(channel);
            Iterator<Scrcpy.ReplyMessage> stream = stub.a(Scrcpy.Empty.getDefaultInstance());

            int count = 0;
            long total = 0;
            byte[] collected = new byte[0];
            while (stream.hasNext() && count < maxMessages) {
                Scrcpy.ReplyMessage message = stream.next();
                ByteString data = message.getDataBytes();
                ByteString video = data;
                Scrcpy.ParamValue payloadData = message.getPayloadMap().get("data");
                if (payloadData != null && payloadData.getValBytes().size() > 0) {
                    video = payloadData.getValBytes();
                }
                total += video.size();
                System.out.printf(
                        "msg=%d replyType=%d dataBytes=%d videoBytes=%d payloadKeys=%s first=%s%n",
                        count,
                        message.getReplyType(),
                        data.size(),
                        video.size(),
                        message.getPayloadMap().keySet(),
                        firstBytes(video)
                );
                for (Map.Entry<String, Scrcpy.ParamValue> entry : message.getPayloadMap().entrySet()) {
                    Scrcpy.ParamValue value = entry.getValue();
                    if (value.getValBytes().size() > 0) {
                        System.out.printf(
                                "  payload[%s] valBytes=%d first=%s%n",
                                entry.getKey(),
                                value.getValBytes().size(),
                                firstBytes(value.getValBytes())
                        );
                    }
                }
                if (output != null && video.size() > 0) {
                    byte[] old = collected;
                    byte[] next = video.toByteArray();
                    collected = new byte[old.length + next.length];
                    System.arraycopy(old, 0, collected, 0, old.length);
                    System.arraycopy(next, 0, collected, old.length, next.length);
                }
                count++;
            }
            if (output != null) {
                Files.write(output, collected);
                System.out.printf("wrote=%s bytes=%d%n", output, collected.length);
            }
            System.out.printf("readMessages=%d totalVideoBytes=%d%n", count, total);
        } finally {
            channel.shutdownNow();
            channel.awaitTermination(2, TimeUnit.SECONDS);
        }
    }

    private static String firstBytes(ByteString bytes) {
        int limit = Math.min(bytes.size(), 16);
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < limit; i++) {
            if (i > 0) {
                builder.append(' ');
            }
            builder.append(String.format("%02x", bytes.byteAt(i) & 0xff));
        }
        return builder.toString();
    }
}
