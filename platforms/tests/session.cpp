// Exercise the public ABI, including the lifetime and event rules native hosts rely on.
#include "prelude_platform.h"
#include <chrono>
#include <filesystem>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <tuple>
#include <utility>
#ifdef __linux__
#include <poll.h>
#endif
#define CHECK(expr) do { if (!(expr)) { std::fprintf(stderr, "FAILED %s:%d %s\n", __FILE__, __LINE__, #expr); std::exit(1); } } while (0)

struct Client {
    PreludeSession *s;
    explicit Client(PreludeResources *data, unsigned options = 0) : s(prelude_create(data,options)) { CHECK(s); }
    Client(const Client &) = delete;
    ~Client() { prelude_destroy(s); }
    PreludeView view() const {
        PreludeView v{};
        CHECK(prelude_view(s,&v));
        CHECK(v.preedit && v.commit && v.count>=0 && v.count<=PRE_PAGE_SIZE);
        CHECK(v.count==0 ? v.highlighted==0 : v.highlighted<v.count);
        CHECK(v.total>=v.count + v.page*PRE_PAGE_SIZE);
        return v;
    }
    PreludeView key(unsigned code, unsigned mods=0) {
        const auto rev = view().revision;
        CHECK(prelude_test(s,code,mods));
        CHECK(view().revision==rev);
        CHECK(prelude_key(s,code,mods));
        CHECK(view().revision!=rev);
        return view();
    }
    void pass(unsigned code, unsigned mods=0) {
        const auto rev=view().revision;
        CHECK(!prelude_test(s,code,mods));
        CHECK(!prelude_key(s,code,mods));
        CHECK(rev==view().revision);
    }
    void type(const char *raw) {
        while (*raw) key(*raw++);
    }
    void select(const char *word) {
        auto v=view();
        for (int i=0;i<v.count;i++) {
            if (std::strcmp(v.words[i],word)) continue;
            CHECK(prelude_choose(s,v.revision,i));
            CHECK(!prelude_choose(s,v.revision,i));
            return;
        }
        std::fprintf(stderr,"Missing %s for %s\n",word,v.preedit);
        std::exit(1);
    }
    void expect(const char *raw, const char *commit) {
        prelude_reset(s);
        type(raw);
        auto v=key(' ');
        if (std::strcmp(v.commit,commit)) {
            std::fprintf(stderr,"%s gave %s instead of %s\n",raw,v.commit,commit);
            std::exit(1);
        }
        CHECK(!v.composing && !*v.preedit);
    }
    void laterPage(const char *raw, const char *word) {
        prelude_reset(s);
        type(raw);
        auto v=view();
        CHECK(v.total>45);
        for (int page=0; page*PRE_PAGE_SIZE<v.total; ++page) {
            CHECK(v.page==page);
            for (int i=0;i<v.count;++i) {
                if (std::strcmp(v.words[i], word)) continue;
                CHECK(prelude_choose(s,v.revision,i));
                CHECK(!view().composing && std::string(view().commit)==word);
                return;
            }
            v=key(PRE_PAGE_DOWN);
        }
        std::fprintf(stderr, "Missing exact match %s for %s\n", word, raw);
        std::exit(1);
    }
};

