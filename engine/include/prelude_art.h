// Shared candidate decoration and contrast rules for Cairo, GDI+ and Cocoa.
// The host measures and draws all actual text, hit areas and focus feedback.
#pragma once
#include "prelude_colors.h"
#include "prelude_style.h"
#include <math.h>

enum PreMaterial {
    PRE_FROSTED, PRE_GLASS, PRE_CAPS_STYLE, PRE_CONTRAST, PRE_PORCELAIN,
    PRE_LETTER, PRE_BARE, PRE_GRID, PRE_BONBON, PRE_TYPEWRITER, PRE_PIXEL, PRE_NEON,
    // 12 and up are the presets in prelude_presets.h.
    PRE_EXTERNAL = 999 // synthesized palette, never an index into pre_looks
};
// Pixel terminal uses one repeating 1 x 1 dot, including on high-DPI
// displays. Pass the whole field to the renderer instead of constructing
// a separate graphics path for every pixel of the decoration.
enum { PRE_DOT_PITCH = 5 };
typedef struct PreMark {
    double x,y,w,h,r,stroke;
    unsigned color, middle, end;
    int dots;
} PreMark;
typedef void (*PreBrush)(void *, PreMark);
static inline unsigned pre_mix(unsigned a, unsigned b, int percent) {
    unsigned result=0;
    for (int shift=0;shift<=16;shift+=8)
        result |= ((((a>>shift)&255)*(100-percent)+((b>>shift)&255)*percent+50)/100)<<shift;
    return result;
}
#include "prelude_presets.h"
typedef struct PreArt {
    void *surface;
    PreBrush draw;
    PrePathBrush path; // set by the host, only the presets use it
    int style, dark, quiet;
    unsigned accent, text;
    PreColors c;
    double radius,focus,border;
} PreArt;
static inline PreArt pre_art(void *surface, PreBrush draw, int style, int accent, int dark, int quiet) {
    if (pre_is_preset(style)) {
        const PreLook *look=&pre_looks[style];
        const PreColors c=dark?look->dark:look->light;
        const PreArt a={surface,draw,NULL,style,dark,quiet,pre_preset(style)->mode[dark!=0].accent,c.ink,c,
                        (double)look->radius,(double)look->focus,0};
        return a;
    }
    if (style<0 || style>=PRE_PRESET) style=0;
    const PreLook *s=&pre_looks[style];
    if (accent<0 || accent>=16) accent=s->accent;
    const unsigned ink=dark?pre_swatches[accent].dark:pre_swatches[accent].light;
    const unsigned text=(!dark && accent==11 && (style==PRE_LETTER || style==PRE_PIXEL)) ? 0x982911:
        (!dark && style==PRE_LETTER ? pre_mix(ink,s->light.ink,17):ink);
    PreArt a={surface,draw,NULL,style,dark,quiet,ink,text,dark?s->dark:s->light,(double)s->radius,(double)s->focus,1};
    return a;
}
// Preserve the user's base appearance outside the overlay. Every painter
// consumes the same colour roles, with no format parsing in the render loop.
static inline PreArt pre_with_style(PreArt a, const PreKeyStyle *style) {
    if (!style || !style->enabled) return a;
    const uint32_t *p = a.dark ? style->dark : style->light;
    a.style = PRE_EXTERNAL;
    a.c.base = a.c.deck = p[0];
    a.c.key = p[1];
    a.c.modifier = a.c.side = p[2];
    a.c.ink = a.c.deckInk = a.c.command = a.c.muted = p[3];
    a.c.edge = pre_mix(p[0], p[3], 32);
    a.accent = p[4];
    a.text = p[3];
    a.c.onAccent = p[5];
    a.radius = a.focus = style->radius;
    a.border = style->border;
    return a;
}
static inline void pre_shape(const PreArt *a,double x,double y,double w,double h,double r,unsigned color,double stroke){
    if (w<=0 || h<=0) return;
    PreMark m={x,y,w,h,fmin(fmin(w,h)*.5,fmax(r,0)),stroke,color,color,color,0};
    a->draw(a->surface,m);
}
static inline void pre_card_edge(const PreArt *a, double w, double h) {
    const double b = a->border;
    if (b > 0) pre_shape(a, b/2, b/2, w-b, h-b, a->radius, a->c.edge, b);
}
static inline void pre_band(const PreArt *a,double x,double y,double w,double h,double r,unsigned left,unsigned mid,unsigned right){
    PreMark m={x,y,w,h,r,0,left,mid,right,0};
    a->draw(a->surface,m);
}
static inline void pre_flower(const PreArt *a,double x,double y,double size,unsigned color){
    static const double axis[][2]={{0,-1},{.951,-.309},{.588,.809},{-.588,.809},{-.951,-.309}};
    for(int i=0;i<5;i++){
        const double u=x+axis[i][0]*size*.26, v=y+axis[i][1]*size*.26;
        pre_shape(a,u-size*.19,v-size*.19,size*.38,size*.38,size,color,0);
    }
    pre_shape(a,x-size*.11,y-size*.11,size*.22,size*.22,size,a->c.base,0);
    pre_shape(a,x-size*.06,y-size*.06,size*.12,size*.12,size,color,0);
}

