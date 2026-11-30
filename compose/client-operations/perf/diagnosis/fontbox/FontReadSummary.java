import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

class FontReadSummary {
    static class FileGroup {
        long events;
        long bytes;
        final Set<String> paths = new HashSet<>();
        Instant first, last;

        void add(RecordedEvent event, String path) {
            events++;
            bytes += event.getLong("bytesRead");
            paths.add(path);
            if (first == null || event.getStartTime().isBefore(first)) first=event.getStartTime();
            if (last == null || event.getEndTime().isAfter(last)) last=event.getEndTime();
        }

        public String toString() {
            long span = first == null ? 0 : Duration.between(first,last).toMillis();
            return events + " events, " + bytes + " bytes, " + paths.size() + " unique paths, span " + span + " ms";
        }
    }

    static String category(RecordedEvent event) {
        var stack=event.getStackTrace();
        if (stack==null) return "no-stack";
        for (var frame : stack.getFrames()) {
            var method=frame.getMethod();
            var owner=method.getType().getName();
            if (owner.endsWith(".FileSystemFontProvider") && method.getName().equals("scanFonts"))
                return "metadata-scan";
        }
        for (var frame : stack.getFrames()) {
            var method=frame.getMethod();
            var owner=method.getType().getName();
            if (owner.contains("FileSystemFontProvider$FSFontInfo") || owner.endsWith(".FontMapperImpl"))
                return "font-selection";
        }
        return "other";
    }

    static boolean fontFile(String path) {
        return path != null && path.toLowerCase(Locale.ROOT).matches(".*\\.(ttf|ttc|otf|pfb|dfont|afm|pfa|ttc)");
    }

    public static void main(String[] sources) throws Exception {
        for (var source:sources) {
            var files=new TreeMap<String,FileGroup>();
            var allocation=new TreeMap<String,Map<String,Long>>();
            var heap=new TreeMap<String,Long>();
            var selectionByteSites=new TreeMap<String,Long>();
            var byPath=new TreeMap<String,Map<String,Long>>();
            var glyphArraySizes=new TreeMap<String,Long>();
            try (var recording=new RecordingFile(Path.of(source))) {
                while (recording.hasMoreEvents()) {
                    var event=recording.readEvent();
                    String name=event.getEventType().getName();
                    if (name.equals("jdk.FileRead")) {
                        var path=event.getString("path");
                        var kind=category(event);
                        if (path!=null && (fontFile(path) || kind.equals("font-selection"))) {
                            files.computeIfAbsent(kind,unused->new FileGroup()).add(event,path);
                            byPath.computeIfAbsent(path,unused->new TreeMap<>()).merge(kind,event.getLong("bytesRead"),Long::sum);
                        }
                    } else if (name.equals("jdk.ObjectAllocationSample")) {
                        var kind=category(event);
                        var type=event.getClass("objectClass").getName();
                        allocation.computeIfAbsent(kind,unused->new TreeMap<>()).merge(type,event.getLong("weight"),Long::sum);
                        if (kind.equals("font-selection") && type.equals("[B")) {
                            var site=event.getStackTrace().getFrames().stream().limit(5)
                                .map(f->f.getMethod().getType().getName()+"."+f.getMethod().getName()+":"+f.getLineNumber())
                                .reduce((a,b)->a+" > "+b).orElse("");
                            selectionByteSites.merge(site,event.getLong("weight"),Long::sum);
                        }
                    } else if (name.equals("jdk.ObjectAllocationOutsideTLAB")) {
                        var stack=event.getStackTrace();
                        if (stack!=null && event.getClass("objectClass").getName().equals("[B") && stack.getFrames().stream()
                            .anyMatch(f->f.getMethod().getType().getName().equals("org.apache.fontbox.ttf.GlyphTable") &&
                                 f.getMethod().getName().equals("read"))) {
                            var site=stack.getFrames().getFirst().getMethod().getType().getName();
                            glyphArraySizes.merge(site,event.getLong("allocationSize"),Math::max);
                        }
                    } else if (name.equals("jdk.GCHeapSummary")) {
                        heap.merge(event.getString("when"),event.getLong("heapUsed"),Math::max);
                    }
                }
            }
            System.out.println(source);
            for (var line:files.entrySet()) {
                var group=line.getValue();
                String dirs=group.paths.stream().map(s->Path.of(s).getParent().toString()).distinct()
                    .sorted().reduce((a,b)->a+" | "+b).orElse("");
                System.out.println(line.getKey() + " " + group + " directories " + dirs);
                if (line.getKey().equals("font-selection"))
                    for (var path:group.paths) System.out.println("selected path "+path+" all read bytes "+byPath.get(path));
            }
            for (var line:allocation.entrySet()) {
                var group=line.getValue();
                var top=group.entrySet().stream().sorted(Map.Entry.<String,Long>comparingByValue().reversed()).limit(5).toList();
                System.out.println(line.getKey()+" allocation-sample weight "+group.values().stream().mapToLong(x->x).sum()+" top "+top);
            }
            System.out.println("selected byte[] top allocation sites "+
                selectionByteSites.entrySet().stream().sorted(Map.Entry.<String,Long>comparingByValue().reversed()).limit(8).toList());
            System.out.println("largest glyph allocation outside TLAB by site "+glyphArraySizes);
            System.out.println("natural GC max observed heap used "+heap);
        }
    }
}
