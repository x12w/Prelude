#import "PREPanel.h"
#import "PREPreferences.h"
#import <QuartzCore/QuartzCore.h>
#include <math.h>

@implementation PREButton
- (BOOL)acceptsFirstMouse:(NSEvent *)event { return YES; }
- (BOOL)needsPanelToBecomeKey { return NO; }
// The card paints all typography. Buttons keep native mouse tracking and
// accessibility while their title is exposed only to VoiceOver.
- (void)drawRect:(NSRect)dirtyRect { }
- (void)resetCursorRects { [self addCursorRect:self.bounds cursor:NSCursor.pointingHandCursor]; }
@end

@implementation PREPanel
- (instancetype)init {
    self = [super initWithContentRect:NSMakeRect(0, 0, 230, 32)
                            styleMask:NSWindowStyleMaskBorderless | NSWindowStyleMaskNonactivatingPanel
                              backing:NSBackingStoreBuffered defer:YES];
    if (self) {
        self.opaque = NO;
        self.backgroundColor = NSColor.clearColor;
        self.hasShadow = YES;
        self.hidesOnDeactivate = NO;
        self.becomesKeyOnlyIfNeeded = YES;
        self.level = NSPopUpMenuWindowLevel;
        self.collectionBehavior = NSWindowCollectionBehaviorCanJoinAllSpaces |
                                  NSWindowCollectionBehaviorFullScreenAuxiliary |
                                  NSWindowCollectionBehaviorTransient;
        self.releasedWhenClosed = NO;
    }
    return self;
}
- (BOOL)canBecomeKeyWindow { return NO; }
- (BOOL)canBecomeMainWindow { return NO; }

- (void)dismiss {
    [NSObject cancelPreviousPerformRequestsWithTarget:self selector:@selector(dismiss) object:nil];
    [self orderOut:nil];
    self.contentView = nil;
}

- (void)present:(PREState *)state at:(NSRect)caret target:(id)target action:(SEL)action {
    [NSObject cancelPreviousPerformRequestsWithTarget:self selector:@selector(dismiss) object:nil];
    NSScreen *screen = NSScreen.mainScreen;
    for (NSScreen *s in NSScreen.screens) {
        if (NSPointInRect(caret.origin, s.frame)) { screen = s; break; }
    }
    NSRect area = screen.visibleFrame;
    CGFloat freeSide = MAX(NSMinY(caret)-NSMinY(area), NSMaxY(area)-NSMaxY(caret))-4;
    PRECardView *content = [[PRECardView alloc] initWithState:state width:MIN(720, area.size.width)
        height:MIN(area.size.height,MAX(165,freeSide)) target:target action:action];
    CGFloat width = content.frame.size.width, height = content.frame.size.height;
    CGFloat x = MIN(MAX(NSMinX(area), NSMinX(caret)), NSMaxX(area) - width);
    CGFloat y = NSMinY(caret) - height - 4;
    if (y < NSMinY(area)) y = MIN(NSMaxY(caret) + 4, NSMaxY(area) - height);
    y = MIN(MAX(NSMinY(area),y), NSMaxY(area)-height);
    [self setFrame:NSMakeRect(x, y, width, height) display:NO];
    self.contentView = content;
    [self orderFrontRegardless];
    if (!state.words.count && !state.composing)
        [self performSelector:@selector(dismiss) withObject:nil afterDelay:0.9];
}
@end

static NSColor *color(unsigned c) {
    return [NSColor colorWithSRGBRed:(c >> 16) / 255.0 green:((c >> 8) & 255) / 255.0
                                blue:(c & 255) / 255.0 alpha:1];
}

