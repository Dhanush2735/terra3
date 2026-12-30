package io.netty.buffer;
public class ByteBuf {
  public final java.nio.ByteBuffer b; public int idx;
  public ByteBuf(byte[] d) { this.b = java.nio.ByteBuffer.wrap(d); }
  public double readDouble() { double v = b.getDouble(idx); idx += 8; return v; }
  public int readableBytes() { return b.capacity() - idx; }
}
