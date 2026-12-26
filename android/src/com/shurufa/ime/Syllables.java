package com.shurufa.ime;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/** The toneless syllables of the bundled dictionary, for code keyboards that must know a complete one. */
final class Syllables {
    private Syllables() { }
    static final Set<String> ALL=Collections.unmodifiableSet(new HashSet<>(Arrays.asList((
            "a ai an ang ao ba bai ban bang bao bei ben beng bi bian biao bie bin bing bo bu ca cai can cang " +
            "cao ce cen ceng cha chai chan chang chao che chen cheng chi chong chou chu chua chuai chuan " +
            "chuang chui chun chuo ci cong cou cu cuan cui cun cuo da dai dan dang dao de dei deng di dia " +
            "dian diao die ding diu dong dou du duan dui dun duo e ei en er fa fan fang fei fen feng fo fou " +
            "fu ga gai gan gang gao ge gei gen geng gong gou gu gua guai guan guang gui gun guo ha hai han " +
            "hang hao he hei hen heng hong hou hu hua huai huan huang hui hun huo ji jia jian jiang " +
            "jiao jie jin jing jiong jiu ju juan jue jun ka kai kan kang kao ke kei ken keng kong kou ku kua " +
            "kuai kuan kuang kui kun kuo la lai lan lang lao le lei len leng li lia lian liang liao lie lin " +
            "ling liu lo long lou lu luan lun luo lv lve ma mai man mang mao me mei men meng mi mian miao " +
            "mie min ming miu mo mou mu na nai nan nang nao ne nei nen neng ni nian niang niao nie nin " +
            "ning niu nong nou nu nuan nuo nv nve o ou pa pai pan pang pao pei pen peng pi pian piao pie pin " +
            "ping po pou pu qi qia qian qiang qiao qie qin qing qiong qiu qu quan que qun ran rang rao re ren " +
            "reng ri rong rou ru rua ruan rui run ruo sa sai san sang sao se sen seng sha shai shan shang " +
            "shao she shei shen sheng shi shou shu shua shuai shuan shuang shui shun shuo si song sou su suan " +
            "sui sun suo ta tai tan tang tao te tei teng ti tian tiao tie ting tong tou tu tuan tui tun tuo " +
            "wa wai wan wang wei wen weng wo wu xi xia xian xiang xiao xie xin xing xiong xiu xu xuan xue xun " +
            "ya yan yang yao ye yi yin ying yo yong you yu yuan yue yun za zai zan zang zao ze zei zen zeng " +
            "zha zhai zhan zhang zhao zhe zhei zhen zheng zhi zhong zhou zhu zhua zhuai zhuan zhuang zhui " +
            "zhun zhuo zi zong zou zu zuan zui zun zuo").split(" "))));

    /** Length of the initial consonant. y and w count as initials, as on the keyboard. */
    static int initial(String s) {
        if (s.startsWith("zh") || s.startsWith("ch") || s.startsWith("sh")) return 2;
        return s.isEmpty() || "aoe".indexOf(s.charAt(0))>=0 ? 0 : 1;
    }
}
