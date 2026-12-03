package mtg.ai;

import java.util.*;

/** Optional threshold policy for opening rollouts; no redraw is scored. */
final class OpeningMulligan {
    private final double[] thresholds;
    private OpeningMulligan(double[] thresholds) {this.thresholds=thresholds;}

    static OpeningMulligan parse(String setting) {
        if(setting==null || setting.isBlank()) return null;
        if(setting.equals("observe")) return new OpeningMulligan(null);
        var parts=setting.split(",",-1);
        if(parts.length!=6) throw new IllegalArgumentException("Supply six mulligan thresholds for hand sizes 2 through 7");
        double[] values=new double[6];
        for(int i=0;i<values.length;i++) {
            double value=Double.parseDouble(parts[i]);
            if(!Double.isFinite(value) || Math.abs(value)>1 || (i>0 && value<values[i-1]))
                throw new IllegalArgumentException("Mulligan thresholds must be nondecreasing and in [-1, 1]");
            values[i]=value;
        }
        return new OpeningMulligan(values);
    }

    Map<String,Object> result(int cards,int samples,int completed,double total,String status) {
        Double threshold=thresholds!=null && cards>=2 && cards<=7?thresholds[cards-2]:null;
        Double value=status.equals("complete") && completed==samples && samples>0 && Double.isFinite(total)?total/samples:null;
        return EngineMain.map("status",status,"cardsIfKept",cards,"requestedSamples",samples,
            "completedSamples",completed,"horizonOwnTurns",2,"meanValue",value,"threshold",threshold,
            "keep",threshold==null || value==null || value>=threshold);
    }
}
