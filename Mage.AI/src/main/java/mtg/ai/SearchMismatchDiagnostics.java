package mtg.ai;

import java.util.*;
import mage.game.Game;
import mage.game.events.PlayerQueryEvent;

/** Bounded, detached witnesses. Only structural comparisons leave the replay. */
final class SearchMismatchDiagnostics {
    static final int MAX_QUERIES=24,MAX_BINDINGS=16,MAX_EXAMPLES=4;
    private static final List<String> SOURCE_FIELDS=List.of("class","type","zone","controller","source","sourceIncarnation");
    private static final List<String> SEMANTIC_FIELDS=List.of("class","type","zone","controller","source","sourceIncarnation",
        "manaCosts","payableManaCosts","costs","rule","selection");
    record Query(UUID actor,String type,int menuSize,Map<ActionSearch.Answer,Map<String,String>> bindings) {}
    // These values stay private in the bounded witness table. Avoid thousands
    // of JSON/hash allocations per root; only oversized components need hashing.
    static String digest(Object value) {
        String text=value==null?"null":"value:"+value;
        return text.length()<=256?text:ActionSearch.observerState(text);
    }
    static Query snapshot(ActionSearch.Run run,Game game,PlayerQueryEvent event,List<ActionSearch.Answer> menu) {
        var bindings=new LinkedHashMap<ActionSearch.Answer,Map<String,String>>();
        if(event.getAbilities()!=null) {
            var lineages=ReplayFailureCapture.bindings(run,game,event,menu,false);
            var transport=ReplayFailureCapture.bindings(run,game,event,menu,true);
            for(var answer:menu) {
                if(bindings.size()>=MAX_BINDINGS) break;
                var actual=run.responses.getOrDefault(answer,answer);
                var ability=event.getAbilities().stream().filter(a -> a.getId().toString().equals(String.valueOf(actual.value())))
                    .findFirst().orElse(null);
                if(ability==null) continue;
                var fields=new LinkedHashMap<String,String>();
                if(lineages.containsKey(answer)) fields.put("lineage",digest(lineages.get(answer)));
                if(transport.containsKey(answer)) fields.put("transport",digest(transport.get(answer)));
                fields.put("class",digest(ability.getClass().getName()));
                fields.put("type",digest(ability.getAbilityType()));
                fields.put("zone",digest(ability.getZone()));
                fields.put("controller",digest(ability.getControllerId()));
                fields.put("source",digest(run.identity.object(ability.getSourceId())));
                fields.put("sourceIncarnation",digest(ability.getSourceId()==null?null:
                    game.getState().getZoneChangeCounter(ability.getSourceId())));
                fields.put("manaCosts",digest(ability.getManaCosts().getText()));
                fields.put("payableManaCosts",digest(ability.getManaCostsToPay().getText()));
                fields.put("costs",digest(ability.getCosts().getText()));
                fields.put("rule",digest(ability.getRule()));
                // No identity registration or relaxed rebinding for diagnostics.
                fields.put("selection",digest(ActionSearch.selectionIdentity(ability,game,event.getPlayerId(),null)));
                bindings.put(answer,Map.copyOf(fields));
            }
        }
        return new Query(event.getPlayerId(),event.getQueryType().name(),menu.size(),Map.copyOf(bindings));
    }
    private static boolean canRemember(ActionSearch.Root root,List<ActionSearch.Answer> key,String type) {
        if(root.mismatchQueries.containsKey(key)) return false;
        return root.mismatchQueries.size()<MAX_QUERIES || type.equals("CHOOSE_ABILITY")
            && root.mismatchQueries.values().stream().anyMatch(query -> !query.type().equals("CHOOSE_ABILITY"));
    }
    static void remember(ActionSearch.Root root,List<ActionSearch.Answer> key,Query query) {
        if(!canRemember(root,key,query.type())) return;
        if(root.mismatchQueries.size()>=MAX_QUERIES) {
            // Ability identity mismatches dominate. Do not let early boolean/
            // target menus permanently occupy every bounded witness slot.
            var victim=root.mismatchQueries.entrySet().stream()
                .filter(entry -> !entry.getValue().type().equals("CHOOSE_ABILITY"))
                .map(Map.Entry::getKey).findFirst().orElse(null);
            if(victim==null) return;
            root.mismatchQueries.remove(victim);
        }
        root.mismatchQueries.put(List.copyOf(key),query);
    }
    private static int quality(Map<String,Object> example) {
        return (Boolean.TRUE.equals(example.get("expectedQueryAvailable"))?1:0)
            +(Boolean.TRUE.equals(example.get("requestedBindingAvailable"))?2:0);
    }
    static void addExample(List<Map<String,Object>> examples,Map<String,Object> example) {
        var detached=Map.copyOf(example);
        if(examples.contains(detached)) return;
        if(examples.size()<MAX_EXAMPLES) {examples.add(detached);return;}
        int weakest=0;
        for(int i=1;i<examples.size();i++) if(quality(examples.get(i))<quality(examples.get(weakest))) weakest=i;
        if(quality(detached)>quality(examples.get(weakest))) examples.set(weakest,detached);
    }
    private static long matching(Map<String,String> expected,Query actual,List<String> fields) {
        return actual.bindings().values().stream().filter(candidate -> fields.stream()
            .allMatch(field -> expected.containsKey(field) && Objects.equals(expected.get(field),candidate.get(field)))).count();
    }
    static Map<String,Object> compare(Query expected,Query actual,ActionSearch.Answer requested,int index) {
        var result=EngineMain.map("schemaVersion",1,"firstDivergentQuery",index,
            "expectedQueryAvailable",expected!=null,"actualType",actual.type(),"actualMenuSize",actual.menuSize(),
            "inspectedBindings",actual.bindings().size(),"bindingsTruncated",actual.bindings().size()==MAX_BINDINGS && actual.menuSize()>MAX_BINDINGS);
        result.put("diagnosticCategory",expected==null?"missing_expected_witness":"requested_binding_not_captured");
        if(expected!=null) {
            result.put("expectedType",expected.type());result.put("actorMatches",expected.actor().equals(actual.actor()));
            result.put("expectedMenuSize",expected.menuSize());
            var fields=expected.bindings().get(requested);
            result.put("requestedBindingAvailable",fields!=null);
            if(fields!=null) {
                var matches=new LinkedHashMap<String,Integer>();
                fields.forEach((name,value) -> matches.put(name,(int)actual.bindings().values().stream()
                    .filter(candidate -> Objects.equals(value,candidate.get(name))).count()));
                // Counts are independent per component, not a claimed matching
                // candidate. Never emit hashes, IDs, rules or hidden menu text.
                result.put("candidatesMatchingComponent",matches);
                boolean available=fields.keySet().containsAll(SEMANTIC_FIELDS);
                result.put("semanticComparisonAvailable",available);
                if(available) {
                    long sources=matching(fields,actual,SOURCE_FIELDS),semantics=matching(fields,actual,SEMANTIC_FIELDS);
                    result.put("matchingSourceBindings",sources);result.put("matchingSemanticBindings",semantics);
                    String category=!expected.actor().equals(actual.actor()) || !expected.type().equals(actual.type())?
                        "actor_or_query_changed":semantics>1?"ambiguous_semantic_match":
                        semantics==1 && matches.getOrDefault("lineage",0)==0?"matching_semantics_changed_binding":
                        sources==0?"source_or_effect_changed":"context_or_menu_changed";
                    // Diagnostic only: never use semantic matches to rebind or
                    // accept a rejected action, nor expose private field values.
                    result.put("diagnosticCategory",category);
                }
            }
        }
        return result;
    }
    static void observe(ActionSearch.Run run,Game game,PlayerQueryEvent event,List<ActionSearch.Answer> menu,int index) {
        var key=List.copyOf(run.trace);
        boolean mismatch=index<run.path.size() && !menu.contains(run.path.get(index))
            && !(run.responses.containsKey(run.path.get(index)) && menu.stream().anyMatch(candidate ->
                run.responses.getOrDefault(candidate,candidate).equals(run.responses.get(run.path.get(index)))));
        var expected=run.root.mismatchQueries.get(key);
        boolean informative=mismatch && expected!=null && expected.bindings().containsKey(run.path.get(index));
        if(mismatch && (run.root.mismatchExamples<MAX_EXAMPLES || informative && run.root.mismatchExamples<MAX_EXAMPLES*2)) {
            run.mismatchExample=compare(expected,snapshot(run,game,event,menu),run.path.get(index),index);
            run.root.mismatchExamples++;
        } else if(!mismatch && canRemember(run.root,key,event.getQueryType().name())) {
            remember(run.root,key,snapshot(run,game,event,menu));
        }
    }
}
