package com.shurufa.ime;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** 有界、整表替换的常用拼写。只允许字面匹配已有词条，不接受表达式或全局音节替换。 */
final class SpellingRules {
    static final int MAX_COUNT = 256, MAX_BYTES = 12 * 1024;
    static final String HEADER = "PreludeSpellings1";
    final String digest;
    final int count;
    private final Map<String, List<Rule>> buckets = new HashMap<>();
    private final HashSet<String> readings = new HashSet<>();

    // 只在明确的短答复前允许省去分隔符。不会把所有 en 音节改写成“嗯”。
    private static final java.util.Set<String> REPLIES = new HashSet<String>(java.util.Arrays.asList(
            "haode", "haoa", "haoba", "haoya", "haodi", "haole", "haohao", "haodeya",
            "keyi", "keyia", "keyide", "xing", "xingba", "xingde", "xingya", "meiwenti",
            "zhidao", "zhidaole", "wozhidao", "wozhidaole", "mingbai", "mingbaile", "womingbaile",
            "shoudao", "shoudaole", "xiexie", "xiexieni", "duide", "duiya", "meicuo",
            "wozai", "zaide", "zenme", "zenmele", "zenmo", "zenmole", "dengxia", "dengyixia"));

    static final class Rule {
        final String[] canonical;
        final boolean whole;
        final WordPack.Term form;
        final double adjustment;
        Rule(String[] row, int weight) {
            canonical = row[1].split(" ");
            form = new WordPack.Term(row[0], row[2], 0);
            whole = row[3].equals("whole");
            adjustment = weight / 10.0;
        }

        boolean startsReply(String input, int end) {
            if (!(form.word.equals("嗯") || form.word.equals("嗯嗯")) || input.length() - end > 18) return false;
            // 纯数字无法区分 en 和 fo，九键由用户点选 en 或输入明确分隔符。
            return !Character.isDigit(input.charAt(0)) && REPLIES.contains(input.substring(end).replace("'", ""));
        }
    }

    private SpellingRules(int count, byte[] data) {
        this.count = count;
        digest = WordPack.sha256(data);
    }

    static SpellingRules read(InputStream in) throws IOException {
        byte[] bytes = WordPack.readBytes(in);
        if (bytes.length > MAX_BYTES) throw new IOException("拼音规则过大");
        return parse(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
    }

    static SpellingRules parse(String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES || !text.endsWith("\n")) throw new IOException("拼音规则大小或结尾错误");
        String[] lines = text.split("\n", -1);
        int count = lines.length - 2;
        if (count > MAX_COUNT || !lines[0].equals(HEADER + "\t" + count))
            throw new IOException("拼音规则版本或条数错误");
        SpellingRules result = new SpellingRules(count, bytes);
        HashSet<String> seen = new HashSet<>();
        for (int i = 1; i <= count; i++) {
            String[] row = lines[i].split("\t", -1);
            if (row.length != 5 || !row[0].matches("[一-鿿]{1,8}") || !WordPack.validReading(row[0], row[1])
                    || !row[2].matches("[a-z]{1,6}( [a-z]{1,6}){0,7}") || row[2].length() < 2
                    || row[2].split(" ").length != row[0].length()
                    || row[2].replace(" ", "").equals(row[1].replace(" ", ""))
                    || !(row[3].equals("word") || row[3].equals("whole"))
                    || !row[4].matches("0|-?[1-9][0-9]?")
                    || !seen.add(row[0] + "|" + row[2].replace(" ", "")))
                throw new IOException("拼音规则第 " + i + " 条无效或重复");
            int weight = Integer.parseInt(row[4]);
            if (weight < -80 || weight > 20) throw new IOException("拼音规则权重越界");
            Rule rule = new Rule(row, weight);
            String head = rule.form.full.substring(0, 2);
            result.index(head, rule);
            result.index(KeyGeometry.toT9(head), rule);
            result.readings.add(row[1]);
            result.readings.add(row[2]);
        }
        return result;
    }

    private void index(String key, Rule rule) {
        List<Rule> b = buckets.get(key);
        if (b == null) buckets.put(key, b = new ArrayList<>());
        b.add(rule);
    }

    void retainReadings(java.util.Set<String> into) { into.addAll(readings); }

    List<Rule> starting(String key) {
        List<Rule> matches = buckets.get(key);
        return matches == null ? Collections.<Rule>emptyList() : matches;
    }
}
