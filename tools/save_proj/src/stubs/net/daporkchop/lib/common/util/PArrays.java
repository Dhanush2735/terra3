package net.daporkchop.lib.common.util;
import java.util.function.IntFunction;
public final class PArrays {
  public static <T> T[] filledBy(int n, IntFunction<T[]> fac, IntFunction<T> gen) {
    T[] a = fac.apply(n);
    for (int i = 0; i < n; i++) a[i] = gen.apply(i);
    return a;
  }
}