#ifdef __linux__
static void bursts(PreludeResources *data) {
    Client desk(data), reference(data), touch(data, PRE_TOUCH), trial(data, PRE_TRIAL);
    CHECK(prelude_watch_predictions(data, touch.s) < 0);
    CHECK(prelude_watch_predictions(data, trial.s) < 0);
    const int fd = prelude_watch_predictions(data, desk.s);
    CHECK(fd >= 0 && prelude_watch_predictions(data, desk.s) == fd);
    auto settle = [&] {
        const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
        while (prelude_prediction_pending(desk.s)) {
            pollfd event{fd, POLLIN, 0};
            CHECK(std::chrono::steady_clock::now() < deadline);
            CHECK(poll(&event, 1, 5000) == 1 && (event.revents & POLLIN));
            prelude_collect_prediction(desk.s);
        }
        CHECK(!prelude_collect_prediction(desk.s));
    };
    auto compare = [&] {
        settle();
        auto a = desk.view(), b = reference.view();
        CHECK(std::string(a.preedit) == b.preedit && a.cursor == b.cursor);
        CHECK(std::string(a.commit) == b.commit && a.composing == b.composing);
        CHECK(a.total == b.total && a.page == b.page && a.count == b.count && a.highlighted == b.highlighted);
        for (int i = 0; i < a.count; ++i)
            CHECK(std::string(a.words[i]) == b.words[i] && std::string(a.hints[i]) == b.hints[i]);
    };
    for (const char *keys : {"n","nihao","jia'gou","jintianwanshangchishenme","zhrmghg","woyaoqubeijing"}) {
        prelude_reset(desk.s);
        prelude_reset(reference.s);
        std::string raw;
        for (auto p = keys; *p; ++p) {
            raw += *p;
            auto v = desk.key(*p);
            CHECK(v.composing && !*v.commit && !v.count && std::string(v.preedit) == raw);
        }
        reference.type(keys);
        compare();
    }
    // Typing past the search window must keep the pending result and the
    // extra keys. Compare both an in-flight and an already collected row.
    const std::string longKeys = "jintianwanshangchishenmewomendengxiayiqiquchaoshimaidianxigua"
                                 "ningmengsuannayongwanleme";
    CHECK(longKeys.size()>65);
    for (auto *c : {&desk,&reference}) {
        prelude_reset(c->s);
        c->type(longKeys.c_str());
        auto v=c->view();
        CHECK(v.composing && !*v.commit && std::string(v.preedit)==longKeys);
    }
    compare();
    CHECK(desk.view().count>0);
    const auto staleWindow=desk.view().revision;
    for (auto *c : {&desk,&reference}) c->key('n');
    CHECK(!prelude_choose(desk.s,staleWindow,0));
    compare();
    for (auto *c : {&desk,&reference}) {
        auto v=c->key(PRE_RETURN);
        CHECK(!v.composing && std::string(v.commit)==longKeys+"n");
        c->type("woyaoqubeijing");
    }
    compare();
    // A pointer from the preceding panel must never select the new input.
    auto old = desk.view().revision;
    desk.key('a');
    CHECK(!prelude_choose(desk.s, old, 0));
    desk.pass('c', PRE_CTRL);
    desk.key(PRE_BACKSPACE);
    compare();
    // No event-loop turn before these boundaries: convert the complete
    // spelling, not an earlier prefix or a temporary empty candidate list.
    desk.expect("nihao", "你好");
    for (unsigned key : {unsigned('1'), unsigned(' '), unsigned(','), unsigned(PRE_RETURN),
                         unsigned(PRE_PAGE_DOWN), unsigned(PRE_TAB), unsigned(PRE_TOGGLE)}) {
        for (auto *c : {&desk, &reference}) {
            prelude_reset(c->s);
            c->type("nihao");
            c->key(key);
        }
        compare();
    }
    desk.pass('x');
    desk.key(PRE_TOGGLE);
    desk.type("shihao");
    settle();
    desk.select("是");
    CHECK(std::string(desk.view().preedit) == "是hao");
    desk.key(PRE_BACKSPACE);
    CHECK(std::string(desk.view().preedit) == "shihao");
    desk.key(PRE_ESCAPE);
    CHECK(!prelude_prediction_pending(desk.s) && !prelude_collect_prediction(desk.s));
    desk.type("nihao");
    prelude_privacy(desk.s, PRE_SECURE);
    desk.pass('a');
    CHECK(!prelude_prediction_pending(desk.s) && !prelude_collect_prediction(desk.s));
    CHECK(!desk.view().composing && !desk.view().count && !*desk.view().commit);
    prelude_privacy(desk.s, PRE_NORMAL);
    desk.type("nihao");
    prelude_reset(desk.s);
    CHECK(!prelude_prediction_pending(desk.s) && !prelude_collect_prediction(desk.s));
    prelude_unwatch_predictions(desk.s);
    desk.type("nihao");
    CHECK(desk.view().count && !prelude_prediction_pending(desk.s));
    for (int i = 0; i < 20; ++i) {
        Client disappearing(data);
        CHECK(prelude_watch_predictions(data, disappearing.s) >= 0);
        disappearing.type("shurufajiagou");
    }
}
#endif

