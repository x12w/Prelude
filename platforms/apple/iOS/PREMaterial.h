#pragma once
#import <UIKit/UIKit.h>
#import "PREStorage.h"
#import "prelude_art.h"

// The containing app writes the shared profile. The keyboard only reads it.
// If the App Group is unavailable, a keyboard-local menu stores the same four
// integers in the extension's own sandbox, without asking for open access.
static inline NSString *PRELocalMaterial(void) {
    return [NSHomeDirectory() stringByAppendingPathComponent:@"Library/Application Support/Prelude"];
}
static inline int PREVisualOption(NSString *dir, NSString *name) {
    return dir.length ? MAX(0, prelude_option(dir.fileSystemRepresentation, name.UTF8String, -1)) : 0;
}
// Fills or strokes one path of a preset. The colors carry their own alpha.
static inline void PRETrace(void *context, const PrePath *p) {
    CGContextRef cg = UIGraphicsGetCurrentContext();
    const double *v = p->points;
    CGContextSaveGState(cg);
    CGContextBeginPath(cg);
    for (int i=0; i<p->count; ++i) switch (p->ops[i]) {
        case 'M': CGContextMoveToPoint(cg, v[0], v[1]); v += 2; break;
        case 'L': CGContextAddLineToPoint(cg, v[0], v[1]); v += 2; break;
        case 'C': CGContextAddCurveToPoint(cg, v[0], v[1], v[2], v[3], v[4], v[5]); v += 6; break;
        default: CGContextClosePath(cg);
    }
    if (p->stroke > 0) {
        CGContextSetLineWidth(cg, p->stroke);
        CGContextSetLineCap(cg, p->butt ? kCGLineCapButt : kCGLineCapRound);
        CGContextSetLineJoin(cg, kCGLineJoinRound);
    }
    CGColorSpaceRef space = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
    CGFloat parts[24];
    const int stops = p->stops > 6 ? 6 : p->stops;
    for (int i=0; i<(stops ? stops : 1); ++i) {
        const unsigned c = stops ? p->colors[i] : p->color;
        parts[4*i] = (c>>16 & 255)/255.0; parts[4*i+1] = (c>>8 & 255)/255.0;
        parts[4*i+2] = (c & 255)/255.0; parts[4*i+3] = (c>>24)/255.0;
    }
    if (stops) {
        CGFloat at[6];
        for (int i=0; i<stops; ++i) at[i] = p->at[i];
        if (p->stroke > 0) CGContextReplacePathWithStrokedPath(cg);
        CGContextClip(cg);
        CGGradientRef band = CGGradientCreateWithColorComponents(space, parts, at, stops);
        CGContextDrawLinearGradient(cg, band, CGPointMake(p->x0,p->y0), CGPointMake(p->x1,p->y1),
            kCGGradientDrawsBeforeStartLocation | kCGGradientDrawsAfterEndLocation);
        CGGradientRelease(band);
    } else {
        CGColorRef tone = CGColorCreate(space, parts);
        if (p->stroke > 0) { CGContextSetStrokeColorWithColor(cg, tone); CGContextStrokePath(cg); }
        else { CGContextSetFillColorWithColor(cg, tone); CGContextFillPath(cg); }
        CGColorRelease(tone);
    }
    CGColorSpaceRelease(space);
    CGContextRestoreGState(cg);
}
static inline PreArt PREMaterial(NSString *dir, UITraitCollection *traits) {
    int choice = PREVisualOption(dir, @"touchLook");
    int mode = PREVisualOption(dir, @"theme");
    int dark = mode == 2 || (!mode && traits.userInterfaceStyle == UIUserInterfaceStyleDark);
    PreKeyStyle custom = prelude_keyboard_style(dir.fileSystemRepresentation);
    // Choices 1 to 8 are the painted styles, the presets follow at 9.
    PreArt base = pre_art(NULL, NULL, choice ? PRE_PORCELAIN+choice-1 : 0,
                   PREVisualOption(dir,@"accent")-1, dark, PREVisualOption(dir,@"quiet"));
    base.path = PRETrace;
    return pre_with_style(base, &custom);
}
static inline NSArray<NSString *> *PREMaterialNames(void) {
    NSMutableArray *names = [NSMutableArray arrayWithObject:@"原生"];
    for (int i=PRE_PORCELAIN;i<PRE_PRESET+PRE_PRESETS;++i) [names addObject:@(pre_looks[i].name)];
    return names;
}
// The menu lists the painted styles first, then one submenu for each preset group.
static inline NSArray<UIMenuElement *> *PREMaterialMenu(int current, void (^choose)(int)) {
    NSMutableArray *plain = [NSMutableArray array], *groups = [NSMutableArray array], *presets = [NSMutableArray array];
    NSArray *names = PREMaterialNames();
    for (int i=0;i<(int)(sizeof(pre_preset_groups)/sizeof(*pre_preset_groups));++i) [groups addObject:[NSMutableArray array]];
    for (int i=0;i<(int)names.count;++i) {
        UIAction *action = [UIAction actionWithTitle:names[i] image:nil identifier:nil handler:^(UIAction *a) { choose(i); }];
        action.state = i==current ? UIMenuElementStateOn : UIMenuElementStateOff;
        const int style = PRE_PORCELAIN+i-1;
        [(i && pre_is_preset(style) ? groups[pre_preset(style)->group] : plain) addObject:action];
    }
    for (NSUInteger i=0;i<groups.count;++i)
        [presets addObject:[UIMenu menuWithTitle:@(pre_preset_groups[i]) children:groups[i]]];
    [plain addObject:[UIMenu menuWithTitle:@"风格预设" children:presets]];
    return plain;
}
static inline NSArray<NSString *> *PREAccentNames(void) {
    NSMutableArray *names = [NSMutableArray arrayWithObject:@"推荐色"];
    for (int i=0;i<16;++i) [names addObject:@(pre_swatches[i].name)];
    return names;
}
static inline UIColor *PREColor(unsigned c) {
    return [UIColor colorWithRed:(c>>16 & 255)/255.0 green:(c>>8 & 255)/255.0 blue:(c & 255)/255.0 alpha:1];
}
static inline UIFont *PRETypeface(PreArt a, CGFloat size, BOOL strong) {
    if (pre_is_preset(a.style)) {
        const int face = pre_preset(a.style)->font;
        UIFontWeight w = face==4 ? UIFontWeightBold : strong || face==3 ? UIFontWeightSemibold : UIFontWeightRegular;
        if (face==2) return [UIFont monospacedSystemFontOfSize:size weight:w];
        UIFont *plain = [UIFont systemFontOfSize:size weight:w];
        UIFontDescriptor *d = face==1 || face==3 ? [plain.fontDescriptor fontDescriptorWithDesign:
            face==1 ? UIFontDescriptorSystemDesignSerif : UIFontDescriptorSystemDesignRounded] : nil;
        return d ? [UIFont fontWithDescriptor:d size:size] : plain;
    }
    UIFontWeight weight = (strong || a.style==PRE_GRID) ? UIFontWeightSemibold : UIFontWeightRegular;
    if (a.style==PRE_TYPEWRITER || a.style==PRE_PIXEL)
        return [UIFont monospacedSystemFontOfSize:size weight:weight];
    UIFont *regular = [UIFont systemFontOfSize:size weight:weight];
    if (a.style==PRE_PORCELAIN || a.style==PRE_LETTER || a.style==PRE_BONBON) {
        UIFontDescriptor *d = [regular.fontDescriptor fontDescriptorWithDesign:
            a.style==PRE_BONBON ? UIFontDescriptorSystemDesignRounded : UIFontDescriptorSystemDesignSerif];
        if (d) return [UIFont fontWithDescriptor:d size:size];
    }
    return regular;
}

