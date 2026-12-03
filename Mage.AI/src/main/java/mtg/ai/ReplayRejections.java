package mtg.ai;

import java.util.*;

/** Bounded negative transport evidence, never a value/teacher or an information
 * set cache. A rejected explicit prefix can reject its descendants only under
 * the SAME root, depth, sampled world, actor belief and binding registry epoch.
 * Only failures before the first real engine mutation are memoized: resolved
 * random effects and activation costs must never be mistaken for a deterministic
 * replay recipe. Deadlines, partial work, ambiguous bindings and scripts are
 * not cacheable. Refining private bindings invalidates all hits.
 */
final class ReplayRejections {
    private static final int LIMIT=256;
    private static final Set<String> CAUSES=Set.of("changed_ability_lineage_or_menu","changed_followup_menu",
        "unavailable_generated_target","unavailable_ability_source");
    record Scope(UUID observer,int depth,long seed,SearchTree.Belief belief,
                 SearchKnowledge.Constraints knowledge,Object bindings,int observedPrefix,
                 boolean stablePriority,boolean stableStack,boolean mergeRollbacks,
                 boolean neural,boolean proof) {}
    record Key(Scope scope,List<ActionSearch.Answer> prefix) {}
    private final Map<Key,Boolean> rejected=new LinkedHashMap<>();

    static Scope scope(ActionSearch.Root root,UUID observer,int depth,long seed,SearchTree.Belief belief,
                       SearchKnowledge.Constraints knowledge,ActionSearch.Budget budget) {
        return new Scope(observer,depth,seed,belief,knowledge,root.bindingStamp,root.prefix.size(),
            budget.stablePriority,budget.stableStackIdentity,budget.mergeUnchangedRollbacks,
            SearchModel.POLICY.get()!=null,SearchModel.PROOF_ONLY.get());
    }
    synchronized boolean contains(Scope scope,List<ActionSearch.Answer> path) {
        for(int end=1;end<=path.size();end++)
            if(rejected.containsKey(new Key(scope,path.subList(0,end)))) return true;
        return false;
    }
    synchronized void remember(Scope scope,List<ActionSearch.Answer> prefix) {
        if(prefix.isEmpty()) return;
        rejected.put(new Key(scope,List.copyOf(prefix)),Boolean.TRUE);
        if(rejected.size()>LIMIT) rejected.remove(rejected.keySet().iterator().next());
    }
    static boolean cacheable(String reason,String cause,boolean scripted,int failedIndex) {
        return "path_mismatch".equals(reason) && !scripted && failedIndex>=0 && cause!=null
            && CAUSES.contains(cause);
    }
}
