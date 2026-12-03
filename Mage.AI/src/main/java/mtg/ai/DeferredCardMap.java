package mtg.ai;

import java.util.*;
import mage.MageObjectImpl;
import mage.abilities.AbilitiesImpl;
import mage.abilities.mana.ActivatedManaAbilityImpl;
import mage.cards.Card;
import mage.cards.CardImpl;
import mage.constants.Zone;
import mage.game.Game;
import mage.players.Library;
import mage.util.Copyable;

/** Copy-on-read card storage for an already detached search snapshot.
 * Unexposed cards are immutable templates. Every API returning a card detaches
 * it first; subsequent game copies eagerly copy only cards already exposed.
 * Never install this on a live game whose card references have escaped.
 */
final class DeferredCardMap extends AbstractMap<UUID,Card>
        implements Copyable<DeferredCardMap>, java.io.Serializable {
    private static final long serialVersionUID=1L;
    // Registration changes much less often than game state. Share the immutable
    // UUID layout across forks and copy only a dense array and escaped cards.
    private static final class Layout implements java.io.Serializable {
        private static final long serialVersionUID=1L;
        final UUID[] ids;
        final Map<UUID,Integer> slots;
        Layout(Set<UUID> keys) {
            ids=keys.toArray(UUID[]::new);
            slots=new HashMap<>(Math.max(1,(int)(ids.length/0.75f)+1));
            for(int i=0;i<ids.length;i++) slots.put(ids[i],i);
        }
    }
    private static final Layout EMPTY=new Layout(Set.of());
    private Layout layout;
    private Card[] cards;
    private BitSet owned;
    private BitSet exclusive;

    DeferredCardMap(Map<UUID,Card> detached) {
        var ordered=new HashMap<>(detached);
        layout=ordered.isEmpty()?EMPTY:new Layout(ordered.keySet());
        cards=ordered.values().toArray(Card[]::new);
    }
    private DeferredCardMap(Layout layout,Card[] cards,BitSet exclusive) {
        this.layout=layout;this.cards=cards;this.exclusive=exclusive;
    }

    // Library.putOnBottom in pinned XMage only calls these four methods.
    // Ordinary cards therefore need no mutable clone merely to reorder IDs.
    // Multipart/custom zone behavior always retains the engine's detached path.
    private static final ClassValue<Boolean> SIMPLE_LIBRARY_CARD=new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("setZone",Zone.class,Game.class).getDeclaringClass()==CardImpl.class
                    && type.getMethod("getOwnerId").getDeclaringClass()==CardImpl.class
                    && type.getMethod("isOwnedBy",UUID.class).getDeclaringClass()==Card.class
                    && type.getMethod("getId").getDeclaringClass()==MageObjectImpl.class;
            } catch(ReflectiveOperationException ex) {return false;}
        }
    };
    synchronized boolean putTemplateOnBottom(UUID id,UUID owner,Library library,Game game) {
        Integer slot=layout.slots.get(id);
        if(library.getClass()!=Library.class || slot==null) return false;
        Card card=cards[slot];
        if(!SIMPLE_LIBRARY_CARD.get(card.getClass()) || !owner.equals(card.getOwnerId())) return false;
        library.putOnBottom(card,game);
        return true;
    }

    private static final ClassValue<Boolean> STORED_ABILITIES=new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            try {return type.getMethod("getAbilities").getDeclaringClass()==CardImpl.class;}
            catch(ReflectiveOperationException ex) {return false;}
        }
    };
    /** Read printed/attached ability metadata without exposing mutable card templates.
     * Objects shadowing registered cards must be checked through the normal game lookup. */
    synchronized void addPossibleManaCards(Game game,Set<UUID> shadowed,Set<UUID> candidates) {
        var state=game.getState();
        var battlefield=state.getBattlefield();
        var entering=game.getPermanentsEntering();
        for(var card:cards) {
            UUID id=card.getId();
            Zone zone=state.getZone(id);
            if(zone==null) continue;
            if(shadowed.contains(id) || battlefield.containsPermanent(id) || entering.containsKey(id)
                    || !STORED_ABILITIES.get(card.getClass())) {
                candidates.add(id);
                continue;
            }
            var abilities=card.getAbilities();
            if(abilities.getClass()!=AbilitiesImpl.class) {
                candidates.add(id);
                continue;
            }
            for(var ability:abilities) {
                if(ability instanceof ActivatedManaAbilityImpl && ability.getZone().match(zone)) {
                    candidates.add(id);
                    break;
                }
            }
        }
    }

    @Override public synchronized DeferredCardMap copy() {
        var detached=cards.clone();
        exclusive=null; // Nested forks share only cards that have never escaped.
        if(owned!=null) for(int i=owned.nextSetBit(0);i>=0;i=owned.nextSetBit(i+1)) detached[i]=cards[i].copy();
        return new DeferredCardMap(layout,detached,owned==null?null:(BitSet)owned.clone());
    }
    private Card expose(int slot) {
        if(owned==null) owned=new BitSet(cards.length);
        if(!owned.get(slot)) {
            if(exclusive==null || !exclusive.get(slot)) cards[slot]=cards[slot].copy();
            else exclusive.clear(slot);
            owned.set(slot);
        }
        return cards[slot];
    }
    @Override public synchronized Card get(Object key) {
        Integer slot=layout.slots.get(key);
        return slot==null?null:expose(slot);
    }
    @Override public synchronized boolean containsKey(Object key) {return layout.slots.containsKey(key);}
    @Override public synchronized int size() {return cards.length;}
    @Override public synchronized Card put(UUID id,Card card) {
        Objects.requireNonNull(card);
        Integer slot=layout.slots.get(id);
        if(slot==null) {
            replaceLayout(id,card);
            return null;
        }
        Card previous=expose(slot);cards[slot]=card;
        return previous;
    }
    @Override public synchronized Card remove(Object key) {
        Integer slot=layout.slots.get(key);
        if(slot==null) return null;
        Card previous=expose(slot);
        replaceLayout(layout.ids[slot],null);
        return previous;
    }
    // Cold path. Preserve the hash-map registration order without publishing
    // any card values merely to add/remove a key or move its slot.
    private void replaceLayout(UUID id,Card inserted) {
        var keys=new HashSet<>(layout.slots.keySet());
        if(inserted==null) keys.remove(id);else keys.add(id);
        var next=new Layout(keys);
        var values=new Card[next.ids.length];
        var nextOwned=new BitSet(values.length);
        var nextExclusive=exclusive==null?null:new BitSet(values.length);
        for(int i=0;i<next.ids.length;i++) {
            Integer old=layout.slots.get(next.ids[i]);
            if(old==null) {values[i]=inserted;nextOwned.set(i);}
            else {
                values[i]=cards[old];
                if(owned!=null && owned.get(old)) nextOwned.set(i);
                if(nextExclusive!=null && exclusive.get(old)) nextExclusive.set(i);
            }
        }
        layout=next;cards=values;owned=nextOwned.isEmpty()?null:nextOwned;exclusive=nextExclusive;
    }
    @Override public synchronized void clear() {layout=EMPTY;cards=new Card[0];owned=null;exclusive=null;}
    @Override public Set<Entry<UUID,Card>> entrySet() {
        return new AbstractSet<>() {
            @Override public int size() {return DeferredCardMap.this.size();}
            @Override public void clear() {DeferredCardMap.this.clear();}
            @Override public Iterator<Entry<UUID,Card>> iterator() {
                UUID[] keys;
                synchronized(DeferredCardMap.this) {keys=layout.ids;}
                return new Iterator<>() {
                    int next;UUID current;boolean removable;
                    public boolean hasNext() {return next<keys.length;}
                    public Entry<UUID,Card> next() {
                        if(!hasNext()) throw new NoSuchElementException();
                        UUID id=keys[next++];current=id;removable=true;
                        return new Entry<>() {
                            public UUID getKey() {return id;}
                            public Card getValue() {return DeferredCardMap.this.get(id);}
                            public Card setValue(Card value) {return DeferredCardMap.this.put(id,value);}
                            public boolean equals(Object other) {
                                return other instanceof Entry<?,?> e && Objects.equals(id,e.getKey())
                                    && Objects.equals(getValue(),e.getValue());
                            }
                            public int hashCode() {return Objects.hashCode(id)^Objects.hashCode(getValue());}
                        };
                    }
                    public void remove() {
                        if(!removable) throw new IllegalStateException();
                        synchronized(DeferredCardMap.this) {
                            if(layout.slots.containsKey(current)) replaceLayout(current,null);
                        }
                        removable=false;
                    }
                };
            }
        };
    }
}
