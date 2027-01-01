// End-to-end desktop behavior through the same ABI used by the three hosts.
// Always use a new, disposable profile. No access to an existing keyboard.
#include "prelude_platform.h"
#include "prelude_settings.hpp"
#include "prelude_card.h"
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <string>
#include <tuple>
#include <vector>
#if defined(__linux__) && !defined(__ANDROID__)
#include <poll.h>
#endif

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
// Use an independent profile and the real candidate/acknowledge path. No
// personal phrases or fixtures inject a desired answer into the candidate row.
static void learning(const char *models,const fs::path &dir) {
    auto path=dir.string();
    const char *profile=path.c_str();
    auto opt=[&](const char *key,int value){CHECK(prelude_option(profile,key,value)==value);};
    auto cmd=[&](const char *op,const char *a="",const char *b="",const char *c=""){
        char *answer=prelude_command(profile,op,a,b,c);
        CHECK(answer);std::string value(answer);prelude_free_text(answer);return value;
    };
    auto *data=prelude_load_user(models,profile);
    CHECK(data);
    {
        Client ime(data),other(data),trial(data,PRE_TRIAL);
        auto type=[&](const char *code,const char *context=""){
            ime.reset();prelude_context(ime.s,context);ime.type(code);
        };
        auto confirm=[&](const char *word){
            auto result=ime.choose(word);
            CHECK(!result.composing && *result.commit);
            CHECK(prelude_acknowledge(ime.s,result.revision));
            CHECK(!prelude_acknowledge(ime.s,result.revision));
            CHECK(!ime.view().count && !prelude_passive(ime.s));
        };
        CHECK(prelude_option(profile,"learn",-1)==0);
        CHECK(prelude_option(profile,"adaptive",-1)==1);
        type("jg");std::string original=ime.view().words[0];
        CHECK(original!="加购");
        type("jiagou");ime.top("架构");
        opt("learn",1);prelude_refresh(ime.s);
        auto startedBefore=ime.choose("加购");
        CHECK(!prelude_acknowledge(ime.s,startedBefore.revision));
        type("jiagou");ime.choose("加购"); // editor rejected the edit
        type("jg");ime.top(original.c_str());CHECK(cmd("history.list").empty());
        type("jiagou");confirm("加购");
        const auto single=cmd("history.list");
        CHECK(single.rfind("pinyin\tjiagou\t加购\t1\t",0)==0);
        for(const char *code:{"jiagou","jg","jiag","jgou","jia'gou","j'g"}) {
            type(code);ime.top("加购");
        }
        type("jiago");CHECK(ime.find("加购")>=0 && ime.find("加购")<=1);
        type("jiagu");CHECK(ime.find("加购",false)<0);
        type("j");CHECK(ime.find("加购",false)<0);
        other.type("jg");other.top("加购");
        const auto rev=other.view().revision;
        opt("adaptive",0);
        CHECK(!prelude_choose(other.s,rev,0));other.top(original.c_str());
        type("jiagou");ime.top("加购");
        opt("adaptive",1);
        type("jiagoudan");
        const auto partial=ime.choose("加购");
        CHECK(!*partial.commit && std::string(partial.preedit)=="加购dan");
        CHECK(!prelude_acknowledge(ime.s,partial.revision));
        CHECK(std::string(ime.key(PRE_BACKSPACE).preedit)=="jiagoudan");
        CHECK(cmd("history.list")==single);
        ime.choose("加购");
        auto combined=ime.choose("单");
        CHECK(std::string(combined.commit)=="加购单" && cmd("history.list")==single);
        CHECK(prelude_acknowledge(ime.s,combined.revision));
        auto pairs=cmd("history.list");
        CHECK(pairs.find("pinyin\tjiagoudan\t加购单\t1\t")==0 && pairs.find("\tdan\t单\t")==std::string::npos);
        type("jgd");ime.top("加购单");
        type("dan","我要加购");ime.top("单");
        type("jiagoudan");ime.choose("加购");ime.top("单");
        cmd("history.remove","pinyin","jiagoudan","加购单");
        type("jgd");CHECK(ime.find("加购单",false)<0);
        CHECK(cmd("history.list")==single);
        // Privacy and per-method restrictions suspend both directions.
        prelude_privacy(ime.s,PRE_PRIVATE);
        type("jiagou");ime.top("架构");
        CHECK(!prelude_acknowledge(ime.s,ime.key(' ').revision));
        prelude_privacy(ime.s,PRE_NORMAL);
        for(const char *s:{"验证码","邮箱 abc@","id 123","Password: ","https://example.org/"}) {
            type("jiagou",s);ime.top("架构");
            CHECK(!prelude_acknowledge(ime.s,ime.key(' ').revision));
        }
        trial.type("jiagou");auto trialPick=trial.choose("架构");
        CHECK(!prelude_acknowledge(trial.s,trialPick.revision));
        opt("skip.pinyin.learn",1);
        type("jg");ime.top(original.c_str());
        CHECK(!prelude_acknowledge(ime.s,ime.key(' ').revision));
        opt("skip.pinyin.learn",0);
        type("jiagou");auto late=ime.choose("架构");
        opt("learn",0);CHECK(!prelude_acknowledge(ime.s,late.revision));
        type("jg");ime.top(original.c_str());
        CHECK(cmd("history.list")==single);
        opt("learn",1);
        type("jiagou");CHECK(std::string(ime.key(PRE_RETURN).commit)=="jiagou");
        CHECK(!prelude_acknowledge(ime.s,ime.view().revision));
        CHECK(cmd("history.list")==single);
        // A recent collocation can disambiguate an identical code. Never
        // infer an association from text provided by an unrelated editor.
        cmd("history.clear");
        type("gouwu");confirm("购物");
        ime.type("jiagou");confirm("加购");
        type("jiagou");confirm("架构");
        type("jiagou");ime.top("架构");
        type("jiagou","今天购物");ime.top("加购");
        type("jiagou","网购");ime.top("架构");
        opt("context",0);prelude_refresh(ime.s);
        type("jiagou","购物");ime.top("架构");
        opt("context",1);prelude_refresh(ime.s);
        CHECK(cmd("history.list").find("今天")==std::string::npos);
        // Manual shortcuts take precedence. Reload on external deletion,
        // including a same-length atomic replacement.
        cmd("history.clear");cmd("history.import",single.c_str());
        cmd("phrases.add","pinyin","jg","精工");
        type("jg");ime.top("精工");
        cmd("phrases.remove","pinyin","jg","精工");
        prelude_refresh(ime.s);ime.top("加购");
        const auto stale=ime.view().revision;
        cmd("history.clear");
        CHECK(!prelude_choose(ime.s,stale,0));ime.top(original.c_str());
        cmd("history.import",single.c_str());
        prelude_refresh(ime.s);ime.top("加购");
        const auto archive=dir/"selections-v1.tsv";
        const auto time=fs::last_write_time(archive);
        auto replacement=single;
        replacement.replace(replacement.find("加购"),std::string("加购").size(),"架构");
        cmd("history.clear");cmd("history.import",replacement.c_str());
        fs::last_write_time(archive,time);
        prelude_refresh(ime.s);ime.top("架构");
        cmd("history.clear");cmd("history.import",single.c_str());
#if defined(__linux__) && !defined(__ANDROID__)
        Client worker(data);
        int fd=prelude_watch_predictions(data,worker.s);CHECK(fd>=0);
        worker.type("jiag");
        for(int i=0;i<10 && prelude_prediction_pending(worker.s);++i) {
            pollfd event{fd,POLLIN,0};
            CHECK(poll(&event,1,5000)==1);
            prelude_collect_prediction(worker.s);
        }
        CHECK(!prelude_prediction_pending(worker.s));worker.top("加购");
        prelude_unwatch_predictions(worker.s);
#endif
        ime.reset();ime.key(PRE_SET_ENGLISH_PREDICT);
        prelude_english_anchor(ime.s);ime.type("hel");
        auto english=ime.choose("hello");
        CHECK(std::string(english.commit)=="lo " && prelude_acknowledge(ime.s,english.revision));
        type("hel");ime.top("hello"); // append-only editor
        CHECK(std::string(ime.key(PRE_TAB).commit)=="lo ");
        type("he");CHECK(ime.find("hello")>=0);
        type("Hel");CHECK(ime.find("hello",false)<0);
        ime.reset();prelude_english_anchor(ime.s);ime.type("teh");confirm("the");
        type("teh");CHECK(ime.find("the",false)<0);
        ime.reset();prelude_english_anchor(ime.s);ime.type("hello");confirm("hello");
        CHECK(cmd("history.list").find("en\thello\thello\t1\t")!=std::string::npos);
        type("hel","https://example.org/");CHECK(!ime.view().count);
        ime.reset();ime.key(PRE_SET_WUBI);
        type("wqi");confirm("低温");type("wq");
        CHECK(ime.find("低温")>=0 && ime.find("低温")<=2);
        type("wqiy");CHECK(ime.find("低温",false)<0);
        ime.reset();ime.key(PRE_SET_PINYIN);
        type("hel");CHECK(ime.find("hello",false)<0);
        opt("english",1);type("hel");confirm("help");
        type("hel");ime.top("help");
        opt("english",0);prelude_refresh(ime.s);CHECK(ime.find("help",false)<0);
        cmd("history.approve","pinyin","hel","help");cmd("history.train");
        for(int adaptive:{0,1}) {
            opt("adaptive",adaptive);type("hel");CHECK(ime.find("help",false)<0);
            opt("english",1);type("hel");ime.top("help");
            opt("english",0);
        }
        cmd("phrases.add","pinyin","hel","Helpdesk");
        type("hel");ime.top("Helpdesk");CHECK(ime.find("help",false)<0);
        cmd("phrases.remove","pinyin","hel","Helpdesk");
        type("jg");ime.top("加购");
    }
    prelude_unload(data);
    data=prelude_load_user(models,profile);
    CHECK(data);
    {
        Client reopened(data);
        reopened.type("jg");reopened.top("加购");
        cmd("history.clear");prelude_refresh(reopened.s);
        CHECK(reopened.find("加购",false)<0);
        reopened.reset();CHECK(!reopened.view().count);
        // Reviewed-only mode keeps collecting choices but cannot alter
        // candidates until the specific row is approved and trained.
        CHECK(prelude_option(profile,"reviewOnly",-1)==0);
        CHECK(prelude_option(profile,"trainDays",-1)==0);
        CHECK(prelude_option(profile,"trainDays",6)==-1);
        opt("reviewOnly",1);
        reopened.type("jiagou");
        CHECK(prelude_acknowledge(reopened.s,reopened.choose("加购").revision));
        auto before=cmd("history.list");
        auto approved=[&](const char *op){return cmd(op,"pinyin","jiagou","加购");};
        CHECK(cmd("history.status")=="0\t0\t0");
        CHECK(!prelude_command(profile,"history.train","","",""));
        CHECK(!prelude_command(profile,"history.approve","pinyin","jiagou","架构"));
        reopened.reset();reopened.type("jg");CHECK(reopened.find("加购",false)<0);
        CHECK(approved("history.approve")=="1\t0\t0");
        prelude_refresh(reopened.s);CHECK(reopened.find("加购",false)<0);
        CHECK(cmd("history.train").rfind("1\t1\t",0)==0);
        CHECK(cmd("history.list")==before);
        CHECK(cmd("history.review").ends_with("\t2\n"));
        prelude::EntryCatalog records;
        CHECK(records.load("history", "", profile));
        CHECK(records.summary().trained == 1 && records.summary().approved == 1 && records.summary().trained_at);
        auto matched = records.filter(" JIAGOU ", "pinyin");
        CHECK(matched.size() == 1 && records.filter("jiagou", "wubi").empty());
        const auto rec = records.at(matched[0]);
        CHECK(rec.last && rec.count && rec.approved && std::string(rec.label) == "已训练");
        CHECK(std::string(rec.text) == "加购" && std::string(rec.code) == "jiagou");
        prelude_refresh(reopened.s);reopened.top("加购");
        const auto stale=reopened.view().revision;
        opt("skip.pinyin.learn",1);
        CHECK(!prelude_command(profile,"history.train","","",""));
        CHECK(!prelude_command(profile,"history.approve","pinyin","jiagou","加购"));
        opt("skip.pinyin.learn",0);
        opt("private",1);CHECK(!prelude_command(profile,"history.train","","",""));
        opt("private",0);
        CHECK(approved("history.revoke")=="0\t0\t0");
        CHECK(records.at(matched[0]).approved && records.summary().trained == 1);
        CHECK(records.load("history", "", profile) && records.summary().approved == 0);
        CHECK(!records.at(records.filter("加购").at(0)).approved);
        CHECK(!prelude_choose(reopened.s,stale,0));
        CHECK(reopened.find("加购",false)<0);
        approved("history.approve");
        opt("trainDays",7);
        reopened.reset();reopened.type("jiagou");
        auto ack=reopened.choose("架构");
        CHECK(cmd("history.status")=="1\t0\t0"); // no timer or keystroke work
        CHECK(prelude_acknowledge(reopened.s,ack.revision));
        CHECK(cmd("history.status").rfind("1\t1\t",0)==0);
        reopened.reset();reopened.type("jg");reopened.top("加购");
        cmd("history.approve","pinyin","jiagou","架构");
        reopened.reset();reopened.type("jiagou");reopened.top("加购");
        CHECK(prelude_acknowledge(reopened.s,reopened.choose("加购").revision));
        CHECK(cmd("history.status").rfind("2\t1\t",0)==0); // not due yet
        opt("trainDays",0);
        const auto unchanged=cmd("history.list");
        cmd("history.reset");
        CHECK(cmd("history.status")=="0\t0\t0" && cmd("history.list")==unchanged);
        approved("history.approve");cmd("history.train");
        // New imported counts are not silently authorized. No new columns
        // are required by an older five-column export.
        cmd("history.import","pinyin\tjiagou\t加购\t66\t1\n");
        CHECK(cmd("history.status")=="0\t0\t0");
        approved("history.approve");cmd("history.train");
    }
    prelude_unload(data);
    data=prelude_load_user(models,profile);CHECK(data);
    {
        Client restarted(data);
        restarted.type("jg");restarted.top("加购");
        const auto saved=cmd("history.list");
        cmd("history.remove","pinyin","jiagou","加购");
        CHECK(cmd("history.status")=="0\t0\t0");
        cmd("history.import",saved.c_str());
        prelude_refresh(restarted.s);
        CHECK(restarted.find("加购",false)<0);
        cmd("history.approve","pinyin","jiagou","加购");cmd("history.train");
        cmd("history.clear");
        CHECK(!fs::exists(dir/"selection-model-v1.tsv") && cmd("history.list").empty());
        opt("reviewOnly",0);
        auto type=[&](const char *code,const char *context=""){
            restarted.reset();prelude_context(restarted.s,context);restarted.type(code);
        };
        type("f");const std::string first=restarted.view().words[0];
        type("sdwn");const int prefixBefore=restarted.find("山顶",false);
        type("kbd");const std::string common=restarted.view().words[0];
        type("bs");const std::string usual=restarted.view().words[0];
        auto stamp=std::to_string(std::chrono::duration_cast<std::chrono::seconds>(
            std::chrono::system_clock::now().time_since_epoch()).count());
        std::string sample;
        for (auto row:{"kuai\t快\t1","fei\t费\t2","woyaojiagoudan\t我要加购单\t2","shanding\t山顶\t1","kanbudong\t看不懂\t1","bishi\t鄙视\t1"})
            sample+=std::string("pinyin\t")+row+"\t"+stamp+"\n";
        cmd("history.import",sample.c_str());
        type("f");restarted.top(first.c_str());
        CHECK(restarted.find("费")>=0 && restarted.find("费")<=2);
        type("sdwn");CHECK(restarted.find("山顶",false)==prefixBefore);
        type("kbd");restarted.top(common.c_str());
        opt("reviewOnly",1);
        cmd("history.approve","pinyin","woyaojiagoudan","我要加购单");
        cmd("history.approve","pinyin","shanding","山顶");
        cmd("history.approve","pinyin","kanbudong","看不懂");
        cmd("history.approve","pinyin","bishi","鄙视");
        cmd("history.train");
        // Once-trained full spellings should not take over an unrelated
        // common abbreviation or bury a complete first-page match.
        type("sdwn");CHECK(restarted.find("山顶",false)==prefixBefore);
        type("kbd");restarted.top(common.c_str());
        type("bs");restarted.top(usual.c_str());CHECK(restarted.find("鄙视")==1);
        // Repetition makes this a clear preference, even after a gap.
        type("bishi");CHECK(prelude_acknowledge(restarted.s,restarted.choose("鄙视").revision));
        type("woyaojiagoudan");CHECK(prelude_acknowledge(restarted.s,restarted.choose("我要加购单").revision));
        type("bs");restarted.top("鄙视");
        type("jgd","我要");restarted.top("加购单");
        type("dan","看看加购");restarted.top("单");
        type("f");CHECK(restarted.find("费",false)<0);
        // A single deliberate correction is a stronger alias signal than
        // accepting the default. A normal export does not transfer this bit.
        cmd("history.clear");
        type("jl");const std::string prior=restarted.view().words[0];
        type("jilu");restarted.top("记录");
        CHECK(prelude_acknowledge(restarted.s,restarted.choose("纪录").revision));
        type("bishi");restarted.top("鄙视");
        CHECK(prelude_acknowledge(restarted.s,restarted.choose("鄙视").revision));
        auto fit=[&]{
            cmd("history.approve","pinyin","jilu","纪录");
            cmd("history.approve","pinyin","bishi","鄙视");
            cmd("history.train");
        };
        fit();type("jl");restarted.top("纪录");
        auto exported=cmd("history.list");CHECK(exported.find('#')==std::string::npos);
        cmd("history.clear");cmd("history.import",exported.c_str());
        fit();type("jl");restarted.top(prior.c_str());
        CHECK(restarted.find("纪录")==1);
    }
    prelude_unload(data);
    fs::remove_all(dir);
}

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
    for(int look=PRE_FROSTED;look<PRE_PRESET+PRE_PRESETS;++look)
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

