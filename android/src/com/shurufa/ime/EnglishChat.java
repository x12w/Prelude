package com.shurufa.ime;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** Public conversational priors. Independent of dictionary ordering and user history.
 * Only the explicitly authored short forms may add new spellings to suggestions. */
final class EnglishChat {
    private final HashMap<String,Double> priors=new HashMap<>();
    private final TreeMap<String,Double> extra=new TreeMap<>();
    private static final Pattern WORD=Pattern.compile("[a-z]+(?:'[a-z]+)?");

    EnglishChat(InputStream input) throws IOException {
        BufferedReader in=new BufferedReader(new InputStreamReader(input,"US-ASCII"));
        String[] header=fields(in,2);
        if (!header[0].equals("PEC1")) throw new IOException("English conversation version");
        int words=number(header[1],1,24576);
        for (int i=0;i<words;i++) {
            String[] row=fields(in,3);
            String w=word(row[0]);
            double p=-number(row[1],1,4096)/256.;
            if (w.length()<2 || priors.put(w,p)!=null) throw new IOException("conversation word");
            if (number(row[2],0,1)==1) extra.put(w,p);
        }
        if (extra.size()>512) throw new IOException("conversation forms");
        if (in.read()!=-1) throw new IOException("conversation trailing data");
    }

    private static String word(String w) throws IOException {
        if (w.length()>24 || !WORD.matcher(w).matches()) throw new IOException("conversation spelling");
        return w;
    }

    private static String[] fields(BufferedReader in,int count) throws IOException {
        String s=in.readLine();
        if (s==null || s.length()>96) throw new IOException("conversation line");
        String[] row=s.split("\t",-1);
        if (row.length!=count) throw new IOException("conversation columns");
        return row;
    }

    private static int number(String s,int min,int max) throws IOException {
        try {
            int n=Integer.parseInt(s);
            if (n>=min && n<=max) return n;
        } catch (NumberFormatException bad) { throw new IOException(bad); }
        throw new IOException("conversation range");
    }

    boolean literal(String w) { return extra.containsKey(w); }

    double adjustment(String w,double base) {
        Double p=priors.get(w);
        if (p==null) return 0;
        // Retain the dictionary's broad vocabulary, particularly on a partial
        // prefix. The neural scorer already accounts for conversational context.
        return Math.max(-2,Math.min(3,p-base))*.70;
    }

    Map<String,Double> completions(String prefix) {
        if (prefix.length()<2) return Collections.emptyMap();
        return extra.subMap(prefix,prefix+'\uffff');
    }
}
