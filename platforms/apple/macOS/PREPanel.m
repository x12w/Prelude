#import "PREPanel.h"
#import <QuartzCore/QuartzCore.h>
#include <math.h>

@implementation PREButton
- (BOOL)acceptsFirstMouse:(NSEvent *)event { return YES; }
- (BOOL)needsPanelToBecomeKey { return NO; }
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
    BOOL paging = state.total > PRE_PAGE_SIZE;
    NSString *mode = state.mode == PRE_ENGLISH ? @"英" : state.mode == PRE_WUBI ? @"五笔" : @"拼音";
    if (state.mode == PRE_ENGLISH_PREDICT) mode = @"EN · Tab";
    else if (state.mode != PRE_ENGLISH) mode = [mode stringByAppendingString:state.punctuation ? @" 。" : @" ."];
    NSString *head = [NSString stringWithFormat:@"%@   %@", mode, state.composing ? state.preedit :
                      (state.words.count ? @"联想" : @"")];
    NSFont *font = [NSFont systemFontOfSize:16];
    CGFloat width = [head sizeWithAttributes:@{NSFontAttributeName:font}].width + (paging ? 128 : 30);
    NSMutableArray<NSString *> *rows = [NSMutableArray array];
    for (NSUInteger i = 0; i < state.words.count; i++) {
        NSString *row = state.mode == PRE_ENGLISH_PREDICT ? state.words[i] :
                        [NSString stringWithFormat:@"%lu    %@    %@", (unsigned long)i + 1,
                         state.words[i], state.hints[i]];
        [rows addObject:row];
        width = MAX(width, [row sizeWithAttributes:@{NSFontAttributeName:font}].width + 40);
    }
    width = ceil(MIN(MAX(width, paging ? 236 : 100), MIN(630, area.size.width)));
    CGFloat height = 38 + 30 * rows.count;
    NSVisualEffectView *content = [[NSVisualEffectView alloc] initWithFrame:NSMakeRect(0, 0, width, height)];
    content.material = NSVisualEffectMaterialPopover;
    content.state = NSVisualEffectStateActive;
    content.wantsLayer = YES;
    content.layer.cornerRadius = 10;
    content.layer.masksToBounds = YES;
    NSTextField *title = [NSTextField labelWithString:head];
    title.frame = NSMakeRect(12, height - 28, width - (paging ? 118 : 22), 22);
    title.font = [NSFont systemFontOfSize:14 weight:NSFontWeightMedium];
    title.lineBreakMode = NSLineBreakByTruncatingHead;
    [content addSubview:title];
    if (paging) {
        NSTextField *page = [NSTextField labelWithString:
            [NSString stringWithFormat:@"%d/%d", state.page + 1, (state.total + PRE_PAGE_SIZE - 1) / PRE_PAGE_SIZE]];
        page.frame = NSMakeRect(width - 109, height - 26, 48, 18);
        page.textColor = NSColor.secondaryLabelColor;
        page.alignment = NSTextAlignmentRight;
        [content addSubview:page];
        for (int i = 0; i < 2; ++i) {
            PREButton *arrow = [[PREButton alloc] initWithFrame:NSMakeRect(width - 56 + 25 * i, height - 30, 24, 24)];
            arrow.title = i ? @"›" : @"‹";
            arrow.font = [NSFont systemFontOfSize:19];
            arrow.bordered = NO;
            arrow.target = target;
            arrow.action = action;
            arrow.revision = state.revision;
            arrow.key = i ? PRE_PAGE_DOWN : PRE_PAGE_UP;
            arrow.enabled = i ? (state.page + 1) * PRE_PAGE_SIZE < state.total : state.page > 0;
            [content addSubview:arrow];
        }
    }
    for (NSUInteger i = 0; i < rows.count; ++i) {
        PREButton *b = [[PREButton alloc] initWithFrame:NSMakeRect(6, height - 34 - 30 * (i + 1), width - 12, 29)];
        b.tag = (NSInteger)i;
        b.revision = state.revision;
        b.target = target;
        b.action = action;
        b.bordered = NO;
        b.font = font;
        b.alignment = NSTextAlignmentLeft;
        b.title = [@"  " stringByAppendingString:rows[i]];
        if (b.tag == state.highlighted) {
            b.wantsLayer = YES;
            b.layer.cornerRadius = 5;
            b.layer.backgroundColor = [NSColor.controlAccentColor colorWithAlphaComponent:0.22].CGColor;
        }
        [content addSubview:b];
    }
    CGFloat x = MIN(MAX(NSMinX(area), NSMinX(caret)), NSMaxX(area) - width);
    CGFloat y = NSMinY(caret) - height - 4;
    if (y < NSMinY(area)) y = MIN(NSMaxY(caret) + 4, NSMaxY(area) - height);
    [self setFrame:NSMakeRect(x, y, width, height) display:NO];
    self.contentView = content;
    [self orderFrontRegardless];
    if (!rows.count && !state.composing)
        [self performSelector:@selector(dismiss) withObject:nil afterDelay:0.9];
}
@end