static void packCatalog(const fs::path &path) {
    const auto user = path.string();
    const auto *dir = user.c_str();
    std::vector<std::string> keys;
    auto append = [](void *ctx, const PrePack *row) {
        CHECK(row->local == 7 && !row->remote && !row->available && !row->newer);
        CHECK(std::string(row->title) == row->key && std::string(row->version) == "v7");
        CHECK(std::string(row->state) == "已停用" && std::string(row->group) == "Languages");
        static_cast<std::vector<std::string> *>(ctx)->emplace_back(row->key);
    };
    CHECK(!prelude_packs_open(dir, "unknown", "stable", nullptr, append, &keys));
    auto *empty = prelude_packs_open(dir, "interests", "beta", nullptr, append, &keys);
    CHECK(empty && keys.empty());
    prelude_packs_close(empty);
    // Missing old receipts must not hide removable packs. Editing the index
    // on disk must not retarget search results in an already open window.
    const auto file = path / "packages-v1.json";
    std::ofstream(file) << R"({"version":1,"sources":{},"installed":{"languages:ja":{"version":7,)"
                        << R"("channel":"stable","receipt":")" << std::string(64, '0')
                        << R"("}},"maximum":{},"revoked":{}})";
    auto *packs = prelude_packs_open(dir, "languages", "stable", "Languages", append, &keys);
    CHECK(packs && keys == std::vector<std::string>{"ja"});
    std::ofstream(file) << "bad";
    CHECK(!prelude_packs_open(dir, "languages", "stable", nullptr, append, &keys));
    auto select = [](void *ctx, size_t i) { CHECK(i == 0); ++*static_cast<int *>(ctx); };
    int matches = 0;
    prelude_packs_filter(packs, " JA ", 0, "Languages", 1, select, &matches);
    CHECK(matches == 1);
    prelude_packs_filter(packs, "", 0, "", 2, select, &matches);
    prelude_packs_filter(packs, "", 0, "", 3, select, &matches);
    prelude_packs_filter(packs, "", 10, "", 0, select, &matches);
    CHECK(matches == 1);
    prelude_packs_close(packs);
    prelude_packs_close(nullptr);
    fs::remove(file);
}

