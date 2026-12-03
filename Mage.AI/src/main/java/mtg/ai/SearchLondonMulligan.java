package mtg.ai;

import java.util.UUID;
import mage.game.Game;
import mage.game.mulligan.LondonMulligan;

/** Mark the engine's synchronous London bottom prompts without parsing their text. */
final class SearchLondonMulligan extends LondonMulligan {
    private record Bottom(Game game,UUID actor,int keep) {}
    private static final ThreadLocal<Bottom> BOTTOM=new ThreadLocal<>();

    SearchLondonMulligan() {super(0);}

    @Override public void mulligan(Game game,UUID actor) {
        var previous=BOTTOM.get();
        BOTTOM.set(new Bottom(game,actor,mulliganDownTo(game,actor)));
        try {super.mulligan(game,actor);}
        finally {if(previous==null) BOTTOM.remove();else BOTTOM.set(previous);}
    }

    static int keepSize(Game game,UUID actor) {
        var bottom=BOTTOM.get();
        return bottom!=null && bottom.game()==game && bottom.actor().equals(actor)?bottom.keep():-1;
    }
}
