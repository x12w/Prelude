package com.shurufa.ime;

import java.util.Arrays;

/** An immutable toolbar belongs to one keyboard draft. Identities never change
 * with the order of the slots, so an old press can't trigger a different tool. */
final class KeyboardTools {
    static final String[] IDS = {"mode","clipboard","quick","emoji","privacy","float","settings","hide","symbols","split","voice"};
    static final String[] TITLES = {"切换输入法","剪贴板","快速输入","表情面板","隐私模式","悬浮键盘","设置","收起键盘","符号","横屏分体","语音输入"};
    static final int MODE=0, HIDE=7, SYMBOLS=8, SPLIT=9, VOICE=10;
    static final int MIN=50, MAX=250;
    static final KeyboardTools DEFAULT = new KeyboardTools(new int[]{0,1,2,3,4,5,6,7}, new int[]{100,100,100,100,100,100,100,100});
    static final KeyboardTools FULL=DEFAULT.add(SPLIT).move(SPLIT,6);
    private final int[] order, weights;

    private KeyboardTools(int[] ids, int[] values) { order=ids; weights=values; }
    int size() { return order.length; }
    int id(int i) { return order[i]; }
    int index(int id) {
        for (int i=0;i<size();i++) if (order[i]==id) return i;
        return -1;
    }
    boolean has(int id) { return index(id)>=0; }
    int weight(int id) { return weights[index(id)]; }

    KeyboardTools add(int id) {
        if (has(id) || id<0 || id>=IDS.length) return this;
        int[] a=Arrays.copyOf(order,size()+1), w=Arrays.copyOf(weights,size()+1);
        a[size()]=id;
        w[size()]=100;
        return new KeyboardTools(a,w);
    }

    KeyboardTools remove(int id) {
        int i=index(id);
        if (i<0) return this;
        int[] a=Arrays.copyOf(order,size()-1), w=Arrays.copyOf(weights,size()-1);
        System.arraycopy(order,i+1,a,i,a.length-i);
        System.arraycopy(weights,i+1,w,i,w.length-i);
        return new KeyboardTools(a,w);
    }

    KeyboardTools move(int id, int to) {
        int i=index(id);
        if (i<0 || to<0 || to>=size() || to==i) return this;
        int[] a=order.clone(), w=weights.clone();
        int start=Math.min(i,to);
        System.arraycopy(order,start+(i<to?1:0),a,start+(i<to?0:1),Math.abs(i-to));
        System.arraycopy(weights,start+(i<to?1:0),w,start+(i<to?0:1),Math.abs(i-to));
        a[to]=id;
        w[to]=weights[i];
        return new KeyboardTools(a,w);
    }

    KeyboardTools resize(int id, int weight) {
        int i=index(id);
        if (i<0 || weights[i]==weight || weight<MIN || weight>MAX) return this;
        int[] w=weights.clone();
        w[i]=weight;
        return new KeyboardTools(order,w);
    }

    String encode() {
        StringBuilder text=new StringBuilder();
        for (int i=0;i<size();i++) {
            if (i!=0) text.append('.');
            text.append(slot(order[i])).append(':').append(weights[i]);
        }
        return text.toString();
    }

    /** One character for each tool. Digits first, so older layouts keep their form. */
    private static char slot(int id) { return (char)(id<10 ? '0'+id : 'a'+id-10); }

    static KeyboardTools decode(String text) {
        KeyboardTools out=new KeyboardTools(new int[0],new int[0]);
        if (text.isEmpty()) return out;
        if (text.length()>IDS.length*6) throw new IllegalArgumentException();
        for (String slot:text.split("\\.",-1)) {
            if (slot.length()<4 || slot.charAt(1)!=':') throw new IllegalArgumentException();
            char mark=slot.charAt(0);
            int id=mark>='a' ? mark-'a'+10 : mark<='9' ? mark-'0' : -1, weight=Integer.parseInt(slot.substring(2));
            if (id<0 || id>=IDS.length || out.has(id) || weight<MIN || weight>MAX)
                throw new IllegalArgumentException();
            out=out.add(id).resize(id,weight);
        }
        if (!out.encode().equals(text)) throw new IllegalArgumentException();
        return out;
    }

    boolean matches(KeyboardTools other) {
        return this==other || Arrays.equals(order,other.order) && Arrays.equals(weights,other.weights);
    }

