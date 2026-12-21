package com.shurufa.ime;

import java.util.HashMap;
import java.util.Map;

/** Exact, optional literals for built-in and downloaded keyboards. Keep these
 * separate from user frequencies, language models, and long-press mappings. */
final class SymbolNames {
    private static final String[] CODES={"zh","en","ja","ko","es","fr","de","pt","ru"};
    private static final Map<String,String> TABLE=new HashMap<>();

    private static void add(String glyph,String... names) {
        if (names.length!=CODES.length) throw new IllegalArgumentException(glyph);
        for (int i=0;i<names.length;i++) {
            String code=CODES[i];
            for (String spelling:names[i].split(" ")) {
                String key=code+":"+ScriptInput.fold(code,spelling);
                String old=TABLE.put(key,glyph);
                if (old!=null && !old.equals(glyph)) throw new IllegalArgumentException(key);
            }
        }
    }

    static {
        // Literal words for Wubi and handwriting, English, kana, Korean, Spanish,
        // French, German, Portuguese and Russian. Pinyin/T9 retain SymbolCandidates.
        add("+","加 加号","plus add plussign","ぷらす たす","더하기 플러스","más suma sumar","plus addition","plus addition","mais soma somar","плюс сложение");
        add("-","减 减号","minus subtract dash hyphen","まいなす ひく","빼기 마이너스","menos resta restar","moins soustraction","minus subtraktion","menos subtrair","минус вычитание");
        add("×","乘 乘以 乘号","times multiply multiplication","かける かけざん","곱하기 곱셈","multiplicar multiplicación","fois multiplier multiplication","mal multiplizieren","vezes multiplicar","умножить умножение");
        add("÷","除 除以 除号","divide division","わる わりざん","나누기 나눗셈","dividir división","diviser division","geteilt teilen division","dividir divisão","делить деление");
        add("=","等于 等号","equals equal equalto","いこーる いこおる ひとしい","같다 등호 이퀄","igual iguales","égal égale égalité","gleich gleichheitszeichen","igual iguais","равно равняется");
        add("%","百分比 百分号 百分之","percent percentage pct","ぱーせんと ぱあせんと","퍼센트 프로 백분율","porcentaje porciento","pourcent pourcentage","prozent","porcento porcentagem percentual percentagem","процент процентов процента");
        add("‰","千分号 千分比","permille","ぱーみる","퍼밀","pormil","pourmille","promille","pormil","промилле");
        add("±","正负 正负号","plusminus","ぷらすまいなす","플러스마이너스","másmenos","plusmoins","plusminus","maismenos","плюсминус");
        add("≠","不等于 不等号","notequal unequal","のっといこーる","같지않다","distinto diferente","différent inégal","ungleich","diferente","неравно");
        add("≈","约等于 近似","approx approximately","にありーいこーる","약등호","aproximadamente","environ","ungefähr","aproximadamente","примерно");
        add(">","大于 大于号","greaterthan","だいなり","크다","mayorque","supérieur","größer","maiorque","больше");
        add("<","小于 小于号","lessthan","しょうなり","작다","menorque","inférieur","kleiner","menorque","меньше");
        add("≥","大于等于","greaterequal","だいなりいこーる","이상","mayorigual","supérieurouégal","größergleich","maiorigual","большеравно");
        add("≤","小于等于","lessequal","しょうなりいこーる","이하","menorigual","inférieurouégal","kleinergleich","menorigual","меньшеравно");
        add("√","根号 平方根","sqrt squareroot","るーと","루트 제곱근","raíz","racine","wurzel","raiz","корень");
        add("∞","无穷 无穷大","infinity infinite","むげん","무한 무한대","infinito","infini","unendlich","infinito","бесконечность");
        add("π","圆周率","pi","ぱい えんしゅうりつ","파이 원주율","pi","pi","pi","pi","пи");
        add("°","度数","degree degrees","ど","도","grado grados","degré degrés","grad","grau graus","градус градусов");
        add("℃","摄氏度","celsius","せっし","섭씨","celsius","celsius","celsius","celsius","цельсий");
        add("℉","华氏度","fahrenheit","かし","화씨","fahrenheit","fahrenheit","fahrenheit","fahrenheit","фаренгейт");
        add("$","美元 美元符号","dollar dollars usd","どる","달러","dólar dólares","dollar dollars","dollar","dólar dólares","доллар долларов");
        add("€","欧元","euro euros eur","ゆーろ","유로","euro euros","euro euros","euro","euro euros","евро");
        add("£","英镑","pound pounds gbp","ぽんど","파운드","libra","livre sterling","pfund","libra","фунт");
        add("¥","人民币 日元","yen yuan jpy cny","えん","엔 위안","yen yuan","yen yuan","yen yuan","iene yuan","иена юань");
        add("₩","韩元","won krw","うぉん","원 원화","won","won","won","won","вона");
        add("₽","卢布","ruble rouble rub","るーぶる","루블","rublo","rouble","rubel","rublo","рубль рублей рубля");
        add("@","艾特","atsign atsymbol","あっと あっとまーく","골뱅이","arroba","arobase","atzeichen klammeraffe","arroba","собака собачка");
        add("#","井号 井字号","hash hashtag numbersign","しゃーぷ はっしゅたぐ","샵 해시태그","almohadilla hashtag","dièse hashtag","raute hashtag","cerquilha hashtag","решётка хештег");
        add("&","和号","ampersand","あんぱさんど","앰퍼샌드","ampersand","esperluette","kaufmannsund","ecomercial","амперсанд");
        add("*","星号","asterisk","あすたりすく","별표","asterisco","astérisque","sternchen","asterisco","звёздочка");
        add("/","斜杠 正斜杠","slash forwardslash","すらっしゅ","슬래시","barra","barre slash","schrägstrich slash","barra","слеш слэш");
        add("\\","反斜杠","backslash","ばっくすらっしゅ","역슬래시","barrainversa","antislash","backslash","barrainvertida","обратныйслеш");
        add("_","下划线","underscore","あんだーばー","밑줄 언더바","guionbajo","souligné underscore","unterstrich","sublinhado","подчёркивание");
        add("^","次方 次方号 幂运算 幂号 幂符号 插入号 插入符 插入符号 脱字符 尖角号","caret circumflex exponent","きゃれっと はっと","캐럿 삿갓표","circunflejo","circonflexe","zirkumflex","circunflexo","циркумфлекс");
        add("|","竖线 竖杠 管道符","pipe verticalbar","たてぼう","세로줄","barravertical","barreverticale","senkrechtstrich","barravertical","вертикальнаячерта");
        add("`","反引号 重音符","backtick graveaccent","ばっくくぉーと","백틱","acentograve","accentgrave","gravis","acentograve","гравис");
        add("~","波浪号","tilde","ちるだ","물결표","tilde","tilde","tilde","til","тильда");
        add(",","逗号","comma","かんま","쉼표","coma","virgule","komma","vírgula","запятая");
        add(".","句号","period dot fullstop","ぴりおど どっと","마침표","punto","point","punkt","ponto","точка");
        add(":","冒号","colon","ころん","쌍점 콜론","dospuntos","deuxpoints","doppelpunkt","doispontos","двоеточие");
        add(";","分号","semicolon","せみころん","세미콜론","puntoycoma","pointvirgule","semikolon","pontoevírgula","точкасзапятой");
        add("?","问号","question questionmark","はてな ぎもんふ","물음표","interrogación","interrogation","fragezeichen","interrogação","вопрос");
        add("!","感叹号 叹号","exclamation exclamationmark","びっくり かんたんふ","느낌표","exclamación","exclamation","ausrufezeichen","exclamação","восклицание");
        add("…","省略号","ellipsis","さんてんりーだー","말줄임표","suspensivos","suspension","auslassungspunkte","reticências","многоточие");
        add("→","箭头 右箭头","arrow rightarrow","やじるし みぎやじるし","화살표 오른쪽화살표","flecha","flèche","pfeil","seta","стрелка");
    }

    static String find(String code,String input) {
        if (input.isEmpty() || input.length()>48) return null;
        String literal=TABLE.get(code+":"+ScriptInput.strokes(code,input));
        if (literal!=null && code.equals("zh")) {
            int i=",.:;?!".indexOf(literal);
            if (i>=0) return "，。：；？！".substring(i,i+1);
            if (literal.equals("…")) return "……";
        }
        return literal;
    }
}
