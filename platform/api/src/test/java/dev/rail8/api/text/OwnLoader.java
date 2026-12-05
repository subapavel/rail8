package dev.rail8.api.text;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;

/**
 * A class loader that defines one class itself from the bytes of the class of that name on the class path, as a plugin's
 * loader would, and leaves every other class to its parent.
 */
public final class OwnLoader extends ClassLoader {

    private final String name;

    private OwnLoader(String name, ClassLoader parent) {
        super(parent);
        this.name = name;
    }

    /** What the static method {@code make()} of {@code type}, loaded by a loader of its own, returns. */
    public static Phrase makeThroughOwnLoader(Class<?> type) throws ReflectiveOperationException {
        OwnLoader loader = new OwnLoader(type.getName(), type.getClassLoader());
        Class<?> own = loader.loadClass(type.getName());
        if (own == type || own.getClassLoader() != loader) throw new IllegalStateException("not loaded by its own loader");
        Method make = own.getMethod("make");
        return (Phrase) make.invoke(null);
    }

    @Override
    protected Class<?> loadClass(String className, boolean resolve) throws ClassNotFoundException {
        if (!className.equals(name)) return super.loadClass(className, resolve);
        synchronized (getClassLoadingLock(className)) {
            Class<?> c = findLoadedClass(className);
            if (c != null) return c;
            try (InputStream in = getParent().getResourceAsStream(className.replace('.', '/') + ".class")) {
                if (in == null) throw new ClassNotFoundException(className);
                byte[] bytes = in.readAllBytes();
                return defineClass(className, bytes, 0, bytes.length);
            } catch (IOException e) {
                throw new ClassNotFoundException(className, e);
            }
        }
    }
}
