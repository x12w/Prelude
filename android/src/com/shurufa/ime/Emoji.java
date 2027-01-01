package com.shurufa.ime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** 表情面板分类和口语别名。候选按设备字体实际支持的字形过滤。 */
final class Emoji {
    static final String[] TABS = {"最近", "笑脸", "人物", "心情", "自然", "美食", "活动", "出行", "物品", "符号", "旗帜"};
    private static final String[][] FAVORITES = {
            {},
            split("😀 😃 😄 😁 😆 😅 🤣 😂 🙂 🙃 😉 😊 😇 🥰 😍 🤩 😘 😗 😚 😙 😋 😛 😜 🤪 😝 🤑 🤗 🤭 🤫 🤔 🤐 🤨 😐 😑 😶 😏 😒 🙄 😬 🤥 😌 😔 😪 🤤 😴 😷 🤒 🤕 🤢 🤮 🤧 🥵 🥶 🥴 😵 🤯 🤠 🥳 😎 🤓 🧐 😕 😟 🙁 😮 😯 😲 😳 🥺 😦 😧 😨 😰 😥 😢 😭 😱 😖 😣 😞 😓 😩 😫 🥱 😤 😡 😠 🤬 😈 👿 💀 💩 🤡 👻 👽 🤖 😺 😸 😹 😻 😼 😽 🙀 😿 😾"),
            split("👋 🤚 🖐 ✋ 🖖 👌 🤏 ✌️ 🤞 🤟 🤘 🤙 👈 👉 👆 👇 ☝️ 👍 👎 ✊ 👊 🤛 🤜 👏 🙌 👐 🤲 🤝 🙏 ✍️ 💪 🦵 🦶 👂 👃 🧠 👀 👁 👅 👄 👶 🧒 👦 👧 🧑 👨 👩 🧓 👴 👵 🙍 🙎 🙅 🙆 💁 🙋 🙇 🤦 🤷 👮 👷 💂 🕵️ 👩‍⚕️ 👨‍🎓 👩‍🏫 👨‍💻 👩‍🍳 🧑‍🤝‍🧑 👫 👪 💃 🕺 🏃 🚶"),
            split("❤️ 🧡 💛 💚 💙 💜 🖤 🤍 🤎 💔 ❣️ 💕 💞 💓 💗 💖 💘 💝 💟 💯 💢 💥 💫 💦 💨 💬 💭 💤 ✨ 🎉 🎊 🎈 🎁 🎂 🔥 ⭐ 🌟 ⚡ ☀️ 🌈 ☁️ ❄️ ☔ 🌙 ✅ ❌ ❓ ❗ ⭕ 🆗 🆒 🆕 🔞 ⚠️ 🚫 💤 🎵 🎶 ➕ ➖ ✖️ ➗ ♻️"),
            split("🐶 🐱 🐭 🐹 🐰 🦊 🐻 🐼 🐨 🐯 🦁 🐮 🐷 🐸 🐵 🙈 🙉 🙊 🐔 🐧 🐦 🐤 🦆 🦅 🦉 🐺 🐗 🐴 🦄 🐝 🐛 🦋 🐌 🐞 🐜 🐢 🐍 🦎 🐙 🦑 🦀 🐠 🐟 🐬 🐳 🐋 🦈 🐊 🐅 🐆 🦓 🐘 🦒 🐪 🐄 🐎 🐖 🐑 🐐 🦌 🐕 🐈 🐓 🦃 🕊 🐇 🐁 🌵 🎄 🌲 🌳 🌴 🌱 🌿 🍀 🍁 🍂 🍃 🌷 🌹 🥀 🌺 🌸 🌼 🌻"),
            split("🍎 🍐 🍊 🍋 🍌 🍉 🍇 🍓 🍈 🍒 🍑 🥭 🍍 🥥 🥝 🍅 🍆 🥑 🥦 🥒 🌶 🌽 🥕 🥔 🍠 🥐 🍞 🥖 🧀 🥚 🍳 🥞 🥓 🍗 🍖 🌭 🍔 🍟 🍕 🥪 🌮 🍝 🍜 🍲 🍛 🍣 🍱 🥟 🍤 🍙 🍚 🍘 🍥 🥮 🍢 🍡 🍧 🍨 🍦 🥧 🍰 🎂 🍮 🍭 🍬 🍫 🍿 🍩 🍪 🥛 ☕ 🍵 🧃 🥤 🍶 🍺 🍻 🥂 🍷 🥃 🍸 🍹 🥢 🍽"),
            split("⚽ 🏀 🏈 ⚾ 🎾 🏐 🏉 🎱 🏓 🏸 🥅 🏒 🏏 ⛳ 🏹 🎣 🥊 🥋 ⛸ 🎿 🏂 🏋️ 🤸 ⛹️ 🤺 🏊 🚴 🏆 🥇 🥈 🥉 🏅 🎖 🎫 🎪 🎭 🎨 🎬 🎤 🎧 🎼 🎹 🥁 🎷 🎺 🎸 🎻 🎲 🧩 🎯 🎳 🎮 🕹 🎰"),
            split("🚗 🚕 🚙 🚌 🚎 🏎 🚓 🚑 🚒 🚐 🚚 🚛 🚜 🛵 🏍 🚲 🛴 🚨 🚔 🚍 🚘 🚖 🚡 🚠 🚃 🚋 🚝 🚄 🚅 🚈 🚂 🚆 🚇 🚊 🚉 ✈️ 🛫 🛬 🚀 🛸 🚁 ⛵ 🚤 🛳 🚢 ⚓ ⛽ 🚧 🚦 🗺 🗽 🗼 🏰 🏯 🏟 🎡 🎢 🎠 ⛲ 🏖 🏝 ⛰ 🏔 🗻 🏕 🏠 🏡 🏢 🏥 🏦 🏨 🏪 🏫 🏛 ⛪ 🕌 🌃 🌆 🌇 🌉"),
            split("💡 🔦 🕯 📱 💻 ⌨️ 🖥 🖨 🖱 💽 💾 💿 📷 📸 📹 🎥 📞 ☎️ 📺 📻 ⏰ ⌛ ⏳ 🔋 🔌 💰 💴 💵 💳 💎 ⚖️ 🔧 🔨 🛠 ⚙️ 🔫 💣 🔪 🛡 🔮 💊 💉 🧬 🌡 🚽 🚿 🛁 🔑 🗝 🚪 🛋 🛏 🧸 🎁 🎈 ✉️ 📩 📦 📝 📁 📅 📌 📎 ✂️ 🔒 🔓 🔍 📖 📚 🏷 ✏️ 🖊 📣 🔔 🔕"),
    };

