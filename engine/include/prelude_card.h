// Candidate geometry in logical pixels. Both the IME and its trial editor
// consume the same frames. All strings and measurements belong to the host.
#pragma once
#include "prelude.h"
#include "prelude_art.h"

typedef struct PreRect { double x, y, w, h; } PreRect;
typedef struct PreTile {
    PreRect box;
    double labelX, wordX, wordWidth;
} PreTile;
typedef struct PreCard {
    double w, h, bar, diameter;
    int pages, count, active, vertical;
    PreRect title, previous, next;
    PreTile tiles[PRE_PAGE_SIZE];
} PreCard;

enum { PRE_MISS=-1, PRE_PREV_HIT=-2, PRE_NEXT_HIT=-3 };

// A single local selection for all paged appearance samples. This state
// never enters composition, the user model, or the clipboard.
enum { PRE_SAMPLE_WORDS = 18 };
static inline const char *pre_sample_word(int index) {
    static const char *const words[PRE_SAMPLE_WORDS] = {
        "晚霞", "晚夏", "晚", "玩", "万", "湾", "完", "碗", "弯",
        "挽", "丸", "腕", "宛", "顽", "婉", "豌", "皖", "蜿"
    };
    return (unsigned)index < PRE_SAMPLE_WORDS ? words[index] : "";
}
static inline int pre_sample_move(int index, int pageSize, int hit) {
    if (pageSize < 1 || pageSize > PRE_PAGE_SIZE || (unsigned)index >= PRE_SAMPLE_WORDS) return 0;
    const int first = index - index % pageSize;
    int next = hit == PRE_NEXT_HIT ? first + pageSize :
               hit == PRE_PREV_HIT ? first - pageSize :
               (unsigned)hit < (unsigned)pageSize ? first + hit : index;
    return (unsigned)next < PRE_SAMPLE_WORDS ? next : index;
}

static inline const char *pre_name(int mode) {
    static const char *const names[]={"全拼","英文直通","五笔","Prelude","English","日本語","한국어",
        "Español","Français","Deutsch","Português","Русский"};
    return mode>=PRE_PINYIN&&mode<=PRE_RUSSIAN?names[mode]:"Prelude";
}
static inline const char *pre_code(int mode){
    static const char *const codes[]={"pinyin","","wubi","","en","ja","ko","es","fr","de","pt","ru"};
    return mode>=PRE_PINYIN&&mode<=PRE_RUSSIAN?codes[mode]:"";
}
static inline int pre_contains(PreRect r, double x, double y) {
    return x>=r.x && y>=r.y && x<r.x+r.w && y<r.y+r.h;
}
static inline int pre_hit(const PreCard *p, double x, double y) {
    if(p->pages && pre_contains(p->previous,x,y))return PRE_PREV_HIT;
    if(p->pages && pre_contains(p->next,x,y))return PRE_NEXT_HIT;
    for(int i=0;i<p->count;i++)if(pre_contains(p->tiles[i].box,x,y))return i;
    return PRE_MISS;
}

static inline PreCard pre_layout(PreludeAppearance a, int count, int active, int pages, int numbers,
        double font, double titleWidth, const double *widths, double maxWidth, double maxHeight){
#ifdef __cplusplus
    PreCard p{};
#else
    PreCard p={0};
#endif
    p.count=count;
    p.active=active;
    p.pages=pages;
    p.vertical=a.vertical;
    const double inset=8, gap=a.look==PRE_GRID?2:4;
    const double limit=fmax(114,floor(maxWidth)), usable=limit-inset*2;
    const double desired=ceil(font*1.55)+10;
    p.bar=ceil(fmax(36,font*1.3+12));
    // Measure the actual number of rows before distributing the available
    // height. A one-line list must not get nine compressed lines' worth of
    // space. On a short screen use a grid rather than cutting glyphs in half.
    const double shortest=ceil(font*1.35)+4;
    const double room=fmax(shortest,floor(maxHeight)-inset-p.bar);
    const int capacity=(int)fmax(1,floor((room+gap)/(shortest+gap)));
    p.diameter=numbers?fmin(shortest-5,ceil(font*1.04)+5):0;
    const double offset=numbers ? (pre_badge(a.look)?p.diameter+15:ceil(font*.68)+16) : 11;
    p.w=fmin(limit,fmax(count?238:156,ceil(titleWidth)+28+(pages?p.bar*2:0)));
    double x=inset;
    int lines=count?1:0;
    for(int i=0;i<count;i++){
        const double length=ceil(widths[i]);
        const double width=fmin(usable,fmax(46,length+offset+12));
        if(i && (a.vertical || x+width>limit-inset)){ x=inset; ++lines; }
        PreTile tile={{x,(double)(lines-1),width,0},0,0,length};
        p.tiles[i]=tile;
        p.w=fmax(p.w,x+width+inset);
        x+=width+gap;
    }
    const int grid=lines>capacity;
    if(grid) {
        int cols=(count+capacity-1)/capacity;
        lines=(count+cols-1)/cols;
        double cell=floor((usable-gap*(cols-1))/cols);
        // Preserve the reading order of the selected orientation.
        for(int i=0;i<count;i++){
            PreRect *r=&p.tiles[i].box;
            r->x=inset+(a.vertical?i/lines:i%cols)*(cell+gap);
            r->y=a.vertical?i%lines:i/cols;
            r->w=cell;
        }
        p.w=2*inset+cols*cell+(cols-1)*gap;
    }
    const double row=lines?fmin(desired,floor((room-gap*(lines-1))/lines)):0;
    for(int i=0;i<count;i++) {
        PreTile *t=&p.tiles[i];
        t->box.y=p.bar+t->box.y*(row+gap);
        t->box.h=row;
        if(a.vertical&&!grid)t->box.w=p.w-inset*2;
        t->labelX=t->box.x+offset*.48;
        t->wordX=t->box.x+offset;
    }
    p.h=p.bar+(lines?lines*row+(lines-1)*gap+inset:0);
    PreRect title={14,0,fmax(0,p.w-28-(pages?p.bar*2:0)),p.bar};
    p.title=title;
    if(pages) {
        PreRect prev={p.w-inset-p.bar*2,0,p.bar,p.bar};
        PreRect next={p.w-inset-p.bar,0,p.bar,p.bar};
        p.previous=prev;
        p.next=next;
    }
    return p;
}
static inline PreTextInk pre_paint_tile(const PreArt *a,const PreCard *p,int i,int hover,int down) {
    const PreTile t=p->tiles[i];
    const PreRect r=t.box;
    return pre_cell(a,i,i==p->active,i==hover,i==down,r.x,r.y,r.w,r.h,t.labelX,
                    p->diameter,t.wordX,t.wordWidth,p->vertical);
}
