import com.sun.tools.attach.VirtualMachine;
import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.lang.management.BufferPoolMXBean;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import jdk.jfr.consumer.RecordingStream;

public final class KtorResidency {
    private static Path output;

    public static void main(String[] args) throws Exception {
        var target = VirtualMachine.attach(args[0]);
        try {
            target.loadAgent(args[1], args[2]);
        } finally {
            target.detach();
        }
    }

    public static void agentmain(String destination, Instrumentation unused) throws Exception {
        output = Path.of(destination);
        var allocator = Class.forName("io.netty.buffer.ByteBufAllocator").getField("DEFAULT").get(null);
        var metric = Class.forName("io.netty.buffer.ByteBufAllocatorMetricProvider").getMethod("metric").invoke(allocator);
        var metricClass = Class.forName("io.netty.buffer.ByteBufAllocatorMetric");
        var direct = metricClass.getMethod("usedDirectMemory");
        var heap = metricClass.getMethod("usedHeapMemory");
        var withoutCleaner = Class.forName("io.netty.util.internal.PlatformDependent").getMethod("usedDirectMemory");
        write(String.format(Locale.ROOT, "{\"event\":\"attach\",\"epochMs\":%d,\"pid\":%d,\"allocator\":\"%s\"}",
            System.currentTimeMillis(), ProcessHandle.current().pid(), allocator.getClass().getName()));
        var recording = new RecordingStream();
        recording.enable("jdk.GCHeapSummary").withoutStackTrace();
        recording.enable("jdk.GarbageCollection").withoutStackTrace();
        recording.onEvent("jdk.GCHeapSummary", event -> write(String.format(Locale.ROOT,
            "{\"event\":\"gc_heap\",\"epochMs\":%d,\"gcId\":%d,\"when\":\"%s\",\"used\":%d,\"committed\":%d}",
            event.getStartTime().toEpochMilli(), event.getLong("gcId"), event.getString("when"),
            event.getLong("heapUsed"), event.getValue("heapSpace.committedSize"))));
        recording.onEvent("jdk.GarbageCollection", event -> write(String.format(Locale.ROOT,
            "{\"event\":\"gc\",\"epochMs\":%d,\"endMs\":%d,\"gcId\":%d,\"collector\":\"%s\"}",
            event.getStartTime().toEpochMilli(), event.getEndTime().toEpochMilli(),
            event.getLong("gcId"), event.getString("name"))));
        Thread.ofPlatform().daemon().name("ft-residency-jfr").start(recording::start);
        sample(metric, heap, direct, withoutCleaner);
        var executor = Executors.newSingleThreadScheduledExecutor(task -> {
            var thread = new Thread(task, "ft-residency-diagnostic");
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleWithFixedDelay(() -> sample(metric, heap, direct, withoutCleaner), 250, 250, TimeUnit.MILLISECONDS);
    }

    private static void sample(Object metric, Method heap, Method direct, Method withoutCleaner) {
        var bean = ManagementFactory.getMemoryMXBean();
        var memory = bean.getHeapMemoryUsage();
        var nonHeap = bean.getNonHeapMemoryUsage();
        var buffers = ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class);
        var collectors = ManagementFactory.getGarbageCollectorMXBeans();
        long gcCollections = collectors.stream().mapToLong(collector -> Math.max(0, collector.getCollectionCount())).sum();
        long gcMs = collectors.stream().mapToLong(collector -> Math.max(0, collector.getCollectionTime())).sum();
        write(String.format(Locale.ROOT,
            "{\"event\":\"sample\",\"epochMs\":%d,\"pid\":%d,\"used\":%d,\"committed\":%d,\"nonHeapUsed\":%d,\"nonHeapCommitted\":%d," +
            "\"javaThreads\":%d,\"jdkDirect\":%d,\"jdkMapped\":%d,\"nettyDirect\":%d,\"nettyHeap\":%d,\"nettyNoCleaner\":%d," +
            "\"gcCollections\":%d,\"gcMs\":%d}",
            System.currentTimeMillis(), ProcessHandle.current().pid(), memory.getUsed(), memory.getCommitted(),
            nonHeap.getUsed(), nonHeap.getCommitted(), ManagementFactory.getThreadMXBean().getThreadCount(),
            buffer(buffers, "direct"), buffer(buffers, "mapped"), metric(direct, metric),
            metric(heap, metric), metric(withoutCleaner, null), gcCollections, gcMs));
    }

    private static long buffer(Iterable<BufferPoolMXBean> buffers, String name) {
        for (var buffer : buffers) if (buffer.getName().equals(name)) return buffer.getMemoryUsed();
        return -1;
    }

    private static long metric(Method method, Object target) {
        try {
            return ((Number) method.invoke(target)).longValue();
        } catch (ReflectiveOperationException | ClassCastException unavailable) {
            return -1;
        }
    }

    private static synchronized void write(String line) {
        try {
            Files.writeString(output, line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException error) {
            throw new IllegalStateException("Could not write residency scalars", error);
        }
    }
}