    private static String[][] defaults() {
        String[][] out=java.util.Arrays.copyOf(FAVORITES,TABS.length);
        out[9]=split("㊗️ ㊙️ 🈴 🆗 🆙 🆕 🔴 🟢");
        out[10]=split("🏁 🚩 🏳️ 🏴 🏳️‍🌈 🇨🇳");
        return out;
    }
    static volatile String[][] CATS = defaults();
    private static volatile Map<String,List<String>> variants = Collections.emptyMap();
    private static volatile Map<String,List<String>> names = Collections.emptyMap();

    static List<String> tones(String glyph) {
        List<String> options=variants.get(key(glyph));
        return options==null ? Collections.<String>emptyList() : options;
    }

    static List<String> named(String input) {
        List<String> matches=names.get(input);
        return matches==null ? Collections.<String>emptyList() : matches;
    }

    /** Publish a complete snapshot. Existing hand-picked favorites come first,
     * with the rest of each Unicode group following in keyboard order. */
    static void loadCatalog(java.io.InputStream input) throws java.io.IOException {
        ArrayList<ArrayList<String>> groups=new ArrayList<>();
        HashMap<String,List<String>> tones=new HashMap<>(), codes=new HashMap<>();
        HashMap<String,String> bases=new HashMap<>();
        for (int i=0;i<TABS.length;i++) groups.add(new ArrayList<String>());
        try (java.io.BufferedReader r=new java.io.BufferedReader(new java.io.InputStreamReader(input,"UTF-8"))) {
            String line;
            while ((line=r.readLine())!=null) {
                if (line.startsWith("#")) continue;
                String[] t=line.split("\t");
                if (t.length!=5 || t[1].isEmpty() || t[4].isEmpty()) throw new java.io.IOException("表情条目格式错误");
                int tab=Integer.parseInt(t[0]);
                if (tab<1 || tab>=TABS.length) throw new java.io.IOException("表情分组错误");
                if (t[1].equals(t[2])) {
                    groups.get(tab).add(t[1]);
                    bases.put(key(t[1]),t[1]);
                } else {
                    String first=key(t[2]);
                    if (!tones.containsKey(first)) indexTerm(tones,first,t[2]);
                    indexTerm(tones,first,t[1]);
                }
                indexTerm(codes,t[4],t[1]);
                if (t[4].length()>=6) indexTerm(codes,KeyGeometry.toT9(t[4]),t[1]);
            }
        } catch (NumberFormatException malformed) { throw new java.io.IOException("表情分组错误",malformed); }
        String[][] ordered=defaults();
        HashSet<String> used=new HashSet<>();
        ArrayList<ArrayList<String>> buckets=new ArrayList<>();
        for (int i=0; i<ordered.length; i++) {
            ArrayList<String> items=new ArrayList<>();
            buckets.add(items);
            if (i!=0) for (String g : ordered[i]) {
                String canonical=bases.get(key(g));
                if (canonical!=null && used.add(canonical)) items.add(canonical);
            }
        }
        for (int i=1;i<TABS.length;i++) {
            for (String g : groups.get(i)) if (used.add(g)) buckets.get(i).add(g);
            ordered[i]=buckets.get(i).toArray(new String[0]);
        }
        for (List<String> row : new ArrayList<>(tones.values()))
            for (String g : row) tones.put(key(g),row);
        variants=tones;
        names=codes;
        concrete=null;
        CATS=ordered;
    }

