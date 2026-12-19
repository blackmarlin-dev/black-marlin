package dev.blackmarlin.core.metrics;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.util.List;
import java.util.function.ToLongFunction;

/** Memory, garbage collection, threads, classes and CPU, from the JDK's management beans. */
public final class JvmMetrics {

    private JvmMetrics() {
    }

    /**
     * Registers the JVM's metrics.
     *
     * @param metrics the app's metrics
     */
    public static void register(Metrics metrics) {
        var memory = ManagementFactory.getMemoryMXBean();
        metrics.gauge("jvm.memory.used", "Memory in use", "bytes", () -> memory.getHeapMemoryUsage().getUsed(), "area", "heap");
        metrics.gauge("jvm.memory.used", "Memory in use", "bytes", () -> memory.getNonHeapMemoryUsage().getUsed(), "area", "nonheap");
        metrics.gauge("jvm.memory.committed", "Memory the JVM holds from the OS", "bytes",
            () -> memory.getHeapMemoryUsage().getCommitted(), "area", "heap");
        metrics.gauge("jvm.memory.committed", "Memory the JVM holds from the OS", "bytes",
            () -> memory.getNonHeapMemoryUsage().getCommitted(), "area", "nonheap");
        metrics.gauge("jvm.memory.max", "The most memory the JVM may use; -1 when unbounded", "bytes",
            () -> memory.getHeapMemoryUsage().getMax(), "area", "heap");

        List<MemoryPoolMXBean> heapPools = ManagementFactory.getMemoryPoolMXBeans().stream()
            .filter(p -> p.getType() == MemoryType.HEAP && p.isCollectionUsageThresholdSupported()).toList();
        // What survived the last collection: a heap that keeps rising here is a leak or an undersized heap.
        metrics.gauge("jvm.memory.used_after_gc", "Heap in use after the last garbage collection", "bytes",
            () -> sum(heapPools, p -> {
                MemoryUsage u = p.getCollectionUsage();
                return u == null ? 0 : u.getUsed();
            }), "area", "heap");

        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            String name = gc.getName();
            metrics.counter("jvm.gc.collections", "Garbage collections", gc::getCollectionCount, "collector", name);
            metrics.gauge("jvm.gc.time", "Time spent collecting garbage, since start", "seconds",
                () -> gc.getCollectionTime() / 1000.0, "collector", name);
        }

        var threads = ManagementFactory.getThreadMXBean();
        metrics.gauge("jvm.threads.live", "Live platform threads (virtual threads aren't counted)", "", threads::getThreadCount);
        metrics.gauge("jvm.threads.daemon", "Live platform daemon threads", "", threads::getDaemonThreadCount);
        metrics.gauge("jvm.threads.peak", "The most live platform threads since start", "", threads::getPeakThreadCount);

        var classes = ManagementFactory.getClassLoadingMXBean();
        metrics.gauge("jvm.classes.loaded", "Classes loaded now", "", classes::getLoadedClassCount);

        var runtime = ManagementFactory.getRuntimeMXBean();
        metrics.gauge("process.uptime", "Time since the JVM started", "seconds", () -> runtime.getUptime() / 1000.0);
        metrics.gauge("process.cpu.count", "Processors available to the JVM", "", () -> Runtime.getRuntime().availableProcessors());
        if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os) {
            // Between 0 and 1 of the whole machine (or container limit); negative when not yet known.
            metrics.gauge("process.cpu.usage", "This process's share of the CPUs, from 0 to 1", "", os::getProcessCpuLoad);
            metrics.gauge("system.cpu.usage", "The whole machine's CPU use, from 0 to 1", "", os::getCpuLoad);
            metrics.gauge("process.cpu.time", "CPU time this process has used", "seconds", () -> os.getProcessCpuTime() / 1e9);
            metrics.gauge("system.memory.total", "Memory on the machine, or the container's limit", "bytes",
                os::getTotalMemorySize);
        }
        if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.UnixOperatingSystemMXBean unix) {
            metrics.gauge("process.files.open", "Open file descriptors", "", unix::getOpenFileDescriptorCount);
            metrics.gauge("process.files.max", "The most file descriptors this process may open", "", unix::getMaxFileDescriptorCount);
        }
    }

    private static <T> long sum(List<T> items, ToLongFunction<T> value) {
        long total = 0;
        for (T item : items) {
            total += value.applyAsLong(item);
        }
        return total;
    }
}