static void extensionCatalog(const char *profile) {
    struct Results { int count = 0; int exact = -1; };
    Results rows;
    auto append = [](void *context, const PreExtension *entry) {
        auto &collected = *static_cast<Results *>(context);
        CHECK(entry->key && *entry->key && entry->title && *entry->title);
        CHECK(!entry->active && !entry->version && !*entry->digest && *entry->format);
        if (std::string(entry->key) == "exact") collected.exact = collected.count;
        ++collected.count;
    };
    auto status = prelude_catalog(profile, "style", nullptr, append, &rows);
    CHECK(status.readable && status.selected == -1 && !rows.count && !*status.selection_digest);
    status = prelude_catalog(profile, "invalid", nullptr, append, &rows);
    CHECK(!status.readable && status.selected == -1 && !rows.count && !*status.selection_digest);
    status = prelude_catalog(profile, "prediction", "exact", append, &rows);
    CHECK(status.readable && rows.count >= 12 && rows.exact >= 0 && status.selected == rows.exact);
    CHECK(!*status.selection_digest);
    struct Snapshot {
        int rows = 0, modes = 0, usable = 0;
    } config;
    auto option = [](void *context, const char *key, int32_t) {
        auto &s = *static_cast<Snapshot *>(context);
        CHECK(key && *key);
        ++s.rows;
    };
    auto method = [](void *context, int32_t mode, int32_t usable) {
        auto &s = *static_cast<Snapshot *>(context);
        CHECK(mode != PRE_ENGLISH && mode != PRE_T9);
        if (!s.modes) CHECK(mode == PRE_PINYIN);
        ++s.modes;
        s.usable += usable;
    };
    CHECK(prelude_read_settings(profile, &config, option, method));
    CHECK(config.rows > 40 && config.modes == PRE_RUSSIAN - 1 && config.usable == 3);
    CHECK(!prelude_read_settings(profile, &config, nullptr, method));
    CHECK(!prelude_layout_open(profile));
    prelude_layout_close(nullptr);
}

