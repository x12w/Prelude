package com.shurufa.ime;

import java.util.Arrays;

/** An immutable toolbar belongs to one keyboard draft. Identities never change
 * with the order of the slots, so an old press can't trigger a different tool. */
final class KeyboardTools {
    static final String[] IDS = {"mode","clipboard","quick","emoji","privacy","float","settings","hide","symbols"};
    static final String[] TITLES = {"切换输入法","剪贴板","快速输入","表情面板","隐私模式","悬浮键盘","设置","收起键盘","符号"};
    static final int MODE=0, HIDE=7, SYMBOLS=8;
    static final int MIN=50, MAX=250;
    static final KeyboardTools DEFAULT = new KeyboardTools(new int[]{0,1,2,3,4,5,6,7}, new int[]{100,100,100,100,100,100,100,100});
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
            text.append(order[i]).append(':').append(weights[i]);
        }
        return text.toString();
    }

    static KeyboardTools decode(String text) {
        KeyboardTools out=new KeyboardTools(new int[0],new int[0]);
        if (text.isEmpty()) return out;
        if (text.length()>IDS.length*6) throw new IllegalArgumentException();
        for (String slot:text.split("\\.",-1)) {
            if (slot.length()<4 || slot.charAt(1)!=':') throw new IllegalArgumentException();
            int id=slot.charAt(0)-'0', weight=Integer.parseInt(slot.substring(2));
            if (id<0 || id>=IDS.length || out.has(id) || weight<MIN || weight>MAX)
                throw new IllegalArgumentException();
            out=out.add(id).resize(id,weight);
        }
        if (!out.encode().equals(text)) throw new IllegalArgumentException();
        return out;
    }

    boolean standard() {
        return this==DEFAULT || Arrays.equals(order,DEFAULT.order) && Arrays.equals(weights,DEFAULT.weights);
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
