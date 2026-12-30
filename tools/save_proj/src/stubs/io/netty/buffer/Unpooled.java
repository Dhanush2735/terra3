package io.netty.buffer;
public final class Unpooled { public static ByteBuf wrappedBuffer(byte[] d) { return new ByteBuf(d); } }
