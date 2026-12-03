package mtg.ai;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.*;
import mage.constants.RangeOfInfluence;
import mage.abilities.ActivatedAbility;
import mage.abilities.common.PassAbility;
import mage.game.Game;
import mage.player.ai.ComputerPlayerMCTS;
import mage.player.ai.MCTSExecutor;
import mage.player.ai.MCTSPlayer;
import mage.util.XmageThreadFactory;

/** Compatibility adapter for the XMage MCTS implementation. */
class BoundedMctsPlayer extends ComputerPlayerMCTS implements AutoCloseable {
    // Preserve upstream's adaptive think-time policy without copying it. The
    // pinned dependency does not expose this method; a layout change fails closed.
    private static final Method THINK_TIME=thinkTimeMethod();
    private static final Field NODE_GAME=nodeField("game");
    private static final Field NODE_PLAYER=nodeField("playerId");
    private final int searchNodes;
    private final long searchMillis;
    private transient ExecutorService simulations;
    private long totalBudgetMillis;
    transient int completedSearches;

    BoundedMctsPlayer(String name,RangeOfInfluence range,int thinkTime) {
        this(name,range,thinkTime,0,250);
    }
    BoundedMctsPlayer(String name,RangeOfInfluence range,int thinkTime,int nodes,long millis) {
        super(name,range,thinkTime);
        if(nodes<0 || nodes>1024 || millis<1 || millis>2000)
            throw new IllegalArgumentException("Invalid MCTS search budget");
        searchNodes=nodes;searchMillis=millis;
    }
    private BoundedMctsPlayer(BoundedMctsPlayer source) {
        super(source);
        searchNodes=source.searchNodes;searchMillis=source.searchMillis;
        maxThinkTime=source.maxThinkTime;lastPhase=source.lastPhase;
        totalThinkTime=source.totalThinkTime;totalSimulations=source.totalSimulations;
        totalBudgetMillis=source.totalBudgetMillis;
    }
    @Override public BoundedMctsPlayer copy() { return new BoundedMctsPlayer(this); }

    @Override public boolean priority(Game game) {
        game.getState().setPriorityPlayerId(getId());
        game.firePriorityEvent(getId());
        getNextAction(game,MCTSPlayer.NextAction.PRIORITY);
        var choice=root==null?null:root.getAction();
        if(choice==null) {root=null;yieldPriority(game);return false;}
        if(!(choice instanceof ActivatedAbility ability))
            throw new IllegalStateException("MCTS returned a non-activated priority action");
        boolean activated=activateAbility(ability,game);
        if(ability instanceof PassAbility) {yieldPriority(game);return false;}
        if(!activated) {
            // Upstream discards activateAbility's result and always retains
            // priority. A stale/unpayable choice can then repeat indefinitely.
            root=null;yieldPriority(game);
            org.apache.log4j.Logger.getLogger(BoundedMctsPlayer.class).warn(
                "MCTS action could not activate; yielding priority");
        }
        return activated;
    }

    @Override public void selectBlockers(mage.abilities.Ability source,Game game,java.util.UUID defender) {
        getNextAction(game,MCTSPlayer.NextAction.SELECT_BLOCKERS);
        if(root!=null && root.getCombat()!=null) applyBlockPlan(game,root.getCombat());
    }
    void applyBlockPlan(Game game,mage.game.combat.Combat plan) {
        // Ninjutsu, removal and other effects can leave an empty group behind or
        // change group order. Never pair simulated/live groups by array index.
        for(var live:new java.util.ArrayList<>(game.getCombat().getGroups())) {
            if(live.getAttackers().isEmpty()) continue;
            var intended=plan.getGroups().stream().filter(group ->
                java.util.Objects.equals(group.getDefenderId(),live.getDefenderId())
                && group.getAttackers().stream().anyMatch(live.getAttackers()::contains)).findFirst();
            if(intended.isEmpty()) continue;
            var attacker=live.getAttackers().get(0);
            if(game.getPermanent(attacker)==null) continue;
            for(var blocker:new java.util.ArrayList<>(intended.get().getBlockers())) {
                var permanent=game.getPermanent(blocker);
                if(permanent!=null && getId().equals(permanent.getControllerId())
                        && !live.getBlockers().contains(blocker) && live.canBlock(permanent,game))
                    declareBlocker(getId(),blocker,attacker,game);
            }
        }
    }

    private void yieldPriority(Game game) {
        // Cancelling a payment can restore a copied player into the live state.
        // Mark that current instance passed, not just this stale call-stack owner.
        var current=game.getPlayer(getId());
        if(current!=null && current!=this) {current.pass(game);passed=true;}
        else pass(game);
    }