int main(int argc,char **argv){
    panelGeometry();
    CHECK(argc==2||argc==3);
    auto path=fs::temp_directory_path()/("prelude-features-"+std::to_string(std::chrono::steady_clock::now().time_since_epoch().count()));
    CHECK(fs::create_directory(path));
    const std::string dir=path.string();
    const char *profile=dir.c_str();
    extensionCatalog(profile);
    const auto local = prelude_english_status(profile);
    CHECK(local.current == 1 && !local.downloaded && !local.damaged && !local.checked);
    size_t reads = 0;
    auto refuse = [](void *ctx, const char *path, uint8_t *, size_t cap) -> size_t {
        CHECK(std::string(path) == "/prelude/languages/v1/stable/manifest.json" && cap);
        ++*static_cast<size_t *>(ctx);
        return 0;
    };
    CHECK(!prelude_sync(profile,"english","invalid","",refuse,&reads).ok && reads == 0);
    CHECK(!prelude_sync(profile,"english","stable","ko",refuse,&reads).ok && reads == 0);
    CHECK(!prelude_sync(profile,"english","stable","",refuse,&reads).ok && reads == 1);
    CHECK(!prelude_download(profile,"english","stable","en",refuse,&reads) && reads == 2);
    CHECK(!prelude_sync(profile,"english","stable","en",nullptr,nullptr).ok);
    packCatalog(path);
    checkLegacySettings(path / "upgrade");
    learning(argv[1],path/"learning");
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
        opt("look",PRE_PRESET+PRE_PRESETS-1);prelude_refresh(ime.s);
        CHECK(prelude_appearance(ime.s).look==PRE_PRESET+PRE_PRESETS-1 && ime.view().revision==editing);
        CHECK(prelude_option(profile,"look",PRE_PRESET+PRE_PRESETS)<0);
        opt("look",11);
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
        ime.type("v12.5x4=");CHECK(std::string(ime.key('2').commit)=="12.5x4=50");
        ime.type("v1/0");CHECK(std::string(ime.key(PRE_RETURN).commit)=="v1/0");
        ime.type("uriyue");ime.top("明");
        CHECK(std::string(ime.key('1').commit)=="明" && !ime.view().composing);
        ime.type("ud");ime.top("丶");CHECK(std::string(ime.key('1').commit)=="丶");
        ime.type("uriyue");CHECK(!*ime.key('9').commit);
        ime.key(PRE_BACKSPACE);CHECK(std::string(ime.key('2').commit)=="昌");
        ime.type("uhspn");ime.top("木");
        ime.key(PRE_PAGE_DOWN);CHECK(ime.view().page==1 && ime.view().count>=2);
        const std::string stroke=ime.view().words[1];
        CHECK(std::string(ime.key('2').commit)==stroke);
        ime.type("u1234=");CHECK(std::string(ime.key('1').commit)=="木");
        ime.type("u+4e0c");int y=ime.find("丌");CHECK(y>=0);CHECK(*ime.view().hints[y]);
        ime.reset();ime.type("u+1f416");ime.top("🐖");
        ime.key('=');CHECK(std::string(ime.key('1').commit)=="🐖");
        ime.reset();ime.type("vvywz");CHECK(ime.view().count>3);
        ime.reset();ime.type("v20240229");CHECK(ime.view().count>=3);
        ime.key('=');CHECK(std::string(ime.key('2').commit)=="2024-02-29");
        ime.reset();ime.type("vsj");CHECK(std::string(ime.view().words[0]).find(':')!=std::string::npos);
        CHECK(ime.view().count>=2);
        const std::string secondTime=ime.view().words[1];
        CHECK(std::string(ime.key('2').commit)==secondTime && !ime.view().composing);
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
        // The base model can independently compose 语音画布. Use a
        // distinctive homophone and prove it was absent before import.
        ime.type("yuyinhuabu");CHECK(ime.find("玉茵桦布",false)==-1);ime.reset();
        const char *dictionary="PreludeWords1\t1\t3\t9ccaeab9d0bba3bc08b37ca6a871c3a21253473793b00ec6636c69c2fc00f599\n"
             "星河工坊\txing he gong fang\t95\n玉茵桦布\tyu yin hua bu\t85\n端云协同\tduan yun xie tong\t80\n";
        const prelude::WordPreview wordsPreview(dictionary, profile);
        CHECK(wordsPreview && wordsPreview.version == 1 && wordsPreview.count == 3);
        CHECK(wordsPreview.sample == "星河工坊、玉茵桦布、端云协同" && wordsPreview.digest.size() == 64);
        CHECK(wordsPreview.approval == cmd("words.preview",dictionary));
        CHECK(!prelude::WordPreview(std::string(dictionary) + '\0', profile));
        CHECK(!prelude::WordPreview(std::string(524289, 'a'), profile));
        CHECK(!prelude_command(profile,"words.import",dictionary,"unconfirmed",nullptr));
        auto newer = std::string(dictionary);
        newer.replace(newer.find("\t1\t"), 3, "\t2\t");
        CHECK(prelude::WordPreview(newer, profile));
        CHECK(!prelude_command(profile,"words.import",newer.c_str(),wordsPreview.approval.c_str(),nullptr));
        CHECK(cmd("words.list").empty());
        cmd("words.import",dictionary,wordsPreview.approval.c_str());
        CHECK(cmd("words.list")==dictionary);
        prelude::EntryCatalog terms;
        CHECK(terms.load("words", "", profile) && terms.size() == 3 && terms.summary().version == 1);
        CHECK(std::string(terms.summary().sample) == "星河工坊、玉茵桦布、端云协同");
        const auto term = terms.at(1);
        CHECK(std::string(term.text) == "玉茵桦布" && std::string(term.code) == "yu yin hua bu");
        CHECK(std::string(term.label) == "词语" && std::string(term.note) == "权重 85");
        CHECK(term.record_key && !*term.record_key);
        CHECK(terms.filter(" YUYIN ", nullptr, 1) == std::vector<size_t>{1});
        CHECK(terms.filter("yu yin", nullptr, 2).empty() && !terms.at(3).text);
        ime.reset();ime.type("yuyinhuabu");ime.top("玉茵桦布");
        opt("skip.pinyin.wordPack",1);prelude_refresh(ime.s);
        CHECK(ime.find("玉茵桦布",false)<0 && std::string(ime.view().preedit)=="yuyinhuabu");
        opt("inherit.pinyin",1);prelude_refresh(ime.s);ime.top("玉茵桦布");
        ime.reset();ime.type("yyhb");CHECK(ime.find("玉茵桦布")>=0);
        ime.reset();ime.key(PRE_SET_PINYIN);opt("wordPack",0);
        ime.type("yuyinhuabu");CHECK(ime.find("玉茵桦布",false)==-1);
        ime.reset();opt("wordPack",1);cmd("words.clear");
        CHECK(terms.filter("权重 85") == std::vector<size_t>{1});
        CHECK(terms.load("words", "", profile) && !terms.size() && !terms.summary().version);
        CHECK(!terms.load("interests", "not-installed", profile) && !terms.summary().index);
        ime.type("yuyinhuabu");CHECK(ime.find("玉茵桦布",false)==-1);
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
        CHECK(terms.load("phrases", "", profile) && terms.size() == 1);
        CHECK(terms.filter(" WXSR ", "pinyin") == std::vector<size_t>{0});
        CHECK(std::string(terms.at(0).mode) == "pinyin" && std::string(terms.at(0).text) == "闻弦输入法");
        // Restoring selection must distinguish duplicate codes and methods.
        const std::string original = terms.at(0).record_key;
        CHECK(!original.empty() && !*terms.at(0).note);
        CHECK(!prelude_command(profile,"phrases.add","pinyin","WXSR","严格格式"));
        CHECK(!prelude_command(profile,"history.save","pinyin","wxsr","不写历史"));
        CHECK(cmd("phrases.save","pinyin"," WXSR ","闻弦输入法") == original);
        const auto variant = cmd("phrases.save","pinyin","WXsr","闻弦");
        const auto other = cmd("phrases.save","wubi"," WXSR","闻弦");
        CHECK(original != variant && variant != other && other != original);
        CHECK(terms.load("phrases","",profile) && terms.size() == 3);
        for (size_t i = 0; i < terms.size(); ++i) {
            const auto item = terms.at(i);
            CHECK(std::string(item.code) == "wxsr");
            const auto &expected = std::string(item.mode) == "wubi" ? other :
                std::string(item.text) == "闻弦" ? variant : original;
            CHECK(expected == item.record_key);
        }
        cmd("phrases.remove","pinyin","wxsr","闻弦");
        cmd("phrases.remove","wubi","wxsr","闻弦");
        CHECK(cmd("phrases.list") == "pinyin\twxsr\t闻弦输入法\n");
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
    const auto ink = prelude::recognizeInk(data, std::vector<float>(pen, pen + 12));
    CHECK(!ink.empty() && ink.front().text == "十" && ink.front().reading.empty());
    std::string legacyInk;
    for (const auto &candidate : ink) legacyInk += candidate.text + "\t" + candidate.reading + "\n";
    CHECK(legacyInk == hand);
    CHECK(prelude::recognizeInk(data, {}).empty() && prelude::recognizeInk(data, {1,2}).empty());
    CHECK(prelude::recognizeInk(nullptr, {1,2,1}).empty());
    CHECK(!prelude_ink_candidates(data,pen,4,nullptr,nullptr));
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
            // The optional fixture is a disposable signed-package profile.
            CHECK(prelude_option(argv[2],"learn",1)==1);
            for(const auto &[mode,code,word,prefix] : std::initializer_list<std::tuple<int,const char*,const char*,const char*>>{
                {PRE_JAPANESE,"konnichiha","こんにちは","konn"},
                {PRE_KOREAN,"dkssudgktpdy","안녕하세요","dsgt"},
                {PRE_RUSSIAN,"ghbdtn","привет","ghb"},
                {PRE_SPANISH,"holandesa","holandesa","ho"},
                {PRE_FRENCH,"bonjour","bonjour","bon"},
                {PRE_PORTUGUESE,"obrigada","obrigada","obri"},
                {PRE_GERMAN,"hallo","hallo","hal"}}) {
                ime.reset();ime.key(int(PRE_SET_MODE)+mode);ime.type(code);
                const auto chosen=ime.choose(word);
                CHECK(prelude_acknowledge(ime.s,chosen.revision));
                ime.reset();ime.type(prefix);
                CHECK(ime.find(word)>=0 && ime.find(word)<=2);
            }
            ime.reset();ime.key(int(PRE_SET_MODE)+PRE_FRENCH);ime.type("ho");
            CHECK(ime.find("holandesa",false)<0);
            ime.reset();ime.type("zvxqjkw");
            const auto rawFallback=ime.choose("zvxqjkw");
            CHECK(!prelude_acknowledge(ime.s,rawFallback.revision));
            CHECK(prelude_option(argv[2],"learn",0)==0);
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
