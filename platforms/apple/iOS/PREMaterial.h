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
static inline PreArt PREMaterial(NSString *dir, UITraitCollection *traits) {
    int choice = PREVisualOption(dir, @"touchLook");
    int mode = PREVisualOption(dir, @"theme");
    int dark = mode == 2 || (!mode && traits.userInterfaceStyle == UIUserInterfaceStyleDark);
    return pre_art(NULL, NULL, choice ? PRE_PORCELAIN+choice-1 : 0,
                   PREVisualOption(dir,@"accent")-1, dark, PREVisualOption(dir,@"quiet"));
}
static inline NSArray<NSString *> *PREMaterialNames(void) {
    NSMutableArray *names = [NSMutableArray arrayWithObject:@"原生"];
    for (int i=PRE_PORCELAIN;i<=PRE_NEON;++i) [names addObject:@(pre_looks[i].name)];
    return names;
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
static inline void PREPaintKey(PreArt a, CGRect r, NSInteger row, PREKeyParts parts, BOOL pressed) {
    if (CGRectIsEmpty(r)) return;
    PreColors c = a.c;
    BOOL primary = parts & (PREFocus|PREEnter);
    BOOL command = (parts & PREFunction) && !(parts & PRESpace);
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
