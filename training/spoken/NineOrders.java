package com.shurufa.ime;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Distill the existing word Transformer into four beam indices per code.
 * Enumerate the complete digit space. Never read replays or user history.
 */
public final class NineOrders {
    private final ArrayList<String> words=new ArrayList<>(), names=new ArrayList<>();
    private final ArrayList<short[]> ids=new ArrayList<>();
    private final HashSet<String> full=new HashSet<>();
    private final HashMap<String,Integer> counts=new HashMap<>();
    private final SentencePrior prior;
    private final Path daily, model;
    private final byte[] odds;

    private NineOrders(Path data,Path models,Path model,Path train,int max) throws IOException {
        this.model=model;
        this.daily=models.resolve("daily-zh.bin");
        try (InputStream in=Files.newInputStream(models.resolve("sentence.bin"))) {
            prior=new SentencePrior(in);
        }
        odds=Files.readAllBytes(train.resolve("odds.bin"));
        if (odds.length!=NineOrder.ODDS_SIZE) throw new IOException("nine-key odds length");
        countSpans(train,max);
        // Only one-character pronunciations contribute to the decoding mask.
        try (BufferedReader in=Files.newBufferedReader(data.resolve("lexicon.tsv"))) {
            for (String row;(row=in.readLine())!=null;) {
                int start=row.indexOf('\t')+1;
                String py=row.substring(start,row.indexOf('\t',start));
                for (String s:py.split(" ")) full.add(Engine.toT9(s));
                if (start!=2 || py.indexOf(' ')>=0) continue;
                if (names.size()>=Short.MAX_VALUE) throw new IOException("too many readings");
                words.add(row.substring(0,1));
                ids.add(new short[]{(short)names.size()});
                names.add(py);
            }
        }
    }

    // Only count spans from the same input files as the encoder. The table
    // never stores strings, frequencies or indices into these training rows.
    private void countSpans(Path train,int max) throws IOException {
        byte[] labels=Files.readAllBytes(train.resolve("labels"));
        if (labels.length!=4095*2) throw new IOException("nine-key label count");
        try (DataInputStream in=new DataInputStream(Files.newInputStream(model))) {
            byte[] table=new byte[labels.length];
            if (in.readInt()!=0x50394931) throw new IOException("wrong encoder type");
            in.readFully(table);
            if (!Arrays.equals(labels,table)) throw new IOException("different training labels");
        }
        char[] alphabet=new char[4096];
        ByteBuffer.wrap(labels).order(ByteOrder.LITTLE_ENDIAN).asCharBuffer().get(alphabet,1,4095);
        for (int n=3;n<=max;n++) {
            ByteBuffer data=ByteBuffer.wrap(Files.readAllBytes(train.resolve(n+".bin")))
                    .order(ByteOrder.LITTLE_ENDIAN);
            if (data.remaining()%(n*4)!=0) throw new IOException("truncated nine-key samples");
            String[] spans=new String[data.remaining()/(n*4)];
            char[] text=new char[n];
            for (int i=0;i<spans.length;i++) {
                for (int j=0;j<n;j++) {
                    int digit=data.getShort(),id=data.getShort();
                    if (digit<4096 || digit>4103 || id<1 || id>=4096)
                        throw new IOException("invalid nine-key sample");
                    text[j]=alphabet[id];
                }
                spans[i]=new String(text);
            }
            Arrays.sort(spans);
            for (int i=0,j;i<spans.length;i=j) {
                j=i+1;
                while (j<spans.length && spans[i].equals(spans[j])) j++;
                if (j-i>=2) counts.put(spans[i],j-i);
            }
        }
    }

    private boolean skip(String code) {
        if (code.chars().allMatch(v -> v==code.charAt(0))) return true;
        int reachable=1;
        for (int j=1;j<=code.length();j++)
            for (int i=0;i<j;i++) if ((reachable&(1<<i))!=0 && full.contains(code.substring(i,j))) {
                reachable|=1<<j;
                break;
            }
        return (reachable&(1<<code.length()))!=0;
    }

