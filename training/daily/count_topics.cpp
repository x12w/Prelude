// Sentence-level topic associations and the immediate left character.
// Streams use the same little-endian training IDs as count_links.cpp.
// Keep one count per (cue, target) per utterance. Never read a test split.
#include <algorithm>
#include <cstdint>
#include <fstream>
#include <iostream>
#include <stdexcept>
#include <string>
#include <vector>

namespace {
using Id = std::uint16_t;
constexpr int size = 16384;
std::vector<uint32_t> frequency(size), pairs(size*size), left(size*size);
uint32_t samples = 0;
Id row[64];
int n = 0;

void finish() {
    if (!n) return;
    for (int i=0; i<n; ++i) {
        ++frequency[row[i]];
        for (int j=0; j<i; ++j) {
            ++pairs[row[i]*size+row[j]];
            ++pairs[row[j]*size+row[i]];
        }
    }
    ++samples;
    n=0;
}

void count(const std::string& source) {
    std::ifstream input(source+".labels",std::ios::binary), words(source+".words",std::ios::binary);
    if (!input || !words) throw std::runtime_error("missing streams");
    Id x, y, previous=0;
    int used=-1;
    while (input.read(reinterpret_cast<char*>(&y),2)) {
        if (!words.read(reinterpret_cast<char*>(&x),2) || y>=size || x>=size)
            throw std::runtime_error("bad stream");
        if (!x) {
            if (y) throw std::runtime_error("bad boundary");
            finish();
            used=0;
        } else {
            if (used<0 || ++used>64) throw std::runtime_error("bad length");
            if (y>1) {
                if (previous>1) ++left[previous*size+y];
                if (std::find(row,row+n,y)==row+n) row[n++]=y;
            }
        }
        previous=x;
    }
    if (input.gcount() || words.peek()!=EOF) throw std::runtime_error("misaligned streams");
    finish();
}
} // namespace

int main(int argc, char** argv) {
    if (argc!=3) throw std::runtime_error("usage: count_topics work/zh counts.bin");
    const Id one=1;
    if (!*reinterpret_cast<const char*>(&one)) throw std::runtime_error("requires little endian");
    for (std::string group: {"train","general.train","daily.train","travel.train"})
        count(std::string(argv[1])+"/"+group);
    std::ofstream out(argv[2],std::ios::binary);
    out.write(reinterpret_cast<char*>(&samples),sizeof(samples));
    out.write(reinterpret_cast<char*>(frequency.data()),frequency.size()*4);
    for (int i=2;i<size;i++) for (int j=2;j<size;j++) {
        uint32_t shared=pairs[i*size+j], suffix=left[i*size+j];
        if (shared<10 && suffix<10) continue;
        uint32_t item[]={uint32_t(i),uint32_t(j),shared,suffix};
        out.write(reinterpret_cast<char*>(item),sizeof(item));
    }
    out.close();
    if (!out) throw std::runtime_error("failed to write counts");
    std::cout << "utterances " << samples << std::endl;
}
