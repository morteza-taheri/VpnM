package vn.unlimit.softether.test;

/** JNI helpers backed by softether_test; descriptors remain owned by the test. */
public final class NativePacketSocketPair {
    private NativePacketSocketPair() {}

    static {
        System.loadLibrary("softether_test");
    }

    public static native int[] nativeCreate();
    public static native int nativeWrite(int fd, byte[] packet);
    public static native byte[] nativeRead(int fd, int timeoutMs);
    public static native void nativeClose(int fd);
}