typedef NS_OPTIONS(NSUInteger, PREKeyParts) {
    PREFunction=1, PREEnter=2, PRESpace=4, PREDelete=8, PRECandidate=16, PREFocus=32
};
static inline unsigned PREInkColor(PreArt a, PREKeyParts parts) {
    if (pre_is_preset(a.style)) {
        if (parts & PRECandidate) return parts & PREFocus ? pre_preset_text(&a.c,a.style,a.dark,PRE_PICKED) : a.c.deckInk;
        return pre_preset_text(&a.c,a.style,a.dark,parts & PREEnter ? PRE_ENTER_KEY :
            (parts & PREFunction) && !(parts & PRESpace) ? PRE_COMMAND_KEY : PRE_LETTER_KEY);
    }
    if (parts & (PREEnter | PREFocus)) return a.style==PRE_BARE && (parts & PRECandidate) ?
        pre_mix(a.accent,a.c.ink,26) : a.c.onAccent;
    if ((parts & PREFunction) && a.style==PRE_TYPEWRITER && !(parts & PRESpace)) return a.c.command;
    if ((parts & PREFunction) && a.style==PRE_BARE) return pre_mix(a.accent,a.c.ink,28);
    return a.c.ink;
}
static inline void PREPlate(CGRect rect, CGFloat radius, unsigned color, CGFloat line) {
    if (CGRectIsEmpty(rect)) return;
    UIBezierPath *path = [UIBezierPath bezierPathWithRoundedRect:rect
        cornerRadius:MIN(radius, MIN(rect.size.width,rect.size.height)/2)];
    [PREColor(color) set];
    if (line > 0) { path.lineWidth=line; [path stroke]; }
    else [path fill];
}
static inline void PREBand(CGRect r, CGFloat radius, PreColors c) {
    CGContextRef context = UIGraphicsGetCurrentContext();
    CGContextSaveGState(context);
    [[UIBezierPath bezierPathWithRoundedRect:r cornerRadius:radius] addClip];
    NSArray *colors = @[(id)PREColor(c.band0).CGColor,(id)PREColor(c.band1).CGColor,(id)PREColor(c.band2).CGColor];
    CGGradientRef gradient = CGGradientCreateWithColors(NULL, (__bridge CFArrayRef)colors, NULL);
    CGContextDrawLinearGradient(context,gradient, r.origin,CGPointMake(CGRectGetMaxX(r),CGRectGetMaxY(r)),0);
    CGGradientRelease(gradient);
    CGContextRestoreGState(context);
}
// Both the live button and the phone/tablet settings preview call this painter.
// It never changes a key frame or the predictive hit-area calculation.
static inline void PREPaintKeyAt(PreArt a, CGRect r, NSInteger row, PREKeyParts parts, BOOL pressed, double across, BOOL accented, double slack) {
    if (CGRectIsEmpty(r)) return;
    if (pre_is_preset(a.style)) {
        PreColors tones = a.c;
        void *surface = UIGraphicsGetCurrentContext();
        if (parts & PRECandidate) {
            if (parts & PREFocus) pre_preset_pick(surface,a.path,&tones,a.style,a.dark,r.origin.x,r.origin.y,r.size.width,r.size.height);
            else if (pressed) PREPlate(r,pre_preset(a.style)->pickRadius,pre_mix(tones.deck,a.accent,14),0);
            return;
        }
        const int part = parts & PREEnter ? PRE_ENTER_KEY : parts & PRESpace ? PRE_SPACE_KEY :
            parts & PREFunction ? PRE_COMMAND_KEY : PRE_LETTER_KEY;
        pre_preset_key(surface,a.path,&tones,a.style,a.dark,part,(int)row,(int)(across*10),across,accented,pressed,
            r.origin.x,r.origin.y,r.size.width,r.size.height,slack);
        return;
    }
    PreColors c = a.c;
    BOOL primary = parts & (PREFocus|PREEnter);
    BOOL command = (parts & PREFunction) && !(parts & PRESpace);
    if (a.style == PRE_EXTERNAL) {
        if ((parts & PRECandidate) && !primary && !pressed) return;
        unsigned fill = primary ? a.accent : command ? c.modifier : c.key;
        if (pressed) fill = pre_mix(fill, primary ? c.onAccent : c.ink, 12);
        PREPlate(r, a.radius, fill, 0);
        if (a.border && !(parts & PRECandidate))
            PREPlate(CGRectInset(r,a.border/2,a.border/2), a.radius, c.edge, a.border);
        return;
    }
    CGFloat radius = pre_looks[a.style].keyRadius;
    if (parts & PRECandidate) {
        if (!primary && !pressed) return;
        if (a.style==PRE_BARE) {
            PREPlate(CGRectMake(r.origin.x+6,CGRectGetMaxY(r)-3,r.size.width-12,2),1,a.accent,0);
        } else {
            PREPlate(r,a.style==PRE_PIXEL||a.style==PRE_GRID ? 0:9,primary?a.accent:c.modifier,0);
            if (primary && !a.quiet && (a.style==PRE_PORCELAIN || a.style==PRE_LETTER || a.style==PRE_TYPEWRITER))
                PREPlate(CGRectInset(r,2,2),7,c.onAccent,.6);
        }
        return;
    }
    if (!a.style) {
        UIColor *fill = primary ? UIColor.systemBlueColor :
            command ? UIColor.systemGray4Color : UIColor.secondarySystemGroupedBackgroundColor;
        [fill setFill];
        [[UIBezierPath bezierPathWithRoundedRect:r cornerRadius:5] fill];
        return;
    }
    const unsigned pastels[] = {c.row0,c.row1,c.row2,c.row3};
    unsigned face = primary ? a.accent : command ? c.modifier : a.style==PRE_BONBON ? pastels[row&3] : c.key;
    if ((parts & PREDelete) && a.style==PRE_GRID) face=c.side;
    if (pressed) face=pre_mix(face, primary ? c.onAccent : a.accent,15);
    if (a.style==PRE_BARE && !pressed && !primary) return;
    if (a.style==PRE_TYPEWRITER && !command && !(parts & PRESpace)) {
        CGFloat side=MIN(r.size.width,r.size.height);
        if (r.size.width<r.size.height*1.5)
            r=CGRectMake(CGRectGetMidX(r)-side/2,CGRectGetMidY(r)-side/2,side,side);
    }
    if (a.style==PRE_GRID) {
        PREPlate(r,0,face,0); PREPlate(CGRectInset(r,.3,.3),0,c.edge,.6); return;
    }
    if (a.style==PRE_NEON && !a.quiet) {
        PREBand(r,radius,c); r=CGRectInset(r,1.2,1.2);
    }
    if (a.style==PRE_LETTER && !primary && !pressed) {
        PREPlate(CGRectMake(r.origin.x,CGRectGetMaxY(r)-1,r.size.width,1),0,c.edge,0); return;
    }
    if (a.style==PRE_PIXEL && !a.quiet) {
        PREPlate(CGRectInset(r,2,0),0,c.edge,0); PREPlate(CGRectInset(r,0,2),0,c.edge,0);
        PREPlate(CGRectInset(r,3,1),0,face,0); PREPlate(CGRectInset(r,1,3),0,face,0); return;
    }
    if (a.style==PRE_PORCELAIN || a.style==PRE_BONBON || a.style==PRE_TYPEWRITER) {
        r.size.height-=1.5;
        if (pressed) r.origin.y+=1.5;
        else PREPlate(CGRectOffset(r,0,1.5),radius,c.side,0);
    }
    PREPlate(r,radius,face,0);
    if (a.style!=PRE_BARE && (a.style!=PRE_NEON || a.quiet))
        PREPlate(CGRectInset(r,.5,.5),radius,a.style==PRE_TYPEWRITER?c.metal:c.edge,1);
    if (a.quiet) return;
    if (a.style==PRE_TYPEWRITER || (a.style==PRE_LETTER && primary))
        PREPlate(CGRectInset(r,2.5,2.5),radius,primary?c.onAccent:c.edge,.6);
    if (a.style==PRE_BONBON)
        PREPlate(CGRectMake(CGRectGetMidX(r)-r.size.width*.13,r.origin.y+2,r.size.width*.26,1),1,pre_mix(face,0xffffff,62),0);
    if ((parts & PRESpace) && a.style==PRE_PORCELAIN && r.size.width>68) {
        for (int side=0;side<2;++side) {
            CGFloat x=side?CGRectGetMaxX(r)-15:r.origin.x+15, y=CGRectGetMidY(r);
            for (unsigned j=0;j<5;++j)
                PREPlate(CGRectMake(x+4*sin(j*2*M_PI/5)-1.6,y+4*cos(j*2*M_PI/5)-1.6,3.2,3.2),2,c.edge,0);
        }
    }
}
static inline void PREPaintKey(PreArt a, CGRect r, NSInteger row, PREKeyParts parts, BOOL pressed) {
    PREPaintKeyAt(a,r,row,parts,pressed,.5,NO,0);
}
// The scene behind the whole keyboard. The candidate bar sits on its faded top.
static inline BOOL PREPaintDeck(PreArt a, CGSize size, CGFloat bar) {
    if (!pre_is_preset(a.style)) return NO;
    pre_preset_deck(UIGraphicsGetCurrentContext(),a.path,&a.c,a.style,a.dark,a.quiet,size.width,size.height,bar);
    return YES;
}
// Two letters and the command keys carry the second color of a few presets.
static inline BOOL PREAccentKey(NSString *slot) {
    return [@[@"shift",@"del",@"d",@"D",@"g",@"G"] containsObject:slot];
}
