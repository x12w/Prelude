package com.shurufa.ime;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;

/** Exercise production classes without linking Android or the decoding engine. */
public final class TypingProbe {
    public static void main(String[] args) throws Exception {
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        PrintWriter out = new PrintWriter(new OutputStreamWriter(System.out, StandardCharsets.UTF_8));
        for (String line; (line = in.readLine()) != null;) {
            String op = line.substring(0, 2), s = line.substring(3);
            switch (op) {
                case "ja":
                case "ko": out.println(ScriptInput.compose(op, s)); break;
                case "ro": out.println(ScriptInput.roma(s)); break;
                case "ks": out.println(ScriptInput.fold("ko", s)); break;
                case "t9": out.println(KeyGeometry.toT9(s)); break;
                case "ds":
                    double d = KeyGeometry.distance(s.charAt(0), s.charAt(1));
                    out.println(Math.round(d * d * 4));
                    break;
                case "nb": out.println(KeyGeometry.neighbours(s.charAt(0))); break;
                default: throw new AssertionError(op);
            }
        }
        out.flush();
    }
}
