// Native renderer for the preset looks. Shapes, layer recipes and backdrops
// come from presets.json, so a new look needs no platform code. Hosts only
// implement PrePathBrush: fill or stroke one path, optionally with a gradient.
// Included by prelude_art.h.
#pragma once
#include "prelude_preset_data.h"
#include <stdlib.h>

enum { PRE_PRESET=12, PRE_PRESETS=sizeof(pre_presets)/sizeof(pre_presets[0]) };
enum { PRE_LETTER_KEY, PRE_COMMAND_KEY, PRE_ENTER_KEY, PRE_SPACE_KEY, PRE_PICKED, PRE_PANEL };
// Points are x,y pairs. M and L use one pair, C three and Z none.
typedef struct PrePath {
    const char *ops;
    const double *points;
    int count;
    unsigned color;                // 0xAARRGGBB
    double stroke;                 // 0 fills the path, nonzero winding
    int butt;
    int stops;                     // 0 for a solid color
    unsigned colors[6];
    double at[6], x0,y0,x1,y1;
} PrePath;
typedef void (*PrePathBrush)(void *, const PrePath *);

static inline int pre_is_preset(int style) { return style>=PRE_PRESET && style<PRE_PRESET+PRE_PRESETS; }
static inline const PrePreset *pre_preset(int style) { return &pre_presets[pre_is_preset(style)?style-PRE_PRESET:0]; }

typedef struct PreTrace { char *ops; double *points; int count,used,opRoom,room; } PreTrace;
static inline void pp_put(PreTrace *t,char op,const double *v,int n) {
    if (t->count+1>t->opRoom) {
        const int size=t->opRoom?t->opRoom*2:64;
        char *next=(char *)realloc(t->ops,(size_t)size);
        if (!next) return;
        t->ops=next; t->opRoom=size;
    }
    if (t->used+n>t->room) {
        const int size=(t->room+n)*2+64;
        double *next=(double *)realloc(t->points,(size_t)size*sizeof(double));
        if (!next) return;
        t->points=next; t->room=size;
    }
    t->ops[t->count++]=op;
    for (int i=0;i<n;i++) t->points[t->used++]=v[i];
}
static inline void pp_move(PreTrace *t,double x,double y){ const double v[]={x,y}; pp_put(t,'M',v,2); }
static inline void pp_line(PreTrace *t,double x,double y){ const double v[]={x,y}; pp_put(t,'L',v,2); }
static inline void pp_curve(PreTrace *t,double a,double b,double c,double d,double x,double y){ const double v[]={a,b,c,d,x,y}; pp_put(t,'C',v,6); }
static inline void pp_close(PreTrace *t){ pp_put(t,'Z',NULL,0); }
static inline void pp_reset(PreTrace *t){ t->count=t->used=0; }
static inline void pp_free(PreTrace *t){ free(t->ops); free(t->points); }
static inline void pp_circle(PreTrace *t,double x,double y,double r){
    const double k=r*.5523;
    pp_move(t,x-r,y); pp_curve(t,x-r,y-k,x-k,y-r,x,y-r); pp_curve(t,x+k,y-r,x+r,y-k,x+r,y);
    pp_curve(t,x+r,y+k,x+k,y+r,x,y+r); pp_curve(t,x-k,y+r,x-r,y+k,x-r,y); pp_close(t);
}
// Radii are rx,ry from the top left corner, clockwise. Oversized corners
// shrink together, like CSS.
static inline void pp_round(PreTrace *t,double x,double y,double w,double h,const double *radii){
    double r[8],f=1;
    if (w<=0 || h<=0) return;
    for (int i=0;i<8;i++) r[i]=fmax(0,radii[i]);
    f=fmin(f,fmin(w/fmax(w,r[0]+r[2]),w/fmax(w,r[4]+r[6])));
    f=fmin(f,fmin(h/fmax(h,r[1]+r[7]),h/fmax(h,r[3]+r[5])));
    for (int i=0;i<8;i++) r[i]*=f;
    const double k=.4477,u=x+w,b=y+h;
    pp_move(t,x+r[0],y); pp_line(t,u-r[2],y); pp_curve(t,u-r[2]*k,y,u,y+r[3]*k,u,y+r[3]);
    pp_line(t,u,b-r[5]); pp_curve(t,u,b-r[5]*k,u-r[4]*k,b,u-r[4],b);
    pp_line(t,x+r[6],b); pp_curve(t,x+r[6]*k,b,x,b-r[7]*k,x,b-r[7]);
    pp_line(t,x,y+r[1]); pp_curve(t,x,y+r[1]*k,x+r[0]*k,y,x+r[0],y); pp_close(t);
}
static inline void pp_even(PreTrace *t,double x,double y,double w,double h,double r){
    r=fmin(r,fmin(w,h)*.5);
    const double v[]={r,r,r,r,r,r,r,r};
    pp_round(t,x,y,w,h,v);
}
static inline void pp_poly(PreTrace *t,const double *v,int n){
    for (int i=0;i<n;i++) if (i) pp_line(t,v[2*i],v[2*i+1]); else pp_move(t,v[0],v[1]);
    pp_close(t);
}