static inline PreMark pre_dot_field(const PreArt *a,double w,double h){
    const unsigned faint=pre_mix(a->c.base,a->c.ink,12);
    const int enabled=a->style==PRE_PIXEL && !a->quiet && w>14 && h>11;
    const PreMark dots={8,6,w-14,h-11,0,0,faint,faint,faint,enabled};
    return dots;
}

// The caller clips this decoration to the rounded panel.
static inline void pre_backdrop(const PreArt *a,double w,double h,double bar){
    const PreColors c=a->c;
    const int s=a->style;
    if (pre_is_preset(s)) {
        pre_preset_card(a->surface,a->path,&c,s,a->dark,a->quiet,w,h);
        return;
    }
    const unsigned fine=pre_mix(c.base,c.ink,16);
    if (s==PRE_NEON && !a->quiet){
        pre_band(a,1,1,w-2,h-2,a->radius-1,pre_mix(c.base,c.band0,50),c.base,pre_mix(c.base,c.band2,42));
        pre_band(a,7,bar-4,w-14,2,1,c.band0,a->accent,c.band2);
    } else if(s==PRE_PORCELAIN){
        pre_shape(a,3.5,3.5,w-7,h-7,a->radius-3,pre_mix(c.base,a->accent,44),1);
        if(!a->quiet){
            const unsigned cobalt=pre_mix(c.base,a->accent,h<130?12:23);
            pre_flower(a,w-30,h-24,36,cobalt);
            pre_flower(a,w-57,h-13,21,cobalt);
            pre_flower(a,w-14,h-45,17,cobalt);
            pre_shape(a,w-80,h-56,110,110,55,cobalt,1.1);
            pre_shape(a,w-70,h-29,16,6,5,cobalt,0);
            pre_shape(a,w-47,h-48,7,17,6,cobalt,0);
        }
        pre_shape(a,10,bar-2,w-20,1,0,c.edge,0);
    }else if(s==PRE_PIXEL){
        const PreMark dots=pre_dot_field(a,w,h);
        if(dots.dots)a->draw(a->surface,dots);
    }else if(s==PRE_TYPEWRITER){
        pre_shape(a,3,3,w-6,h-6,a->radius-3,c.metal,1.5);
        pre_shape(a,10,bar-2,w-20,1,0,c.edge,0);
    }else if(s==PRE_LETTER || s==PRE_GRID){
        pre_shape(a,7,bar-2,w-14,1,0,s==PRE_GRID?c.edge:c.side,0);
        if(s==PRE_LETTER&&!a->quiet){
            for(int i=0;i<60;i++)pre_shape(a,6+fmod(i*47.,w-12),5+fmod(i*61.,h-10),1,1,0,fine,0);
        }
    }
}
static inline int pre_badge(int style) {
    return style==PRE_LETTER || style==PRE_GRID || style==PRE_CAPS_STYLE ||
        style==PRE_BONBON || style==PRE_TYPEWRITER;
}
typedef struct PreTextInk { unsigned label, word; int bold; } PreTextInk;

