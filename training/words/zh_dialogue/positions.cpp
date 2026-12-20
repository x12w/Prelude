// One vote per normalized training line and role. The input inventory is closed.
// train.lines contains only BMP Han characters, segmentation spaces and Chinese commas.
#include <algorithm>
#include <array>
#include <cstdint>
#include <fstream>
#include <iostream>
#include <stdexcept>
#include <string>
#include <unordered_map>
#include <vector>

using namespace std;

struct Counter {
    unsigned int count = 0, last = 0;
    void vote(unsigned int line) {
        if (last != line) {
            count++;
            last = line;
        }
    }
};

struct Node {
    unordered_map<uint32_t, int> next;
    array<Counter, 5> totals{};  // substring, word boundary, opening, ending, whole clause
};

static uint32_t han(const string& s, size_t& at) {
    if (at+3 > s.size()) throw runtime_error("short character");
    auto a = (unsigned char)s[at++], b = (unsigned char)s[at++], c = (unsigned char)s[at++];
    unsigned int value = ((a&15u)<<12) | ((b&63u)<<6) | (c&63u);
    if ((a & 240) != 224 || (b & 192) != 128 || (c & 192) != 128 ||
        !(value == 0xff0c || (value>=0x4e00 && value<=0x9fff))) {
        throw runtime_error("unexpected character in normalized data");
    }
    return value;
}

int main(int argc, char** argv) {
    if (argc != 2) return 2;
    vector<Node> trie(1);
    vector<int> rows;
    string s;
    while (getline(cin,s)) {
        if (s.empty()) throw runtime_error("empty input key");
        int node=0;
        for (size_t i=0; i<s.size();) {
            uint32_t ch=han(s,i);
            int child = trie[node].next.emplace(ch,static_cast<int>(trie.size())).first->second;
            if (child==static_cast<int>(trie.size())) trie.emplace_back();
            node=child;
        }
        rows.push_back(node);
    }
    ifstream stream(argv[1]);
    if (!stream || rows.empty()) return 2;
    vector<uint32_t> text;
    vector<unsigned char> cuts;
    unsigned int line=0, clauses=0, chars=0;
    while (getline(stream,s)) {
        ++line;
        text.clear();
        cuts.assign(1,1);
        for(size_t i=0; i<s.size();) {
            if (s[i]==' ') {
                ++i;
                cuts.back()=1;
            } else {
                uint32_t c=han(s,i);
                if (c!=0xff0c) ++chars;
                if (c==0xff0c) cuts.back()=1;
                text.push_back(c);
                cuts.push_back(c==0xff0c);
            }
        }
        cuts.back()=1;
        for (size_t i=0; i<text.size(); ++i) {
            if (text[i]==0xff0c) continue;
            const bool opening=(i==0 || text[i-1]==0xff0c);
            if (opening) ++clauses;
            int node=0;
            for (size_t j=i; j<text.size() && text[j]!=0xff0c; ++j) {
                auto found=trie[node].next.find(text[j]);
                if (found==trie[node].next.end()) break;
                node=found->second;
                bool end=j+1==text.size() || text[j+1]==0xff0c;
                auto& counts=trie[node].totals;
                counts[0].vote(line);
                if (cuts[i] && cuts[j+1]) counts[1].vote(line);
                if (opening) counts[2].vote(line);
                if (end) counts[3].vote(line);
                if (opening && end) counts[4].vote(line);
            }
        }
    }
    if (!stream.eof()) return 3;
    cout<<line<<"\t"<<clauses<<"\t"<<chars<<"\n";
    for (int row:rows) {
        int i=0;
        for (const auto& c:trie[row].totals) {
            if (i++) cout<<'\t';
            cout<<c.count;
        }
        cout<<'\n';
    }
}
