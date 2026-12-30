package net.daporkchop.lib.binary.oio;
public final class StreamUtil {
  public static byte[] toByteArray(java.io.InputStream in) throws java.io.IOException {
    java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
    byte[] buf = new byte[65536]; int n;
    while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
    return o.toByteArray();
  }
}
