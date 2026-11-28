import com.sun.tools.attach.VirtualMachine;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.management.BufferPoolMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.RuntimeMXBean;
import javax.management.remote.JMXConnectorFactory;
import javax.management.remote.JMXServiceURL;

public final class JvmMemoryObserver {
    public static void main(String[] args) throws Exception {
        var vm = VirtualMachine.attach(args[0]);
        String address;
        try {
            address = vm.startLocalManagementAgent();
        } finally {
            vm.detach();
        }
        try (var connector = JMXConnectorFactory.connect(new JMXServiceURL(address));
             var commands = new BufferedReader(new InputStreamReader(System.in))) {
            var server = connector.getMBeanServerConnection();
            var memory = ManagementFactory.getPlatformMXBean(server, MemoryMXBean.class);
            var runtime = ManagementFactory.getPlatformMXBean(server, RuntimeMXBean.class);
            var pools = ManagementFactory.getPlatformMXBeans(server, MemoryPoolMXBean.class);
            var buffers = ManagementFactory.getPlatformMXBeans(server, BufferPoolMXBean.class);
            var collectors = ManagementFactory.getPlatformMXBeans(server, GarbageCollectorMXBean.class);
            System.out.println("runtime\t" + runtime.getVmName() + "\t" + runtime.getVmVersion());
            System.out.println("end");
            for (String line; (line = commands.readLine()) != null;) {
                if (!line.equals("sample")) throw new IllegalArgumentException("Only the sample command is supported");
                printUsage("usage", "heap", memory.getHeapMemoryUsage());
                printUsage("usage", "nonheap", memory.getNonHeapMemoryUsage());
                for (var pool : pools) {
                    printUsage("pool", pool.getName() + "\t" + pool.getType().name(), pool.getUsage());
                }
                for (var buffer : buffers) {
                    System.out.printf("buffer\t%s\t%d\t%d\t%d%n", buffer.getName(), buffer.getCount(),
                        buffer.getMemoryUsed(), buffer.getTotalCapacity());
                }
                for (var collector : collectors) {
                    System.out.printf("gc\t%s\t%d\t%d%n", collector.getName(), collector.getCollectionCount(),
                        collector.getCollectionTime());
                }
                System.out.println("end");
            }
        }
    }

    private static void printUsage(String kind, String name, MemoryUsage usage) {
        if (usage == null) {
            System.out.printf("%s\t%s\t-1\t-1\t-1\t-1%n", kind, name);
            return;
        }
        System.out.printf("%s\t%s\t%d\t%d\t%d\t%d%n", kind, name, usage.getInit(), usage.getUsed(),
            usage.getCommitted(), usage.getMax());
    }
}
