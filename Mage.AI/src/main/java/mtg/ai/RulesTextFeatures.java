package mtg.ai;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/** Lexical features of visible card rules, not prompt text or advice. */
final class RulesTextFeatures {
    private static final int CACHE_LIMIT=8192, KEY_LIMIT=4096;
    private static final Pattern MARKUP=Pattern.compile("<[^>]*>|&(?:#[xX]?[0-9a-fA-F]+|[a-zA-Z]+);"),
        UUID=Pattern.compile("(?i)\\b[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}\\b"),
        WORD=Pattern.compile("\\{[a-z0-9/]+}|[\\p{L}\\p{N}]+");
    private static final ConcurrentHashMap<String,List<String>> CACHE=new ConcurrentHashMap<>();

    private static List<String> line(String text) {
        if(text.length()>KEY_LIMIT) return parse(text); // Don't retain unusually large keys in the cache.
        var cached=CACHE.get(text);
        if(cached!=null) return cached;
        if(CACHE.size()>=CACHE_LIMIT) CACHE.clear();
        return CACHE.computeIfAbsent(text,RulesTextFeatures::parse);
    }
    private static List<String> parse(String text) {
        String plain=UUID.matcher(MARKUP.matcher(text).replaceAll(" ")).replaceAll(" ").toLowerCase(Locale.ROOT);
        var matcher=WORD.matcher(plain);var result=new LinkedHashSet<String>();
        String last=null;
        while(matcher.find()) {
            String word=matcher.group();
            result.add("word:"+word);
            if(last!=null) result.add("pair:"+last+" "+word);
            last=word;
        }
        return List.copyOf(result);
    }
    static List<String> card(Object rules) {
        if(!(rules instanceof List<?> lines) || lines.isEmpty()) return List.of();
        if(lines.size()==1) return lines.get(0) instanceof String s?line(s):List.of();
        var result=new LinkedHashSet<String>();
        for(Object raw:lines) if(raw instanceof String s) result.addAll(line(s));
        return List.copyOf(result);
    }
}
