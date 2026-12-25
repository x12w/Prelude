// End-to-end desktop behavior through the same ABI used by the three hosts.
// Always use a new, disposable profile. No access to an existing keyboard.
#include "prelude_platform.h"
#include "prelude_card.h"
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <string>
#include <tuple>

namespace fs=std::filesystem;
#define CHECK(ok) do{if(!(ok)){std::fprintf(stderr,"FAILED %s:%d: %s\n",__FILE__,__LINE__,#ok);std::exit(1);}}while(false)
struct Client {
    PreludeSession *s;
    Client(PreludeResources *r,int opts=0):s(prelude_create(r,opts)){CHECK(s);}
    ~Client(){prelude_destroy(s);}
    PreludeView view()const {PreludeView v{};CHECK(prelude_view(s,&v));return v;}
    PreludeView key(unsigned k,unsigned mods=0)const{
        if(!prelude_test(s,k,mods))std::fprintf(stderr,"Cannot dispatch %u mode=%d preedit=%s\n",k,view().mode,view().preedit);
        CHECK(prelude_test(s,k,mods)); CHECK(prelude_key(s,k,mods)); return view();
    }
    void type(const char* word)const{for(;*word;++word)key(*word);}
    void reset()const{prelude_reset(s);}
    int find(const std::string &word, bool expected=true)const {
        const auto v=view();
        for(int i=0;i<v.count;++i)if(v.words[i]==word)return i;
        if(!expected)return -1;
        std::fprintf(stderr,"Absent %s in [%s]",word.c_str(),v.preedit);
        for(int i=0;i<v.count;++i)std::fprintf(stderr," [%s]",v.words[i]);
        std::fprintf(stderr,"\n");return -1;
    }
    void top(const char *word)const{CHECK(find(word)==0);}
    auto choose(const char *word)const{
        const int n=find(word);CHECK(n>=0);
        CHECK(prelude_choose(s,view().revision,n));
        return view();
    }
};
// The appearance preview and native candidate windows use the same geometry.
// Exercise the short trial editor as well as the screen space above a caret.
static void panelGeometry(){
    int calls = 0;
    auto mark = [](void *count, PreMark dot) {
        CHECK(dot.dots && dot.x==8 && dot.y==6 && dot.w==698 && dot.h==268);
        ++*static_cast<int *>(count);
    };
    auto art = pre_art(&calls, mark, PRE_PIXEL, -1, 1, 0);
    pre_backdrop(&art,712,279,36);
    CHECK(calls==1);
    art.quiet = 1;
    pre_backdrop(&art,712,279,36);
    CHECK(calls==1);
    for(int size=3;size<=9;++size){
        for(int i=0;i<PRE_SAMPLE_WORDS;++i){
            CHECK(*pre_sample_word(i));
            CHECK(pre_sample_move(i,size,i%size)==i);
            const int next = pre_sample_move(i,size,PRE_NEXT_HIT);
            CHECK(next==i || next==i-i%size+size);
            CHECK(next<PRE_SAMPLE_WORDS);
        }
    }
    for(int look=PRE_FROSTED;look<=PRE_NEON;++look)
        for(int vertical:{0,1})for(int size:{10,13,17,22})
            for(int n:{1,3,5,8,9})for(int numbers:{0,1})for(int wide:{0,1})
                for(auto [width,height]:{std::pair{692.,172.},std::pair{688.,270.},
                                          std::pair{320.,242.},std::pair{720.,748.}}){
        PreludeAppearance a{};
        a.look=look; a.vertical=vertical; a.fontSize=size;
        CHECK(*pre_scene(look,0)&&*pre_scene(look,1));
        const double em=size*4./3.;
        double widths[PRE_PAGE_SIZE]{};
        for(int i=0;i<n;++i)widths[i]=em*(wide?10+i:i%3+1);
        auto card=pre_layout(a,n,n-1,1,numbers,em,167,widths,width,height);
        CHECK(card.w<=width&&card.h<=height&&card.count==n&&card.active==n-1);
        CHECK(pre_hit(&card,card.next.x+2,2)==PRE_NEXT_HIT);
        CHECK(pre_hit(&card,card.previous.x+2,2)==PRE_PREV_HIT);
        for(int i=0;i<n;++i){
            auto &tile=card.tiles[i];
            const auto &r=tile.box;
            // Exact device-unit threshold: 4/3 * 1.35 == 9/5. Comparing
            // against an extended-precision x87 product can reject 22 == 22.
            CHECK(r.h*5>=size*9+20);
            CHECK(tile.wordX<r.x+r.w-5);
            CHECK(r.y>=card.bar&&r.x>=0&&r.x+r.w<=card.w&&r.y+r.h<=card.h);
            CHECK(pre_hit(&card,r.x+r.w/2,r.y+r.h/2)==i);
            for(int j=0;j<i;++j){
                auto q=card.tiles[j].box;
                CHECK(r.x>=q.x+q.w||q.x>=r.x+r.w||r.y>=q.y+q.h||q.y>=r.y+r.h);
            }
        }
    }
}
static void checkLegacySettings(const fs::path &path){
    CHECK(fs::create_directory(path));
    const std::string dir = path.string();
    const char *profile = dir.c_str();
    const auto settings = path / "desktop-v1.json";
    // Upgrade a real v1 layout without resetting unrelated preferences.
    std::ofstream(settings) << R"({"version":1,"modes":["t9","wubi","pinyin"],"default":"t9",)"
        R"("next":1,"skip.en.next":1,"skip.wubi.emoji":1,"cycle.t9":true,"cycle.wubi":false,"cycle.pinyin":false,"skip.t9.context":1,"theme":2})";
    CHECK(prelude_option(profile,"default",-1)==PRE_WUBI);
    CHECK(prelude_option(profile,"cycle.wubi",-1)==1);
    CHECK(prelude_option(profile,"cycle.pinyin",-1)==0);
    CHECK(prelude_option(profile,"theme",-1)==2);
    CHECK(prelude_option(profile,"skip.wubi.emoji",-1)==1);
    CHECK(prelude_option(profile,"next",-1)<0 && prelude_option(profile,"skip.en.next",-1)<0);
    CHECK(prelude_option(profile,"theme",1)==1);
    {
        std::ifstream saved(settings);
        std::string contents((std::istreambuf_iterator<char>(saved)), {});
        CHECK(!contents.empty() && contents.find("t9")==std::string::npos);
        CHECK(contents.find("next")==std::string::npos);
    }
    std::ofstream(settings) << R"({"version":1,"modes":["t9"],"default":"t9","cycle.pinyin":false})";
    CHECK(prelude_option(profile,"default",-1)==PRE_PINYIN);
    CHECK(prelude_option(profile,"enable.pinyin",-1)==1);
    CHECK(prelude_option(profile,"cycle.pinyin",-1)==1);
    fs::remove_all(path);
}

