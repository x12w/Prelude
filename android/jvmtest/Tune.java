import com.shurufa.ime.Engine;

/** 评测时用 -D 参数覆盖引擎参数（调参用）：-Dabbr= -Dpure= -Dinterj= -Dwp= -Dfinit= -Dffinal= */
final class Tune {
    static void apply(Engine e) throws java.io.IOException {
        e.reviewFirst = true;
        String assets = System.getProperty("prediction");
        if (assets == null) {
            for (String path : new String[]{"prediction", "../prediction", "../../prediction"}) {
                if (new java.io.File(path, "context.tsv").isFile()) { assets=path; break; }
            }
        }
        if (assets != null) {
            try (java.io.InputStream ctx = new java.io.FileInputStream(new java.io.File(assets, "context.tsv"));
                 java.io.InputStream terms = new java.io.FileInputStream(new java.io.File(assets, "words.tsv"))) {
                e.loadPrediction(ctx, terms);
            }
        } else System.err.println("未找到补充预测资源，可通过 -Dprediction=目录 指定");
        String v;
        if ((v = System.getProperty("abbr")) != null) e.abbrevPenalty = Double.parseDouble(v);
        if ((v = System.getProperty("pure")) != null) e.abbrevPenaltyPure = Double.parseDouble(v);
        if ((v = System.getProperty("interj")) != null) e.interjPenalty = Double.parseDouble(v);
        if ((v = System.getProperty("wp")) != null) e.pureWordPenalty = Double.parseDouble(v);
        if ((v = System.getProperty("wb")) != null) e.multiWordBonus = Double.parseDouble(v);
        if ((v = System.getProperty("pool")) != null) e.predictPool = Integer.parseInt(v);
        if ((v = System.getProperty("finit")) != null) e.initialEditFactor = Double.parseDouble(v);
        if ((v = System.getProperty("ffinal")) != null) e.finalEditFactor = Double.parseDouble(v);
    }
}