enum { PP_ROUNDED, PP_PILL, PP_MIXED, PP_PIXEL, PP_CUT, PP_DECO, PP_SLANT, PP_TICKET, PP_COOKIE, PP_SKETCH,
       PP_BLOB, PP_PETAL, PP_ARCH, PP_IVORY, PP_NOTE, PP_TAPE, PP_BRUSH, PP_STICKER };
typedef struct PreForm { int kind,part,index; double radius,x,y,w,h; } PreForm;

static inline void pp_eight(double *r,double a,double b,double c,double d){
    r[0]=r[1]=a; r[2]=r[3]=b; r[4]=r[5]=c; r[6]=r[7]=d;
}
static inline void pp_form(PreTrace *t,const PreForm *f,double l,double top,double right,double bottom){
    const double x=f->x+l,y=f->y+top,w=f->w-l-right,h=f->h-top-bottom,u=x+w,b=y+h;
    const double in=fmin(fmin(l,right),fmin(top,bottom));
    const int wide=f->part!=PRE_LETTER_KEY, n=f->index<0?0:f->index;
    double r[8],turn=0;
    if (w<=0 || h<=0) return;
    pp_reset(t);
    pp_eight(r,f->radius,f->radius,f->radius,f->radius);
    switch (f->kind) {
    case PP_PIXEL: {
        const double q=fmin(3,fmin(w,h)*.2),v[]={x+q,y,u-q,y,u-q,y+q,u,y+q,u,b-q,u-q,b-q,u-q,b,x+q,b,x+q,b-q,x,b-q,x,y+q,x+q,y+q};
        pp_poly(t,v,12); return;
    }
    case PP_CUT: {
        const double q=fmin(f->part==PRE_PICKED?7:8,fmin(w,h)*.4);
        if (f->part==PRE_PICKED) { const double v[]={x+q,y,u,y,u,b-q,u-q,b,x,b,x,y+q}; pp_poly(t,v,6); }
        else { const double v[]={x,y,u-q,y,u,y+q,u,b,x+q,b,x,b-q}; pp_poly(t,v,6); }
        return;
    }
    case PP_DECO: {
        const double q=fmax(1,fmin(5,fmin(w,h)*.3)-in*.6),v[]={x+q,y,u-q,y,u,y+q,u,b-q,u-q,b,x+q,b,x,b-q,x,y+q};
        pp_poly(t,v,8); return;
    }
    case PP_SLANT: {
        // Keep the inset edges parallel to the full key.
        const double k=.19438,m=f->y+f->h*.5,v[]={x+(m-y)*k,y,u+(m-y)*k,y,u+(m-b)*k,b,x+(m-b)*k,b};
        pp_poly(t,v,4); return;
    }
    case PP_TICKET: {
        const double q=fmin(3.6,h*.12),k=q*1.3333,c=fmin(fmax(0,f->radius-in),h*.25),m=f->y+f->h*.68,e=.4477*c;
        pp_move(t,x+c,y); pp_line(t,u-c,y); pp_curve(t,u-e,y,u,y+e,u,y+c); pp_line(t,u,m-q);
        pp_curve(t,u-k,m-q,u-k,m+q,u,m+q); pp_line(t,u,b-c); pp_curve(t,u,b-e,u-e,b,u-c,b);
        pp_line(t,x+c,b); pp_curve(t,x+e,b,x,b-e,x,b-c); pp_line(t,x,m+q);
        pp_curve(t,x+k,m+q,x+k,m-q,x,m-q); pp_line(t,x,y+c); pp_curve(t,x,y+e,x+e,y,x+c,y); pp_close(t);
        return;
    }
    case PP_COOKIE: {
        if (in>2) { pp_even(t,x,y,w,h,fmax(2,f->radius-in)); return; }
        const double d=2.6,a=x+d,c=y+d,W=w-2*d,H=h-2*d;
        if (W<=0 || H<=0) { pp_even(t,x,y,w,h,4); return; }
        const int cols=(int)fmax(2,floor(W/7+.5)),rows=(int)fmax(2,floor(H/7+.5));
        const double p=W/cols,q=H/rows,k=d*1.3333;
        pp_move(t,a,c);
        for (int i=0;i<cols;i++) pp_curve(t,a+i*p,c-k,a+(i+1)*p,c-k,a+(i+1)*p,c);
        for (int i=0;i<rows;i++) pp_curve(t,a+W+k,c+i*q,a+W+k,c+(i+1)*q,a+W,c+(i+1)*q);
        for (int i=cols;i>0;i--) pp_curve(t,a+i*p,c+H+k,a+(i-1)*p,c+H+k,a+(i-1)*p,c+H);
        for (int i=rows;i>0;i--) pp_curve(t,a-k,c+i*q,a-k,c+(i-1)*q,a,c+(i-1)*q);
        pp_close(t); return;
    }
    case PP_TAPE: {
        pp_move(t,x,y);
        for (int i=1;i<=8;i++) pp_line(t,x+(i&1?w*.02:0),y+h*i/8);
        for (int i=8;i>=0;i--) pp_line(t,u-(i&1?w*.02:0),y+h*i/8);
        pp_close(t); turn=-1.5; break;
    }
    case PP_BRUSH: {
        const double a=x+w*.04,W=w*.96,c=b-6;
        const double p[]={0,55,8,20,40,8,78,22,100,0,90,42,97,60,70,62,46,84,12,96};
        double v[20];
        for (int i=0;i<10;i++) { v[2*i]=a+W*p[2*i]/100; v[2*i+1]=c+6*p[2*i+1]/100; }
        pp_poly(t,v,10); return;
    }
    case PP_PILL: pp_eight(r,wide&&f->part!=PRE_PICKED?22:99,99,99,99); if (wide&&f->part!=PRE_PICKED) pp_eight(r,22,22,22,22); break;
    case PP_MIXED:
        if (f->part==PRE_ENTER_KEY) pp_eight(r,14,99,99,14);
        else if (wide) pp_eight(r,99,99,99,99);
        else { const double q=n%3==0?8:n%3==1?18:f->radius; pp_eight(r,q,q,q,q); }
        break;
    case PP_SKETCH: {
        const double p[]={255,15,15,225,225,15,15,255};
        const double q[]={15,255,225,15,15,225,255,15};
        for (int i=0;i<8;i++) r[i]=(n&1?q[i]:p[i])*(i&1?h:w)/270;
        if (n&1) turn=-.6;
        break;
    }
    case PP_BLOB:
        if (f->part==PRE_PICKED) pp_eight(r,14,9,16,8);
        else if (wide) pp_eight(r,20,13,22,12);
        else {
            const double p[3][8]={{58,34,42,44,50,56,50,66},{46,38,54,34,42,66,58,62},{40,52,60,32,56,68,44,48}};
            for (int i=0;i<8;i++) r[i]=p[n%3][i]*(i&1?h:w)/100;
        }
        break;
    case PP_PETAL: if (f->part==PRE_PICKED) pp_eight(r,14,4,14,4); else pp_eight(r,17,5,17,5); break;
    case PP_ARCH: if (f->part==PRE_PICKED) pp_eight(r,13,13,3,3); else pp_eight(r,17,17,4,4); break;
    case PP_IVORY: pp_eight(r,1.5,1.5,f->radius,f->radius); break;
    case PP_NOTE:
        pp_eight(r,1,1,9,1); r[5]=3;
        if (!wide) turn=n%4==1?1.3:n%4==2?-1.2:n%4==3?.7:0;
        break;
    case PP_STICKER: turn=n%3==2?1.6:n%4==0?-1.5:0; break;
    default: break;
    }
    if (f->kind!=PP_TAPE) {
        for (int i=0;i<8;i++) if (r[i]>0) r[i]=fmax(0,r[i]-in);
        pp_round(t,x,y,w,h,r);
    }
    if (turn!=0) {
        // Long keys turn by the same edge offset as a letter key.
        const double a=turn*fmin(1,46/f->w)*.0174533,s=sin(a),c=cos(a),cx=f->x+f->w*.5,cy=f->y+f->h*.5;
        for (int i=0;i+1<t->used;i+=2) {
            const double p=t->points[i]-cx,q=t->points[i+1]-cy;
            t->points[i]=cx+p*c-q*s; t->points[i+1]=cy+p*s+q*c;
        }
    }
}