    private static String[] split(String s) { return s.split(" "); }

    // 自编常用口语表优先（一个词可对应多个表情）；不在表里的词再查 CLDR 词表（assets/emoji.tsv）
    private static final HashMap<String, java.util.ArrayList<String>> WORD = new HashMap<>();
    private static final HashMap<String, String[]> CLDR = new HashMap<>();
    private static void put(String emoji, String words) {
        for (String w : words.split(" ")) {
            java.util.ArrayList<String> l = WORD.get(w);
            if (l == null) WORD.put(w, l = new java.util.ArrayList<>());
            if (!l.contains(emoji)) l.add(emoji);
        }
    }
    // Only explicit object names qualify for a single-syllable shortcut. Reading
    // the general homophone list here would also match pronouns, particles etc.
    private static final Map<String,String> animalCodes = new HashMap<>();
    private static final HashSet<String> animalNames = new HashSet<>();

    private static void animal(String code, String aliases, String glyphs) {
        String noun = aliases.split(" ")[0];
        animalNames.add(noun);
        animalCodes.put(code, noun);
        if (code.length() >= 3) {
            String digits = KeyGeometry.toT9(code);
            // Never choose between two unrelated animals sharing a nine-key code.
            animalCodes.put(digits, animalCodes.containsKey(digits) ? "" : noun);
        }
        for (String g : glyphs.split(" ")) put(g, aliases);
    }

    static String animalKeyword(String code) { return animalCodes.get(code); }
    static boolean animalName(String text) { return animalNames.contains(text); }