    private static Method thinkTimeMethod() {
        try {
            Method method=ComputerPlayerMCTS.class.getDeclaredMethod("calculateThinkTime",Game.class,MCTSPlayer.NextAction.class);
            method.setAccessible(true);return method;
        } catch(ReflectiveOperationException ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }
    private static Field nodeField(String name) {
        try {
            Field field=mage.player.ai.MCTSNode.class.getDeclaredField(name);
            field.setAccessible(true);return field;
        } catch(ReflectiveOperationException ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }
    static boolean hasDecisionPlayer(mage.player.ai.MCTSNode node) {
        try {
            Game game=(Game)NODE_GAME.get(node);
            var id=(java.util.UUID)NODE_PLAYER.get(node);
            // Upstream caches terminal/player state at node construction. A
            // resumed simulation can stop between decisions with no priority
            // player. Such a leaf is not an actionable state or outcome evidence.
            return game!=null && id!=null && game.getPlayer(id) instanceof MCTSPlayer player
                && player.getNextAction()!=null;
        } catch(IllegalAccessException ex) {
            throw new IllegalStateException("Cannot inspect MCTS decision state",ex);
        }
    }
    static boolean expandDecision(mage.player.ai.MCTSNode node) {
        if(!hasDecisionPlayer(node)) return false;
        try {
            Game game=(Game)NODE_GAME.get(node);
            var player=(MCTSPlayer)game.getPlayer((java.util.UUID)NODE_PLAYER.get(node));
            if(player.getNextAction()==MCTSPlayer.NextAction.SELECT_BLOCKERS) {
                // Upstream getBlocks admits blockers for empty combat groups,
                // then SelectBlockersNextAction indexes their first attacker.
                // Normalize only this private search snapshot, before either
                // enumerating plans or copying them into child simulations.
                game.getCombat().getGroups().removeIf(group -> group.getAttackers().isEmpty());
                if(game.getCombat().getGroups().isEmpty()) return false;
            }
        } catch(IllegalAccessException ex) {
            throw new IllegalStateException("Cannot inspect MCTS combat state",ex);
        }
        node.expand();
        return node.getNumChildren()>0;
    }
    synchronized ExecutorService simulationPool() {
        if(simulations==null) {
            // ThreadUtils accepts AI-SIM-MAD but accidentally rejects AI-SIM-MCTS.
            // Only simulation workers receive the accepted simulation prefix.
            simulations=Executors.newFixedThreadPool(1,new XmageThreadFactory("AI-SIM-MAD-MCTS"));
        }
        return simulations;
    }
    @Override protected void applyMCTS(Game game,MCTSPlayer.NextAction action) {
        int seconds;
        try {seconds=(Integer)THINK_TIME.invoke(this,game,action);}
        catch(ReflectiveOperationException ex) {throw new IllegalStateException("Cannot calculate MCTS budget",ex);}
        if(seconds<=0) return;
        Game snapshot=createMCTSGame(game);
        ((MCTSPlayer)snapshot.getPlayer(getId())).setNextAction(action);
        long millis=Math.min(searchMillis,TimeUnit.SECONDS.toMillis(seconds));
        var task=new TimedSimulation(snapshot,getId(),millis,searchNodes);
        Future<Boolean> future=simulationPool().submit(task);
        try {
            // The task owns its deadline. Unlike upstream invokeAll/cancel, do
            // not merge a tree that is still being mutated by a cancelled job.
            future.get(millis+2000L,TimeUnit.MILLISECONDS);
            root.merge(task.getRoot());
            totalBudgetMillis+=millis;totalThinkTime=totalBudgetMillis/1000;
            totalSimulations+=task.getSimCount();completedSearches++;
        } catch(InterruptedException ex) {
            future.cancel(true);Thread.currentThread().interrupt();
            throw new IllegalStateException("MCTS search interrupted",ex);
        } catch(ExecutionException|TimeoutException ex) {
            future.cancel(true);
            throw new IllegalStateException("MCTS simulation failed to finish within its budget",ex);
        }
    }
    private static final ThreadLocal<TimedSimulation> ACTIVE=new ThreadLocal<>();
    static final class BudgetEnd extends Error {
        BudgetEnd() {super(null,null,false,false);}
    }
    static void checkBudget() {
        TimedSimulation task=ACTIVE.get();
        if(task!=null && task.expired()) throw new BudgetEnd();
    }
    /** Upstream's traversal, with a deadline and cooperative cancellation added. */
    static class TimedSimulation extends MCTSExecutor {
        private final long deadline;
        private final int maxTraversals;
        int completedTraversals;
        TimedSimulation(Game game,java.util.UUID player,long millis) {
            this(game,player,millis,0);
        }
        TimedSimulation(Game game,java.util.UUID player,long millis,int maxTraversals) {
            super(game,player,0);
            this.maxTraversals=maxTraversals;
            deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(millis);
        }
        boolean expired() {return Thread.currentThread().isInterrupted() || System.nanoTime()>=deadline;}
        @Override public Boolean call() {
            simCount=0;completedTraversals=0;
            ACTIVE.set(this);
            try {
                while(!expired() && (maxTraversals==0 || completedTraversals<maxTraversals)) {
                    var node=root;
                    while(!node.isLeaf()) {
                        if(expired()) return false;
                        node=node.select(playerId);
                    }
                    int result;
                    if(!node.isTerminal()) {
                        // Do not let an incomplete simulated decision crash the
                        // live game, or label it a loss. Retain only prior evidence.
                        if(!expandDecision(node) || expired()) return false;
                        if(node.getNumChildren()>1) {
                            node=node.select(playerId);
                            if(node.isTerminal()) result=node.isWinner(playerId)?1:-1;
                            else {
                                if(!hasDecisionPlayer(node)) return false;
                                result=node.simulate(playerId);
                                if(expired()) return false;
                                simCount++;
                            }
                        } else {node=node.select(playerId);result=0;}
                    } else result=node.isWinner(playerId)?1:-1;
                    node.backpropagate(result);
                    completedTraversals++;
                }
            } catch(BudgetEnd expected) {
                // An interrupted rollout is not a loss or a game error. Keep
                // only evidence backpropagated before this incomplete path.
            } finally {ACTIVE.remove();}
            return false;
        }
    }
    @Override public synchronized void close() {
        if(simulations!=null) simulations.shutdownNow();
    }
}
