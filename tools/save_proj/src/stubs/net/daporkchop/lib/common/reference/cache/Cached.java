package net.daporkchop.lib.common.reference.cache;
import net.daporkchop.lib.common.function.io.IOSupplier;
import net.daporkchop.lib.common.reference.ReferenceStrength;
public final class Cached<T> {
  private IOSupplier<T> s; private T v;
  public static <T> Cached<T> global(IOSupplier<T> s, ReferenceStrength st) { Cached<T> c = new Cached<>(); c.s = s; return c; }
  public T get() { if (v == null) { try { v = s.get(); } catch (java.io.IOException e) { throw new RuntimeException(e); } } return v; }
}
