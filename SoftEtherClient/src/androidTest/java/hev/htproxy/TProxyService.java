package hev.htproxy;

/**
 * Test APK copy of Hev's JNI binding. Its package and class name must remain
 * identical to the upstream JNI registration defaults.
 */
public final class TProxyService {
    private TProxyService() {}

    static {
        System.loadLibrary("hev-socks5-tunnel");
    }

    public static native boolean TProxyStartService(String configPath, int fd);
    public static native boolean TProxyStopService();
    public static native boolean TProxyIsRunning();

    /** 0=STOPPED, 1=STARTING, 2=READY, 3=STOPPING, 4=FAILED. */
    public static native int TProxyGetState();
    public static native int TProxyGetLastError();
    public static native long[] TProxyGetStats();
}
