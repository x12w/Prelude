// Run only with a staging prefix. fcitx-utils isolates config and addon lookup.
#include <fcitx-utils/testing.h>
#include <fcitx/addonmanager.h>
#include <fcitx/inputcontext.h>
#include <fcitx/inputmethodmanager.h>
#include <fcitx/inputmethodgroup.h>
#include <fcitx/inputpanel.h>
#include <fcitx/instance.h>
#include <fcitx/surroundingtext.h>
#include "../linux/desktop/pinyin_preedit.h"
#include <cstdio>
#include <cstdlib>
#include <filesystem>
#include <fstream>
using namespace fcitx;
#define CHECK(x) do { if (!(x)) { std::fprintf(stderr,"FAILED %d: %s\n",__LINE__,#x); std::exit(1); } } while (0)

struct Client final : InputContext {
    explicit Client(Instance &instance) : InputContext(instance.inputContextManager(), "prelude-test") { created(); }
    ~Client() override { destroy(); }
    const char *frontend() const override { return "prelude-test"; }
    void commitStringImpl(const std::string &text) override { commit += text; }
    void forwardKeyImpl(const ForwardKeyEvent &) override {}
    void deleteSurroundingTextImpl(int offset,unsigned size) override {
        CHECK(offset==-int(size) && size<=commit.size());
        commit.resize(commit.size()-size); // English test run is ASCII.
        erased+=size;
    }
    unsigned inlineUpdates = 0;
    void updatePreeditImpl() override { ++inlineUpdates; }
    std::string commit;
    unsigned erased=0;
    bool send(KeySym sym, KeyStates mods = KeyStates(), bool up = false) {
        KeyEvent ev(this,Key(sym, mods),up);
        return keyEvent(ev);
    }
    void type(const char *s) {
        for (; *s; s++) CHECK(send(static_cast<KeySym>(*s)));
    }
};

static void pinyinFocus(InputPanel &panel) {
    Text mixed("你h", TextFormatFlag::Underline);
    mixed.append("ao", TextFormatFlag::HighLight);
    mixed.setCursor(4);
    panel.setClientPreedit(mixed);
    prelude::protectPinyin(panel, "keyboard-us");
    CHECK(panel.clientPreedit().toStringForCommit()=="你hao");
    prelude::protectPinyin(panel, "pinyin");
    const auto &text=panel.clientPreedit();
    CHECK(text.toString()=="你hao" && text.toStringForCommit()=="你");
    CHECK(text.cursor()==4 && text.size()==3);
    CHECK(text.formatAt(1).test(TextFormatFlag::Underline));
    CHECK(text.formatAt(2).test(TextFormatFlag::HighLight));
    for (auto raw : {"ni", "ni hao", "xi'an", "j;"}) {
        panel.setClientPreedit(Text(raw));
        prelude::protectPinyin(panel, "shuangpin");
        CHECK(panel.clientPreedit().toString()==raw && panel.clientPreedit().toStringForCommit().empty());
    }
    panel.setClientPreedit(Text("你好"));
    prelude::protectPinyin(panel, "pinyin");
    CHECK(panel.clientPreedit().toStringForCommit()=="你好");
    Text spelling("ni hao", TextFormatFlag::HighLight);
    spelling.setCursor(0);
    panel.setClientPreedit(spelling);
    prelude::protectPinyin(panel, "shuangpin", true);
    CHECK(panel.clientPreedit().empty() && panel.preedit().toString()=="ni hao" && panel.preedit().cursor()==6);
    panel.setClientPreedit(Text("你好"));
    prelude::protectPinyin(panel, "pinyin", true);
    CHECK(panel.clientPreedit().empty() && panel.preedit().toString()=="ni hao");
    panel.reset();
}