// A locale independent parser. The data uses only digits, a sign and a dot.
static inline double pp_number(const char **s){
    const char *p=*s;
    while (*p==' ' || *p==',') p++;
    const int minus=*p=='-';
    if (minus) p++;
    double v=0,k=1;
    while (*p>='0' && *p<='9') v=v*10+(*p++-'0');
    if (*p=='.') for (p++;*p>='0' && *p<='9';p++) v+=(*p-'0')*(k*=.1);
    *s=p;
    return minus?-v:v;
}
typedef struct PreInks {
    const PreColors *c; const PrePresetMode *m;
    unsigned accent,face,text; int row;
} PreInks;
static inline unsigned pp_letter(const PreInks *k,char s){
    switch (s) {
    case 'f': return k->face; case 'k': return k->c->key; case 'm': return k->c->modifier;
    case 'a': return k->accent; case 'o': return k->c->onAccent; case 'i': return k->c->ink;
    case 'u': return k->c->muted; case 'd': return k->c->deck; case 'b': return k->c->base;
    case 'e': return k->c->edge; case 's': return k->c->side; case 't': return k->text;
    case 'w': return 0xffffff; case 'c': return 0x111824;
    case 'r': return k->m->extra[k->row<=0?0:k->row==1?1:2];
    case '0': case '1': case '2': return k->m->extra[s-'0'];
    default: return 0;
    }
}
static inline unsigned pp_color(const PreInks *k,const char **s){
    while (**s==' ') ++*s;
    if (!**s || **s==';') return 0;
    unsigned c=pp_letter(k,*(*s)++),alpha=255;
    if (**s=='+') { const char with=*++*s; ++*s; c=pre_mix(c,pp_letter(k,with),(int)pp_number(s)); }
    if (**s=='*') { ++*s; alpha=(unsigned)(pp_number(s)*2.55+.5); }
    return c|alpha<<24;
}
static inline void pp_draw(void *surface,PrePathBrush brush,const PreTrace *t,PrePath p){
    if (!t->count) return;
    p.ops=t->ops; p.points=t->points; p.count=t->count;
    brush(surface,&p);
}
static inline PrePath pp_ink(unsigned color,double stroke){
#ifdef __cplusplus
    PrePath p{};
#else
    PrePath p={0};
#endif
    p.color=color; p.stroke=stroke;
    return p;
}
static inline void pp_layers(void *surface,PrePathBrush brush,const char *s,const PreForm *f,const PreInks *ink){
#ifdef __cplusplus
    PreTrace t{};
#else
    PreTrace t={0};
#endif
    while (*s) {
        const char op=*s++;
        double v[9];
        if (op=='F' || op=='B') {
            for (int i=0;i<4;i++) v[i]=pp_number(&s);
            const double blur=op=='B'?pp_number(&s):0;
            const unsigned c=pp_color(ink,&s);
            if (op=='F') { pp_form(&t,f,v[0],v[1],v[2],v[3]); if (f->w>v[0]+v[2] && f->h>v[1]+v[3]) pp_draw(surface,brush,&t,pp_ink(c,0)); }
            else {
                // Four nested fills approximate a small blur. A crescent
                // keeps its zero insets, so it never leaves the key.
                const double alpha=(c>>24)/255.;
                const int inner=v[0]>=0 && v[1]>=0 && v[2]>=0 && v[3]>=0;
                double before=0;
                for (int i=0;i<4;i++) {
                    const double g=blur*(.75-.5*i),goal=alpha*(i+1)/4,a=(goal-before)/(1-before);
                    double q[4];
                    before=goal;
                    for (int j=0;j<4;j++) q[j]=inner?(v[j]>0?fmax(0,v[j]-g):0):v[j]-g;
                    if (f->w<=q[0]+q[2] || f->h<=q[1]+q[3]) break;
                    pp_form(&t,f,q[0],q[1],q[2],q[3]);
                    pp_draw(surface,brush,&t,pp_ink((c&0xffffff)|(unsigned)(a*255+.5)<<24,0));
                }
            }
        } else if (op=='S' || op=='D') {
            const double in=pp_number(&s),w=pp_number(&s),i=in+w*.5;
            const unsigned c=pp_color(ink,&s);
            if (f->w>2*i && f->h>2*i) {
                pp_form(&t,f,i,i,i,i);
                if (op=='S') pp_draw(surface,brush,&t,pp_ink(c,w));
                else {
                    // Dashes are cut here, every host then strokes plain lines.
                    PreTrace d=t;
                    d.ops=NULL; d.points=NULL; d.count=d.used=d.opRoom=d.room=0;
                    double x=0,y=0,sx=0,sy=0,run=0; int on=1;
                    for (int n=0,p=0;n<t.count;n++) {
                        const char o=t.ops[n];
                        double q[8]={x,y};
                        const int steps=o=='C'?6:1;
                        if (o=='M') { x=sx=t.points[p]; y=sy=t.points[p+1]; p+=2; pp_move(&d,x,y); continue; }
                        if (o=='Z') { q[2]=sx; q[3]=sy; } else if (o=='L') { q[2]=t.points[p]; q[3]=t.points[p+1]; p+=2; }
                        else { for (int j=0;j<6;j++) q[2+j]=t.points[p+j]; p+=6; }
                        for (int j=1;j<=steps;j++) {
                            const double e=(double)j/steps,g=1-e;
                            const double X=o=='C'?g*g*g*q[0]+3*g*g*e*q[2]+3*g*e*e*q[4]+e*e*e*q[6]:q[2];
                            const double Y=o=='C'?g*g*g*q[1]+3*g*g*e*q[3]+3*g*e*e*q[5]+e*e*e*q[7]:q[3];
                            double left=sqrt((X-x)*(X-x)+(Y-y)*(Y-y));
                            while (left>1e-6) {
                                const double go=fmin(left,3-run);
                                x+=(X-x)*go/left; y+=(Y-y)*go/left; left-=go; run+=go;
                                if (on) pp_line(&d,x,y);
                                if (run>=3-1e-6) { run=0; on=!on; if (on) pp_move(&d,x,y); }
                            }
                        }
                    }
                    PrePath p=pp_ink(c,w); p.butt=1;
                    pp_draw(surface,brush,&d,p);
                    pp_free(&d);
                }
            }
        } else if (op=='V' || op=='L') {
            PrePath p=pp_ink(0xff000000,0);
            while (*s && *s!=';') {
                const unsigned c=pp_color(ink,&s);
                const double at=pp_number(&s)/100;
                if (p.stops<6) { p.colors[p.stops]=c; p.at[p.stops++]=at; }
            }
            // A half transparent tail that stops early stays transparent.
            if (p.stops && p.stops<6 && p.at[p.stops-1]<1) { p.colors[p.stops]=p.colors[p.stops-1]; p.at[p.stops++]=1; }
            p.x0=p.x1=f->x; p.y0=p.y1=f->y;
            if (op=='V') p.y1+=f->h; else p.x1+=f->w;
            pp_form(&t,f,0,0,0,0);
            pp_draw(surface,brush,&t,p);
        } else if (op=='P') {
            for (int i=0;i<9;i++) v[i]=pp_number(&s);
            const double x=f->x+f->w*v[0]+v[1],y=f->y+f->h*v[2]+v[3],w=f->x+f->w*v[4]+v[5]-x,h=f->y+f->h*v[6]+v[7]-y;
            PrePath p=pp_ink(pp_color(ink,&s),0);
            while (*s==' ') s++;
            if (*s && *s!=';') {
                p.stops=2; p.colors[0]=p.color; p.colors[1]=pp_color(ink,&s);
                p.at[0]=0; p.at[1]=1; p.x0=p.x1=x; p.y0=y; p.y1=y+h;
            }
            pp_reset(&t);
            if (w>0 && h>0) { pp_even(&t,x,y,w,h,v[8]); pp_draw(surface,brush,&t,p); }
        } else if (op=='Q') {
            for (int i=0;i<5;i++) v[i]=pp_number(&s);
            const unsigned c=pp_color(ink,&s);
            const double y=f->y+f->h*v[2]+fmin(v[3],f->h*.17),end=f->x+f->w*v[1];
            pp_reset(&t);
            for (double x=f->x+f->w*v[0];x<end;x+=6) { pp_move(&t,x,y); pp_line(&t,fmin(end,x+3),y); }
            PrePath p=pp_ink(c,v[4]); p.butt=1;
            pp_draw(surface,brush,&t,p);
        }
        while (*s && *s!=';') s++;
        if (*s) s++;
    }
    pp_free(&t);
}

