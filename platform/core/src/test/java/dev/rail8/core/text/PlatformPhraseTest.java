package dev.rail8.core.text;

import dev.rail8.api.text.Phrase;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A class of the platform makes a platform phrase; the same class loaded by another loader, as a plugin is, makes a component's. */
public class PlatformPhraseTest {

    /** A phrase made here. */
    public static Phrase make() {
        return Phrase.platform("cannot-serve-unset", "connection {connection} is not set", "connection", dev.rail8.api.text.Ref.connection("acme/erp"));
    }

    @Test
    void thePlatformMakesPlatformPhrases() {
        assertEquals("platform", make().namespace());
    }

    @Test
    void thePlatformsPackageThroughAnotherLoaderMakesAComponentsPhrase() throws Exception {
        String name = PlatformPhraseTest.class.getName();
        ClassLoader parent = PlatformPhraseTest.class.getClassLoader();
        ClassLoader own = new ClassLoader(parent) {
            @Override
            protected Class<?> loadClass(String className, boolean resolve) throws ClassNotFoundException {
                if (!className.equals(name)) return super.loadClass(className, resolve);
                synchronized (getClassLoadingLock(className)) {
                    Class<?> c = findLoadedClass(className);
                    if (c != null) return c;
                    try (InputStream in = parent.getResourceAsStream(className.replace('.', '/') + ".class")) {
                        byte[] bytes = in.readAllBytes();
                        return defineClass(className, bytes, 0, bytes.length);
                    } catch (IOException e) {
                        throw new ClassNotFoundException(className, e);
                    }
                }
            }
        };
        Class<?> again = own.loadClass(name);
        assertEquals(own, again.getClassLoader());
        Method make = again.getMethod("make");
        assertEquals("component", ((Phrase) make.invoke(null)).namespace());
    }
}
