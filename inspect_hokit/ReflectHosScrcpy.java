import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

public class ReflectHosScrcpy {
    private static final String[] CLASSES = {
            "com.huawei.hosscrcpy.api.HosRemoteConfig",
            "com.huawei.hosscrcpy.api.HosRemoteDevice",
            "com.huawei.hosscrcpy.api.ScreenCapCallback",
            "com.huawei.hosscrcpy.api.Size",
            "com.huawei.hosscrcpy.protocol.ScrcpyServiceGrpc",
            "com.huawei.hosscrcpy.protocol.ScrcpyServiceGrpc$c",
            "com.huawei.hosscrcpy.protocol.ScrcpyServiceGrpc$e",
            "com.huawei.hosscrcpy.protocol.ScrcpyServiceGrpc$g",
            "com.huawei.hosscrcpy.protocol.Scrcpy$ReplyMessage",
            "com.huawei.hosscrcpy.protocol.Scrcpy$ParamValue",
            "com.huawei.hosscrcpy.protocol.Scrcpy$ReplyEndMessage"
    };

    public static void main(String[] args) throws Exception {
        for (String className : CLASSES) {
            Class<?> type = Class.forName(className);
            System.out.println("=== " + className + " ===");
            for (Constructor<?> constructor : type.getDeclaredConstructors()) {
                if (Modifier.isPublic(constructor.getModifiers())) {
                    System.out.println("ctor " + constructor);
                }
            }
            for (Method method : type.getDeclaredMethods()) {
                if (Modifier.isPublic(method.getModifiers())) {
                    System.out.println("method " + method);
                }
            }
            System.out.println();
        }
    }
}
