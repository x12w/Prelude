package com.shurufa.ime;

import java.util.ArrayList;
import java.util.Properties;

/** Aggregate transition counts. No key strings, timestamps, app IDs or coordinates. */
final class KeyCounts {
    private final int[][][] counts = {null, new int[27][26], new int[27][26], new int[9][8], new int[27][26]};

    private final ArrayList<Receipt> edits=new ArrayList<>();

    // Keep only per-row transition totals. No ordered key sequence is stored.
    // Reapplying later increments handles edits in the middle of the field,
    // even when a counter crosses the 255 rescaling threshold.
    final class Receipt {
        private final int mode;
        private final int[][] before,increments;
        private boolean active=true;
        Receipt(int mode) {
            this.mode = mode;
            before = new int[counts[mode].length][];
            increments = new int[before.length][];
        }
        void add(int from,int key) {
            if (increments[from]==null) increments[from]=new int[counts[mode][from].length];
            increments[from][key]++;
        }
        private void apply(int from) {
            int[] row=counts[mode][from], delta=increments[from];
            if (before[from]==null) before[from]=row.clone();
            else System.arraycopy(row,0,before[from],0,row.length);
            if (!active) return;
            for (int key=0;key<row.length;key++) for (int n=delta[key];n>0;n--) {
                if (row[key]==255) for (int j=0;j<row.length;j++) row[j]/=2;
                row[key]++;
            }
        }
        void undo() { change(false); }
        boolean change(boolean restore) {
            synchronized (KeyCounts.this) {
                int start=edits.indexOf(this);
                if (start<0 || active==restore) return false;
                active=restore;
                for (int row=0;row<before.length;row++) if (before[row]!=null) {
                    System.arraycopy(before[row],0,counts[mode][row],0,before[row].length);
                    for (int i=start;i<edits.size();i++) {
                        Receipt later=edits.get(i);
                        if (later.mode==mode && later.increments[row]!=null) later.apply(row);
                    }
                }
                return true;
            }
        }
    }

    synchronized Receipt observe(int mode, String code) {
        if (mode<=0 || mode>=counts.length || code.isEmpty()) return null;
        for (int i=0; i<code.length(); i++) if (KeyPredictor.index(mode, code.charAt(i)) < 0) return null;
        Receipt receipt = new Receipt(mode);
        int previous = 0;
        for (int i=0; i<code.length(); i++) {
            int key = KeyPredictor.index(mode, code.charAt(i));
            receipt.add(previous,key);
            previous = key+1;
        }
        if (edits.size()>=128) edits.remove(0);
        edits.add(receipt);
        for (int i=0;i<receipt.increments.length;i++) if (receipt.increments[i]!=null) receipt.apply(i);
        return receipt;
    }

    synchronized void blend(int mode, String prefix, float[] probabilities) {
        int last = prefix.isEmpty() ? 0 : KeyPredictor.index(mode, prefix.charAt(prefix.length()-1))+1;
        int[] row = counts[mode][last];
        int total = 0;
        for (int n : row) total += n;
        if (total < 6) return;
        double weight = .24 * total / (total+24.);
        for (int i=0; i<row.length; i++)
            probabilities[i] = (float)((1-weight)*probabilities[i] + weight*row[i]/total);
    }

    synchronized void finishEdits() { edits.clear(); }

    synchronized void clearLanguage(boolean english) {
        for (int i=edits.size()-1;i>=0;i--)
            if ((edits.get(i).mode==KeyPredictor.ENGLISH)==english) edits.remove(i);
        for (int mode=1;mode<counts.length;mode++)
            if ((mode==KeyPredictor.ENGLISH)==english) {
                for (int[] row:counts[mode]) java.util.Arrays.fill(row,0);
            }
    }

    synchronized void write(Properties p) {
        for (int mode=1; mode<counts.length; mode++) {
            int[][] table = counts[mode];
            StringBuilder data = new StringBuilder();
            boolean used = false;
            for (int[] row : table) for (int n : row) {
                if (n > 0) used = true;
                data.append(Character.forDigit(n >> 4, 16)).append(Character.forDigit(n & 15, 16));
            }
            if (used) p.setProperty("key_counts_"+mode, data.toString());
        }
    }

    void read(Properties p) {
        for (int mode=1; mode<counts.length; mode++) {
            int[][] table = counts[mode];
            String data = p.getProperty("key_counts_"+mode, "");
            int size = table[0].length;
            if (data.length() != table.length * size * 2 || !data.matches("[0-9a-f]+")) continue;
            for (int i=0; i<data.length()/2; i++)
                table[i/size][i%size] = Character.digit(data.charAt(i*2),16)*16 + Character.digit(data.charAt(i*2+1),16);
        }
    }
}