int main(int argc, char **argv) {
    CHECK(argc==4);
    setupTestingEnvironment(argv[1], {argv[2]}, {argv[3]});
    char user[] = "/tmp/prelude-fcitx-XXXXXX";
    CHECK(mkdtemp(user) && setenv("XDG_DATA_HOME", user, 1)==0);
    const auto profile = std::filesystem::path(user) / "prelude";
    std::filesystem::create_directory(profile);
    char arg0[]="prelude-test", arg1[]="--disable=all", arg2[]="--enable=keyboard,prelude";
    char *args[]={arg0,arg1,arg2,nullptr};
    Instance instance(3,args);
    instance.addonManager().registerDefaultLoader(nullptr);
    instance.initialize();
    auto &manager=instance.inputMethodManager();
    CHECK(manager.entry("prelude"));
    auto group=manager.currentGroup();
    group.inputMethodList().emplace_back("prelude");
    group.setDefaultInputMethod("prelude");
    manager.setGroup(std::move(group));
    Client client(instance);
    pinyinFocus(client.inputPanel());
    client.focusIn();
    instance.setCurrentInputMethod(&client,"prelude",true);
    CHECK(instance.inputMethod(&client)=="prelude");
    client.setCapabilityFlags(CapabilityFlag::Preedit);
    client.type("nihao");
    auto &panel=client.inputPanel();
    CHECK(panel.clientPreedit().toString()=="nihao");
    CHECK(panel.clientPreedit().toStringForCommit().empty());
    auto list=panel.candidateList();
    CHECK(list && list->candidate(0).text().toString()=="你好");
    list->candidate(0).select(&client);
    CHECK(client.commit=="你好" && !panel.candidateList());
    client.type("shi");
    list->candidate(0).select(&client);
    CHECK(client.commit=="你好");
    auto page=panel.candidateList();
    CHECK(page && page->toPageable() && page->toPageable()->hasNext());
    page->toPageable()->next();
    auto next=panel.candidateList();
    CHECK(next && next->toPageable()->currentPage()==1);
    auto word=next->candidate(0).text().toString();
    CHECK(client.send(FcitxKey_1) && client.commit=="你好"+word);
    client.type("shihao");
    list=panel.candidateList();
    bool selected=false;
    for (int i=0;i<list->size();i++) {
        if (list->candidate(i).text().toString()=="是") {
            list->candidate(i).select(&client); selected=true; break;
        }
    }
    CHECK(selected && panel.clientPreedit().toString()=="是hao" && panel.clientPreedit().cursor()==6);
    CHECK(client.send(FcitxKey_space) && client.commit=="你好"+word+"是好");
    client.type("beij");
    client.reset();
    CHECK(panel.clientPreedit().empty());
    {
        const auto before = client.commit;
        const auto shown = client.inlineUpdates;
        const auto prefs = profile / "desktop-v1.json";
        std::ofstream(prefs) << R"({"version":1,"modes":["pinyin","en","wubi"],"default":"pinyin","panelPreedit":1})";
        client.type("nihao");
        CHECK(panel.clientPreedit().empty() && panel.preedit().toString()=="nihao");
        CHECK(client.send(FcitxKey_Left) && panel.preedit().cursor()==4);
        CHECK(client.commit==before && client.send(FcitxKey_Return) && client.commit==before+"nihao");
        CHECK(!client.send(FcitxKey_Return) && panel.preedit().empty());
        client.commit=before;
        client.type("shihao");
        const auto choices=panel.candidateList();
        for (int i=0;i<choices->size();++i) {
            if (choices->candidate(i).text().toString()=="是") { choices->candidate(i).select(&client); break; }
        }
        CHECK(panel.clientPreedit().empty() && panel.preedit().toString()=="是hao");
        CHECK(client.send(FcitxKey_BackSpace) && panel.preedit().toString()=="shihao");
        CHECK(client.send(FcitxKey_Escape) && panel.preedit().empty());
        client.type("nihao");
        CHECK(client.send(FcitxKey_space) && client.commit==before+"你好");
        CHECK(client.inlineUpdates==shown);
        client.commit=before;
        client.type("beij");
        client.focusOut();
        client.focusIn();
        CHECK(client.commit==before && panel.preedit().empty() && !panel.candidateList());
        std::filesystem::remove(prefs);
    }
    CHECK(!client.send(FcitxKey_c,KeyState::Ctrl));
    client.type("nihao");
    list = panel.candidateList();
    CHECK(list);
    const auto saved = client.commit;
    client.setCapabilityFlags(CapabilityFlag::Password);
    CHECK(!panel.candidateList());
    list->candidate(0).select(&client);
    CHECK(client.commit == saved && !client.send(FcitxKey_n));
    client.setCapabilityFlags(CapabilityFlags(CapabilityFlag::Sensitive) | CapabilityFlag::SurroundingText);
    client.surroundingText().setText("我想喝",3,3);
    CHECK(!client.send(FcitxKey_semicolon,KeyState::Ctrl));
    client.type("nh");
    CHECK(client.send(FcitxKey_space) && client.commit == saved + "你好");
    client.setCapabilityFlags(CapabilityFlag::SurroundingText);
    client.surroundingText().setText("我想喝",3,3);
    CHECK(!client.send(FcitxKey_semicolon,KeyState::Ctrl));
    CHECK(!panel.candidateList());
    client.type("kafei");
    CHECK(panel.candidateList() && panel.candidateList()->candidate(0).text().toString()=="咖啡");
    client.send(FcitxKey_Escape);
    // Some GTK editors filter an unhandled native key twice.
    client.send(FcitxKey_Shift_L);
    client.send(FcitxKey_Shift_L);
    client.send(FcitxKey_Shift_L,KeyState::Shift,true);
    client.send(FcitxKey_Shift_L,KeyState::Shift,true);
    CHECK(!client.send(FcitxKey_x));
    client.send(FcitxKey_Shift_L);
    client.send(FcitxKey_Shift_L,KeyState::Shift,true);
    client.send(FcitxKey_Shift_L);
    CHECK(!client.send(FcitxKey_X,KeyState::Shift));
    client.send(FcitxKey_Shift_L,KeyState::Shift,true);
    client.type("zhong");
    CHECK(panel.candidateList());
    client.focusOut(); client.focusIn();
    CHECK(!panel.candidateList());

    // Run a click through the actual candidate callback. The client must
    // see the typo first. A correction needs the same field and caret.
    CHECK(client.send(FcitxKey_E,KeyStates(KeyState::Ctrl) | KeyState::Shift));
    client.commit.clear();
    client.surroundingText().setText("say ",4,4);
    client.type("teh");
    CHECK(client.commit=="teh" && panel.clientPreedit().empty());
    list=panel.candidateList();
    CHECK(list && list->candidate(0).text().toString()=="the");
    client.surroundingText().setText("say teh",7,7);
    list->candidate(0).select(&client);
    CHECK(client.erased==3 && client.commit=="the ");
    client.commit.clear();
    client.surroundingText().setText("say ",4,4);
    client.type("teh");
    list->candidate(0).select(&client); // callback from the previous list
    CHECK(client.erased==3 && client.commit=="teh");
    list=panel.candidateList();
    CHECK(list);
    client.surroundingText().setText("new teh",7,7);
    list->candidate(0).select(&client);
    CHECK(client.erased==3 && client.commit=="teh" && !panel.candidateList());
    client.focusOut();
    std::filesystem::remove_all(user);
    std::puts("OK: Fcitx 5 loaded the addon and delivered key, click, page, focus and privacy events");
}