    private int rank(String code,AlignedInitials net,DailyWords lm) throws IOException {
        if (skip(code)) return 0;
        AlignedInitials.Result r=net.predict("",code,Collections.emptyList());
        if (r==null || r.text.length>16) throw new IOException("invalid digit beam");
        double[] score=new double[r.text.length];
        ArrayList<Integer> order=new ArrayList<>();
        for (int i=0;i<score.length;i++) if (!ReviewHistory.sensitive(r.text[i])) {
            score[i]=r.score[i]+.15*prior.score(0,r.text[i]);
            order.add(i);
        }
        if (order.size()<4) return 0;
        Comparator<Integer> best=Comparator.<Integer>comparingDouble(i -> -score[i]).thenComparing(i -> r.text[i]);
        order.sort(best);
        int k=Math.min(order.size(),(DailyPaths.MAX_STATES-1)/(code.length()-1));
        String[] texts=new String[k];
        for (int j=0;j<k;j++) texts[j]=r.text[order.get(j)];
        double[] weights=lm.paths("",texts,32);
        if (weights==null) throw new IOException("missing word scores");
        for (int j=0;j<k;j++) {
            int i=order.get(j);
            score[i]=r.score[i]+.7*weights[j]+1.6*Math.log1p(counts.getOrDefault(r.text[i],0));
            if (!Double.isFinite(score[i])) throw new IOException("invalid score");
        }
        int before=pack(order);
        order.subList(0,k).sort(best);
        int after=pack(order);
        return before==after ? 0 : NineOrder.tag(r.text)|after;
    }

    private static int pack(List<Integer> ids) {
        return ids.get(0)|(ids.get(1)<<4)|(ids.get(2)<<8)|(ids.get(3)<<12);
    }

    private void build(Path output,int workers,int max) throws Exception {
        int[] rows=new int[NineOrder.SIZE];
        int limit=NineOrder.index(String.join("",Collections.nCopies(max,"9")))+1;
        AtomicInteger next=new AtomicInteger();
        ExecutorService pool=Executors.newFixedThreadPool(workers);
        try {
            List<Future<Void>> jobs=new ArrayList<>();
            for (int worker=0;worker<workers;worker++) jobs.add(pool.submit(() -> {
                try (InputStream input=Files.newInputStream(model);
                     AlignedInitials net=new AlignedInitials(input,words,ids,names,words.size(),true);
                     InputStream data=Files.newInputStream(daily);
                     DailyWords lm=new DailyWords(data,true)) {
                    for (int i;(i=next.getAndIncrement())<limit;) {
                        if (Thread.interrupted()) throw new InterruptedException();
                        if (i%10000==0) System.out.println(i+"/"+limit);
                        int offset=0, n=3;
                        while (i-offset>=(1<<(3*n))) offset+=1<<(3*n++);
                        char[] keys=new char[n];
                        for (int j=n-1,v=i-offset;j>=0;j--,v>>>=3) keys[j]=(char)('2'+(v&7));
                        String code=new String(keys);
                        if (NineOrder.index(code)!=i) throw new AssertionError("invalid row index");
                        rows[i]=rank(code,net,lm);
                    }
                }
                return null;
            }));
            for (Future<Void> job:jobs) job.get();
        } finally {
            pool.shutdownNow();
        }
        try (DataOutputStream file=new DataOutputStream(new BufferedOutputStream(
                Files.newOutputStream(output,StandardOpenOption.CREATE_NEW)))) {
            file.writeInt(NineOrder.MAGIC);
            for (int row:rows) file.writeInt(row);
            file.write(odds);
        }
        System.out.println("reordered "+Arrays.stream(rows).filter(x->x!=0).count()+" / "+limit);
    }

    public static void main(String[] args) throws Exception {
        if (args.length<6 || args.length>7) throw new IllegalArgumentException(
                "NineOrders DATA PREDICTION NINE_MODEL SAMPLES OUTPUT WORKERS [MAX_LENGTH]");
        int workers=Integer.parseInt(args[5]),max=args.length==7 ? Integer.parseInt(args[6]) : 6;
        if (workers<1 || workers>32 || max<3 || max>6) throw new IllegalArgumentException();
        new NineOrders(Paths.get(args[0]),Paths.get(args[1]),Paths.get(args[2]),Paths.get(args[3]),max)
                .build(Paths.get(args[4]),workers,max);
    }
}
