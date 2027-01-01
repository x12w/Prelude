package com.shurufa.ime;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/** 只接收主词典的索引及频次档位。短回复由已知词组成，不写入用户词库。 */
final class ChatPrior {
    static final ChatPrior EMPTY = new ChatPrior();
    private final HashMap<String, Integer> bins = new HashMap<>();

    private final HashMap<String, List<String>> byHead = new HashMap<>();

    void expand(java.util.Set<String> words, List<String> heads) {
        for (int j=0; j<Math.min(8, heads.size()); j++) {
            List<String> list = byHead.get(heads.get(j));
            if (list == null) continue;
            words.addAll(list.subList(0, Math.min(j < 3 ? 6 : 3, list.size())));
        }
    }

    static final class Reply {
        final String text;
        final int[] ids;
        final int level;
        Reply(String text, int[] ids, int level) {
            this.text = text;
            this.ids = ids;
            this.level = level;
        }
    }

    private final HashMap<String, List<Reply>> phrases = new HashMap<>();
    List<Reply> replies(String initials) { return phrases.get(initials); }

    static ChatPrior read(InputStream in, List<String> words, int baseSize,
                          List<short[]> readings, List<String> names) throws IOException {
        BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
        try {
            String[] header = fields(r, 4);
            if (!header[0].equals("PreludeChat1") || Integer.parseInt(header[1]) != baseSize)
                throw new IOException("聊天词频与内置词表不匹配");
            int n = Integer.parseInt(header[2]);
            if (n < 1 || n > 8192 || n > baseSize) throw new IOException("聊天词频条数异常");
            int m = Integer.parseInt(header[3]);
            if (m < 0 || m > 1024) throw new IOException("短语计数异常");
            ChatPrior data = new ChatPrior();
            int previous = -1;
            for (int i = 0; i < n; i++) {
                String[] row = fields(r, 4);
                int id = Integer.parseInt(row[0]), hash = Integer.parseInt(row[1]);
                int all = Integer.parseInt(row[2]), start = Integer.parseInt(row[3]);
                if (id <= previous || id >= baseSize || words.get(id).hashCode() != hash
                        || all < 7 || all > 21 || start > all || (start != 0 && start < 4)
                        || data.bins.put(words.get(id), (all << 5) | start) != null)
                    throw new IOException("聊天词频校验失败");
                String word = words.get(id);
                if (word.length() >= 2 && word.length() <= 4) {
                    String key = word.substring(0,1);
                    List<String> group = data.byHead.get(key);
                    if (group == null) data.byHead.put(key, group = new ArrayList<>());
                    group.add(word);
                }
                previous = id;
            }
            java.util.Comparator<String> byFrequency = new java.util.Comparator<String>() {
                public int compare(String a, String b) { return Integer.compare(data.bins.get(b), data.bins.get(a)); }
            };
            for (List<String> group : data.byHead.values()) java.util.Collections.sort(group, byFrequency);
            String last = "";
            for (int i = 0; i < m; i++) {
                String[] row = fields(r, 3);
                String[] parts = row[0].split(" ", -1);
                int hash = Integer.parseInt(row[1]), level = Integer.parseInt(row[2]);
                if (parts.length < 2 || parts.length > 5 || level < 7 || level > 23)
                    throw new IOException("短语分段异常");
                int[] ids = new int[parts.length];
                StringBuilder text = new StringBuilder(), key = new StringBuilder();
                for (int j = 0; j < ids.length; j++) {
                    int id = ids[j] = Integer.parseInt(parts[j]);
                    if (id < 0 || id >= baseSize) throw new IOException("短语索引越界");
                    text.append(words.get(id));
                    for (short sy : readings.get(id)) {
                        String name = names.get(sy);
                        if (name.length() < 2 || "bpmfdtnlgkhjqxzcsrwy".indexOf(name.charAt(0)) < 0)
                            throw new IOException("短语声母校验失败");
                        key.append(name.charAt(0));
                    }
                }
                String s = text.toString(), code = key.toString();
                if (s.length() != code.length() || s.length() < 3 || s.length() > 5
                        || s.hashCode() != hash || s.compareTo(last) <= 0 || !ReviewHistory.eligible(s))
                    throw new IOException("短语校验失败");
                Reply reply = new Reply(s,ids,level);
                data.addReply(code,reply);
                data.addReply(KeyGeometry.toT9(code),reply);
                last = s;
            }
            if (r.readLine() != null) throw new IOException("聊天词频有多余记录");
            return data;
        } catch (NumberFormatException ex) {
            throw new IOException("聊天词频格式错误", ex);
        }
    }

    private void addReply(String code, Reply reply) {
        List<Reply> group=phrases.get(code);
        if (group==null) phrases.put(code,group=new ArrayList<>());
        group.add(reply);
    }

    private static String[] fields(BufferedReader r, int size) throws IOException {
        String line = r.readLine();
        if (line == null || line.length() > 64) throw new IOException("聊天词频记录异常");
        String[] fields = line.split("\t", -1);
        if (fields.length != size) throw new IOException("聊天词频字段数错误");
        return fields;
    }

    boolean frequent(String word) {
        Integer code = bins.get(word);
        return code != null && (code >> 5) >= 13;
    }

    boolean contains(String word) { return bins.containsKey(word); }

    // 将分档计数换算成相对于原语言模型的增量。已有强上文时，同样的词频只贡献很小一部分。
    static final double CAP = 3.5;
    private static final double SCALE = .8, MASS = 130_000_000;
    double bonus(String word, double lm, boolean start) {
        Integer code = bins.get(word);
        if (code == null) return 0;
        int heads = code & 31;
        double mass = 1 << (code >> 5);
        if (start && heads != 0) mass += 6.0 * (1 << heads);
        return Math.min(CAP, SCALE * Math.log1p(mass / (MASS * Math.exp(lm))));
    }
}
