package mtg.ai;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.*;
import java.util.function.Supplier;

/** Opt-in per-thread task accounting; diagnostic only, never search evidence. */
final class SearchThreadProfile {
    final boolean enabled;
    final ThreadMXBean threads;
    final boolean cpu,contention;
    static final class Totals {
        final String name,role;
        long started,finished,wall,queue,cpu,blocked,waited;
        Totals(String name,String role) {this.name=name;this.role=role;}
    }
    final Map<Long,Totals> totals=new LinkedHashMap<>();
    SearchThreadProfile(boolean enabled) {
        this.enabled=enabled;threads=enabled?ManagementFactory.getThreadMXBean():null;
        if(enabled && threads.isThreadContentionMonitoringSupported() && !threads.isThreadContentionMonitoringEnabled())
            threads.setThreadContentionMonitoringEnabled(true);
        cpu=enabled && threads.isCurrentThreadCpuTimeSupported() && threads.isThreadCpuTimeEnabled();
        contention=enabled && threads.isThreadContentionMonitoringSupported() && threads.isThreadContentionMonitoringEnabled();
    }
    <T> T measure(String role,long queued,Supplier<T> work) {
        if(!enabled) return work.get();
        long id=Thread.currentThread().getId(),start=System.nanoTime();
        long cpuBefore=cpu?threads.getCurrentThreadCpuTime():0;
        var before=contention?threads.getThreadInfo(id):null;
        Totals row;
        synchronized(this) {
            row=totals.computeIfAbsent(id,k -> new Totals(Thread.currentThread().getName(),role));
            row.started++;row.queue+=Math.max(0,start-queued);
        }
        try {return work.get();}
        finally {
            long wall=System.nanoTime()-start,cpuAfter=cpu?threads.getCurrentThreadCpuTime():0;
            var after=contention?threads.getThreadInfo(id):null;
            synchronized(this) {
                row.finished++;row.wall+=wall;row.cpu+=Math.max(0,cpuAfter-cpuBefore);
                if(before!=null && after!=null) {
                    row.blocked+=Math.max(0,after.getBlockedTime()-before.getBlockedTime());
                    row.waited+=Math.max(0,after.getWaitedTime()-before.getWaitedTime());
                }
            }
        }
    }
    synchronized Map<String,Object> snapshot() {
        var rows=new ArrayList<Map<String,Object>>();
        totals.forEach((id,row) -> rows.add(EngineMain.map("threadId",id,"name",row.name,"role",row.role,
            "tasksStarted",row.started,"tasksFinished",row.finished,"taskWallMs",row.wall/1e6,
            "queueMs",row.queue/1e6,"cpuMs",cpu?row.cpu/1e6:null,
            "monitorBlockedMs",contention?row.blocked:null,"waitedMs",contention?row.waited:null)));
        return EngineMain.map("schemaVersion",1,"scope","one_depth_pass_tasks",
            "cpuTimeAvailable",cpu,"contentionTimeAvailable",contention,"threads",rows,
            "interpretation","Completed task intervals only; running/cancelled queued tasks may be absent. "
                +"Queue time is not execution. Thread wall intervals overlap. Waited time includes deliberate parks; "
                +"unaccounted wall time is not proof of lock contention. Executor idle time is excluded.");
    }
}
