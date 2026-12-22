import java.io.InputStream;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.util.ServiceLoader;
import java.util.function.Supplier;

/**
 * What {@code ReflectionScan} has to find and what it has to leave alone, so that a scan that silently finds nothing is
 * noticed: {@code ReflectionScan.selfTest} reads this class file before every scan. Never run.
 */
final class ReflectionScanFixture {

    private Object text$lzy1;
    private Object other;

    // Found.
    static Object byName(String name) throws Exception { return Class.forName(name); }
    static Object instance(Class<?> c) throws Exception { return c.getDeclaredConstructor().newInstance(); }
    static Object loaded(ClassLoader loader, String name) throws Exception { return loader.loadClass(name); }
    static Object onTheClassPath() { return ServiceLoader.load(Runnable.class); }
    static java.lang.reflect.Method[] arrayOnly = null;
    static Object handle() throws Exception {
        return MethodHandles.lookup().findVirtual(String.class, "length", MethodType.methodType(int.class));
    }
    static VarHandle field() throws Exception {
        return MethodHandles.lookup().findVarHandle(ReflectionScanFixture.class, "other", Object.class);
    }

    // Left alone: a lazy val's field, a lambda, a string concatenation, a class's name and a test for a class, a resource.
    static VarHandle lazyVal() throws Exception {
        return MethodHandles.lookup().findVarHandle(ReflectionScanFixture.class, "text$lzy1", Object.class);
    }
    static Supplier<String> lambda(int n) { return () -> "n" + n; }
    static String named(Object o) { return o.getClass().getName() + o.getClass().getSimpleName() + Number.class.isInstance(o); }
    static InputStream resource() { return ReflectionScanFixture.class.getResourceAsStream("x"); }
}