    KeyboardTools visible(boolean splitAvailable) {
        if (splitAvailable || !has(SPLIT)) return this;
        return this==FULL ? DEFAULT : remove(SPLIT);
    }

    /** Pixel-independent minimums keep every target usable. A narrow floating
     * keyboard gets another page instead of several single-digit tap areas. */
    static final class Strip {
        final float[] left=new float[IDS.length],right=new float[IDS.length];
        int start,next;
        float more;
        boolean paged;
    }

    private int minimum(int i) { return id(i)==MODE ? 58 : 32; }

    /** Choose a boundary between tools, never through an icon. Page only if
     * even the two banks together can't accommodate the minimum touch sizes. */
    Strip splitStrip(float pane,int start) {
        if (size()==0 || pane<=0) return new Strip();
        if (start<0 || start>=size()) start=0;
        float room=pane-12;
        int count=0,total=0;
        for (int i=start;i<size();i++) { count+=minimum(i); total+=share(i); }
        int cut=start,sum=0,need=0,best=Integer.MAX_VALUE;
        for (int i=start;i<=size() && need<=room;i++) {
            int distance=Math.abs(2*sum-total);
            if (count-need<=room && distance<best) { best=distance; cut=i; }
            if (i<size()) { need+=minimum(i); sum+=share(i); }
        }
        if (best==Integer.MAX_VALUE) {
            for (need=0;cut<size() && need+minimum(cut)<=room;cut++) need+=minimum(cut);
        }
        KeyboardTools a=new KeyboardTools(Arrays.copyOfRange(order,start,cut),Arrays.copyOfRange(weights,start,cut));
        KeyboardTools b=new KeyboardTools(Arrays.copyOfRange(order,cut,size()),Arrays.copyOfRange(weights,cut,size()));
        Strip result=a.strip(pane,0), tail=b.strip(pane,0);
        for (int i=0;i<IDS.length;i++) if (tail.right[i]>tail.left[i]) {
            result.left[i]=pane+tail.left[i];
            result.right[i]=pane+tail.right[i];
        }
        result.start=start;
        result.next=tail.next==0 ? 0 : cut+tail.next;
        result.paged=start!=0 || tail.paged;
        result.more=pane+(tail.paged ? tail.more : pane-40);
        if (start!=0 && !tail.paged) {
            // Keep the return-to-first-page target clear on the last page.
            float factor=(pane-46)/Math.max(1,pane-12);
            for (int i=0;i<IDS.length;i++) if (result.right[i]>pane) {
                result.left[i]=pane+6+(result.left[i]-pane-6)*factor;
                result.right[i]=pane+6+(result.right[i]-pane-6)*factor;
            }
        }
        return result;
    }

    Strip strip(float width,int start) {
        Strip s=new Strip();
        if (size()==0 || width<=0) return s;
        float room=Math.max(1,width-12);
        int need=0;
        for (int i=0;i<size();i++) need+=minimum(i);
        if (room<need && size()>1) {
            s.paged=true;
            s.more=width-6-Math.min(36,room*.36f);
            room=s.more-6;
        }
        if (!s.paged || start<0 || start>=size()) start=0;
        s.start=start;
        int end=start;
        need=0;
        while (end<size() && (end==start || need+minimum(end)<=room)) need+=minimum(end++);
        s.next=end<size() ? end : 0;
        // Allocate the entire width proportionally. Only pin tools whose
        // share would make them too small, then redistribute the remainder.
        float available=room, sum=0;
        for (int i=start;i<end;i++) sum+=share(i);
        boolean changed;
        do {
            changed=false;
            for (int i=start;i<end && sum>0;i++) {
                int id=id(i);
                if (s.right[id]!=0 || available*share(i)>=minimum(i)*sum) continue;
                s.right[id]=minimum(i);
                available-=minimum(i);
                sum-=share(i);
                changed=true;
            }
        } while (changed);
        float x=6;
        for (int i=start;i<end;i++) {
            int id=id(i);
            s.left[id]=x;
            x+=s.right[id]>0 ? s.right[id] : available*share(i)/sum;
            s.right[id]=i==end-1 ? 6+room : x;
        }
        return s;
    }
    private int share(int i) { return weights[i]*(id(i)==MODE ? 9 : 4); }
}
