package mtg.ai;

import java.util.*;

/** Coordinator-only accounting. Observes work; never changes search admission or evidence. */
final class SearchDeadlineProfile {
    final Map<String,Long> counts=new TreeMap<>();
    final Map<String,Double> attributedMs=new TreeMap<>();
    void round(boolean complete,int worlds,int finishedWorlds,int replaySlots,long workNanos,String cause) {
        String kind=complete?"completed":cause+"Aborted";
        counts.merge(kind+"Rounds",1L,Long::sum);
        counts.merge(kind+"ReplaySlots",(long)replaySlots,Long::sum);
        attributedMs.merge(kind,workNanos/1000000.,Double::sum);
        if(complete) counts.merge("completedWorldValues",(long)finishedWorlds,Long::sum);
        else {
            counts.merge(kind+"DiscardedWorldValues",(long)finishedWorlds,Long::sum);
            counts.merge(kind+"UnfinishedWorlds",(long)(worlds-finishedWorlds),Long::sum);
        }
    }
    Map<String,Object> snapshot(long now,long deadline,Map<String,Long> pending) {
        return EngineMain.map("schemaVersion",1,"scope","depth_pass",
            "counts",new TreeMap<>(counts),"attributedRoundWorkMs",new TreeMap<>(attributedMs),
            "pendingAtExit",new TreeMap<>(pending),"wallDeadlineReached",now>=deadline,
            "wallOverrunMs",Math.max(0.,(now-deadline)/1000000.),
            "semantics","Round work attribution can overlap across coordinator and workers; not CPU time or wall shares. "
                +"Replay slots include reservations. Pending jobs may be queued, running, or ready; their uncollected runtime is unknown. "
                +"World values count root-round outcomes, not independent samples; tactical probes are excluded.");
    }
    @SuppressWarnings("unchecked") static Map<String,Object> aggregate(List<Map<String,Object>> passes) {
        var counts=new TreeMap<String,Long>();var pending=new TreeMap<String,Long>();var times=new TreeMap<String,Double>();
        boolean reached=false;double overrun=0.;
        for(var pass:passes) {
            Object raw=pass.get("deadlineWork");
            if(!(raw instanceof Map<?,?>)) continue;
            var profile=(Map<String,Object>)raw;
            ((Map<String,Number>)profile.get("counts")).forEach((k,v) -> counts.merge(k,v.longValue(),Long::sum));
            ((Map<String,Number>)profile.get("pendingAtExit")).forEach((k,v) -> pending.merge(k,v.longValue(),Long::sum));
            ((Map<String,Number>)profile.get("attributedRoundWorkMs")).forEach((k,v) -> times.merge(k,v.doubleValue(),Double::sum));
            reached|=Boolean.TRUE.equals(profile.get("wallDeadlineReached"));
            overrun=Math.max(overrun,((Number)profile.get("wallOverrunMs")).doubleValue());
        }
        var combined=new SearchDeadlineProfile();combined.counts.putAll(counts);combined.attributedMs.putAll(times);
        var result=combined.snapshot(0,1,pending);
        result.put("scope","all_depth_passes");result.put("wallDeadlineReached",reached);result.put("wallOverrunMs",overrun);
        return result;
    }
}