    static {
        animal("zhu", "猪 小猪 猪猪 猪仔 小猪仔 一头猪 一只猪", "🐖 🐷");
        animal("gou", "狗 小狗 狗狗 小狗狗 狗子 小狗子", "🐶 🐕");
        animal("mao", "猫 小猫 猫咪 猫猫 小猫咪 喵星人", "🐱 🐈");
        animal("tu", "兔 兔子 小兔 小兔子 兔兔", "🐰 🐇");
        animal("niu", "牛 小牛 牛牛", "🐮 🐂 🐄");
        animal("ma", "马 小马 马儿", "🐴 🐎");
        animal("ji", "鸡", "🐔 🐓");
        animal("hou", "猴 猴子 小猴 小猴子", "🐵 🐒");
        animal("hu", "虎 老虎 小老虎 老虎头", "🐯 🐅");
        animal("shu", "鼠 老鼠 小老鼠", "🐭 🐁");
        animal("she", "蛇 小蛇", "🐍");
        animal("long", "龙 小龙 神龙", "🐉 🐲");
        animal("yang", "羊 小羊 羊羊 小绵羊", "🐑 🐏");
        animal("yu", "鱼 小鱼 鱼儿", "🐟 🐠");
        animal("niao", "鸟 小鸟 鸟儿", "🐦");
        animal("xiong", "熊 小熊 熊熊", "🐻 🧸");
        animal("ya", "鸭 鸭子 小鸭 小鸭子 鸭鸭", "🦆");
        put("㊗️", "祝 祝贺 祝福 庆贺 祝好 祝你 祝愿 恭祝 祝你好运");
        put("㊙️", "秘 秘密 保密");
        put("🈴", "合 合格");
        put("🈚", "无 没有");
        put("🈶", "有");
        put("🈲", "禁 禁止");
        put("🐷", "猪头 猪脸 小猪头");
        put("🐽", "猪鼻 猪鼻子");
        put("🐤", "小鸡 小鸡仔 小黄鸡");
        put("🐄", "奶牛 大奶牛");
        put("🐕", "一只狗 小狗仔");
        put("🐈", "一只猫 小猫仔");
        put("🐾", "爪印 猫爪 狗爪 脚印");
        put("😂", "哈哈 哈哈哈 笑死 笑哭 哈哈哈哈 太好笑 笑死我了 笑死了 笑不活了");
        put("🫶", "比心 双手比心 爱心 爱你哟 给你比心");
        put("🫰", "比心 手指比心 比个心");
        put("🧋", "奶茶 珍珠奶茶 喝奶茶 一杯奶茶");
        put("🥹", "感动 泪目 感动哭了 忍住眼泪");
        put("🫂", "抱抱 拥抱 安慰 给你抱抱");
        put("🫡", "敬礼 遵命 收到啦 收到了");
        put("🫣", "偷看 捂眼 偷瞄");
        put("🥱", "打哈欠 哈欠 困死了");
        put("🫠", "融化了 热化了 热死了");
        put("🐶", "狗头 旺柴 柴犬 汪 汪汪");
        put("🐱", "喵 喵喵");
        put("🎂", "生日快乐 生快 生日蛋糕");
        put("🎉", "恭喜 恭喜恭喜 撒花 生日快乐 庆祝");
        put("🤝", "握手 合作愉快");
        put("🌹", "玫瑰花 送花");
        put("☕", "喝咖啡 咖啡 咖啡杯");
        put("🥛", "牛奶 喝牛奶 一杯牛奶");
        put("🆗", "可以 没问题 行");
        // 常见单字（同音单字也会参与表情匹配，CLDR 的单字对应有些偏，这里给出更直观的首选）
        put("🐸", "蛙"); put("🐝", "蜂"); put("🌿", "草"); put("☀️", "日"); put("🌊", "海 浪");
        put("⚽", "球"); put("✋", "手"); put("🦷", "牙"); put("🌸", "樱"); put("🌼", "菊");
        put("🌙", "月"); put("🌬️", "风"); put("👀", "眼"); put("💡", "灯"); put("💧", "水");
        put("🦴", "骨"); put("🐮", "黄牛");
        put("🎋", "竹"); put("🌺", "梅");
        put("😄", "开心 高兴 快乐 嘻嘻 愉快");
        put("😊", "微笑 害羞 嘿嘿");
        put("🥰", "喜欢 好喜欢");
        put("😍", "好看 漂亮 美 色 心动");
        put("😘", "亲亲 么么哒 么么 亲一个 啵 飞吻 亲一口");
        put("😋", "好吃 馋 美味 真香");
        put("😜", "调皮 略略略");
        put("🤔", "思考 想想 让我想想 嗯 疑问 怀疑");
        put("🤫", "嘘 安静 保密");
        put("😐", "无语 无聊");
        put("🙄", "白眼 翻白眼 切");
        put("😏", "得意 坏笑 呵呵");
        put("😌", "放松 舒服 满足");
        put("😴", "睡觉 困 好困 晚安 睡了 犯困");
        put("😷", "生病 口罩 感冒");
        put("🤮", "恶心 吐了 想吐");
        put("🥵", "热 好热 太热了");
        put("🥶", "冷 好冷 太冷了");
        put("🤯", "崩溃 炸裂 震惊");
        put("🥳", "庆祝 派对 生日快乐 恭喜");
        put("😎", "酷 帅 墨镜 自信");
        put("😕", "困惑 迷茫");
        put("😮", "哇 惊讶 天哪");
        put("😳", "尴尬 脸红");
        put("🥺", "可怜 拜托 求求 求求你了 委屈");
        put("😢", "难过 伤心 悲伤 呜呜 流泪");
        put("😭", "哭 大哭 呜呜呜 泪目 哭了");
        put("😱", "害怕 恐怖 吓死 惊恐 可怕");
        put("😩", "累 好累 疲惫 心累");
        put("😤", "哼 不服");
        put("😡", "生气 愤怒 气死 火大");
        put("🤬", "骂人 气炸");
        put("💀", "骷髅 死了 寄了");
        put("💩", "便便 屎");
        put("🤡", "小丑");
        put("👻", "鬼 幽灵");
        put("🤖", "机器人");
        put("👍", "好的 赞 点赞 厉害 棒 不错 可以 牛 好 行 没问题 收到");
        put("👎", "差评 踩 不行");
        put("👌", "好嘞 嗯嗯 妥 OK 没毛病");
        put("✌️", "耶 胜利 剪刀手");
        put("👏", "鼓掌 拍手 太棒了 棒棒哒");
        put("🙏", "谢谢 感谢 拜托了 祈祷 多谢 感恩 谢谢你 谢啦 谢了 辛苦啦");
        put("💪", "加油 努力 坚持 奋斗 力量");
        put("🤝", "合作 握手 成交");
        put("👋", "你好 再见 拜拜 嗨 哈喽");
        put("🙈", "不看 害羞死了");
        put("🤦", "捂脸 无奈 捂脸哭");
        put("🤷", "不知道 摊手 随便");
        put("👀", "看看 围观 吃瓜");
        put("❤️", "爱 爱你 我爱你 爱心 心 喜欢你");
        put("💔", "心碎 分手 失恋");
        put("💯", "满分 一百分 完美");
        put("🔥", "火 火爆 厉害了 燃");
        put("✨", "闪亮 闪闪 星星 亮");
        put("🎉", "撒花 祝贺 庆贺 太好了");
        put("🎂", "生日 蛋糕");
        put("🎁", "礼物 惊喜");
        put("⭐", "星 收藏");
        put("☀️", "太阳 晴天 早安 早上好");
        put("🌙", "月亮 晚上 夜晚");
        put("🌈", "彩虹");
        put("❄️", "雪 下雪 雪花");
        put("☔", "下雨 雨伞");
        put("⚡", "闪电 雷");
        put("✅", "完成 对 正确 搞定 好了");
        put("❌", "错 错误 不对");
        put("❓", "问号 为什么 什么");
        put("❗", "感叹号 注意 重要");
        put("⚠️", "警告 小心");
        put("🎵", "音乐 唱歌 歌");
        put("🦊", "狐狸");
        put("🐼", "熊猫");
        put("🦁", "狮子");
        put("🐸", "青蛙");
        put("🐧", "企鹅");
        put("🦄", "独角兽");
        put("🐝", "蜜蜂");
        put("🦋", "蝴蝶");
        put("🐢", "乌龟");
        put("🐳", "鲸鱼");
        put("🌹", "玫瑰");
        put("🌸", "花 樱花 鲜花");
        put("🌻", "向日葵");
        put("🍀", "幸运 四叶草");
        put("🌲", "树");
        put("🍎", "苹果");
        put("🍌", "香蕉");
        put("🍉", "西瓜 吃瓜群众");
        put("🍇", "葡萄");
        put("🍓", "草莓");
        put("🍑", "桃子");
        put("🍋", "柠檬 酸");
        put("🍊", "橘子 橙子");
        put("🍚", "米饭 吃饭 饭");
        put("🍜", "面条 拉面 面");
        put("🥟", "饺子");
        put("🍔", "汉堡");
        put("🍟", "薯条");
        put("🍕", "披萨");
        put("🍰", "甜品 蛋糕");
        put("🍦", "冰淇淋");
        put("🍫", "巧克力");
        put("🍬", "糖 糖果");
        put("☕", "咖啡");
        put("🍵", "茶 喝茶");
        put("🍺", "啤酒 喝酒 干杯");
        put("🍷", "红酒");
        put("🥛", "牛奶");
        put("⚽", "足球");
        put("🏀", "篮球");
        put("🏓", "乒乓球");
        put("🏸", "羽毛球");
        put("🏊", "游泳");
        put("🏃", "跑步 跑");
        put("🏆", "冠军 奖杯");
        put("🎮", "游戏 打游戏");
        put("🎬", "电影");
        put("🎤", "麦克风 K歌");
        put("🎨", "画画 艺术");
        put("🚗", "汽车 开车 车");
        put("🚌", "公交 巴士");
        put("🚇", "地铁");
        put("🚄", "高铁 火车");
        put("✈️", "飞机 出差 旅行");
        put("🚀", "火箭 起飞");
        put("🏠", "家 回家 房子");
        put("🏥", "医院");
        put("🏫", "学校");
        put("💡", "灯泡 想法 主意 灵感");
        put("📱", "手机");
        put("💻", "电脑 笔记本");
        put("⏰", "闹钟 时间 起床");
        put("💰", "钱 发财 红包 赚钱");
        put("💎", "钻石");
        put("🔑", "钥匙");
        put("📚", "书 学习 读书");
        put("📝", "笔记 记录 写作业");
        put("🔒", "锁 密码");
        put("🔔", "提醒 铃");
        put("🎈", "气球");
        // —— 常用口语补充（参考主流输入法常见的表情联想） ——
        put("🤣", "哈哈 哈哈哈 哈哈哈哈 笑死 笑死我了 笑疯了 绷不住了 笑不活了 乐死");
        put("😆", "哈哈 哈哈哈 嘻嘻 好开心 乐");
        put("😁", "嘿嘿 嘻嘻 露齿笑 得意");
        put("😅", "汗 尴尬 苦笑 捂汗 囧");
        put("🙃", "呵呵 无奈 倒脸");
        put("😑", "无语 呵呵 服了 醉了 无言以对");
        put("😶", "沉默 无话可说 闭嘴");
        put("😓", "汗颜 冷汗 流汗");
        put("🥲", "苦涩 含泪微笑");
        put("😭", "哭哭 呜呜 呜呜呜 好难过 破防了 泪奔 心酸");
        put("😢", "哭 心疼");
        put("🤗", "抱抱 拥抱 抱一下 么么");
        put("🥰", "爱你 好爱 宝贝 甜蜜");
        put("😚", "亲亲 么么哒");
        put("💕", "爱你 么么哒 喜欢 甜蜜 爱心");
        put("💗", "心动 爱心");
        put("❤️", "喜欢 爱 比心 宝贝");
        put("💖", "比心 爱你哦");
        put("👍", "点赞 赞 厉害 牛 牛逼 牛啊 666 好棒 真棒 优秀 绝了 太强了 可以的 稳 好评 nice");
        put("💪", "加油 冲 冲鸭 奥利给 努力 坚持住 打气 fighting");
        put("✊", "加油 奋斗 冲");
        put("🔥", "冲 火 666 绝了 太强了 燃起来");
        put("🎉", "庆祝 恭喜 好耶 撒花 完结撒花 太好了 成功");
        put("🎊", "恭喜 庆祝 新年快乐");
        put("👌", "好的 好滴 好哒 行 OK 没问题 收到 了解 明白 可以");
        put("🙆", "好的 可以 没问题");
        put("🫡", "收到 遵命 敬礼");
        put("🙏", "谢谢 感谢 谢谢你 多谢 谢啦 拜托 求求 拜托了 辛苦了");
        put("😡", "生气 气死 气死我了 愤怒 烦死了 火大 怒");
        put("😠", "生气 哼 不爽");
        put("😤", "哼 生气 气鼓鼓");
        put("😴", "晚安 睡觉 好困 困了 睡了 想睡觉 碎觉");
        put("🌙", "晚安 好梦");
        put("🌞", "早安 早上好 早");
        put("🙋", "我 举手 有 在吗 到");
        put("👋", "你好 嗨 哈喽 拜拜 再见 回头见");
        put("🤔", "思考 想想 嗯 为什么 怎么回事 不确定 疑惑");
        put("😏", "嘿嘿 坏笑 懂了");
        put("🤭", "偷笑 捂嘴笑 嘻嘻");
        put("😳", "啊这 害羞 脸红 尴尬");
        put("😱", "天哪 我的天 卧槽 吓死 救命 惊呆了");
        put("😲", "震惊 惊呆 惊了 不会吧");
        put("🥺", "委屈 可怜巴巴 求你了 拜托嘛 嘤嘤嘤");
        put("🍉", "吃瓜 瓜");
        put("🫠", "融化 摆烂 躺平");
        put("🤡", "小丑 小丑竟是我自己");
        put("🧧", "红包 发红包 恭喜发财 新年快乐 拜年");
        put("🧨", "鞭炮 新年快乐 过年");
        put("🎂", "生日快乐 生日 蛋糕");
        put("🍻", "干杯 喝酒 聚会 喝一杯");
        put("☕", "咖啡 下午茶");
        put("🍚", "吃饭 干饭 饭 吃了吗");
        put("🏃", "跑步 跑了 溜了 先走了");
        put("✌️", "耶 胜利 比耶");
        put("👏", "鼓掌 厉害 太棒了 优秀");
        put("🙈", "害羞 不敢看 捂眼");
        put("💯", "满分 完美 一百分 对");
        put("⭐", "星星 好评");
        put("✨", "闪亮 好看 漂亮");
        put("💔", "心碎 伤心 难受");
        put("🤝", "合作 握手 成交 谈妥");
        put("👀", "看看 围观 盯 偷看");
        put("💤", "睡觉 困 好困");
    }

