package com.shurufa.ime;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;

/** Bounded arithmetic grammar. No scripts, code evaluation, exponents or locale parsing. */
final class DecimalExpression {
    static final int MAX = 64;
    private final String code;
    private int at, operations;
    private boolean rounded;

    static final class Result {
        final String value;
        final boolean approximate;
        Result(BigDecimal number, boolean rounded) {
            BigDecimal display = number.stripTrailingZeros();
            if (display.scale() > 12) display = display.setScale(Math.max(12,display.scale()-display.precision()+12),
                    RoundingMode.HALF_UP).stripTrailingZeros();
            value = display.toPlainString();
            approximate = rounded || display.compareTo(number) != 0;
        }
        String answer() { return (approximate ? "≈" : "=")+value; }
    }

    private DecimalExpression(String code) { this.code = code; }

    static Result evaluate(String text) {
        if (text.isEmpty() || text.length() > MAX) return null;
        String code = text.replace('×','*').replace('÷','/').replace('−','-');
        if (code.endsWith("=")) code = code.substring(0,code.length()-1);
        DecimalExpression p = new DecimalExpression(code);
        try {
            BigDecimal result = p.sum(0);
            if (p.at != code.length() || p.operations == 0) return null;
            return new Result(result,p.rounded);
        } catch (ArithmeticException | IllegalArgumentException invalid) { return null; }
    }

    private boolean take(char c) {
        if (at == code.length() || code.charAt(at)!=c) return false;
        at++;
        return true;
    }

    private BigDecimal sum(int depth) {
        BigDecimal value = product(depth);
        for (;;) {
            if (take('+')) value = value.add(product(depth));
            else if (take('-')) value = value.subtract(product(depth));
            else return value;
            bounded(value);
        }
    }

    private BigDecimal product(int depth) {
        BigDecimal value = factor(depth);
        for (;;) {
            if (take('*')) value = value.multiply(factor(depth));
            else if (take('/')) {
                BigDecimal by = factor(depth);
                if (by.signum() == 0) throw new ArithmeticException();
                try { value = value.divide(by); }
                catch (ArithmeticException repeating) {
                    value = value.divide(by, MathContext.DECIMAL128);
                    rounded = true;
                }
            } else return value;
            bounded(value);
        }
    }

    private BigDecimal factor(int depth) {
        if (depth > 10) throw new IllegalArgumentException();
        boolean negative = take('-');
        BigDecimal x;
        if (take('(')) {
            x = sum(depth+1);
            if (!take(')')) throw new IllegalArgumentException();
        } else {
            int start = at;
            while (digit()) at++;
            if (take('.')) {
                if (!digit()) throw new IllegalArgumentException();
                while (digit()) at++;
            }
            if (start == at || at-start>24) throw new IllegalArgumentException();
            x = new BigDecimal(code.substring(start, at));
        }
        if (take('%')) { x = x.movePointLeft(2); bounded(x); }
        return negative ? x.negate() : x;
    }

    private boolean digit() { return at<code.length() && code.charAt(at)>='0' && code.charAt(at)<='9'; }
    private void bounded(BigDecimal x) {
        if (++operations>24 || x.precision()>68 || Math.abs(x.scale())>64 || x.precision()-x.scale()>32)
            throw new ArithmeticException();
    }
}
