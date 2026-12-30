package dev.blackmarlin.firebase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;

/** marlin-queue is optional: Push loads and sends in an app without it. */
class WithoutQueueTest {

    /** Loads marlin-firebase's classes itself and hides marlin-queue's, as in an app without it. */
    private static final class WithoutQueue extends ClassLoader {
        WithoutQueue() {
            super(WithoutQueueTest.class.getClassLoader());
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith("dev.blackmarlin.queue.")) {
                throw new ClassNotFoundException(name);
            }
            if (!name.startsWith("dev.blackmarlin.firebase.") || name.startsWith("dev.blackmarlin.firebase.app.")) {
                return super.loadClass(name, resolve);
            }
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded != null) {
                    return loaded;
                }
                try (InputStream in = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                    if (in == null) {
                        throw new ClassNotFoundException(name);
                    }
                    byte[] bytes = in.readAllBytes();
                    return defineClass(name, bytes, 0, bytes.length);
                } catch (IOException e) {
                    throw new ClassNotFoundException(name, e);
                }
            }
        }
    }

    @Test
    void pushSendsWithoutMarlinQueue() throws Exception {
        assertThrows(ClassNotFoundException.class,
            () -> Class.forName("dev.blackmarlin.queue.Queues", false, new WithoutQueue()));
        Class<?> check = Class.forName(Sends.class.getName(), true, new WithoutQueue());
        Object sent = check.getMethod("sendOne").invoke(null);
        assertEquals(List.of(1, "Sent"), sent);
    }

    /** Runs inside the class loader without marlin-queue. */
    public static final class Sends {
        public static List<Object> sendOne() {
            FakeFirebase firebase = FakeFirebase.project("demo-shop", "1");
            PushResult result = firebase.push().build().send(PushMessage.builder().topic("news").build());
            return List.of(firebase.pushed().size(), result.getClass().getSimpleName());
        }
    }
}