    /** 系统字体能否显示（由键盘视图用 Paint.hasGlyph 提供；未设置时都当作能显示） */
    interface Glyph { boolean has(String s); }
    static volatile Glyph glyph;
    private static final HashMap<String, Boolean> shown = new HashMap<>();
    static boolean canShow(String e) {
        Glyph g = glyph;
        if (g == null) return true;
        synchronized (shown) {
            Boolean b = shown.get(e);
            if (b == null) {
                // Some Android fonts answer false for the selector even though
                // the base glyph exists. Preserve the qualified text on commit.
                b = g.has(e) || !key(e).equals(e) && g.has(key(e));
                shown.put(e, b);
            }
            return b;
        }
    }

    /** Read the two bundled indexes on the worker. Keep English out of pinyin lookups. */
    private static Map<String,String[]> readIndex(java.io.InputStream in) throws java.io.IOException {
        HashMap<String,String[]> m = new HashMap<>();
        try (java.io.BufferedReader reader=new java.io.BufferedReader(new java.io.InputStreamReader(in,"UTF-8"))) {
            for (String line; (line=reader.readLine())!=null;) {
                if (line.startsWith("#")) continue;
                int t=line.indexOf('\t');
                if (t>0) m.put(line.substring(0,t),line.substring(t+1).split(" "));
            }
        }
        return m;
    }