static void mark(void *context, PreMark m) {
    if (m.dots) {
        CGRect dots[128];
        size_t count = 0;
        CGContextRef cg = [NSGraphicsContext currentContext].CGContext;
        [color(m.color) setFill];
        for (double y = m.y; y < m.y + m.h; y += PRE_DOT_PITCH) {
            for (double x = m.x; x < m.x + m.w; x += PRE_DOT_PITCH) {
                dots[count++] = CGRectMake(x, y, 1, 1);
                if (count == sizeof(dots) / sizeof(*dots)) {
                    CGContextFillRects(cg, dots, count);
                    count = 0;
                }
            }
        }
        if (count) CGContextFillRects(cg, dots, count);
        return;
    }
    NSBezierPath *path = [NSBezierPath bezierPathWithRoundedRect:NSMakeRect(m.x, m.y, m.w, m.h)
                                                         xRadius:m.r yRadius:m.r];
    if (m.stroke) {
        [color(m.color) setStroke];
        path.lineWidth = m.stroke;
        [path stroke];
    } else if (m.color != m.end) {
        NSGradient *band = [[NSGradient alloc] initWithColors:@[color(m.color), color(m.middle), color(m.end)]];
        [band drawInBezierPath:path angle:0];
    } else {
        [color(m.color) setFill];
        [path fill];
    }
}
// Fills or strokes one path of a preset. The colors carry their own alpha.
static void trace(void *context, const PrePath *p) {
    CGContextRef cg = [NSGraphicsContext currentContext].CGContext;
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
static NSRect frame(PreRect r) { return NSMakeRect(r.x, r.y, r.w, r.h); }

@implementation PRECardView {
    PreCard _layout;
    PreKeyStyle _custom;
    PREState *_state;
    NSFont *_strong, *_normal, *_caption;
    NSString *_title;
    NSArray<NSString *> *_rows;
    NSInteger _hover;
    NSArray<PREButton *> *_arrows;
}
- (BOOL)isFlipped { return YES; }
- (instancetype)initWithState:(PREState *)state width:(CGFloat)width height:(CGFloat)height
                        target:(id)target action:(SEL)action {
    if (!(self = [super initWithFrame:NSZeroRect])) return nil;
    _state = state;
    _hover = PRE_MISS;
    _custom = prelude_keyboard_style(NULL);
    PreludeAppearance prefs = state.appearance;
    if (_custom.enabled) prefs.look = PRE_FROSTED;
    CGFloat em = MAX(12, MIN(30, prefs.fontSize * 4. / 3.));
    _strong = [NSFont systemFontOfSize:em weight:NSFontWeightSemibold];
    _normal = [NSFont systemFontOfSize:em];
    _caption = [NSFont systemFontOfSize:MAX(12, em * .76) weight:NSFontWeightMedium];
    BOOL pages = state.total > state.pageSize;
    const int locale = PRELocale(state.uiLanguage);
    NSMutableString *head = [PREString(locale, state.choosingMethod ? @"全部输入法" : @(pre_name(state.mode))) mutableCopy];
    if (!state.choosingMethod && state.mode == PRE_ENGLISH_PREDICT) [head appendString:@"  ·  Tab"];
    if (!state.choosingMethod && (state.mode == PRE_PINYIN || state.mode == PRE_WUBI))
        [head appendString:state.punctuation ? @"。" : @"."];
    if (state.composing) {
        NSMutableString *line = [state.preedit mutableCopy];
        [line insertString:@"│" atIndex:MIN(line.length, state.caret)];
        [head appendFormat:@"   %@", line];
    }
    if (pages) [head appendFormat:@"    %d / %d", state.page+1, (state.total+state.pageSize-1)/state.pageSize];
    _title = head.copy;
    double widths[PRE_PAGE_SIZE] = {0};
    NSMutableArray *rows = [NSMutableArray array];
    for (NSUInteger i = 0; i < state.words.count; i++) {
        NSString *s = state.words[i];
        if (state.hints[i].length) s = [s stringByAppendingFormat:@" · %@", state.hints[i]];
        [rows addObject:s];
        widths[i] = [s sizeWithAttributes:@{NSFontAttributeName:_strong}].width + 2;
    }
    _rows = rows.copy;
    _layout = pre_layout(prefs, (int)_rows.count, state.highlighted, pages,
        state.choosingMethod || state.mode != PRE_ENGLISH_PREDICT, em,
        [_title sizeWithAttributes:@{NSFontAttributeName:_caption}].width, widths, width, height);
    self.frame = NSMakeRect(0, 0, _layout.w, _layout.h);
    if (!target) return self;
    for (int i = 0; i < _layout.count; i++) {
        PREButton *button = [[PREButton alloc] initWithFrame:frame(_layout.tiles[i].box)];
        button.bordered = NO;
        button.title = _rows[i];
        button.accessibilityLabel = _rows[i];
        button.revision = state.revision;
        button.tag = i;
        button.target = target;
        button.action = action;
        [self addSubview:button];
    }
    if (pages) {
        NSMutableArray *arrows = [NSMutableArray array];
        for (int i = 0; i < 2; i++) {
            PREButton *b = [[PREButton alloc] initWithFrame:frame(i ? _layout.next : _layout.previous)];
            b.bordered = NO;
            b.title = i ? PREString(locale, @"下一页") : PREString(locale, @"上一页");
            b.accessibilityLabel = b.title;
            b.revision = state.revision;
            b.key = i ? PRE_PAGE_DOWN : PRE_PAGE_UP;
            b.target = target;
            b.action = action;
            b.enabled = i ? (state.page + 1) * state.pageSize < state.total : state.page > 0;
            [arrows addObject:b];
            [self addSubview:b];
        }
        _arrows = arrows.copy;
    }
    [self addTrackingArea:[[NSTrackingArea alloc] initWithRect:self.bounds
        options:NSTrackingMouseMoved | NSTrackingMouseEnteredAndExited | NSTrackingActiveAlways
        owner:self userInfo:nil]];
    return self;
}
- (void)mouseMoved:(NSEvent *)event {
    NSPoint point = [self convertPoint:event.locationInWindow fromView:nil];
    NSInteger hit = pre_hit(&_layout, point.x, point.y);
    if (_hover != hit) { _hover = hit; self.needsDisplay = YES; }
}
- (void)mouseExited:(NSEvent *)event { _hover = PRE_MISS; self.needsDisplay = YES; }
- (void)scrollWheel:(NSEvent *)event {
    if (_arrows.count && event.scrollingDeltaY != 0) {
        if (event.momentumPhase == NSEventPhaseNone) [_arrows[event.scrollingDeltaY < 0] performClick:self];
    } else [super scrollWheel:event];
}
- (void)drawString:(NSString *)s at:(NSRect)r font:(NSFont *)font color:(unsigned)ink center:(BOOL)center {
    NSMutableParagraphStyle *style = [NSMutableParagraphStyle new];
    style.alignment = center ? NSTextAlignmentCenter : NSTextAlignmentLeft;
    style.lineBreakMode = NSLineBreakByTruncatingTail;
    NSDictionary *attrs = @{NSForegroundColorAttributeName:color(ink), NSFontAttributeName:font,
                            NSParagraphStyleAttributeName:style};
    CGFloat h = ceil([s sizeWithAttributes:attrs].height);
    r.origin.y += floor((r.size.height - h) / 2);
    r.size.height = h;
    [s drawInRect:r withAttributes:attrs];
}
- (void)drawRect:(NSRect)dirty {
    const PreludeAppearance prefs = _state.appearance;
    NSAppearanceName style = [self.effectiveAppearance bestMatchFromAppearancesWithNames:
        @[NSAppearanceNameAqua, NSAppearanceNameDarkAqua]];
    BOOL dark = prefs.theme == 2 || (!prefs.theme && [style isEqualToString:NSAppearanceNameDarkAqua]);
    PreArt a = pre_with_style(pre_art(NULL, mark, prefs.look, prefs.accent-1, dark, prefs.quiet), &_custom);
    a.path = trace;
    [NSGraphicsContext saveGraphicsState];
    NSBezierPath *path = [NSBezierPath bezierPathWithRoundedRect:self.bounds xRadius:a.radius yRadius:a.radius];
    [path addClip];
    [color(a.c.base) setFill];
    [path fill];
    pre_backdrop(&a, _layout.w, _layout.h, _layout.bar);
    [self drawString:_title at:frame(_layout.title) font:_caption color:a.text center:NO];
    if (_layout.pages) {
        [self drawString:@"‹" at:frame(_layout.previous) font:_strong color:_hover==PRE_PREV_HIT?a.text:a.c.ink center:YES];
        [self drawString:@"›" at:frame(_layout.next) font:_strong color:_hover==PRE_NEXT_HIT?a.text:a.c.ink center:YES];
    }
    for (int i = 0; i < _layout.count; ++i) {
        const PreTile tile = _layout.tiles[i];
        const PreRect r = tile.box;
        const PreTextInk ink = pre_paint_tile(&a, &_layout, i, (int)_hover, PRE_MISS);
        if (_layout.diameter) {
            NSRect box = NSMakeRect(tile.labelX-_layout.diameter/2, r.y, _layout.diameter, r.h);
            [self drawString:@(i+1).stringValue at:box font:_caption color:ink.label center:YES];
        }
        [self drawString:_rows[i] at:NSMakeRect(tile.wordX, r.y, r.x+r.w-tile.wordX-5, r.h)
                    font:ink.bold?_strong:_normal color:ink.word center:NO];
    }
    pre_card_edge(&a, _layout.w, _layout.h);
    [NSGraphicsContext restoreGraphicsState];
}
@end
