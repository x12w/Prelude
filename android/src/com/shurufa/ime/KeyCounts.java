package com.shurufa.ime;

import java.util.Properties;

/** Aggregate transition counts. No key strings, timestamps, app IDs or coordinates. */
final class KeyCounts {
    private final int[][][] counts = {null, new int[27][26], new int[27][26], new int[9][8], new int[27][26]};

    private final long[] revision=new long[counts.length];

    // Only the most recent confirmed commit can be undone. Copies are bounded by 27 rows.
    final class Receipt {
        private final long version;
        private final int mode;
        private final int[][] before;
        Receipt(int mode) {
            this.mode = mode;
            version = ++revision[mode];
            before = new int[counts[mode].length][];
        }
        void undo() {
            synchronized (KeyCounts.this) {
                if (revision[mode] != version) return;
                revision[mode]++;
                for (int i=0; i<before.length; i++) if (before[i] != null) counts[mode][i] = before[i];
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
            int[] row = counts[mode][previous];
            if (receipt.before[previous] == null) receipt.before[previous] = row.clone();
            if (row[key] == 255) for (int j=0; j<row.length; j++) row[j] /= 2;
            row[key]++;
            previous = key+1;
        }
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

    synchronized void clearLanguage(boolean english) {
        for (int mode=1;mode<counts.length;mode++)
            if ((mode==KeyPredictor.ENGLISH)==english) {
                revision[mode]++;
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