// x/y/width/height are the full cell. The badge is centered at numberX.
// wordWidth is the measured visible text length, used for a short underline.
static inline PreTextInk pre_cell(const PreArt *a,int index,int selected,int hover,int down,
        double x,double y,double w,double h,double numberX,double diameter,double wordX,double wordWidth,int vertical) {
    const PreColors c=a->c;
    const int s=a->style;
    const double middle=y+h*.5;
    if (pre_is_preset(s)) {
        PreTextInk text={c.muted,c.ink,selected};
        if (selected) {
            text.label=text.word=pre_preset_text(&c,s,a->dark,PRE_PICKED);
            pre_preset_pick(a->surface,a->path,&c,s,a->dark,x,y,w,h);
            if (hover||down) pre_shape(a,x+1,y+1,w-2,h-2,a->focus,text.word,1.25);
        } else if (hover||down) pre_shape(a,x,y,w,h,a->focus,pre_mix(c.base,a->accent,down?20:11),0);
        return text;
    }
    const int grid=s==PRE_GRID, receipt=s==PRE_LETTER, bare=s==PRE_BARE, pixel=s==PRE_PIXEL;
    unsigned fill=a->accent, foreground=c.onAccent;
    if(s==PRE_TYPEWRITER){
        fill=pre_mix(c.deck,a->accent,32);
        foreground=c.deckInk;
    }
    PreTextInk ink={selected?foreground:c.muted,selected?foreground:c.ink,
                    selected || grid || s==PRE_CONTRAST || pixel};
    if(grid){
        pre_shape(a,x-1,y-1,w+2,h+2,0,selected?fill:c.key,0);
        pre_shape(a,x-.5,y-.5,w+1,h+1,0,c.edge,1);
    }else if(receipt || bare){
        if(receipt && !a->quiet)pre_shape(a,x+3,y+h,w-6,1,0,pre_mix(c.base,c.edge,42),0);
        if((receipt&&selected)||hover||down)
            pre_shape(a,x,y,w,h,a->focus,pre_mix(c.base,fill,down?19:12),0);
        if(selected&&bare){
            pre_shape(a,wordX,middle+h*.33,fmin(wordWidth,x+w-wordX-2),2.5,2,a->text,0);
            if(!a->quiet)pre_shape(a,x+2,middle-2,4,4,2,a->text,0);
        }
        if(selected){ink.word=a->text;ink.label=a->text;}
    }else if(selected||hover||down){
        const unsigned bg=selected?fill:pre_mix(c.base,fill,down?24:13);
        if(pixel&&!a->quiet){
            pre_shape(a,x+4,y,w-8,h,0,bg,0);
            pre_shape(a,x+2,y+2,w-4,h-4,0,bg,0);
            pre_shape(a,x,y+4,w,h-8,0,bg,0);
            if(selected)for(int i=0;i<3;i++)pre_shape(a,x+3+2*i,middle-5+i*2,2,10-i*4,0,c.onAccent,0);
        }else{
            if(s==PRE_NEON&&!a->quiet)
                pre_band(a,x-1,y-1,w+2,h+2,a->focus+1,c.band0,c.band1,c.band2);
            pre_shape(a,x,y,w,h,a->focus,bg,0);
        }
        if(selected&&s==PRE_PORCELAIN)
            pre_shape(a,x+2.5,y+2.5,w-5,h-5,a->focus-2,pre_mix(fill,c.onAccent,72),1);
        if(s==PRE_TYPEWRITER)pre_shape(a,x+.5,y+.5,w-1,h-1,a->focus,c.metal,1);
        if(selected&&s==PRE_NEON&&!a->quiet&&vertical&&wordX+wordWidth+33<x+w){
            for(int i=0;i<3;i++)for(int j=0;j<6;j++)
                pre_shape(a,x+w-12-5*i-j,middle-6+2*j,2,2.2,0,c.onAccent,0);
        }
    }
    if((hover||down)&&selected)
        pre_shape(a,x+1,y+1,w-2,h-2,a->focus,receipt||bare?a->text:foreground,1.25);
    if(diameter>0 && pre_badge(s)){
        const double r=diameter*.5,bx=numberX-r,by=middle-r;
        if(grid){
            const unsigned bg=selected?(a->dark?0xFFCE54:c.side):c.modifier;
            pre_shape(a,x,y,wordX-x-5,h,0,bg,0);
            pre_shape(a,wordX-5,y,1,h,0,c.edge,0);
            ink.label=selected?0x252019:c.ink;
        }else if(receipt){
            if(selected){
                pre_shape(a,bx,by,diameter,diameter,3,fill,0);
                if(!a->quiet)pre_shape(a,bx+2.5,by+2.5,diameter-5,diameter-5,1,pre_mix(fill,c.onAccent,66),.9);
                ink.label=c.onAccent;
            }
        }else if(s==PRE_BONBON){
            const unsigned colors[]={c.row0,c.row1,c.row2,c.row3};
            pre_shape(a,bx,by+1,diameter,diameter,r,c.side,0);
            pre_shape(a,bx,by,diameter,diameter,r,selected?c.key:colors[index%4],0);
            ink.label=c.ink;
        }else if(s==PRE_TYPEWRITER){
            pre_shape(a,bx,by,diameter,diameter,r,c.key,0);
            pre_shape(a,bx,by,diameter,diameter,r,c.edge,1.6);
            if(!a->quiet)pre_shape(a,bx+2.5,by+2.5,diameter-5,diameter-5,r-2,c.metal,1);
            ink.label=c.ink;
        }else{
            if(!down)pre_shape(a,bx,by+2,diameter,diameter,4,c.side,0);
            pre_shape(a,bx,by,diameter,diameter,4,c.key,0);
            ink.label=c.ink;
        }
    }
    return ink;
}
