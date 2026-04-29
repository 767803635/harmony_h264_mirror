import com.huawei.hosscrcpy.api.HosRemoteConfig;

public class ProbeConfig {
    public static void main(String[] args) {
        print("one", new HosRemoteConfig("ARG1"));
        print("two", new HosRemoteConfig("ARG1", "ARG2"));
    }

    private static void print(String label, HosRemoteConfig config) {
        System.out.printf(
                "%s: sn=%s ip=%s hdcPort=%s hdcPath=%s port=%d extension=%s params=%s%n",
                label,
                config.getSn(),
                config.getIp(),
                config.getHdcPort(),
                config.getHdcPath(),
                config.getPort(),
                config.getExtensionName(),
                config.getParams()
        );
    }
}