static void trialEditor(PreludeResources *data) {
    Client real(data), trial(data, PRE_TRIAL);
    CHECK(!prelude_trial_text(real.s));
    CHECK(!prelude_trial_key(real.s, 'x', 0, 'x'));
    CHECK(!real.view().composing);
    auto text = [&] { return std::string(prelude_trial_text(trial.s)); };
    auto press = [&](unsigned key) {
        CHECK(prelude_trial_key(trial.s, key, 0, key < 127 ? key : 0));
    };
    CHECK(prelude_context_request(real.s, 'n', 0) == PRE_CONTEXT_READ);
    CHECK(!prelude_context_request(real.s, 'n', PRE_CTRL));
    CHECK(!prelude_context_request(real.s, PRE_BACKSPACE, 0));
    CHECK(text().empty());
    for (char c : std::string("nihao")) press(c);
    const auto revision = trial.view().revision;
    CHECK(!prelude_trial_choose(trial.s, revision - 1, 0) && text().empty());
    CHECK(prelude_trial_choose(trial.s, revision, 0) && text() == "你好");
    CHECK(!prelude_trial_choose(trial.s, revision, 0));
    prelude_reset(trial.s);
    CHECK(text() == "你好");
    press(PRE_BACKSPACE);
    CHECK(text() == "你");
    prelude_trial_clear(trial.s);
    CHECK(text().empty() && !trial.view().composing);
    press(PRE_SET_ENGLISH);
    press('Q');
    CHECK(prelude_trial_key(trial.s, 0, 0, 0x1f642));
    CHECK(text() == "Q🙂");
    prelude_trial_boundary(trial.s, [](const char *, size_t end) -> size_t {
        CHECK(end == 3);
        return 1;
    });
    press(PRE_BACKSPACE);
    CHECK(text() == "Q");
    prelude_trial_boundary(trial.s, nullptr);
    prelude_trial_clear(trial.s);
    press(PRE_SET_ENGLISH_PREDICT);
    CHECK(prelude_context_request(trial.s, 'y', 0) == (PRE_CONTEXT_READ | PRE_CONTEXT_START_ENGLISH));
    press('y'); press('o'); press('x'); press(PRE_BACKSPACE);
    CHECK(text() == "yo");
    CHECK(prelude_english_edit(trial.s, nullptr) == PRE_EN_TYPING);
    press(PRE_TAB);
    CHECK(text() == "you ");
    prelude_privacy(trial.s, PRE_SECURE);
    CHECK(!prelude_trial_key(trial.s, 'x', 0, 'x'));
    CHECK(!(prelude_context_request(trial.s, 'x', 0) & PRE_CONTEXT_READ));
    CHECK(text() == "you ");
}

static void english(PreludeResources *data) {
    Client desk(data), touch(data,PRE_TOUCH|PRE_LIGHT);
    CHECK(desk.key(PRE_TOGGLE).mode==PRE_ENGLISH);
    desk.pass('n'); desk.pass('Y',PRE_SHIFT); desk.pass(PRE_TAB);
    CHECK(desk.key('E',PRE_CTRL|PRE_SHIFT).mode==PRE_ENGLISH_PREDICT);
    auto direct = [](Client &c, std::string word) {
        for (char ch:word) {
            auto state=c.key(ch);
            CHECK(std::string(state.commit)==std::string(1,ch) && !state.composing && !*state.preedit);
        }
    };
    direct(desk,"thank");
    auto v=desk.key(' ');
    CHECK(std::string(v.commit)==" " && !v.count);
    desk.pass(PRE_TAB); desk.pass(' '); desk.pass(';',PRE_CTRL);
    direct(desk,"yo");
    CHECK(std::string(desk.key(PRE_TAB).commit)=="u " && !desk.view().count);
    direct(desk,"teh");
    CHECK(std::string(desk.key('.').commit)==".");
    direct(desk,"iPh");
    CHECK(!*desk.key(PRE_TOGGLE).commit);
    desk.pass('x');
    CHECK(desk.key(PRE_TOGGLE).mode==PRE_ENGLISH_PREDICT);
    prelude_context(desk.s,"good ");
    CHECK(std::string(desk.key('M',PRE_CAPS).commit)=="M"); direct(desk,"or");
    desk.select("Morning");
    const char *raw=nullptr;
    CHECK(std::string(desk.view().commit)=="ning ");
    CHECK(prelude_english_edit(desk.s,&raw)==PRE_EN_APPEND && std::string(raw)=="Mor");
    direct(desk,"WORL");
    desk.select("WORLD");
    CHECK(std::string(desk.view().commit)=="D ");
    direct(desk,"don't"); CHECK(std::string(desk.key('!').commit)=="!");
    direct(desk,"hel"); CHECK(std::string(desk.key('1').commit)=="1");
    direct(desk,"teh"); CHECK(!*desk.key(PRE_CLOSE).commit && !desk.view().count);
    prelude_context(desk.s,""); // New field after the identifier ending in 1.
    prelude_english_anchor(desk.s);
    direct(desk,"teh");
    CHECK(prelude_english_edit(desk.s,&raw)==PRE_EN_TYPING && std::string(raw)=="teh");
    desk.select("the");
    CHECK(prelude_english_edit(desk.s,&raw)==PRE_EN_REPLACE && std::string(raw)=="teh");
    CHECK(std::string(desk.view().commit)=="the ");
    prelude_context(desk.s,"good ");
    prelude_english_anchor(desk.s);
    direct(desk,"morx");
    desk.pass(PRE_BACKSPACE);
    auto shorter=desk.key(PRE_ENGLISH_ERASED);
    CHECK(!*shorter.commit && shorter.count && !shorter.composing);
    CHECK(prelude_english_edit(desk.s,&raw)==PRE_EN_TYPING && std::string(raw)=="mor");
    CHECK(std::string(desk.key(PRE_TAB).commit)=="ning ");
    desk.pass(PRE_ENGLISH_ERASED);
    prelude_context(desk.s,"good ");
    direct(desk,"morx");
    desk.pass(PRE_ENGLISH_ERASED);
    CHECK(!*desk.key(PRE_ENGLISH_ERASED_BY_CLIENT).commit);
    CHECK(std::string(desk.key(PRE_TAB).commit)=="ning ");
    CHECK(prelude_english_edit(desk.s,&raw)==PRE_EN_APPEND);
    direct(desk,"hel");
    auto stale=desk.view().revision;
    desk.pass(PRE_RETURN); desk.pass(PRE_BACKSPACE); desk.pass(PRE_LEFT);
    prelude_reset(desk.s);
    CHECK(!prelude_choose(desk.s,stale,0));
    direct(desk,"teh"); CHECK(!*desk.key(PRE_SWITCH_OUT).commit);
    CHECK(desk.key('e',PRE_CTRL|PRE_SHIFT).mode==PRE_PINYIN);
    desk.expect("nihao","你好");
    CHECK(touch.key(PRE_SET_ENGLISH_PREDICT).mode==PRE_ENGLISH_PREDICT);
    CHECK(prelude_english_after(touch.s,"good mor"));
    float p[26]{};
    CHECK(prelude_english_keys(touch.s,p) && p['n'-'a']>.48f && p['n'-'a']<.49f);
    touch.select("morning");
    CHECK(std::string(touch.view().commit)=="ning ");
    CHECK(prelude_english_edit(touch.s,&raw)==PRE_EN_APPEND && std::string(raw)=="mor");
    CHECK(prelude_english_after_typed(touch.s,"say teh","teh"));
    touch.select("the");
    CHECK(prelude_english_edit(touch.s,&raw)==PRE_EN_REPLACE && std::string(raw)=="teh");
    CHECK(std::string(touch.view().commit)=="the ");
    for (auto typed:{static_cast<const char *>(nullptr),"eh","Teh","","teh "}) {
        CHECK(prelude_english_after_typed(touch.s,"say teh",typed));
        auto page=touch.view();
        for (int i=0;i<page.count;i++) CHECK(std::string(page.words[i]).starts_with("teh"));
    }
    CHECK(prelude_english_after_typed(touch.s,"teh","teh"));
    auto abort=touch.view().revision;
    CHECK(prelude_english_after(touch.s,"good mor"));
    CHECK(!prelude_choose(touch.s,abort,0));
    touch.select("morning");
    CHECK(std::string(touch.view().commit)=="ning ");
    CHECK(prelude_english_after(touch.s,"thank "));
    touch.select("you");
    CHECK(std::string(touch.view().commit)=="you ");
    CHECK(prelude_english_after(touch.s,"name@exa") && !touch.view().count);
    CHECK(prelude_english_after(touch.s,"how are ") && touch.view().count);
    auto old=touch.view().revision;
    prelude_privacy(touch.s,PRE_PRIVATE);
    CHECK(!prelude_english_after_typed(touch.s,"teh","teh"));
    CHECK(!prelude_choose(touch.s,old,0) && !prelude_english_after(touch.s,"how are "));
    CHECK(!prelude_english_keys(touch.s,p));
    prelude_privacy(touch.s,PRE_SECURE); touch.pass('n');
}

