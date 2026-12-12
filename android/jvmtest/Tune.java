import com.shurufa.ime.Engine;

/** 评测时用 -D 参数覆盖引擎参数（调参用）：-Dabbr= -Dpure= -Dinterj= -Dwp= -Dfinit= -Dffinal= */
final class Tune {
    static void apply(Engine e) {
        String v;
        if ((v = System.getProperty("abbr")) != null) e.abbrevPenalty = Double.parseDouble(v);
        if ((v = System.getProperty("pure")) != null) e.abbrevPenaltyPure = Double.parseDouble(v);
        if ((v = System.getProperty("interj")) != null) e.interjPenalty = Double.parseDouble(v);
        if ((v = System.getProperty("wp")) != null) e.pureWordPenalty = Double.parseDouble(v);
        if ((v = System.getProperty("pool")) != null) e.predictPool = Integer.parseInt(v);
        if ((v = System.getProperty("finit")) != null) e.initialEditFactor = Double.parseDouble(v);
        if ((v = System.getProperty("ffinal")) != null) e.finalEditFactor = Double.parseDouble(v);
    }
}
