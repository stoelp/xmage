package mtg.ai;

import java.util.*;
import java.util.concurrent.*;
import com.google.gson.JsonObject;

/** Bounded request/reply bridge. Only public numeric features cross the pipe. */
final class SearchLeafBridge {
    private final java.util.function.Consumer<Map<String,Object>> sender;
    SearchLeafBridge(java.util.function.Consumer<Map<String,Object>> sender) { this.sender=sender; }
    interface Evaluator { double[] evaluate(List<double[]> rows,long deadline); }
    static final class Failure extends Error {
        Failure(String message) {super(message);}
    }
    private final Map<String,CompletableFuture<JsonObject>> pending=new ConcurrentHashMap<>();
    void complete(JsonObject reply) {
        var future=pending.get(reply.get("id").getAsString());
        // A late response to a timed-out search must not affect another query.
        if(future!=null) future.complete(reply);
    }
    double[] evaluate(int slot,List<double[]> rows,long deadline) {
        if(rows.isEmpty() || rows.size()>64) throw new Failure("Invalid search leaf batch size");
        if(System.nanoTime()>=deadline) throw new ActionSearch.Cut("leaf_time_limit");
        String id=UUID.randomUUID().toString();
        var future=new CompletableFuture<JsonObject>();pending.put(id,future);
        try {
            sender.accept(EngineMain.map("type","searchLeaves","schemaVersion",1,
                "id",id,"slot",slot,"features",rows,"remainingMs",Math.max(0.,(deadline-System.nanoTime())/1000000.)));
            var reply=future.get(Math.max(1,deadline-System.nanoTime()),TimeUnit.NANOSECONDS);
            return decode(reply,rows.size());
        } catch(TimeoutException ex) {throw new ActionSearch.Cut("leaf_time_limit");}
        catch(InterruptedException ex) {Thread.currentThread().interrupt();throw new Failure("Search leaf evaluation interrupted");}
        catch(ExecutionException | RuntimeException ex) {throw new Failure("Search leaf protocol: "+ex);}
        finally {pending.remove(id);}
    }
    static double[] decode(JsonObject reply,int count) {
        if(reply.has("timedOut")) {
            if(!reply.get("timedOut").isJsonPrimitive() || !reply.get("timedOut").getAsJsonPrimitive().isBoolean())
                throw new Failure("Invalid search leaf timeout response");
            if(reply.get("timedOut").getAsBoolean()) throw new ActionSearch.Cut("leaf_time_limit");
        }
        if(reply.has("error")) throw new Failure("Search leaf evaluator: "+reply.get("error").getAsString());
        var values=reply.getAsJsonArray("values");
        if(values==null || values.size()!=count) throw new Failure("Search leaf value count mismatch");
        double[] result=new double[count];
        for(int i=0;i<result.length;i++) {
            if(!values.get(i).isJsonPrimitive() || !values.get(i).getAsJsonPrimitive().isNumber())
                throw new Failure("Invalid search leaf value");
            result[i]=values.get(i).getAsDouble();
            if(!Double.isFinite(result[i]) || Math.abs(result[i])>20) throw new Failure("Invalid search leaf value");
        }
        return result;
    }
}