static void boundaries(const char *assets) {
    namespace fs = std::filesystem;
    auto dir=fs::temp_directory_path() / ("prelude-session-" +
        std::to_string(std::chrono::steady_clock::now().time_since_epoch().count()));
    CHECK(fs::create_directory(dir));
    auto utf8=dir.u8string();
    auto path=reinterpret_cast<const char *>(utf8.c_str());
    auto *data=prelude_load_user(assets,path);
    CHECK(data);
    Client client(data,PRE_TOUCH);
    prelude_unload(data);
    CHECK(prelude_composition_action(path,PRE_ON_SWITCH,-1)==PRE_FIRST);
    CHECK(prelude_composition_action(path,PRE_ON_CLOSE,-1)==PRE_FIRST);
    CHECK(prelude_composition_action(path,3,PRE_RAW)==-1);
    CHECK(prelude_composition_action(path,PRE_ON_SWITCH,3)==-1);
    client.type("nihao");
    CHECK(std::string(client.key(PRE_SWITCH_OUT).commit)=="你好");
    CHECK(prelude_composition_action(path,PRE_ON_SWITCH,PRE_RAW)==PRE_RAW);
    CHECK(prelude_composition_action(path,PRE_ON_CLOSE,PRE_DISCARD)==PRE_DISCARD);
    client.type("nihao");
    CHECK(client.key(PRE_SET_PINYIN).composing);
    CHECK(std::string(client.key(PRE_TOGGLE).commit)=="nihao");
    client.key(PRE_TOGGLE);
    client.type("nihao");
    auto v=client.key(PRE_CLOSE);
    CHECK(!*v.commit && !v.composing && !v.count);
    client.pass(PRE_CLOSE);
    client.key(PRE_SET_T9);
    client.type("64426");
    CHECK(std::string(client.key(PRE_SWITCH_OUT).commit)=="64426");
    client.key(PRE_SET_ENGLISH_PREDICT);
    for (char c : std::string("Hel")) CHECK(std::string(client.key(c).commit)==std::string(1,c));
    CHECK(!*client.key(PRE_SET_PINYIN).commit);
    CHECK(prelude_undo_pick(path,-1)==1 && prelude_undo_pick(path,2)==-1);
    client.type("ni'hao"); client.select("你");
    CHECK(std::string(client.key(PRE_BACKSPACE).preedit)=="ni'hao");
    client.select("你");
    CHECK(prelude_undo_pick(path,0)==0);
    CHECK(std::string(client.key(PRE_BACKSPACE).preedit)=="你ha");
    CHECK(prelude_undo_pick(path,1)==1);
    CHECK(std::string(client.key(PRE_BACKSPACE).preedit)=="ni'ha");
    client.key(PRE_ESCAPE);
    client.type("nihao");
    CHECK(prelude_composition_action(path,PRE_ON_CLOSE,PRE_FIRST)==PRE_FIRST);
    CHECK(std::string(client.key(PRE_CLOSE).commit)=="你好");
    client.type("nihao");
    prelude_privacy(client.s,PRE_SECURE);
    client.pass(PRE_CLOSE);
    client.pass(PRE_SWITCH_OUT);
    CHECK(!*client.view().commit && !client.view().composing);
    fs::remove_all(dir);
}