    static void loadCldr(java.io.InputStream in) throws java.io.IOException {
        Map<String,String[]> loaded=readIndex(in);
        synchronized (CLDR) { CLDR.putAll(loaded); }
    }

    private static volatile Map<String,String[]> english=Collections.emptyMap();

    static void loadEnglish(java.io.InputStream in) throws java.io.IOException {
        english=readIndex(in);
    }

    static boolean hasEnglishIndex() { return !english.isEmpty(); }

    static List<String> forEnglish(String typed) {
        if (typed.length()<2 || typed.length()>40) return Collections.emptyList();
        String[] matches=english.get(typed.toLowerCase(java.util.Locale.ROOT).replace("'",""));
        return matches==null ? Collections.<String>emptyList() : java.util.Arrays.asList(matches);
    }

    // 仅为内置公开关键词建立读音索引。不能依赖对应汉字恰好排在首屏。
    private static volatile Map<String, List<String>> byCode = Collections.emptyMap();

    static void indexReadings(Engine e, java.io.InputStream aliases) {
        HashSet<String> terms = new HashSet<>(WORD.keySet());
        synchronized (CLDR) { terms.addAll(CLDR.keySet()); }
        ArrayList<String> order = new ArrayList<>(terms);
        Collections.sort(order, new java.util.Comparator<String>() {
            public int compare(String a, String b) {
                int preferred = Boolean.compare(WORD.containsKey(b), WORD.containsKey(a));
                return preferred == 0 ? a.compareTo(b) : preferred;
            }
        });
        HashMap<String, List<String>> index = new HashMap<>();
        terms: for (String w : order) {
            if (w.length() < 2 || w.length() > 12) continue;
            for (int i = 0; i < w.length(); i++)
                if (w.charAt(i) < '一' || w.charAt(i) > '鿿') continue terms;
            String reading = e.inferReading(w).replace('/', ' ');
            // “镐”作工具读 gǎo，旧词典的单字默认 hǎo 常用于地名。只校正表情词表内的工具名。
            if ((w.equals("铁镐") || w.equals("锤子与镐")) && reading.endsWith(" hao"))
                reading = reading.substring(0, reading.length() - 3) + "gao";
            String code = reading.replace(" ", "");
            if (code.length() < 4) continue;
            indexTerm(index, code, w);
            if (code.length() >= 6) indexTerm(index, KeyGeometry.toT9(code), w);
            // u 与 v 在九键上同码，字母索引需要同时保留标准读音和旧词表读音。
            if (code.contains("nu") || code.contains("lu")) {
                String[] syllables = reading.split(" ");
                if (syllables.length != w.length()) continue;
                StringBuilder canonical = new StringBuilder();
                for (int i = 0; i < syllables.length; i++) {
                    String s = syllables[i];
                    if (s.length() == 2 && s.charAt(1) == 'u' && Engine.usesUmlaut(w.charAt(i), s.charAt(0)))
                        canonical.append(s.charAt(0)).append('v');
                    else canonical.append(s);
                }
                if (!code.contentEquals(canonical)) indexTerm(index, canonical.toString(), w);
            }
        }
        if (aliases!=null) {
            try (java.io.BufferedReader reader=new java.io.BufferedReader(
                    new java.io.InputStreamReader(aliases,"UTF-8"))) {
                for (String line; (line=reader.readLine())!=null;) {
                    int tab=line.indexOf('\t');
                    if (line.startsWith("#") || tab<4) continue;
                    String code=line.substring(0,tab), term=line.substring(tab+1);
                    if (!terms.contains(term)) continue;
                    indexTerm(index,code,term);
                    if (code.length()>=6) indexTerm(index,KeyGeometry.toT9(code),term);
                }
            } catch (java.io.IOException unavailable) { /* Keep the dictionary readings. */ }
        }
        byCode = index;
    }

