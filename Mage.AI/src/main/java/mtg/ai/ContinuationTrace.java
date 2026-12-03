package mtg.ai;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Bounded diagnostics only; never consulted by search or exported as model features. */
final class ContinuationTrace {
    static final int MAX_STEPS=8,MAX_EXAMPLES=4;
    static final Set<String> MANA_TYPES=Set.of("WHITE","BLUE","BLACK","RED","GREEN","COLORLESS");
    record Category(String kind,String value,Integer index) {}
    static Category category(boolean sourceKnown,String effect,String query,String action,Object value,
                             Map<String,String> choices) {
        if(!sourceKnown || !(value instanceof String text)) return null;
        if(query.equals("PLAY_MANA") && action.equals("sendPlayerManaType") && MANA_TYPES.contains(text))
            return new Category("mana_pool",text,null);
        // Only a whole fixed-template casting-cost menu with numeric wire keys
        // is admitted. Never retain/hash labels, rules or private choice strings.
        if(!effect.equals("spell") || !query.equals("CHOOSE_CHOICE") || !action.equals("sendPlayerString")
                || !numericKey(text) || choices==null || choices.isEmpty() || choices.size()>64
                || choices.entrySet().stream().anyMatch(e -> !numericKey(e.getKey()) || route(e.getValue())==null)) return null;
        String label=choices.get(text);
        return label==null?null:new Category("casting_cost",route(label),Integer.parseInt(text));
    }
    static boolean numericKey(String key) {return key!=null && key.matches("[1-9][0-9]?") && Integer.parseInt(key)<=64;}
    static String route(String label) {
        if(label==null) return null;
        if(label.startsWith("Cast with no alternative cost: ")) return "normal";
        if(label.startsWith("Cast with alternative cost: ")) return "alternative";
        return null;
    }
    static String key(UUID id) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(id.toString().getBytes(StandardCharsets.UTF_8)));
        } catch(NoSuchAlgorithmException impossible) {throw new IllegalStateException(impossible);}
    }
    static final class Recorder {
        final List<Map<String,Object>> steps=new ArrayList<>();
        int omitted;
        void add(Set<UUID> visible,UUID source,boolean initialEffect,String effect,String cost,String query,String mode,
                 String action,Object value) {
            add(visible,source,initialEffect,effect,cost,query,mode,action,value,null);
        }
        void add(Set<UUID> visible,UUID source,boolean initialEffect,String effect,String cost,String query,String mode,
                 String action,Object value,Category category) {
            if(steps.size()>=MAX_STEPS) {omitted++;return;}
            var step=new LinkedHashMap<String,Object>();
            step.put("query",query);step.put("mode",mode);step.put("effectKind",effect);step.put("costKind",cost);
            step.put("initialEffect",initialEffect);
            // Only root-observer-known identities may be compared with live choices.
            // Hashes survive per-decision recording normalization; no sampled future
            // identities, hidden menus, labels, text, or opponent responses escape.
            if(source!=null && visible.contains(source)) step.put("sourceKey",key(source));
            step.put("action",action);
            if(category!=null && source!=null && visible.contains(source)) {
                step.put("responseKind",category.kind());step.put("responseEnum",category.value());
                if(category.index()!=null) step.put("responseIndex",category.index());
            }
            if(value instanceof Boolean || value instanceof Integer) step.put("value",value);
            else if(action.equals("sendPlayerUUID") && value instanceof String text) {
                try {
                    UUID id=UUID.fromString(text);
                    if(visible.contains(id)) step.put("responseKey",key(id));
                } catch(IllegalArgumentException invalid) { /* withheld */ }
            }
            steps.add(Collections.unmodifiableMap(step));
        }
        Map<String,Object> snapshot() {
            return Map.of("steps",List.copyOf(steps),"omittedSteps",omitted);
        }
    }
    static final class Accumulator {
        final List<Map<String,Object>> examples=new ArrayList<>();
        int recordedVisits,omittedVisits,unavailableVisits;
        void add(int sample,Map<String,Object> trace) {
            if(trace==null) {unavailableVisits++;return;}
            recordedVisits++;
            for(var example:examples) if(example.get("sample").equals(sample) && example.get("trace").equals(trace)) {
                example.put("visits",((Integer)example.get("visits"))+1);return;
            }
            if(examples.size()>=MAX_EXAMPLES) {omittedVisits++;return;}
            var example=new LinkedHashMap<String,Object>();
            example.put("sample",sample);example.put("visits",1);example.put("trace",trace);examples.add(example);
        }
        Map<String,Object> dto() {
            return Map.of("schemaVersion",1,"scope","observer_initial_attempt_completed_root_visits",
                "recordedVisits",recordedVisits,"omittedVisits",omittedVisits,"unavailableVisits",unavailableVisits,
                "examples",examples.stream().map(Map::copyOf).toList());
        }
    }
}
