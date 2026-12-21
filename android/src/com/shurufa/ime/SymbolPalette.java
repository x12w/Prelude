package com.shurufa.ime;

/** Literal symbols. The English tab always offers all ASCII punctuation, even
 * on a Chinese keyboard. Keep frequently used operators above the fold. */
final class SymbolPalette {
    private SymbolPalette() { }

    static final String ASCII = ", . ? ! : ; ' \" @ # $ % ^ & * _ ( ) [ ] { } < > - + = / \\ | ` ~";
    private static final String[] LATIN = (", . ? ! : ; ' \" @ # $ % ^ & * _ "
            + "( ) - + = / \\ | [ ] { } ~ ` € £").split(" ");
    private static final String[][] PAGES = {
            ("， 。 ？ ！ 、 ： ； … @ # % & ^ * + - "
                    + "“ ” ‘ ’ （ ） 《 》 — ～ · = / \\ ¥ _").split(" "),
            ("1 2 3 4 5 6 7 8 9 0 . , + - × ÷ = % ^ / "
                    + ": ( ) ° ¥ $ € # @ * ~ £ ₩ ₽ ‰ ² ³ ± ℃ ℉").split(" "),
            ("， 。 ？ ！ 、 ： ； … “ ” ‘ ’ （ ） 【 】 《 》 〈 〉 「 」 『 』 "
                    + "— ～ · ￥ 〔 〕 ﹏ ※ ｛ ｝ 〖 〗 〝 〞 〃 〇").split(" "),
            ASCII.split(" "),
            ("+ − × ÷ = ^ √ ± < > ≤ ≥ ≠ ≈ ∞ π "
                    + "% ‰ ° ² ³ ㎡ ∑ ∏ ∫ ∈ ∪ ∩ ∵ ∴ ∠ ⊥ ∥ ≡ ∣ ∝ ∆ ∂ ∇ ∅").split(" "),
            "① ② ③ ④ ⑤ ⑥ ⑦ ⑧ ⑨ ⑩ Ⅰ Ⅱ Ⅲ Ⅳ Ⅴ Ⅵ Ⅶ Ⅷ Ⅸ Ⅹ ⑴ ⑵ ⑶ ⑷ ⑸ ⅰ ⅱ ⅲ ⅳ ⅴ".split(" "),
            "← → ↑ ↓ ↖ ↗ ↘ ↙ ⇐ ⇒ ★ ☆ ● ○ ■ □ ▲ △ ◆ ◇ ✓ ✗ ♥ ♡ ♪ ※ § № ℃ ™".split(" "),
    };

    static String[] page(int tab, boolean latin) {
        return tab==0 && latin ? LATIN : PAGES[tab];
    }
}