    private static void indexTerm(Map<String, List<String>> index, String code, String w) {
        List<String> list = index.get(code);
        if (list == null) index.put(code, list = new ArrayList<>());
        if (!list.contains(w)) list.add(w);
    }

    static List<String> keywords(String input) {
        List<String> hits = byCode.get(input);
        if (hits == null || (input.charAt(0) < 'a' && hits.size() != 1)) return Collections.emptyList();
        return hits;
    }

    static String key(String emoji) { return emoji.replace("\uFE0F", "").replace("\uFE0E", ""); }

    private static java.util.HashSet<String> concrete;
    /** 同音的非首选词只用"具体事物"表情：自编表里的，或面板动物植物、食物两类里的（避免"乘→✖️""南→⬇️"之类） */
    static String homophone(String w) {
        if (concrete == null) {
            java.util.HashSet<String> c = new java.util.HashSet<>();
            for (int k = 4; k <= 5; k++) for (String e : CATS[k]) c.add(e.replace("\uFE0F", ""));
            concrete = c;
        }
        java.util.ArrayList<String> mine = WORD.get(w);
        if (mine != null && !mine.isEmpty()) return mine.get(0);
        String[] c;
        synchronized (CLDR) { c = CLDR.get(w); }
        if (c != null) for (String e : c) if (concrete.contains(e.replace("\uFE0F", ""))) return e;
        return null;
    }

    static java.util.List<String> forWord(String w) {
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        if (w == null || w.isEmpty()) return out;
        java.util.ArrayList<String> mine = WORD.get(w);
        if (mine != null) out.addAll(mine);
        String[] c;
        synchronized (CLDR) { c = CLDR.get(w); }
        if (c != null) {
            HashSet<String> seen = new HashSet<>();
            for (String s : out) seen.add(key(s));
            for (String s : c) if (seen.add(key(s))) out.add(s);
        }
        return out;
    }
}