int main(int argc, char **argv) {
    CHECK(argc==2);
    CHECK(!prelude_load(nullptr) && !prelude_load("") && !prelude_create(nullptr,0));
    CHECK(!prelude_test(nullptr,'a',0) && !prelude_key(nullptr,'a',0));
    CHECK(!prelude_choose(nullptr,1,0) && !prelude_view(nullptr,nullptr));
    prelude_unload(nullptr);
    prelude_destroy(nullptr);
    boundaries(argv[1]);
    auto *data=prelude_load_user(argv[1],""); // do not access a user's updates
    CHECK(data);
    CHECK(!prelude_prediction_generation(nullptr) && !prelude_reload_predictions(nullptr,argv[1]));
    CHECK(prelude_prediction_generation(data)==1);
    {
        Client first(data);
        first.type("nihao");
        auto v = first.view();
        CHECK(!prelude_reload_predictions(data,""));
        CHECK(prelude_prediction_generation(data)==1);
        CHECK(prelude_reload_predictions(data,argv[1])==2);
        CHECK(first.view().revision==v.revision && std::string(v.words[0])=="你好");
        CHECK(prelude_choose(first.s,v.revision,0));
        CHECK(std::string(first.view().commit)=="你好");
        CHECK(prelude_reload_predictions(data,nullptr)==3);
        first.expect("nihao","你好");
    }
    trialEditor(data);
    english(data);
#ifdef __linux__
    bursts(data);
#endif
    {
        Client desk(data);
        for (auto [keys,word] : {std::pair{"jiagou","架构"}, {"jia'gou","架构"},
                {"xitongjiagou","系统架构"}, {"shurufajiagou","输入法架构"},
                {"weixin","微信"}, {"shipin","视频"}, {"dazi","打字"}, {"danren","担任"},
                {"huancheng","换成"}, {"liantiao","链条"}})
            desk.expect(keys,word);
        // A single long dictionary entry may have no short word boundary.
        prelude_reset(desk.s);
        desk.type("gongbaojiding");
        desk.select("宫保");
        CHECK(!*desk.view().commit && std::string(desk.view().preedit)=="宫保jiding");
        CHECK(std::string(desk.key(' ').commit)=="宫保鸡丁");
        // A common homophone must be selectable even when the best whole
        // sentence starts differently. Undo restores the exact keystrokes.
        prelude_reset(desk.s);
        desk.type("shijianshang");
        desk.select("是");
        CHECK(!*desk.view().commit && std::string(desk.view().preedit)=="是jianshang");
        CHECK(std::string(desk.key(PRE_BACKSPACE).preedit)=="shijianshang");
        desk.select("事件");
        CHECK(!*desk.view().commit && std::string(desk.view().preedit)=="事件shang");
        CHECK(std::string(desk.key(' ').commit)=="事件上");
        prelude_reset(desk.s);
        desk.type("wjdn");
        auto list=desk.view();
        for (int i=0;i<list.count && std::strcmp(list.words[i],"我觉得");i++)
            CHECK(std::strcmp(list.words[i],"我觉"));
        desk.select("我觉得");
        CHECK(std::string(desk.view().preedit)=="我觉得n");
        CHECK(std::string(desk.key(PRE_BACKSPACE).preedit)=="wjdn");
        for (bool phone : {false,true}) {
            Client phrase(data,phone ? PRE_TOUCH | PRE_LIGHT : 0);
            if(phone) phrase.key(PRE_SET_T9);
            const char *raw=phone ? "546842692674264244743663" : "jintianwanshangchishenme";
            phrase.type(raw);
            phrase.select("今天晚上");
            CHECK(!*phrase.view().commit);
            CHECK(std::string(phrase.view().preedit)==(phone ? "今天晚上244743663" : "今天晚上chishenme"));
            CHECK(std::string(phrase.key(PRE_BACKSPACE).preedit)==raw);
            phrase.select("今天");
            CHECK(std::string(phrase.view().preedit)==(phone ? "今天92674264244743663" : "今天wanshangchishenme"));
            phrase.select("晚上");
            CHECK(!*phrase.view().commit);
            CHECK(std::string(phrase.key(' ').commit)=="今天晚上吃什么");
        }
    }
    if (std::filesystem::is_regular_file(std::filesystem::path(argv[1])/"dialogue-keys.bin")) {
        Client dialogue(data);
        dialogue.type("wzaidtshang");
        dialogue.select("我在地铁上");
        CHECK(std::string(dialogue.view().commit)=="我在地铁上");
        prelude_reset(dialogue.s);
        dialogue.type("hbl");
        dialogue.select("夯爆了");
        CHECK(std::string(dialogue.view().commit)=="夯爆了");
        // Space confirms only the phonetic input. Choosing a longer
        // completion explicitly can add the remainder.
        dialogue.expect("wozaiditie","我在地铁");
        prelude_reset(dialogue.s);
        dialogue.type("wozaiditie");
        dialogue.select("我在地铁上");
        CHECK(std::string(dialogue.view().commit)=="我在地铁上");
        prelude_reset(dialogue.s);
        prelude_context(dialogue.s,"今天晚上");
        dialogue.pass(';',PRE_CTRL);
        CHECK(!dialogue.view().count);
        dialogue.type("chishenme");
        dialogue.select("吃什么");
        CHECK(std::string(dialogue.view().commit)=="吃什么");
    }
    {
        Client preview(data);
        CHECK(!prelude_passive(preview.s));
        CHECK(prelude_set_shortcuts(data,"nh\t示例短语\n"));
        CHECK(!prelude_set_shortcuts(data,"BAD\tbad\n"));
        preview.expect("nh","示例短语");
        prelude_privacy(preview.s,PRE_PRIVATE);
        preview.expect("nh","你好");
        prelude_privacy(preview.s,PRE_NORMAL);
        CHECK(prelude_set_shortcuts(data,""));
        prelude_auto_next(preview.s,1);
        preview.expect("rengong","人工");
        CHECK(!prelude_passive(preview.s) && !preview.view().count);
        preview.pass('1'); preview.pass(' '); preview.pass(PRE_TAB);
        preview.pass(';',PRE_CTRL); preview.pass(PRE_PREDICT);
        preview.type("zhineng");
        preview.select("智能");
        CHECK(std::string(preview.view().commit)=="智能");
        prelude_auto_next(preview.s,0);
        CHECK(!prelude_passive(preview.s) && !preview.view().count);
    }
    Client a(data),b(data),touch(data,PRE_TOUCH|PRE_LIGHT);
    prelude_unload(data); // Clients must keep their own references.
    a.pass(' '); a.pass(PRE_BACKSPACE); a.pass(PRE_RETURN); a.pass(PRE_LEFT);
    a.pass('v',PRE_CTRL); a.pass('s',PRE_META); a.pass('Q',PRE_SHIFT); a.pass('x',PRE_ALT);
    a.pass('n',PRE_CAPS); a.pass('5');
    a.pass(PRE_SET_T9); a.pass(int(PRE_SET_MODE) + PRE_T9);
    for (auto [keys,word] : {std::pair{"f","发"}, {"fou","否"}, {"bu","不"}, {"en","嗯"},
            {"fd","反对"}, {"fs","方式"}, {"fl","分类"}, {"aq","安全"}})
        a.expect(keys,word);
    // Do not borrow the frequency of bu for f, even after a strong cue.
    for (auto left : {"我","我们","从来","你怎么","为什么","并","还真"}) {
        prelude_reset(a.s);
        prelude_context(a.s,left);
        a.type("f");
        CHECK(a.view().count && std::string(a.view().words[0])!="不");
        a.type("ou");
        CHECK(std::string(a.key(' ').commit)=="否");
    }
    // A word crossing the cursor can legitimately change the reading.
    for (auto [left,keys,word] : {std::tuple{"首","du","都"}, {"成","du","都"},
            {"目","di","的"}, {"音","yue","乐"}}) {
        prelude_reset(a.s);
        prelude_context(a.s,left);
        a.type(keys);
        CHECK(std::string(a.key(' ').commit)==word);
    }
    for (auto [keys,word] : {std::pair{"zh","之后"}, {"sh","生活"}, {"tam","天安门"},
            {"fou","不"}, {"fs","发生"}, {"xhs","小红书"}, {"jsq","计算器"}}) {
        prelude_reset(a.s);
        a.type(keys);
        a.select(word);
        CHECK(!a.view().composing && std::string(a.view().commit)==word);
    }
    prelude_reset(a.s);
    a.type("zfb");
    a.select("支付");
    CHECK(std::string(a.view().preedit)=="支付b");
    CHECK(std::string(a.key(PRE_BACKSPACE).preedit)=="zfb");
    a.select("支付");
    CHECK(std::string(a.key(' ').commit)=="支付宝");
    a.laterPage("js","接收");
    for (auto raw:{"nihao","nh","nih","niha","nhao","nihoa","nihap","nihso"}) a.expect(raw,"你好");
    a.expect("zhonguo","中国");
    a.expect("zaijain","再见");
    a.expect("shennme","什么");
#ifdef PRELUDE_TEST_INITIALS
    a.expect("hzxx","还在学校");
    a.expect("hlw","互联网");
    a.expect("mmingtian","明天");
    a.expect("njtwscsm","你今天晚上吃什么");
    a.expect("wmyqqcfb","我们一起去吃饭吧");
    a.expect("wmyqqkdym","我们一起去看电影吗");
#endif
    a.expect("womenqushangabn","我们去上班");
    a.expect("fangjianhenganjjing","房间很干净");
    a.expect("wanshan","完善");
    a.expect("meiti","媒体");
    a.expect("shiji","实际");
    a.expect("wsh","晚上好");
    prelude_reset(a.s);
    a.type("ni'ho'a");
    // A partial match for ni'h is valid, but correction must never
    // consume the letters on the other side of an explicit boundary.
    a.select("你好");
    CHECK(a.view().composing && !*a.view().commit && std::string(a.view().preedit)=="你好o'a");
    a.expect("beijing","北京");
    a.expect("xi'an","西安");
    a.expect("nv","女");
    a.expect("nvpengyou","女朋友");
    a.expect("lvyou","旅游");
    a.expect("lvse","绿色");
    a.expect("nuli","努力");
    a.expect("lu","路");
    for (auto raw:{"lve","lue"}) a.expect(raw,"略");
    for (auto raw:{"nve","nue"}) a.expect(raw,"虐");
    for (auto raw:{"gonglve","gonglue"}) a.expect(raw,"攻略");
    for (auto raw:{"nvedai","nuedai"}) a.expect(raw,"虐待");
    a.expect("nuer","女儿");
    a.laterPage("yi","旖");
    a.laterPage("yi","燚");
    a.expect("shenmo","什么");
    a.expect("nihaom","你好吗");
    a.expect("enhaode","嗯好的");
    a.expect("wxhn","我喜欢你");
    a.expect("nihaoshijie","你好世界");
    a.expect("zhongguo","中国");
    a.expect("rengongzhineng","人工智能");
    a.expect("jintiantianqizhenhao","今天天气真好");
    prelude_reset(a.s);
    a.type("shihao");
    auto v=a.view();
    CHECK(!prelude_choose(a.s,v.revision,-1) && !prelude_choose(a.s,v.revision,v.count));
    a.select("是");
    CHECK(a.view().composing && !*a.view().commit && std::string(a.view().preedit)=="是hao");
    CHECK(a.view().cursor==4 && !*b.view().preedit);
    a.key(PRE_HOME);
    CHECK(a.view().cursor==1);
    CHECK(std::string(a.key(PRE_BACKSPACE).preedit)=="shihao");
    a.select("是");
    a.select("好");
    CHECK(std::string(a.view().commit)=="是好");
    a.pass(' ');
    a.type("shuru");
    a.key(PRE_LEFT); a.key(PRE_DELETE);
    CHECK(std::string(a.view().preedit)=="shur");
    a.key('u'); a.key(PRE_HOME); a.key('a'); a.key(PRE_BACKSPACE); a.key(PRE_END);
    CHECK(std::string(a.key(PRE_RETURN).commit)=="shuru");
    a.type("xi''an"); CHECK(std::string(a.view().preedit)=="xi'an");
    CHECK(!a.key(PRE_ESCAPE).count && !*a.view().commit);
    a.type("shi");
    v=a.view();
    CHECK(v.total>PRE_PAGE_SIZE);
    CHECK(a.key(PRE_PAGE_DOWN).page==1);
    CHECK(!prelude_choose(a.s,v.revision,0));
    std::string second=a.view().words[0];
    a.key('-'); a.key('=');
    CHECK(second==a.key('1').commit);
    a.type("ni");
    auto alt=std::string(a.key(PRE_DOWN).words[1]);
    CHECK(a.view().highlighted==1 && alt==a.key(' ').commit);
    a.type("nihao"); CHECK(std::string(a.key(',').commit)=="你好，");
    a.type("wo"); CHECK(std::string(a.key('A',PRE_SHIFT).commit)=="我A");
    for (const auto &pair : {std::pair<char,const char*>{'?', "？"}, {'!', "！"}, {':', "："}, {';', "；"},
             {'(', "（"}, {')', "）"}, {'[', "【"}, {']', "】"}, {'{', "｛"}, {'}', "｝"},
             {'<', "《"}, {'>', "》"}, {'\\', "、"}, {'`', "·"}, {'~', "～"}}) {
        CHECK(std::string(a.key(pair.first).commit)==pair.second);
    }
    for (char key : std::string("@#%&*+-/=")) a.pass(key);
    a.key('.',PRE_CTRL);
    for (char key : std::string(".,!?()[]{}`~")) a.pass(key);
    a.key('.',PRE_CTRL);
    prelude_context(a.s,"3"); a.pass('.');
    prelude_context(a.s,"人工");
    a.pass(';',PRE_CTRL); a.pass(PRE_PREDICT);
    CHECK(!a.view().count);
    a.type("zhineng");
    a.select("智能"); CHECK(std::string(a.view().commit)=="智能");
    a.type("nihao");
    auto rev=a.view().revision;
    prelude_privacy(a.s,PRE_SECURE);
    CHECK(!a.view().count && !*a.view().preedit && !*a.view().commit);
    CHECK(!prelude_choose(a.s,rev,0));
    a.pass('x'); a.pass('.'); a.pass(PRE_TOGGLE); a.pass(PRE_RETURN);
    prelude_privacy(a.s,PRE_PRIVATE); prelude_context(a.s,"人工"); a.pass(PRE_PREDICT);
    a.expect("nihao","你好");
    prelude_privacy(a.s,PRE_NORMAL);
    a.type("nihao");
    CHECK(std::string(a.key(PRE_TOGGLE).commit)=="你好" && a.view().mode==PRE_ENGLISH);
    a.pass('a'); a.pass(' '); a.pass('.');
    a.key(PRE_TOGGLE);
    CHECK(a.key(PRE_F12,PRE_CTRL|PRE_SHIFT).mode==PRE_WUBI);
    a.type("wq"); CHECK(std::string(a.view().words[0])=="你");
    a.type("vb");
    CHECK(a.view().composing && a.view().count==2); // 你好 and 您好 share a code.
    a.key(' ');
    CHECK(!a.view().composing && std::string(a.view().commit)=="你好");
    a.type("lgyi"); CHECK(!a.view().composing && std::string(a.view().commit)=="国");
    a.laterPage("zzjp","ヾ");
    a.key(PRE_TOGGLE); CHECK(a.key(PRE_TOGGLE).mode==PRE_WUBI);
    a.key(PRE_SCHEME); CHECK(a.view().mode==PRE_PINYIN);
    b.type("nihao"); prelude_reset(b.s); b.pass(' ');
    touch.key(PRE_SET_T9);
    touch.expect("64426","你好");
    CHECK(touch.view().total>0);
    touch.pass(' ');
    // A touch suggestion does not own the first digit of the next word.
    touch.type("94664486");
    CHECK(std::string(touch.view().preedit)=="94664486");
    touch.select("中国");
    CHECK(std::string(touch.view().commit)=="中国");
    touch.expect("743663","什么");
    touch.expect("5468426","今天");
    touch.laterPage("94","旖");
    touch.laterPage("94","燚");
    if (std::filesystem::is_regular_file(std::filesystem::path(argv[1]) / "nine-initials.bin")) {
        touch.expect("6767445","你什么时候回来");
        prelude_reset(touch.s);
        touch.type("9697723");
        auto stale = touch.view().revision;
        touch.key('2');
        CHECK(!prelude_choose(touch.s,stale,0));
        touch.select("我们一起去吃饭吧");
        CHECK(!touch.view().composing && std::string(touch.view().commit)=="我们一起去吃饭吧");
        touch.expect("64426","你好");
        prelude_privacy(touch.s,PRE_SECURE);
        touch.pass('6');
        prelude_privacy(touch.s,PRE_NORMAL);
    }
    touch.key(PRE_SET_PINYIN);
    touch.expect("nihao","你好");
    touch.expect("woqulvyou","我去旅游");
    touch.type("bei");
    v=touch.view();
    for (int i=0;i<v.count;i++)
        if (std::string(v.words[i])=="北京") CHECK(std::string(v.hints[i])=="jing");
    touch.select("北京");
    CHECK(std::string(touch.view().commit)=="北京");
    std::puts("OK: ABI, editing, paging, mixed spelling, Wubi, T9, predictions, privacy and context isolation");
}
