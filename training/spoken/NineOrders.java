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
    private final int[] codeCounts = new int[1<<19];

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
                int key=1;
                for (int j=0;j<n;j++) {
                    int digit=data.getShort(),id=data.getShort();
                    if (digit<4096 || digit>4103 || id<1 || id>=4096)
                        throw new IOException("invalid nine-key sample");
                    key=key*8+(digit-4096);
                    text[j]=alphabet[id];
                }
                if (n<=6) codeCounts[key]++;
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
        // Each code is a separate replay. Reusing a previous code's prefix
        // changes the batch shape (and can break near ties differently
        // depending on which worker happened to run the previous query).
        lm.clear();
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

    // A code is encoded as a leading 1 and one three-bit digit per position.
    // The two sorted tables store complete beams for the decoder and three
    // independent alternatives for the first page respectively. Both are
    // built solely from training counts and the two frozen encoders.
    private static String code(int key) {
        int n=(31-Integer.numberOfLeadingZeros(key))/3;
        char[] keys=new char[n];
        for (int i=n-1;i>=0;i--,key>>>=3) keys[i]=(char)('2'+(key&7));
        return new String(keys);
    }

    private static void putText(ByteBuffer buf, int[] ids, String text) throws IOException {
        for (int i=0;i<6;i++) {
            int id=i<text.length() ? ids[text.charAt(i)] : 0;
            if (i<text.length() && id==0) throw new IOException("unknown short label");
            buf.putShort((short)id);
        }
    }

    private static AlignedInitials.Result candidates(AlignedInitials net,String code) throws IOException {
        AlignedInitials.Result r=net.predict("",code,Collections.emptyList());
        if (r==null || r.text.length!=16) throw new IOException("short digit beam");
        for (int k=0;k<16;k++)
            if (r.text[k].length()!=code.length() || !Double.isFinite(r.score[k]))
                throw new IOException("short digit candidate");
        return r;
    }

    private void shortCodes(Path samples, Path orders, Path refined, Path output) throws IOException {
        char[] alphabet=new char[4096];
        byte[] labels=Files.readAllBytes(samples.resolve("labels"));
        ByteBuffer.wrap(labels).order(ByteOrder.LITTLE_ENDIAN).asCharBuffer().get(alphabet,1,4095);
        int[] ids=new int[65536];
        for (int i=1;i<alphabet.length;i++) ids[alphabet[i]]=i;
        try (DataInputStream input=new DataInputStream(Files.newInputStream(refined))) {
            byte[] table=new byte[labels.length];
            if (input.readInt()!=0x50394931) throw new IOException("wrong refined encoder type");
            input.readFully(table);
            if (!Arrays.equals(labels,table)) throw new IOException("different refined labels");
        }
        NineOrder usage;
        try (InputStream in=Files.newInputStream(refined.resolveSibling("nine-order.bin"))) {
            usage=new NineOrder(in);
        }
        ArrayList<Integer> beams=new ArrayList<>(), alternatives=new ArrayList<>(), frequent=new ArrayList<>();
        for (int n=3;n<=6;n++) {
            int start=1<<(3*n);
            for (int key=start;key<2*start;key++) {
                if (n>=5) {
                    if (codeCounts[key]>=2) frequent.add(key);
                    continue;
                }
                String digits=code(key);
                if (digits.chars().allMatch(v -> v==digits.charAt(0))) continue;
                alternatives.add(key);
                if (!skip(digits)) beams.add(key);
            }
        }
        // A plausible full reading often bypasses the abbreviated beam.
        // Reserve alternatives for those ambiguous cases only. Spend the
        // remaining space on avoiding inference for common unambiguous codes.
        frequent.sort(Comparator.<Integer>comparingInt(k -> -codeCounts[k]).thenComparingInt(k -> k));
        for (int key:frequent) {
            String digits=code(key);
            if (digits.chars().allMatch(v -> v==digits.charAt(0))) continue;
            if (skip(digits) || usage.initialsOdds(digits)<.5) {
                if (alternatives.size()<20992) alternatives.add(key);
            } else if (beams.size()<4608) beams.add(key);
            if (alternatives.size()==20992 && beams.size()==4608) break;
        }
        Collections.sort(beams);
        Collections.sort(alternatives);
        ByteBuffer data=ByteBuffer.allocate(20+264*beams.size()+40*alternatives.size());
        data.position(20);
        try (InputStream input=Files.newInputStream(model);
             AlignedInitials net=new AlignedInitials(input,words,this.ids,names,words.size(),true);
             InputStream second=Files.newInputStream(refined);
             AlignedInitials current=new AlignedInitials(second,words,this.ids,names,words.size(),true);
             DataInputStream prev=new DataInputStream(new BufferedInputStream(Files.newInputStream(orders)))) {
            int magic=prev.readInt();
            if (magic!=0x50395232 && magic!=0x50395233) throw new IOException("short order format");
            int[] old=new int[512+4096];
            for (int i=0;i<old.length;i++) old[i]=prev.readInt();
            for (int key:beams) {
                String digits=code(key);
                boolean original=digits.length()<=4;
                AlignedInitials.Result r=candidates(original ? net : current,digits);
                int row=original ? old[NineOrder.index(digits)] : 0;
                data.putInt(key).putInt((row&0xffff0000)==NineOrder.tag(r.text) ? row : 0);
                for (int k=0;k<16;k++) {
                    putText(data,ids,r.text[k]);
                    data.putFloat((float)r.score[k]);
                }
            }
            for (int key:alternatives) {
                String digits=code(key);
                AlignedInitials.Result fresh=candidates(current,digits);
                ArrayList<Integer> order=new ArrayList<>();
                double[] scores=new double[16];
                for (int k=0;k<16;k++) {
                    String text=fresh.text[k];
                    if (ReviewHistory.sensitive(text)) continue;
                    scores[k]=fresh.score[k]+Math.log1p(counts.getOrDefault(text,0));
                    order.add(k);
                }
                int n=digits.length();
                if (order.size()<24/n) continue;
                order.sort(Comparator.<Integer>comparingDouble(k -> -scores[k]).thenComparing(k -> fresh.text[k]));
                data.putInt(key);
                int[] packed=new int[24];
                for (int k=0;k<24/n;k++) {
                    String text=fresh.text[order.get(k)];
                    for (int j=0;j<n;j++) {
                        int id=ids[text.charAt(j)];
                        if (id<=0 || id>=4096) throw new IOException("unknown reply label");
                        packed[k*n+j]=id;
                    }
                }
                for (int j=0;j<24;j+=2) {
                    int two=packed[j]<<12 | packed[j+1];
                    data.put((byte)(two>>>16)).putShort((short)two);
                }
            }
        }
        int size=data.position(), replies=(size-20-264*beams.size())/40;
        if (size>(2<<20)) throw new IOException("short key budget");
        data.rewind();
        data.putInt(0x50395333).putInt(size).putInt(0).putInt(Arrays.hashCode(alphabet));
        data.putShort((short)beams.size()).putShort((short)replies);
        java.util.zip.CRC32 crc=new java.util.zip.CRC32();
        crc.update(data.array(),12,size-12);
        data.putInt(8,(int)crc.getValue());
        Files.write(output,Arrays.copyOf(data.array(),size),StandardOpenOption.CREATE_NEW);
        System.out.println("short codes "+beams.size()+" / "+replies);
    }

    public static void main(String[] args) throws Exception {
        if (args.length==7 && args[0].equals("--short")) {
            Path samples=Paths.get(args[4]);
            new NineOrders(Paths.get(args[1]),Paths.get(args[2]),Paths.get(args[3]),samples,6)
                    .shortCodes(samples,Paths.get(args[5]),Paths.get(args[2]).resolve("nine-initials.bin"),
                            Paths.get(args[6]));
            return;
        }
        if (args.length<6 || args.length>7) throw new IllegalArgumentException(
                "NineOrders DATA PREDICTION NINE_MODEL SAMPLES OUTPUT WORKERS [MAX_LENGTH]");
        int workers=Integer.parseInt(args[5]),max=args.length==7 ? Integer.parseInt(args[6]) : 6;
        if (workers<1 || workers>32 || max<3 || max>6) throw new IllegalArgumentException();
        new NineOrders(Paths.get(args[0]),Paths.get(args[1]),Paths.get(args[2]),Paths.get(args[3]),max)
                .build(Paths.get(args[4]),workers,max);
    }
}