int main(int argc,char **argv){
    panelGeometry();
    CHECK(argc==2||argc==3);
    auto path=fs::temp_directory_path()/("prelude-features-"+std::to_string(std::chrono::steady_clock::now().time_since_epoch().count()));
    CHECK(fs::create_directory(path));
    const std::string dir=path.string();
    const char *profile=dir.c_str();
    checkLegacySettings(path / "upgrade");
    auto *data=prelude_load_user(argv[1],profile);
    CHECK(data);
    auto cmd=[&](const char *op,const char *a="",const char *b="",const char *c=""){
        char *answer=prelude_command(profile,op,a,b,c);
        if(!answer)std::fprintf(stderr,"command failed: %s\n",op);
        CHECK(answer);std::string result(answer);prelude_free_text(answer);return result;
    };
    auto opt=[&](const char *key,int value){CHECK(prelude_option(profile,key,value)==value);};
    {
        Client ime(data),preview(data,PRE_TRIAL);
        CHECK(prelude_option(profile,"learn",-1)==0);
        CHECK(!prelude_can_paste(ime.s));
        ime.type("nihao");ime.top("你好");
        const auto first=ime.key(' ');
        CHECK(std::string(first.commit)=="你好");
        CHECK(!prelude_acknowledge(ime.s,first.revision));
        CHECK(fs::is_empty(path));
        CHECK(prelude_ui_language(ime.s)==0);
        CHECK(prelude_option(profile,"uiLanguage",10)<0);
        ime.type("nihao");ime.top("你好");
        const auto editing = ime.view().revision;
#ifdef _WIN32
        CHECK(prelude_panel_preedit(ime.s));
#else
        CHECK(!prelude_panel_preedit(ime.s));
#endif
        CHECK(prelude_option(profile,"panelPreedit",2)<0);
        opt("panelPreedit",1);
        prelude_refresh(ime.s);
        CHECK(prelude_panel_preedit(ime.s) && ime.view().revision == editing);
        CHECK(std::string(ime.view().preedit)=="nihao" && !*ime.view().commit);
        {
            Client other(data);
            other.type("nihao");
            CHECK(prelude_panel_preedit(other.s) && other.key(PRE_LEFT).cursor == 4);
            CHECK(std::string(other.key(PRE_RETURN).commit)=="nihao");
            CHECK(!prelude_test(other.s,PRE_RETURN,0));
            other.key(PRE_SET_WUBI);
            other.type("wq");
            CHECK(prelude_panel_preedit(other.s) && std::string(other.key(PRE_RETURN).commit)=="wq");
            other.key(PRE_SET_ENGLISH_PREDICT);
            CHECK(!prelude_panel_preedit(other.s) && std::string(other.key('a').commit)=="a");
            other.key(PRE_SET_ENGLISH);
            CHECK(!prelude_panel_preedit(other.s) && !prelude_test(other.s,'x',0));
        }
        opt("panelPreedit",0);
        prelude_refresh(ime.s);
        CHECK(!prelude_panel_preedit(ime.s) && ime.view().revision == editing);
        for (int lang=1;lang<=9;++lang) {
            opt("uiLanguage",lang);
            prelude_refresh(ime.s);
            CHECK(prelude_ui_language(ime.s)==lang);
            CHECK(ime.view().revision==editing);
            ime.top("你好");
        }
        CHECK(prelude_option(profile,"next",1)<0);
        CHECK(prelude_option(profile,"skip.en.next",1)<0);
        prelude_auto_next(ime.s,1);
        prelude_refresh(ime.s);
        CHECK(ime.view().revision==editing);
        CHECK(prelude_option(profile,"rememberAccent",-1)==0);
        opt("accent",7);opt("look",4);
        CHECK(prelude_option(profile,"accent",-1)==7);
        opt("rememberAccent",1);opt("look",11);
        CHECK(prelude_option(profile,"accent",-1)==0);
        opt("accent",16);opt("look",4);prelude_refresh(ime.s);
        CHECK(prelude_appearance(ime.s).accent==7 && ime.view().revision==editing);
        opt("look",11);prelude_refresh(ime.s);
        CHECK(prelude_appearance(ime.s).accent==16 && ime.view().revision==editing);
        CHECK(prelude_option(profile,"accent.4",2)<0);
        opt("rememberAccent",0);opt("look",0);
        CHECK(prelude_option(profile,"accent",-1)==16);
        opt("accent",0);
        CHECK(prelude_ui_locale(9,"de_DE.UTF-8")==6);
        CHECK(std::string(prelude_ui_label(1,"键盘外观"))=="Appearance");
        opt("uiLanguage",0);
        // The full selector includes enabled methods omitted from quick
        // switch. Menu navigation must not alter the underlying composition.
        CHECK(!prelude_test(ime.s,PRE_F9,0));
        ime.key(PRE_DOWN);
        const auto highlighted = ime.view().highlighted;
        const std::string current = ime.view().words[highlighted];
        ime.key(PRE_F9,PRE_CTRL | PRE_SHIFT);
        CHECK(prelude_choosing_method(ime.s));
        const auto menuRev = ime.key(PRE_RIGHT).revision;
        CHECK(ime.view().total==3 && !*ime.view().commit);
        ime.key(PRE_ESCAPE);
        CHECK(!prelude_choosing_method(ime.s));
        CHECK(ime.view().highlighted == highlighted && current == ime.view().words[highlighted]);
        CHECK(!prelude_choose(ime.s,menuRev,0));
        ime.reset();
        CHECK(prelude_option(profile,"cycle.t9",0)<0);
        CHECK(prelude_option(profile,"enable.t9",1)<0);
        CHECK(prelude_option(profile,"default",PRE_T9)<0);
        CHECK(prelude_option(profile,"skip.t9.context",1)<0);
        CHECK(!prelude_test(ime.s,PRE_SET_T9,0));
        CHECK(!prelude_test(ime.s,int(PRE_SET_MODE)+PRE_T9,0));
        CHECK(cmd("settings").find(".t9")==std::string::npos);
        opt("cycle.wubi",0); opt("pageSize",3);
        prelude_refresh(ime.s);
        ime.key(PRE_METHODS); ime.key(PRE_END);
        CHECK(ime.view().page==0 && ime.find("五笔 Wubi")>=0);
        CHECK(ime.choose("五笔 Wubi").mode==PRE_WUBI);
        CHECK(!*ime.view().commit);
        ime.key(PRE_METHODS); ime.key(PRE_HOME); ime.key(PRE_RETURN);
        CHECK(ime.view().mode==PRE_PINYIN && !*ime.view().commit);
        ime.type("nihao");
        auto oldMenu = ime.key(PRE_METHODS).revision;
        opt("cycle.wubi",1);
        CHECK(!prelude_choose(ime.s,oldMenu,1));
        CHECK(!prelude_choosing_method(ime.s));
        ime.top("你好");
        ime.key(PRE_METHODS); ime.key('1');
        ime.top("你好");
        CHECK(!*ime.view().commit);
        ime.key(PRE_METHODS);
        auto change = ime.key('2');
        CHECK(change.mode==PRE_ENGLISH_PREDICT && std::string(change.commit)=="你好");
        ime.key(PRE_METHODS);ime.key('1');
        prelude_privacy(ime.s,PRE_SECURE);
        CHECK(!prelude_test(ime.s,PRE_METHODS,0) && !prelude_choosing_method(ime.s));
        CHECK(!prelude_test(ime.s,PRE_F9, PRE_CTRL | PRE_SHIFT));
        prelude_privacy(ime.s,PRE_NORMAL);
        opt("pageSize",9);
        prelude_refresh(ime.s);
        ime.reset();ime.type("ni'hao"); CHECK(ime.find("你")==3);
        ime.key('4'); CHECK(std::string(ime.view().preedit)=="你hao");
        ime.key(PRE_BACKSPACE); CHECK(std::string(ime.view().preedit)=="ni'hao");
        ime.reset();ime.type("f");ime.top("发");
        CHECK(ime.find("🍚")<0 && ime.find("🍛")<0);
        ime.reset();ime.type("jia");CHECK(ime.find("+")>=1);
        ime.reset();ime.type("zhu");CHECK(ime.find("㊗️")>=1&&ime.find("🐖")>=1);
        ime.reset();ime.type("nue");CHECK(ime.find("虐")>=0);
        ime.reset();ime.type("lue");CHECK(ime.find("略")>=0);
        ime.reset();ime.type("v12.5*4");ime.top("50");CHECK(std::string(ime.key(' ').commit)=="50");
        ime.type("v1/0");CHECK(std::string(ime.key(PRE_RETURN).commit)=="v1/0");
        ime.type("uriyue");CHECK(ime.find("明")>=0);
        ime.reset();ime.type("u+4e0c");int y=ime.find("丌");CHECK(y>=0);CHECK(*ime.view().hints[y]);
        ime.reset();ime.type("u+1f416");ime.top("🐖");
        ime.reset();ime.type("vvywz");CHECK(ime.view().count>3);
        ime.reset();ime.type("v20240229");CHECK(ime.view().count>=3);
        ime.reset();ime.type("vsj");CHECK(std::string(ime.view().words[0]).find(':')!=std::string::npos);
        ime.reset();ime.key(';',PRE_CTRL|PRE_SHIFT);CHECK(ime.view().count>0);
        ime.type("zhu");CHECK(std::string(ime.view().preedit)=="zhu");
        CHECK(ime.find("🐖")>=0);
        ime.key(PRE_BACKSPACE);CHECK(std::string(ime.view().preedit)=="zh");
        ime.key('u');CHECK(std::string(ime.choose("🐖").commit)=="🐖");
        CHECK(!ime.view().composing);
        ime.key(PRE_EXPRESSIONS);ime.type("pengy");CHECK(ime.view().count>0);
        ime.key(PRE_ESCAPE);
        ime.key(PRE_EXPRESSIONS);ime.type("nohitzzzz");CHECK(ime.view().composing&&!ime.view().count);
        CHECK(!*ime.key(PRE_CLOSE).commit && !ime.view().composing);
        ime.key(PRE_EXPRESSIONS);ime.type("ywz");CHECK(ime.view().count>3);
        ime.key(PRE_ESCAPE);CHECK(!ime.view().count);
        CHECK(ime.key('G',PRE_CTRL|PRE_SHIFT).mode==PRE_ENGLISH_PREDICT);
        prelude_context(ime.s,"in 2026 ");
        prelude_english_anchor(ime.s);
        ime.type("pig");auto chosen=ime.choose("🐖");
        CHECK(std::string(chosen.commit)=="🐖");
        CHECK(prelude_english_edit(ime.s,nullptr)==PRE_EN_REPLACE);
        ime.key(PRE_EXPRESSIONS);ime.type("pig");
        CHECK(!*ime.view().commit && std::string(ime.choose("🐖").commit)=="🐖");
        CHECK(prelude_english_edit(ime.s,nullptr)==PRE_EN_IDLE);
        ime.reset();
        prelude_privacy(ime.s,PRE_NORMAL);
        prelude_english_anchor(ime.s);
        ime.type("than");
        CHECK(std::string(ime.choose("thank").commit)=="k ");
        CHECK(!prelude_passive(ime.s) && !ime.view().count);
        CHECK(!prelude_test(ime.s,PRE_TAB,0) && !prelude_test(ime.s,' ',0));
        CHECK(!prelude_test(ime.s,';',PRE_CTRL));
        // A typed prefix still gets contextual completion.
        prelude_english_anchor(ime.s);
        ime.type("yo");ime.top("you");
        CHECK(std::string(ime.key(PRE_TAB).commit)=="u " && !ime.view().count);
        // Explicit expression search remains independent of emoji suggestions.
        ime.reset(); opt("skip.en.emoji",1); prelude_refresh(ime.s);
        prelude_english_anchor(ime.s);ime.type("pig");CHECK(ime.find("🐖",false)<0);
        CHECK(!prelude_test(ime.s, PRE_EXPRESSIONS, 0)); // finish typing before opening tools
        ime.reset();ime.key(PRE_EXPRESSIONS);ime.type("pig");CHECK(ime.find("🐖")>=0);
        ime.reset();opt("skip.en.context",1);prelude_refresh(ime.s);CHECK(!prelude_can_context(ime.s));
        CHECK(prelude_option(profile,"skip.direct.context",1)<0);
        CHECK(prelude_option(profile,"skip.en.wordPack",1)<0);
        CHECK(prelude_option(profile,"skip.en.context",2)<0);
        CHECK(prelude_option(profile,"skip.ja.unknown",1)<0);
        CHECK(prelude_option(profile,"skip.pinyin.context",-1)==0);
        ime.key(PRE_SET_PINYIN);CHECK(prelude_can_context(ime.s));
        ime.type("zhu");CHECK(ime.find("🐖")>=0);
        const auto oldClick=ime.view().revision;
        opt("skip.wubi.context",1);opt("theme",2);prelude_refresh(ime.s);
        CHECK(ime.view().revision==oldClick);
        opt("skip.pinyin.emoji",1);prelude_refresh(ime.s);
        CHECK(ime.view().revision!=oldClick && ime.find("🐖",false)<0);
        CHECK(!prelude_choose(ime.s,oldClick,0));
        opt("inherit.pinyin",1);prelude_refresh(ime.s);CHECK(ime.find("🐖")>=0);
        CHECK(prelude_option(profile,"skip.en.context",-1)==1);
        opt("inherit.en",1);opt("inherit.wubi",1);
        ime.reset();
        ime.key(PRE_SET_PINYIN);ime.type("nihao");ime.top("你好");
        auto revision=ime.view().revision;
        opt("default",PRE_WUBI);prelude_refresh(ime.s);
        CHECK(ime.view().mode==PRE_PINYIN && revision==ime.view().revision);
        CHECK(std::string(ime.key(' ').commit)=="你好");
        prelude_refresh(ime.s);CHECK(ime.view().mode==PRE_WUBI && !*ime.view().commit);
        opt("default",PRE_PINYIN);prelude_refresh(ime.s);
        ime.type("nihao");opt("enable.pinyin",0);prelude_refresh(ime.s);
        CHECK(std::string(ime.view().preedit)=="nihao" && ime.view().mode==PRE_PINYIN);
        CHECK(std::string(ime.key(PRE_RETURN).commit)=="nihao");
        prelude_refresh(ime.s);CHECK(ime.view().mode!=PRE_PINYIN);
        opt("enable.pinyin",1);opt("default",PRE_PINYIN);
        cmd("move","pinyin","up");cmd("move","pinyin","up");
        prelude_refresh(ime.s);
        ime.reset();ime.type("nsmshhl");CHECK(ime.find("你什么时候回来")>=0);
        ime.reset();ime.key(PRE_SET_PINYIN);
        opt("pageSize",5);ime.type("ni");CHECK(ime.view().count==5);
        auto old=ime.view().revision;ime.key(PRE_PAGE_DOWN);
        CHECK(ime.view().page==1&&!prelude_choose(ime.s,old,0));
        ime.reset();
        const char *dictionary="PreludeWords1\t1\t3\t6b82320b759474ad2a645398107680f6128b32260f0855c20b3cac6f5f998515\n"
             "星河工坊\txing he gong fang\t95\n语音画布\tyu yin hua bu\t85\n端云协同\tduan yun xie tong\t80\n";
        const auto wordsPreview=cmd("words.preview",dictionary);
        CHECK(!prelude_command(profile,"words.import",dictionary,"unconfirmed",nullptr));
        cmd("words.import",dictionary,wordsPreview.c_str());
        CHECK(cmd("words.list")==dictionary);
        ime.reset();ime.type("yuyinhuabu");ime.top("语音画布");
        opt("skip.pinyin.wordPack",1);prelude_refresh(ime.s);
        CHECK(ime.find("语音画布",false)<0 && std::string(ime.view().preedit)=="yuyinhuabu");
        opt("inherit.pinyin",1);prelude_refresh(ime.s);ime.top("语音画布");
        ime.reset();ime.type("yyhb");CHECK(ime.find("语音画布")>=0);
        ime.reset();ime.key(PRE_SET_PINYIN);opt("wordPack",0);
        ime.type("yuyinhuabu");CHECK(ime.find("语音画布",false)==-1);
        ime.reset();opt("wordPack",1);cmd("words.clear");
        ime.type("yuyinhuabu");CHECK(ime.find("语音画布",false)==-1);
        ime.reset();
        CHECK(cmd("phrases.add","pinyin","wxsr","闻弦输入法")=="1");
        ime.type("wxsr");ime.top("闻弦输入法");
        const auto oldPhrase=ime.view().revision;
        cmd("phrases.remove","pinyin","wxsr","闻弦输入法");
        CHECK(!prelude_choose(ime.s,oldPhrase,0));CHECK(ime.find("闻弦输入法",false)<0);
        cmd("phrases.add","pinyin","wxsr","闻弦输入法");
        prelude_refresh(ime.s);ime.top("闻弦输入法");
        opt("skip.pinyin.phrases",1);prelude_refresh(ime.s);CHECK(ime.find("闻弦输入法",false)<0);
        opt("inherit.pinyin",1);ime.reset();
        CHECK(!prelude_command(profile,"phrases.import","abc\t安全\nmalformed",nullptr,nullptr));
        CHECK(cmd("phrases.list")=="pinyin\twxsr\t闻弦输入法\n");
        opt("learn",1);opt("pageSize",9);
        ime.type("ni");ime.top("你");
        const std::string second=ime.view().words[1];CHECK(!second.empty());
        auto selection=ime.choose(second.c_str());
        CHECK(cmd("history.list").empty());
        CHECK(!prelude_acknowledge(ime.s,selection.revision+1));
        CHECK(prelude_acknowledge(ime.s,selection.revision));
        CHECK(!prelude_acknowledge(ime.s,selection.revision));
        auto tsv=cmd("history.list");CHECK(tsv.find("pinyin\tni\t"+second+"\t1\t")==0);
        ime.reset();ime.type("ni");ime.top(second.c_str());
        opt("skip.pinyin.learn",1);prelude_refresh(ime.s);ime.top("你");
        const auto ignored=ime.choose("你");CHECK(!prelude_acknowledge(ime.s,ignored.revision));
        CHECK(cmd("history.list")==tsv);
        opt("inherit.pinyin",1);ime.reset();ime.type("ni");ime.top(second.c_str());ime.reset();
        preview.type("nihao");auto demo=preview.key(' ');CHECK(!prelude_acknowledge(preview.s,demo.revision));
        CHECK(cmd("history.list")==tsv);
        opt("private",1);ime.type("ni");ime.top("你");CHECK(!prelude_can_context(ime.s));
        ime.key(' ');CHECK(!prelude_acknowledge(ime.s,ime.view().revision));CHECK(cmd("history.list")==tsv);
        opt("private",0);opt("clipboard",1);opt("otp",1);
        prelude_privacy(ime.s,PRE_NORMAL);
        prelude_context(ime.s,"手机号 123");CHECK(prelude_can_paste(ime.s));
        CHECK(prelude_clipboard(ime.s,"验证码 903126，请勿告知他人"));ime.top("903126");
        CHECK(std::string(ime.key('1').commit)=="903126");
        CHECK(prelude_clipboard(ime.s,"[拥抱][拥抱][拥抱]"));
        CHECK(std::string(ime.key(' ').commit)=="[拥抱][拥抱][拥抱]");
        CHECK(prelude_clipboard(ime.s,"验证码 1234 或 5678"));CHECK(ime.view().count==1);
        prelude_privacy(ime.s,PRE_SECURE);
        CHECK(!prelude_can_paste(ime.s)&&!prelude_clipboard(ime.s,"no")&&!ime.view().count);
        CHECK(!prelude_key(ime.s,'n',0));CHECK(cmd("history.list")==tsv);
        prelude_privacy(ime.s,PRE_NORMAL);
        cmd("history.clear");CHECK(cmd("history.list").empty());cmd("history.import",tsv.c_str());
        CHECK(cmd("history.list")==tsv);
        // A method can remain available in the menu but be skipped by Ctrl+Shift+G.
        CHECK(ime.key(PRE_SET_WUBI).mode==PRE_WUBI);
        CHECK(ime.key('e',PRE_CTRL|PRE_SHIFT).mode==PRE_ENGLISH_PREDICT);
        CHECK(ime.key(PRE_TOGGLE).mode==PRE_ENGLISH);
        CHECK(ime.key(PRE_TOGGLE).mode==PRE_ENGLISH_PREDICT);
        CHECK(ime.key('E',PRE_CTRL|PRE_SHIFT).mode==PRE_WUBI);
        ime.key('E',PRE_CTRL|PRE_SHIFT);
        opt("enable.wubi",0); prelude_refresh(ime.s);
        CHECK(ime.key('E',PRE_CTRL|PRE_SHIFT).mode==PRE_PINYIN);
        opt("enable.wubi",1);
        opt("cycle.en",0);
        CHECK(ime.key(PRE_NEXT_MODE).mode==PRE_WUBI);
        CHECK(ime.key(PRE_SET_ENGLISH_PREDICT).mode==PRE_ENGLISH_PREDICT);
        CHECK(ime.key(PRE_NEXT_MODE).mode==PRE_PINYIN);
        opt("cycle.en",1);
        opt("enable.en",0);CHECK(!prelude_key(ime.s,PRE_SET_ENGLISH_PREDICT,0));
        CHECK(ime.key(PRE_NEXT_MODE).mode==PRE_WUBI);
        opt("default",PRE_WUBI);prelude_privacy(ime.s,PRE_NORMAL);CHECK(ime.view().mode==PRE_WUBI);
        opt("enable.wubi",0);CHECK(prelude_option(profile,"enable.pinyin",0)<0);
        CHECK(prelude_option(profile,"cycle.pinyin",0)<0);
        CHECK(cmd("settings").find("cycle.pinyin\t1\n")!=std::string::npos);
        CHECK(cmd("settings").find("enable.pinyin\t1\n")!=std::string::npos);
    }
    const float pen[]={9,45,1,88,42,0,52,6,1,49,91,0};
    char *hand=prelude_handwriting(data,pen,4);
    CHECK(hand && std::string(hand).rfind("十\t\n",0)==0);
    prelude_free_text(hand);
    CHECK(!prelude_handwriting(data,nullptr,4));
    CHECK(!prelude_handwriting(data,pen,8193));
    auto *symbols=prelude_assist(data,"fh");
    CHECK(symbols);
    const auto menu="\n"+std::string(symbols)+"\n";
    prelude_free_text(symbols);
    for (char ch:std::string(R"punct(!"#$%&'()*+,-./:;<=>?@[\]^_`{|}~)punct"))
        CHECK(menu.find(std::string("\n")+ch+"\n")!=std::string::npos);
    for (const char *name:{"caret","次方","^"}) {
        auto *literal=prelude_assist(data,name);
        CHECK(literal && std::string(literal)=="^");
        prelude_free_text(literal);
    }
    auto *hint=prelude_assist(data,"reading:龘");
    CHECK(hint && std::string(hint)=="dá");
    prelude_free_text(hint);
    prelude_unload(data);
    fs::remove_all(path);
    if(argc==3){
        char *glossary=prelude_command(argv[2],"packs.terms","interests","zzz-talk",nullptr);
        CHECK(glossary && std::string(glossary).find("word\t邦布语\tbang bu yu\t游戏里")!=std::string::npos);
        prelude_free_text(glossary);
        data=prelude_load_user(argv[1],argv[2]);CHECK(data);
        {
            Client ime(data);
            for(const auto &test: {std::pair{"ja","konnichiha"}, {"ko","dkssudgktpdy"},{"es","hola"},
                                    {"fr","bonjour"},{"pt","obrigado"},{"ru","ghbdtn"},{"de","hallo"}}){
                auto name=std::string("enable.")+test.first;
                CHECK(prelude_option(argv[2],name.c_str(),1)==1);
            }
            prelude_privacy(ime.s,PRE_NORMAL);
            for(int mode=PRE_JAPANESE;mode<=PRE_RUSSIAN;++mode) {
                CHECK(ime.key(int(PRE_SET_MODE)+mode).mode==mode);
                CHECK(ime.key('E',PRE_CTRL|PRE_SHIFT).mode==PRE_ENGLISH_PREDICT);
                CHECK(ime.key('E',PRE_CTRL|PRE_SHIFT).mode==mode);
            }
            CHECK(prelude_option(argv[2],"panelPreedit",0)==0);
            ime.key(int(PRE_SET_MODE)+PRE_JAPANESE);ime.type("konnichiha");CHECK(ime.find("こんにちは")>=0);
            CHECK(prelude_option(argv[2],"panelPreedit",1)==1);
            prelude_refresh(ime.s);
            CHECK(prelude_panel_preedit(ime.s) && std::string(ime.view().preedit)=="konnichiha");
            CHECK(std::string(ime.key(PRE_RETURN).commit)=="konnichiha");
            CHECK(prelude_option(argv[2],"panelPreedit",0)==0);
            ime.reset();ime.key(int(PRE_SET_MODE)+PRE_KOREAN);ime.type("dkssudgktpdy");CHECK(ime.find("안녕하세요")>=0);
            CHECK(ime.view().cursor==5 && std::string(ime.view().preedit)=="안녕하세요");
            CHECK(prelude_option(argv[2],"panelPreedit",1)==1);
            prelude_refresh(ime.s);
            CHECK(prelude_panel_preedit(ime.s) && ime.view().cursor==12 && std::string(ime.view().preedit)=="dkssudgktpdy");
            CHECK(std::string(ime.key(PRE_RETURN).commit)=="dkssudgktpdy");
            ime.reset();ime.key(int(PRE_SET_MODE)+PRE_RUSSIAN);ime.type("ghbdtn");CHECK(ime.find("привет")>=0);
            CHECK(!prelude_panel_preedit(ime.s) && std::string(ime.view().preedit)=="привет");
            CHECK(prelude_option(argv[2],"panelPreedit",0)==0);
            for (const auto &s : std::initializer_list<std::tuple<int,const char*,const char*>>{
                 {PRE_JAPANESE,"kakeru","×"}, {PRE_KOREAN,"rhqgkrl","×"},
                 {PRE_RUSSIAN,"ltktybt","÷"}, {PRE_SPANISH,"multiplicacion","×"},
                 {PRE_FRENCH,"fleche","→"}, {PRE_PORTUGUESE,"divisao","÷"},
                 {PRE_GERMAN,"unendlich","∞"}}){
                auto [mode, input, symbol] = s;
                ime.reset();ime.key(int(PRE_SET_MODE)+mode);ime.type(input);
                CHECK(ime.find(symbol)>0);
                ime.reset();ime.key(PRE_EXPRESSIONS);ime.type(input);ime.top(symbol);
                CHECK(std::string(ime.choose(symbol).commit)==symbol);
                CHECK(prelude_option(argv[2],"symbols",0)==0);
                ime.reset();ime.type(input);CHECK(ime.find(symbol,false)==-1);
                CHECK(prelude_option(argv[2],"symbols",1)==1);
            }
            ime.reset();ime.key(PRE_SET_PINYIN);ime.type("bangbu");CHECK(ime.find("邦布")>=0);
            CHECK(prelude_option(argv[2],"skip.pinyin.interests",1)==1);prelude_refresh(ime.s);
            CHECK(ime.find("邦布",false)<0);
            CHECK(prelude_option(argv[2],"inherit.pinyin",1)==1);prelude_refresh(ime.s);
            CHECK(ime.find("邦布")>=0);
        }
        prelude_unload(data);
    }
    std::puts("Desktop features passed");
}