// Patterns tile from the bottom edge. Pictures cover the area and keep
// their bottom edge, where the composition carries its weight.
static inline void pre_preset_scene(void *surface,PrePathBrush brush,int style,int dark,double w,double h,int right){
    const PrePreset *preset=pre_preset(style);
    if (preset->scene<0 || !brush || w<=0 || h<=0) return;
    const PreScene *scene=&pre_scenes[preset->scene];
    const unsigned *colors=preset->mode[dark!=0].scene;
    const double k=scene->tile?1:fmax(w/scene->w,h/scene->h);
    const double left=right?w-scene->w*k:(w-scene->w*k)*.5, top=h-scene->h*k;
    int before=0,above=0,cols=1,rows=1;
    if (scene->tile) {
        before=(int)ceil(fmax(0,left)/scene->w); above=(int)ceil(fmax(0,top)/scene->h);
        cols=before+(int)ceil((w-left)/scene->w); rows=above+1;
    }
#ifdef __cplusplus
    PreTrace t{};
#else
    PreTrace t={0};
#endif
    const char *s=scene->draw;
    while (*s=='@') {
        ++s;
        const unsigned color=colors[(int)pp_number(&s)];
        const double stroke=pp_number(&s);
        if (*s==',') ++s;
        const char *body=s;
        pp_reset(&t);
        for (int cell=0;cell<cols*rows;cell++) {
            const double x=left+(cell%cols-before)*scene->w,y=top+(cell/cols-above)*scene->h;
            if (x>=w) { while (*s && *s!='@') s++; continue; }
            for (s=body;*s && *s!='@';) {
                const char op=*s++;
                double v[6];
                const int n=op=='C'?6:op=='O'?3:op=='Z'?0:2;
                for (int i=0;i<n;i++) v[i]=pp_number(&s)*k+(op=='O'&&i==2?0:i&1?y:x);
                if (op=='O') pp_circle(&t,v[0],v[1],v[2]); else pp_put(&t,op,v,n);
            }
        }
        PrePath p=pp_ink(color,fabs(stroke)*k);
        p.butt=stroke<0;
        pp_draw(surface,brush,&t,p);
    }
    pp_free(&t);
}
static inline PreInks pp_inks(const PreColors *c,int style,int dark){
    const PrePresetMode *m=&pre_preset(style)->mode[dark!=0];
    const PreInks k={c,m,m->accent,c->key,c->ink,0};
    return k;
}
// Candidate window behind the text. The host has filled the base color.
static inline void pre_preset_card(void *surface,PrePathBrush brush,const PreColors *c,int style,int dark,int quiet,double w,double h){
    const PrePreset *p=pre_preset(style);
    const PreForm f={PP_ROUNDED,PRE_PANEL,0,(double)p->panel,0,0,w,h};
    const PreInks k=pp_inks(c,style,dark);
    if (!brush) return;
    if (!quiet && p->scene>=0) {
#ifdef __cplusplus
        PreTrace t{};
#else
        PreTrace t={0};
#endif
        pre_preset_scene(surface,brush,style,dark,w,h,1);
        pp_form(&t,&f,0,0,0,0);
        pp_draw(surface,brush,&t,pp_ink(c->base|(unsigned)(p->veil*2.55+.5)<<24,0));
        pp_free(&t);
    }
    pp_layers(surface,brush,p->mode[dark!=0].card,&f,&k);
}
// Touch keyboard behind the keys and the candidate strip.
static inline void pre_preset_deck(void *surface,PrePathBrush brush,const PreColors *c,int style,int dark,int quiet,double w,double h,double bar){
    if (!brush) return;
#ifdef __cplusplus
    PreTrace t{};
#else
    PreTrace t={0};
#endif
    pp_even(&t,0,0,w,h,0);
    pp_draw(surface,brush,&t,pp_ink(c->deck|0xff000000,0));
    if (!quiet && pre_preset(style)->scene>=0) {
        pre_preset_scene(surface,brush,style,dark,w,h,0);
        PrePath p=pp_ink(0xff000000,0);
        p.stops=3; p.colors[0]=p.colors[1]=c->deck|0xd6000000; p.colors[2]=c->deck;
        p.y1=bar*1.4; p.at[1]=.64; p.at[2]=1;
        pp_reset(&t);
        pp_even(&t,0,0,w,p.y1,0);
        pp_draw(surface,brush,&t,p);
    }
    pp_free(&t);
}
static inline unsigned pre_preset_text(const PreColors *c,int style,int dark,int part){
    const PreInks k=pp_inks(c,style,dark);
    if (part==PRE_ENTER_KEY) return pp_letter(&k,k.m->enterText);
    if (part==PRE_COMMAND_KEY) return pp_letter(&k,k.m->commandText);
    if (part==PRE_PICKED) return pp_letter(&k,k.m->pickText);
    return c->ink;
}
static inline void pre_preset_pick(void *surface,PrePathBrush brush,const PreColors *c,int style,int dark,double x,double y,double w,double h){
    const PrePreset *p=pre_preset(style);
    const PreForm f={p->pickKind,PRE_PICKED,0,(double)p->pickRadius,x,y,w,h};
    PreInks k=pp_inks(c,style,dark);
    k.text=pre_preset_text(c,style,dark,PRE_PICKED);
    if (brush) pp_layers(surface,brush,k.m->pick,&f,&k);
}
// across is the key's center from 0 to 1. slack is half the gap around it.
static inline void pre_preset_key(void *surface,PrePathBrush brush,const PreColors *c,int style,int dark,
        int part,int row,int index,double across,int accented,int pressed,double x,double y,double w,double h,double slack){
    const PrePreset *p=pre_preset(style);
    PreInks k=pp_inks(c,style,dark);
    const double gx=fmax(p->gx,-slack),gy=fmax(p->gy,-slack);
    PreForm f={p->kind,part,index,(double)p->keyRadius,x+gx,y+gy+p->top,w-2*gx,h-2*gy-p->top};
    if (!brush || f.w<=0 || f.h<=0) return;
    k.row=row;
    k.text=pre_preset_text(c,style,dark,part);
    if (part==PRE_ENTER_KEY) k.face=k.accent;
    else if (part==PRE_COMMAND_KEY) k.face=c->modifier;
    else if (part==PRE_LETTER_KEY) {
        if (p->faces==1 && accented) k.face=k.m->extra[0];
        else if (p->faces==2 && index%4) k.face=k.m->extra[index%4-1];
        else if (p->faces==3) k.face=k.m->extra[(int)fmin(7,fmax(0,across*8))];
    }
    if (pressed) k.face=pre_mix(k.face,part==PRE_ENTER_KEY?c->onAccent:k.accent,part==PRE_ENTER_KEY?12:16);
    const char *s=part==PRE_ENTER_KEY?k.m->enter:part==PRE_COMMAND_KEY?k.m->command:part==PRE_SPACE_KEY?k.m->space:k.m->letter;
    if (pressed && p->big && part!=PRE_ENTER_KEY) { k.face=pre_mix(c->deck,k.accent,16); s="F 0 0 0 0 f"; }
    pp_layers(surface,brush,s,&f,&k);
}
