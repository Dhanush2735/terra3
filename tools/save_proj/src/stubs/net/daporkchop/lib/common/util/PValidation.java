package net.daporkchop.lib.common.util;
public final class PValidation {
  public static void checkState(boolean b, Object... m) { if (!b) throw new IllegalStateException(String.valueOf(m.length>0?m[0]:"")); }
  public static int checkIndex(int i, int max) { if (i < 0 || i >= max) throw new IndexOutOfBoundsException(); return i; }
  public static int checkRange(int i, int from, int to) { if (i < from || i > to) throw new IndexOutOfBoundsException(); return i; }
  public static void checkArg(boolean b, Object... m) { if (!b) throw new IllegalArgumentException(); }
}
