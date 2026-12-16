// Recover high-confidence word endings missing from the neural vocabulary.
// Two passes. Count completions from training word boundaries, then count
// *every* matching prefix (even if the next word is unrelated) for smoothing.
// A sentence separator is ID 0. No event ever reaches into another sentence.
#include <algorithm>
#include <cstdint>
#include <fstream>
#include <iostream>
#include <stdexcept>
#include <string>
#include <unordered_map>
#include <vector>

namespace {
using Id = std::uint16_t;
using Key = std::uint64_t;
constexpr Key mask = (Key{1}<<46)-1;
constexpr Id size = 16384;
std::unordered_map<std::string, Id> dictionary;
std::vector<Key> events;
std::unordered_map<Key, unsigned> totals;

std::vector<Id> read(const std::string& path) {
    std::ifstream f(path, std::ios::binary|std::ios::ate);
    const auto n = f.tellg();
    if (!f || n<=0 || n%2) throw std::runtime_error("invalid ID stream");
    f.seekg(0);
    std::vector<Id> x(n/2);
    if (!f.read(reinterpret_cast<char*>(x.data()),n) || x.front()!=0
            || *std::max_element(x.begin(),x.end())>=size)
        throw std::runtime_error("truncated or malformed stream");
    return x;
}

void load(const std::string& path) {
    std::ifstream input(path);
    unsigned ix,n;
    while (input>>ix>>n) {
        if (ix!=dictionary.size()+1 || ix>=32768 || n<3 || n>6)
            throw std::runtime_error("invalid term");
        std::string key;
        for (unsigned j=0;j<n;j++) {
            unsigned letter;
            if (!(input>>letter) || letter<2 || letter>=size) throw std::runtime_error("invalid character");
            key+=char(letter);
            key+=char(letter>>8);
        }
        if (!dictionary.emplace(key,ix).second) throw std::runtime_error("duplicate");
    }
    if (!input.eof() || dictionary.empty()) throw std::runtime_error("invalid dictionary");
}

void find(const std::vector<Id>& x, const std::vector<Id>& labels) {
    if (x.size()!=labels.size()) throw std::runtime_error("misaligned");
    for (size_t i=1;i<x.size();++i) {
        // Reserve this table for OOV labels. Covered words use PLS1.
        if (labels[i]!=1 || x[i]<2) continue;
        size_t j=i+1;
        while (j<x.size() && !labels[j] && x[j]>1) ++j;
        const size_t width=j-i;
        if (width<3 || width>6) continue;
        auto term=dictionary.find(std::string(reinterpret_cast<const char*>(&x[i]),width*2));
        if (term==dictionary.end()) continue;
        for (size_t cut=1;cut+1<width;++cut) {
            Key h=0;
            for (size_t k=1;k<=5 && k<=i+cut;++k) {
                if (x[i+cut-k]<2) break;
                h=(h*16387+x[i+cut-k])&mask;
                if (k<cut) continue;
                Key group=(Key(k)<<46)|h;
                events.push_back((group<<15)|term->second);
            }
        }
    }
}

void tally(bool output) {
    for (size_t i=0;i<events.size();) {
        size_t j=i+1;
        while (j<events.size() && events[j]==events[i]) ++j;
        const Key group=events[i]>>15;
        if (j-i>=4) {
            if (!output) totals[group]=0;
            else std::cout<<group<<'\t'<<(events[i]&32767)<<'\t'<<(j-i)<<'\t'<<totals.at(group)<<'\n';
        }
        i=j;
    }
}
} // namespace

int main(int argc, char** argv) {
    if (argc!=3) throw std::runtime_error("usage: count_endings WORK/zh terms.num");
    const Id one=1;
    if (!*reinterpret_cast<const char*>(&one)) throw std::runtime_error("requires little endian");
    load(argv[2]);
    std::vector<Id> all(1,0);
    for (std::string name:{"train","daily.train","travel.train","general.train"}) {
        const auto path=std::string(argv[1])+"/"+name;
        auto x=read(path+".words");
        find(x,read(path+".labels"));
        all.insert(all.end(),x.begin(),x.end());
    }
    std::sort(events.begin(),events.end());
    tally(false);
    for (size_t i=1;i<all.size();++i) {
        if (all[i]<2) continue;
        Key h=0;
        for (size_t k=1;k<=5 && k<=i;++k) {
            if (all[i-k]<2) break;
            h=(h*16387+all[i-k])&mask;
            auto pos=totals.find((Key(k)<<46)|h);
            if (pos!=totals.end()) pos->second++;
        }
    }
    tally(true);
    std::cerr<<events.size()<<" events, "<<totals.size()<<" contexts\n";
}
