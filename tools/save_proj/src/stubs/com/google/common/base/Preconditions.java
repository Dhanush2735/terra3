package com.google.common.base;
public final class Preconditions {
  public static void checkArgument(boolean b, Object... m) { if (!b) throw new IllegalArgumentException(String.valueOf(m.length>0?m[0]:"")); }
  public static <T> T checkNotNull(T t) { if (t == null) throw new NullPointerException(); return t; }
}
