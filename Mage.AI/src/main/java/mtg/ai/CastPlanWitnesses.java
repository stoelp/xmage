package mtg.ai;

import java.util.*;

/** Cast-boundary evidence, separate from search visits and leaf values. */
final class CastPlanWitnesses {
    private static final int ROUTES_PER_ACTION=4;
    record Route(List<ActionSearch.Recorded> plan,List<ActionSearch.Answer> path,int worlds) {}
    private final Map<ActionSearch.Answer,List<Route>> routes=new HashMap<>();

    synchronized void remember(List<ActionSearch.Recorded> plan,List<ActionSearch.Answer> path,long seed) {
        long sample=(seed-1729L)/104729L;
        if(sample<0 || sample>=8 || seed!=1729L+104729L*sample || path.isEmpty() || plan.isEmpty()) return;
        int bit=1<<(int)sample;
        var candidates=routes.computeIfAbsent(path.get(0),k -> new ArrayList<>());
        for(int i=0;i<candidates.size();i++) {
            var route=candidates.get(i);
            if(route.plan().equals(plan)) {
                candidates.set(i,new Route(route.plan(),route.path(),route.worlds()|bit));return;
            }
        }
        var route=new Route(List.copyOf(plan),List.copyOf(path),bit);
        if(candidates.size()<ROUTES_PER_ACTION) candidates.add(route);
        else {
            // Keep routes that already agree in multiple worlds. Replace one
            // single-world route so a hot first branch cannot fill the cache forever.
            for(int i=candidates.size()-1;i>=0;i--) if(Integer.bitCount(candidates.get(i).worlds())==1) {
                candidates.set(i,route);break;
            }
        }
    }

    synchronized List<Route> routes(ActionSearch.Answer action) {
        return List.copyOf(routes.getOrDefault(action,List.of()));
    }

    static List<ActionSearch.Recorded> sharedPrefix(List<Route> witnesses,int required) {
        List<ActionSearch.Recorded> best=List.of();
        for(var route:witnesses) for(int n=route.plan().size();n>best.size();n--) {
            var prefix=route.plan().subList(0,n); int worlds=0;
            for(var witness:witnesses) if(startsWith(witness.plan(),prefix)) worlds|=witness.worlds();
            if((worlds&required)==required) {best=List.copyOf(prefix);break;}
        }
        return best;
    }

    static List<ActionSearch.Recorded> legacyPrefix(List<ActionSearch.Recorded> plan) {
        int end=0;
        while(end<plan.size() && !plan.get(end).signature().startsWith("package:")) end++;
        return plan.subList(0,end);
    }

    static boolean startsWith(List<ActionSearch.Recorded> plan,List<ActionSearch.Recorded> prefix) {
        return plan.size()>=prefix.size() && plan.subList(0,prefix.size()).equals(prefix);
    }

    static List<Map<String,Object>> dto(List<ActionSearch.Recorded> plan) {
        return plan.stream().map(step -> EngineMain.map("key",step.signature(),"action",step.answer().action(),
            "value",step.answer().value())).toList();
    }
}
