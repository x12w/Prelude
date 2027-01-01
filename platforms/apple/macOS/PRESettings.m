// This process has no IMKServer. The trial editor uses a private session,
// and the only network requests come from explicit actions in the library.
#import "PREPreferences.h"
#import "prelude_settings.h"
#import "PREPanel.h"
#import "PREUpdate.h"
#import "PRECatalog.h"
#import "PREPacks.h"
#import "PREEntries.h"
#import <Carbon/Carbon.h>
#import <QuartzCore/QuartzCore.h>
#import <UniformTypeIdentifiers/UniformTypeIdentifiers.h>
#import <objc/runtime.h>

// This is the standalone settings process. AppKit builds the interface
// on the main thread, independently of the active input method.
static int displayLocale;
static NSString *PRELabel(NSString *key) { return PREString(displayLocale, key); }
static void installMenu(void);

static NSFont *fitLabel(NSString *text, CGFloat width, CGFloat size, NSFontWeight weight) {
    NSFont *font = [NSFont systemFontOfSize:size weight:weight];
    while (size > 11 && [text sizeWithAttributes:@{NSFontAttributeName:font}].width > width)
        font = [NSFont systemFontOfSize:--size weight:weight];
    return font;
}

typedef void (^PREAction)(NSControl *);
typedef NSArray<NSString *> *PRERow;
enum { Start, Methods, Prediction, Library, Words, Looks, Tools, Handwriting, System, Guide };
enum { Sidebar = 184, Left = Sidebar + 32, Body = 704, Width = Left + Body + 32, Height = 682 };
@interface PRECanvas : NSView
@end
@implementation PRECanvas
- (BOOL)isFlipped { return YES; }
@end

@interface PRETrial : PRECanvas
@property(nonatomic, strong) PREInput *input;
@property(nonatomic, copy) void (^modeChanged)(void);
- (void)tryMode:(int)mode sample:(NSString *)sample;
- (void)type:(unsigned)key modifiers:(unsigned)mods;
- (void)erase;
@end
@implementation PRETrial {
    BOOL _shift;
    PRECardView *_card;
}
- (instancetype)initWithFrame:(NSRect)frame {
    if (!(self = [super initWithFrame:frame])) return nil;
    _input = [[PREInput alloc] initWithOptions:PRE_TRIAL];
    [self setAccessibilityElement:YES];
    [self setAccessibilityLabel:PRELabel(@"试打输入区")];
    return self;
}
- (BOOL)acceptsFirstResponder { return YES; }
- (BOOL)becomeFirstResponder { self.needsDisplay = YES; return YES; }
- (BOOL)resignFirstResponder { self.needsDisplay = YES; _shift = NO; return YES; }
- (void)mouseDown:(NSEvent *)event { [self.window makeFirstResponder:self]; }
- (void)flagsChanged:(NSEvent *)event {
    unsigned mods = PREModifiers(event.modifierFlags);
    BOOL isShift = event.keyCode == kVK_Shift || event.keyCode == kVK_RightShift;
    if (isShift && _shift && !mods) [self type:PRE_TOGGLE modifiers:0];
    _shift = isShift && mods == PRE_SHIFT;
}
- (void)keyDown:(NSEvent *)event {
    _shift = NO;
    unsigned mods = PREModifiers(event.modifierFlags);
    unsigned key = PRECode(event, mods);
    if (!key || (mods & (PRE_META | PRE_ALT))) { [super keyDown:event]; return; }
    [self type:key modifiers:mods];
}
- (void)type:(unsigned)key modifiers:(unsigned)mods {
    [_input setPrivacy:PRE_NORMAL];
    int before = _input.state.mode;
    BOOL handled = [_input trialKey:key modifiers:mods];
    if (!handled && key == PRE_TAB) [self.window selectNextKeyView:self];
    [self showState];
    if (_input.state.mode != before && self.modeChanged) self.modeChanged();
}
- (void)pick:(PREButton *)b {
    PREState *before = _input.state;
    if (b.revision != before.revision) return;
    BOOL handled = b.key ? [_input trialKey:b.key modifiers:0] : [_input trialChoice:b.tag revision:b.revision];
    if (handled) {
        [self showState];
        if (_input.state.mode != before.mode && self.modeChanged) self.modeChanged();
    }
    [self.window makeFirstResponder:self];
}
- (void)erase {
    [_input clearTrial];
    [self showState];
}
- (void)tryMode:(int)mode sample:(NSString *)sample {
    [self erase];
    [_input key:PRE_SET_MODE + mode modifiers:0];
    for (NSUInteger i = 0; i < sample.length; ++i) [self type:[sample characterAtIndex:i] modifiers:0];
    [self showState];
}
- (void)showState {
    [_card removeFromSuperview];
    PREState *state = _input.state;
    _card = nil;
    if (state.words.count || state.composing) {
        _card = [[PRECardView alloc] initWithState:state width:NSWidth(self.bounds)-24
             height:NSHeight(self.bounds)-78 target:self action:@selector(pick:)];
        [_card setFrameOrigin:NSMakePoint(floor((NSWidth(self.bounds)-NSWidth(_card.frame))/2), 62)];
        [self addSubview:_card];
    }
    self.needsDisplay = YES;
}
- (void)drawRect:(NSRect)dirty {
    BOOL focused = self.window.firstResponder == self;
    NSString *document = _input.trialText ?: @"";
    NSBezierPath *path = [NSBezierPath bezierPathWithRoundedRect:NSInsetRect(self.bounds, 1, 1) xRadius:14 yRadius:14];
    [NSColor.controlBackgroundColor setFill]; [path fill];
    [(focused ? NSColor.controlAccentColor : NSColor.separatorColor) setStroke]; [path stroke];
    if (_input && !_card) {
        NSInteger m = _input.state.mode;
        NSString *tip = m == PRE_ENGLISH ? PRELabel(@"英文直通") :
            [NSString stringWithFormat:PRELabel(@"输入 %@ 试一试"), @(pre_mode_info((int)m).example)];
        NSString *help = m == PRE_ENGLISH ? PRELabel(@"输入的内容会原样保留，单按 Shift 返回上一种输入法") :
            m == PRE_ENGLISH_PREDICT ? PRELabel(@"按 Tab 采用候选词，按空格保留原文") :
            PRELabel(@"按空格选首项，按回车保留原文，按 Esc 取消");
        CGFloat mid = NSMidY(self.bounds);
        NSMutableParagraphStyle *center = [NSMutableParagraphStyle new];
        center.alignment = NSTextAlignmentCenter;
        if (!document.length) {
            NSImage *keyboard = [NSImage imageWithSystemSymbolName:@"keyboard" accessibilityDescription:nil];
            [keyboard drawInRect:NSMakeRect(NSMidX(self.bounds)-25,mid-65,50,36)];
            [tip drawInRect:NSMakeRect(0,mid-11,NSWidth(self.bounds),31)
                withAttributes:@{NSFontAttributeName:[NSFont systemFontOfSize:18 weight:NSFontWeightMedium],
                    NSForegroundColorAttributeName:NSColor.labelColor, NSParagraphStyleAttributeName:center}];
        }
        [help drawInRect:NSMakeRect(0,mid+29,NSWidth(self.bounds),30)
            withAttributes:@{NSFontAttributeName:[NSFont systemFontOfSize:15],
                NSForegroundColorAttributeName:NSColor.secondaryLabelColor,NSParagraphStyleAttributeName:center}];
        if (!document.length) return;
    }
    PREState *state = _input.state;
    BOOL showDraft = state.composing && !state.panelPreedit;
    NSMutableString *line = [NSMutableString stringWithString:document];
    if (showDraft) [line appendString:state.preedit];
    BOOL hasText = line.length > 0;
    if (focused && hasText)
        [line insertString:@"│" atIndex:showDraft ? document.length + state.caret : line.length];
    NSString *s = !_input ? PRELabel(@"资源不完整，请检查安装包") : hasText ?
        line : PRELabel(@"选择候选后，文字会显示在这里");
    NSMutableParagraphStyle *style = [NSMutableParagraphStyle new];
    style.lineBreakMode = NSLineBreakByTruncatingHead;
    [s drawInRect:NSMakeRect(20, 17, NSWidth(self.bounds)-40, 35)
        withAttributes:@{NSFontAttributeName:[NSFont systemFontOfSize:hasText?21:16],
            NSForegroundColorAttributeName:hasText?NSColor.labelColor:NSColor.secondaryLabelColor,
            NSParagraphStyleAttributeName:style}];
}
@end

static NSString *modeName(NSString *code) {
    for (int i = 0; i <= PRE_RUSSIAN; ++i) if ([code isEqualToString:@(pre_code(i))]) return PRELabel(@(pre_name(i)));
    return code;
}

// Coordinates use a flipped NSView so the shared recognizer sees the same
// axis orientation as the touchscreen keyboard.
@interface PREInk : PRECanvas
@property(nonatomic, strong) PREInput *input;
@property(nonatomic, copy) void (^changed)(void);
@property(nonatomic, readonly) NSArray<PREInkCandidate *> *choices;
@property(nonatomic, copy) NSString *output;
- (void)clear;
- (void)undoStroke;
@end

@implementation PREInk {
    NSMutableData *_points;
    NSUInteger _generation;
    NSOperationQueue *_worker;
}
- (instancetype)initWithFrame:(NSRect)frame {
    if (!(self = [super initWithFrame:frame])) return nil;
    _points = [NSMutableData data];
    _worker = [NSOperationQueue new];
    _worker.maxConcurrentOperationCount = 1;
    _choices = @[];
    _output = @"";
    [self setAccessibilityLabel:PRELabel(@"手写区")];
    return self;
}
- (void)invalidate {
    ++_generation;
    [_worker cancelAllOperations];
    _choices = @[];
    self.needsDisplay = YES;
    if (self.changed) self.changed();
}
- (void)clear {
    _points.length = 0;
    [self invalidate];
}
- (void)undoStroke {
    const float *points = _points.bytes;
    NSUInteger n = _points.length / sizeof(float);
    while (n >= 3) {
        n -= 3;
        if (points[n+2]) break;
    }
    _points.length = n * sizeof(float);
    [self invalidate];
    [self schedule];
}
- (void)schedule {
    if (!_points.length) return;
    const NSUInteger generation = _generation;
    __weak PREInk *weak = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 130 * NSEC_PER_MSEC), dispatch_get_main_queue(), ^{
        PREInk *view = weak;
        if (!view || view->_generation != generation) return;
        NSData *sample = [view->_points copy];
        PREInput *input = view.input;
        [view->_worker addOperationWithBlock:^{
            NSArray<PREInkCandidate *> *recognized = [input handwritten:sample];
            dispatch_async(dispatch_get_main_queue(), ^{
                PREInk *target = weak;
                if (!target || target->_generation != generation) return;
                target->_choices = recognized;
                if (target.changed) target.changed();
            });
        }];
    });
}
- (void)add:(NSEvent *)event first:(BOOL)start {
    NSPoint p = [self convertPoint:event.locationInWindow fromView:nil];
    NSRect zone = NSInsetRect(self.bounds, 10, 10);
    float point[] = {MAX(NSMinX(zone),MIN(NSMaxX(zone),p.x)), MAX(NSMinY(zone),MIN(NSMaxY(zone),p.y)), start?1.f:0.f};
    NSUInteger n = _points.length / sizeof(float);
    if (n >= 3*8192) return;
    const float *v = _points.bytes;
    if (!start && (!n || hypot(point[0]-v[n-3],point[1]-v[n-2]) < .6)) return;
    [_points appendBytes:point length:sizeof(point)];
    self.needsDisplay = YES;
}
- (void)mouseDown:(NSEvent *)event { [self invalidate]; [self add:event first:YES]; }
- (void)mouseDragged:(NSEvent *)event { [self add:event first:NO]; }
- (void)mouseUp:(NSEvent *)event { [self add:event first:NO]; [self schedule]; }
- (void)drawRect:(NSRect)dirty {
    NSRect r = self.bounds;
    NSBezierPath *box = [NSBezierPath bezierPathWithRoundedRect:NSInsetRect(r,.5,.5) xRadius:14 yRadius:14];
    [NSColor.textBackgroundColor setFill]; [box fill];
    [NSColor.separatorColor setStroke]; [box stroke];
    NSBezierPath *grid = [NSBezierPath bezierPath];
    CGFloat dashes[] = {5,5};
    [grid setLineDash:dashes count:2 phase:0];
    CGFloat m = NSMidX(r), e = NSMaxX(r)-10;
    [grid moveToPoint:NSMakePoint(m,10)]; [grid lineToPoint:NSMakePoint(m,e)];
    [grid moveToPoint:NSMakePoint(10,m)]; [grid lineToPoint:NSMakePoint(e,m)];
    [grid moveToPoint:NSMakePoint(10,10)]; [grid lineToPoint:NSMakePoint(e,e)];
    [grid moveToPoint:NSMakePoint(10,e)]; [grid lineToPoint:NSMakePoint(e,10)];
    [grid stroke];
    const float *v = _points.bytes;
    NSBezierPath *ink = [NSBezierPath bezierPath];
    ink.lineWidth = 5;
    ink.lineCapStyle = NSLineCapStyleRound;
    ink.lineJoinStyle = NSLineJoinStyleRound;
    for (NSUInteger i=0;i<_points.length/sizeof(float);i+=3) {
        NSPoint p = NSMakePoint(v[i],v[i+1]);
        if (v[i+2]) { [ink moveToPoint:p]; [ink lineToPoint:NSMakePoint(p.x+.01,p.y)]; }
        else [ink lineToPoint:p];
    }
    [NSColor.labelColor setStroke]; [ink stroke];
}
@end

// Background artwork belongs to this preview only. Do not capture the
// editor or decorate other applications behind the real input panel.
@interface PREBackdrop : NSView
@property(nonatomic) PreludeAppearance prefs;
@property(nonatomic) BOOL plain;
@end
@implementation PREBackdrop
- (void)viewDidChangeEffectiveAppearance {
    [super viewDidChangeEffectiveAppearance];
    self.needsDisplay = YES;
}
- (void)drawRect:(NSRect)dirty {
    [NSGraphicsContext saveGraphicsState];
    [[NSBezierPath bezierPathWithRoundedRect:self.bounds xRadius:15 yRadius:15] addClip];
    [NSColor.textBackgroundColor setFill];
    NSRectFill(self.bounds);
    if (!_plain) {
        NSAppearanceName style = [self.effectiveAppearance bestMatchFromAppearancesWithNames:
            @[NSAppearanceNameAqua, NSAppearanceNameDarkAqua]];
        BOOL dark = _prefs.theme == 2 || (!_prefs.theme && [style isEqualToString:NSAppearanceNameDarkAqua]);
        NSString *file = @(pre_scene(_prefs.look,dark));
        NSURL *url = [NSBundle.mainBundle URLForResource:file withExtension:nil subdirectory:@"data/preview"];
        NSImage *image = url ? [[NSImage alloc] initWithContentsOfURL:url] : nil;
        if (image.size.width>0 && image.size.height>0) {
            CGFloat scale = MAX(NSWidth(self.bounds)/image.size.width, NSHeight(self.bounds)/image.size.height);
            CGFloat w = NSWidth(self.bounds)/scale, h = NSHeight(self.bounds)/scale;
            NSRect source = NSMakeRect((image.size.width-w)*.5,(image.size.height-h)*.73,w,h);
            [image drawInRect:self.bounds fromRect:source operation:NSCompositingOperationSourceOver fraction:1];
        }
    }
    [NSGraphicsContext restoreGraphicsState];
}
@end

@interface PRESettings : NSWindowController <NSWindowDelegate, NSTableViewDelegate, NSTableViewDataSource,
                                             NSSearchFieldDelegate, NSApplicationDelegate>
@end
@implementation PRESettings {
    PRECanvas *_page;
    PREInk *_pad;
    NSTextField *_written;
    NSMutableArray<NSButton *> *_characters;
    BOOL _news;
    NSInteger _restricted;
    PRETrial *_trial;
    NSTextField *_status, *_code, *_word;
    NSSearchField *_search;
    NSTableView *_table;
    NSMutableArray<NSArray<NSString *> *> *_display, *_shown;
    PREEntries *_entries;
    NSArray<PREEntry *> *_filteredEntries;
    PREPacks *_packs;
    NSArray<PREPack *> *_filteredPacks;
    NSDictionary<NSString *, NSNumber *> *_prefs;
    NSArray<NSNumber *> *_modes, *_available;
    NSArray<NSString *> *_groups;
    PreEnglish _english;
    NSInteger _index, _tab, _language, _group, _scope, _offset;
    NSNumber *_phraseMode;
    NSString *_pendingCode, *_pendingPhrase;
    BOOL _busy, _queued, _plainSample;
    NSNumber *_lookGroup; // 0 for the built-in looks, then the preset groups
    int _sampleIndex;
    NSString *_componentKey;
    PREBackdrop *_scene;
    PRECardView *_sampleCard;
    NSString *_filter, *_selected, *_message, *_localProgress;
    NSString *_termPack, *_termTitle, *_packFilter;
    NSInteger _termKind;
}
- (instancetype)init {
    NSWindow *w = [[NSWindow alloc] initWithContentRect:NSMakeRect(0, 0, Width, Height)
        styleMask:NSWindowStyleMaskTitled | NSWindowStyleMaskClosable | NSWindowStyleMaskMiniaturizable |
                  NSWindowStyleMaskResizable backing:NSBackingStoreBuffered defer:NO];
    if (!(self = [super initWithWindow:w])) return nil;
    w.title = PRELabel(@"闻弦输入法");
    w.releasedWhenClosed = NO;
    w.contentMinSize = NSMakeSize(680, 480);
    w.delegate = self;
    [w center];
    NSScrollView *scroll = [[NSScrollView alloc] initWithFrame:w.contentView.bounds];
    scroll.autoresizingMask = NSViewWidthSizable | NSViewHeightSizable;
    scroll.hasHorizontalScroller = scroll.hasVerticalScroller = YES;
    scroll.autohidesScrollers = YES;
    _page = [[PRECanvas alloc] initWithFrame:NSMakeRect(0, 0, Width, Height)];
    scroll.documentView = _page;
    w.contentView = scroll;
    _filter = @"";
    _trial = [[PRETrial alloc] initWithFrame:NSMakeRect(Left, 161, Body, 370)];
    __weak PRESettings *s = self;
    _trial.modeChanged = ^{ [s update]; };
    _news = prelude_option(NULL,"announce",-1)==1 && prelude_option(NULL,"seen",-1)<2;
    return self;
}
- (void)windowWillClose:(NSNotification *)note { [NSApp terminate:self]; }
- (void)windowDidResize:(NSNotification *)notification {
    NSScrollView *scroll = (NSScrollView *)self.window.contentView;
    if (![scroll isKindOfClass:NSScrollView.class] || !_page) return;
    NSSize size = scroll.contentSize;
    [_page setFrameSize:NSMakeSize(MAX(Width, size.width), MAX(Height, size.height))];
}
- (BOOL)windowShouldClose:(id)sender {
    if (_localProgress) { _status.stringValue = PRELabel(@"资源校验尚未完成，请稍后再关闭设置。"); return NO; }
    return !_busy || [self confirm:PRELabel(@"仍在获取资源，确认中止并关闭设置？")];
}
- (NSInteger)get:(NSString *)key { return _prefs[key].integerValue; }
- (void)note:(NSString *)message {
    _message = message;
    _status.stringValue = _busy ? (_localProgress ?: PRELabel(@"正在获取资源并校验签名…")) :
        message.length ? message : PRELabel(@"⌃ ⇧ G  切换输入方式        ⌃ ⇧ F10  打开闻弦设置");
}
- (BOOL)confirm:(NSString *)title {
    NSAlert *alert = [NSAlert new]; alert.messageText = title;
    [alert addButtonWithTitle:PRELabel(@"取消")]; [alert addButtonWithTitle:PRELabel(@"确认")];
    return [alert runModal] == NSAlertSecondButtonReturn;
}
- (void)update {
    if (_queued) return;
    _queued = YES;
    dispatch_async(dispatch_get_main_queue(), ^{ self->_queued = NO; [self build]; });
}
- (void)set:(NSString *)key value:(NSInteger)value {
    if (prelude_option(NULL, key.UTF8String, (int)value) != value) {
        [self note:[key hasPrefix:@"cycle."] ? PRELabel(@"请在快捷列表中保留至少一种输入法。") :
               PRELabel(@"未保存，请检查语言资源并保留一种可用输入法。")];
    } else {
        if ([key isEqualToString:@"beta"]) _english = (PreEnglish){0};
        [self note:PRELabel(@"已保存")];
    }
    [self update];
}
- (void)go:(NSInteger)index tab:(NSInteger)tab {
    _news = NO;
    if (_index == Handwriting && index != Handwriting) {
        [_pad clear];
        _pad = nil; _characters = nil; _written = nil;
    }
    if (_index == Start && index != Start) [_trial erase];
    _index = index; _tab = tab; _group = _language = _offset = _scope = 0;
    _selected = nil; _filter = @""; _message = nil;
    _termPack = nil; _termTitle = nil; _packFilter = nil;
    [self update];
}
- (void)act:(NSControl *)sender {
    PREAction action = objc_getAssociatedObject(sender, @selector(act:));
    if (action) action(sender);
}
- (void)bind:(NSControl *)control to:(PREAction)action {
    objc_setAssociatedObject(control, @selector(act:), action, OBJC_ASSOCIATION_COPY_NONATOMIC);
    control.target = self;
    control.action = @selector(act:);
    [_page addSubview:control];
}
- (NSTextField *)label:(NSString *)s x:(CGFloat)x y:(CGFloat)y w:(CGFloat)w size:(CGFloat)size {
    NSTextField *label = [NSTextField labelWithString:s ?: @""];
    label.frame = NSMakeRect(x, y, w, ceil(size*1.6));
    label.font = fitLabel(s, w - 5, size, size > 15 ? NSFontWeightSemibold : NSFontWeightRegular);
    if (label.font.pointSize < size) label.toolTip = s;
    label.lineBreakMode = NSLineBreakByTruncatingTail;
    if (size < 14) label.textColor = NSColor.secondaryLabelColor;
    [_page addSubview:label];
    return label;
}
- (NSButton *)button:(NSString *)title x:(CGFloat)x y:(CGFloat)y w:(CGFloat)width primary:(BOOL)primary
              action:(PREAction)action {
    NSButton *b = [NSButton buttonWithTitle:title target:nil action:nil];
    b.bezelStyle = NSBezelStyleRounded;
    b.font = fitLabel(title, width - 24, 13, NSFontWeightRegular);
    if (b.font.pointSize < 13) b.toolTip = title;
    b.frame = NSMakeRect(x, y, width, 34);
    if (primary) b.bezelColor = NSColor.controlAccentColor;
    [self bind:b to:action]; return b;
}
- (void)toggle:(NSString *)title key:(NSString *)key x:(CGFloat)x y:(CGFloat)y width:(CGFloat)w {
    [self label:title x:x y:y+4 w:w-53 size:14];
    NSSwitch *control = [[NSSwitch alloc] initWithFrame:NSMakeRect(x+w-48, y, 48, 28)];
    control.state = [self get:key] ? NSControlStateValueOn : NSControlStateValueOff;
    control.accessibilityLabel = title;
    if ([key isEqualToString:@"otp"]) control.enabled = [self get:@"clipboard"] != 0;
    if ([@[@"context", @"learn", @"interests", @"phrases"] containsObject:key]) control.enabled = ![self get:@"private"];
    if ([key isEqualToString:@"adaptive"] || [key isEqualToString:@"reviewOnly"])
        control.enabled = [self get:@"learn"] && ![self get:@"private"];
    [self bind:control to:^(NSControl *sender) { [self set:key value:((NSSwitch *)sender).state == NSControlStateValueOn]; }];
}
- (void)toggle:(NSString *)title key:(NSString *)key x:(CGFloat)x y:(CGFloat)y {
    [self toggle:title key:key x:x y:y width:326];
}
- (NSPopUpButton *)picker:(PRERow)names index:(NSInteger)index x:(CGFloat)x y:(CGFloat)y w:(CGFloat)w
                   action:(void (^)(NSInteger))action {
    NSPopUpButton *picker = [[NSPopUpButton alloc] initWithFrame:NSMakeRect(x,y,w,30) pullsDown:NO];
    [picker addItemsWithTitles:names];
    CGFloat points = 13;
    for (NSString *name in names) points = fitLabel(name, w - 28, points, NSFontWeightRegular).pointSize;
    picker.font = [NSFont systemFontOfSize:points];
    if (index >= 0 && index < (NSInteger)names.count) [picker selectItemAtIndex:index];
    [self bind:picker to:^(NSControl *sender) { action(((NSPopUpButton *)sender).indexOfSelectedItem); }];
    return picker;
}
- (void)tabs:(PRERow)names {
    NSSegmentedControl *tabs = [NSSegmentedControl segmentedControlWithLabels:names
        trackingMode:NSSegmentSwitchTrackingSelectOne target:nil action:nil];
    // The Words filter starts at Left + 342. Reserve a gap after its tabs.
    CGFloat width = _index == Prediction ? 168 : _index == Words ? 110 : 130;
    tabs.frame = NSMakeRect(Left, 110, names.count * width, 31);
    CGFloat points = 13;
    for (NSString *label in names) points = fitLabel(label, width - 15, points, NSFontWeightRegular).pointSize;
    tabs.font = [NSFont systemFontOfSize:points];
    tabs.selectedSegment = _tab;
    [self bind:tabs to:^(NSControl *sender) {
        NSInteger index = ((NSSegmentedControl *)sender).selectedSegment;
        if (self->_index == Prediction && index == PRE_PER_METHOD) self->_restricted = [self get:@"default"];
        [self go:self->_index tab:index];
    }];
}

- (void)makeTable:(PRERow)titles widths:(NSArray<NSNumber *> *)widths y:(CGFloat)y h:(CGFloat)h {
    NSScrollView *view = [[NSScrollView alloc] initWithFrame:NSMakeRect(Left, y, Body, h)];
    view.borderType = NSBezelBorder;
    view.hasVerticalScroller = YES;
    view.autohidesScrollers = YES;
    _table = [[NSTableView alloc] initWithFrame:view.bounds];
    _table.usesAlternatingRowBackgroundColors = YES;
    _table.rowHeight = 28;
    _table.style = NSTableViewStyleFullWidth;
    for (NSUInteger i = 0; i < titles.count; i++) {
        NSTableColumn *column = [[NSTableColumn alloc] initWithIdentifier:@(i).stringValue];
        column.title = titles[i]; column.width = widths[i].doubleValue;
        [_table addTableColumn:column];
    }
    _display = [NSMutableArray array];
    _shown = [NSMutableArray array];
    _table.delegate = self; _table.dataSource = self;
    view.documentView = _table;
    [_page addSubview:view];
}
- (NSInteger)numberOfRowsInTableView:(NSTableView *)tableView { return _display.count; }
- (NSView *)tableView:(NSTableView *)tableView viewForTableColumn:(NSTableColumn *)column row:(NSInteger)row {
    if (row < 0 || row >= (NSInteger)_display.count) return nil;
    PRERow cells = _display[row];
    NSInteger i = column.identifier.integerValue;
    if (i < 0 || i >= (NSInteger)cells.count) return nil;
    NSTextField *label = [tableView makeViewWithIdentifier:column.identifier owner:self];
    if (!label) {
        label = [NSTextField labelWithString:@""];
        label.identifier = column.identifier;
        label.lineBreakMode = NSLineBreakByTruncatingTail;
        label.font = [NSFont systemFontOfSize:13];
    }
    label.stringValue = cells[i]; label.toolTip = cells[i];
    label.font = fitLabel(cells[i], column.width - 6, 13, NSFontWeightRegular);
    return label;
}
- (void)selectRow:(NSInteger)n {
    [_table reloadData];
    if (n < 0 || n >= (NSInteger)_display.count) return;
    [_table selectRowIndexes:[NSIndexSet indexSetWithIndex:n] byExtendingSelection:NO];
    [_table scrollRowToVisible:n];
}
- (PRERow)selectedRow {
    NSInteger i = _table.selectedRow;
    if (i >= 0 && i < (NSInteger)_shown.count) return _shown[i];
    [self note:PRELabel(@"请先从列表中选择一项。")];
    return nil;
}
- (void)sample:(NSString *)s mode:(int)mode {
    if (![self get:PREModeKey(@"enable.", mode)] || ![self get:PREModeKey(@"installed.", mode)]) {
        [self note:PRELabel(@"请先在「输入方式」中启用相应输入法。")]; return;
    }
    [self go:Start tab:0];
    [_trial tryMode:mode sample:s];
}
- (void)home {
    if (_news) {
        [self label:PRELabel(@"输入时显示候选，选完自动收起") x:Left+139 y:36 w:371 size:14];
        [self button:PRELabel(@"看看怎么用") x:Left+531 y:27 w:173 primary:NO action:^(NSControl *b){ [self go:Guide tab:0]; }];
        if ([self get:@"seen"] < 2) prelude_option(NULL,"seen",2);
    }
    [_trial.input setPrivacy:PRE_NORMAL];
    NSMutableArray *enabled = [_available mutableCopy];
    int current = _trial.input.state.mode;
    if (current == PRE_ENGLISH) [enabled addObject:@(PRE_ENGLISH)];
    NSMutableArray *names = [NSMutableArray array];
    for (NSNumber *mode in enabled) [names addObject:PRELabel(@(pre_name(mode.intValue)))];
    [self picker:names index:[enabled indexOfObject:@(current)] x:Left y:111 w:170 action:^(NSInteger i) {
        [self->_trial type:PRE_SET_MODE + [enabled[i] intValue] modifiers:0];
        [self.window makeFirstResponder:self->_trial];
    }];
    [self button:PRELabel(@"下一输入法") x:Left+181 y:110 w:132 primary:NO action:^(NSControl *b) {
        [self->_trial type:PRE_NEXT_MODE modifiers:0];
    }];
    [self button:PRELabel(@"切换标点") x:Left+323 y:110 w:113 primary:NO action:^(NSControl *b) {
        [self->_trial type:PRE_PUNCTUATION modifiers:0]; [self.window makeFirstResponder:self->_trial];
    }];
    [self button:PRELabel(@"预测引擎") x:Left+447 y:110 w:136 primary:NO action:^(NSControl *b) {
        [self go:Prediction tab:PRE_GENERAL];
    }];
    [self button:PRELabel(@"清空") x:Left+Body-110 y:110 w:110 primary:NO action:^(NSControl *b) {
        [self->_trial erase]; [self.window makeFirstResponder:self->_trial];
    }];
    [_page addSubview:_trial]; [_trial showState];
    [self label:PRELabel(@"输入示例") x:Left y:546 w:200 size:16];
    NSArray *examples = @[current == PRE_ENGLISH ? @"nihao" : @(pre_mode_info((int)current).example), @"v12.5*4", @"uriyue", @"vvzhu"];
    for (int i = 0; i < 4; ++i) {
        [self button:examples[i] x:Left+i*177 y:579 w:169 primary:i==0 action:^(NSControl *b) {
            [self sample:examples[i] mode:i==0 && current!=PRE_ENGLISH?current:PRE_PINYIN];
        }];
    }
    [self.window makeFirstResponder:_trial];
}
- (void)methods {
    [self makeTable:@[PRELabel(@"顺序"), PRELabel(@"输入方式"), PRELabel(@"状态"), PRELabel(@"快捷切换"), PRELabel(@"语言资源"), PRELabel(@"键盘示例")]
              widths:@[@61,@117,@102,@109,@104,@118] y:110 h:371];
    NSInteger chosen = 0;
    for (NSNumber *number in _modes) {
        int m = number.intValue;
        NSInteger order = [self get:PREModeKey(@"order.", m)];
        BOOL installed = [self get:PREModeKey(@"installed.", m)] != 0;
        if ([_selected isEqualToString:@(pre_code(m))]) chosen = _display.count;
        [_display addObject:@[order ? @(order).stringValue : @"—", PRELabel(@(pre_name(m))),
            !installed ? PRELabel(@"待下载") : !order ? PRELabel(@"已停用") : [self get:@"default"] == m ? PRELabel(@"默认输入法") : PRELabel(@"已启用"),
            !order || !installed ? @"—" : [self get:PREModeKey(@"cycle.", m)] ? PRELabel(@"已加入") : PRELabel(@"跳过"),
            m < 5 ? PRELabel(@"离线可用") : installed ? PRELabel(@"已下载") : PRELabel(@"按需下载"), @(pre_mode_info((int)m).example)]];
        [_shown addObject:@[@(m).stringValue]];
    }
    [self selectRow:chosen];
    NSArray *titles = @[PRELabel(@"启用或停用"), PRELabel(@"设为默认"), PRELabel(@"上移"), PRELabel(@"下移"), PRELabel(@"试打")];
    for (int i = 0; i < 5; ++i) {
        [self button:titles[i] x:Left+i*141 y:496 w:132 primary:i==0 action:^(NSControl *b) {
            PRERow row = [self selectedRow]; if (!row) return;
            int m = row[0].intValue;
            NSString *code = @(pre_code(m));
            self->_selected = code;
            NSString *key = PREModeKey(@"enable.", m);
            if (![self get:PREModeKey(@"installed.", m)]) {
                [self go:Library tab:0]; self->_filter = self->_selected = code;
            } else if (i == 0) [self set:key value:![self get:key]];
            else if (![self get:key]) [self note:PRELabel(@"请先启用这项输入法。")];
            else if (i == 1) [self set:@"default" value:m];
            else if (i == 4) [self sample:@"" mode:m];
            else if (PRECommand(@"move", code, i == 2 ? @"up" : @"down", nil)) [self update];
            else [self note:PRELabel(@"无法更改顺序。")];
        }];
    }
    [self label:PRELabel(@"日文用罗马字，韩文用两套式，俄文用 ЙЦУКЕН 键位。")
              x:Left y:546 w:Body size:13];
    [self button:PRELabel(@"加入或移出快捷切换") x:Left+184 y:583 w:190 primary:NO action:^(NSControl *b) {
        PRERow row = [self selectedRow]; if (!row) return;
        int m = row[0].intValue;
        if (![self get:PREModeKey(@"installed.",m)] || ![self get:PREModeKey(@"enable.",m)]) {
            [self note:PRELabel(@"请先启用此输入法。")]; return;
        }
        self->_selected = @(pre_code(m));
        NSString *key = PREModeKey(@"cycle.",m);
        [self set:key value:![self get:key]];
    }];
    [self button:PRELabel(@"单独设置预测") x:Left+387 y:583 w:174 primary:NO action:^(NSControl *b) {
        PRERow row = [self selectedRow]; if (!row) return;
        self->_restricted = row[0].integerValue;
        [self go:Prediction tab:PRE_PER_METHOD];
    }];
    [self button:PRELabel(@"管理语言包") x:Left y:583 w:170 primary:NO action:^(NSControl *b){ [self go:Library tab:0]; }];
}
- (void)exclusions {
    [self label:PRELabel(@"输入方式") x:Left y:180 w:180 size:16];
    NSMutableArray *names = [NSMutableArray array];
    for (NSNumber *mode in _modes) [names addObject:PRELabel(@(pre_name(mode.intValue)))];
    [self picker:names index:[_modes indexOfObject:@(_restricted)] x:Left+192 y:176 w:240
          action:^(NSInteger i) { self->_restricted = self->_modes[i].integerValue; [self update]; }];
    [self label:PRELabel(@"默认沿用通用设置。打开下方开关可单独停用功能，不影响其他输入方式。")
              x:Left y:225 w:Body size:14];
    [self label:[NSString stringWithFormat:PRELabel(@"在「%@」中停用"), PRELabel(@(pre_name((int)_restricted)))] x:Left y:270 w:Body size:18];
    NSString *code = @(pre_code((int)_restricted));
    NSInteger row = 0;
    for (NSUInteger i=0; i<sizeof(pre_method_limits)/sizeof(pre_method_limits[0]); i++) {
        PreLimit limit = pre_method_limits[i];
        if (limit.pinyinOnly && _restricted!=PRE_PINYIN) continue;
        NSString *key = [NSString stringWithFormat:@"skip.%@.%@", code, @(limit.key)];
        [self toggle:PRELabel(@(limit.label)) key:key x:Left+365*(row%2) y:321+55*(row/2)];
        ++row;
    }
    [self button:PRELabel(@"恢复通用设置") x:Left y:551 w:219 primary:NO action:^(NSControl *b) {
        if ([self confirm:PRELabel(@"仅清除此输入方式的限制，保留个人短语和选词记录。继续吗？")])
            [self set:[@"inherit." stringByAppendingString:code] value:1];
    }];
}
- (void)personalization {
    [self label:PRELabel(@"个性化预测") x:Left y:177 w:Body size:18];
    [self toggle:PRELabel(@"用选词记录优化预测") key:@"learn" x:Left y:225];
    [self toggle:PRELabel(@"跨拼法与前缀匹配") key:@"adaptive" x:Left+365 y:225];
    NSArray<NSNumber *> *hours = @[@0,@1,@6,@24,@168];
    [self label:PRELabel(@"近期选词加权") x:Left y:286 w:156 size:14];
    NSPopUpButton *recent = [self picker:@[PRELabel(@"按频次"),PRELabel(@"1 小时"),PRELabel(@"6 小时"),PRELabel(@"24 小时"),PRELabel(@"7 天")]
          index:[hours indexOfObject:_prefs[@"suggestHours"]] x:Left+162 y:281 w:164
          action:^(NSInteger i) { [self set:@"suggestHours" value:hours[i].integerValue]; }];
    recent.enabled = [self get:@"learn"] && ![self get:@"private"];
    [self button:PRELabel(@"选词记录与训练") x:Left+365 y:279 w:339 primary:NO action:^(NSControl *b) { [self go:Words tab:1]; }];
    NSString *tip = [self get:@"private"] ? PRELabel(@"默认不记录选词。隐私模式下停用上下文、个人记录、自定义短语和剪贴板建议。")
        : recent.enabled && [self get:@"adaptive"] ? PRELabel(@"用 jiagou 选过「加购」后，输入 jg 或 jiag 也能找到。关闭后只匹配相同输入码。")
        : PRELabel(@"启用后仅在本机保存输入方式、编码、选词、改选标记、次数和时间。");
    [self label:tip x:Left y:340 w:Body size:13];
    [self label:PRELabel(@"短语与记录") x:Left y:396 w:Body size:18];
    [self toggle:PRELabel(@"使用兴趣词库") key:@"interests" x:Left y:447];
    [self toggle:PRELabel(@"使用自定义短语") key:@"phrases" x:Left+365 y:447];
    [self button:PRELabel(@"兴趣词库") x:Left y:509 w:220 primary:NO action:^(NSControl *b) { [self go:Library tab:PRE_INTERESTS]; }];
    [self button:PRELabel(@"自定义短语") x:Left+242 y:509 w:220 primary:NO action:^(NSControl *b) { [self go:Words tab:0]; }];
    [self button:PRELabel(@"个人词库") x:Left+484 y:509 w:220 primary:NO action:^(NSControl *b) { [self go:Words tab:2]; }];
}
- (void)prediction {
    [self tabs:@[PRELabel(@"通用设置"), PRELabel(@"个性化"), PRELabel(@"按输入方式")]];
    if (_tab == PRE_PER_METHOD) { [self exclusions]; return; }
    if (_tab == PRE_PERSONALIZATION) { [self personalization]; return; }
    [self label:PRELabel(@"候选与上下文") x:Left y:181 w:369 size:18];
    [self button:PRELabel(@"中文预测资源") x:Left+407 y:176 w:297 primary:NO action:^(NSControl *b) { [self go:Library tab:PRE_MODELS]; }];
    for (NSUInteger i=0; i<sizeof(pre_general_switches)/sizeof(pre_general_switches[0]); i++) {
        PreSwitch item = pre_general_switches[i];
        [self toggle:PRELabel(@(item.label)) key:@(item.key) x:Left+365*(i%2) y:238+61*(i/2)];
    }
    [self label:PRELabel(@"每页候选") x:Left+365 y:486 w:142 size:14];
    [self picker:@[@"3",@"4",@"5",@"6",@"7",@"8",@"9"] index:[self get:@"pageSize"]-3 x:Left+527 y:481 w:164
          action:^(NSInteger i) { [self set:@"pageSize" value:i+3]; }];
    if ([self get:@"private"])
        [self label:PRELabel(@"默认不记录选词。隐私模式下停用上下文、个人记录、自定义短语和剪贴板建议。") x:Left y:547 w:Body size:13];
}
- (NSString *)channel { return [self get:@"beta"] ? @"beta" : @"stable"; }
- (NSString *)family { return _tab == PRE_MODELS ? @"english" : _tab == PRE_INTERESTS ? @"interests" : @"languages"; }
- (void)download:(NSString *)identifier {
    if (_busy) return;
    NSString *channel = self.channel, *family = self.family;
    _busy = YES; [self note:nil];
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY,0), ^{
        PreUpdate result = prelude_sync(NULL, family.UTF8String, channel.UTF8String,
                                        identifier.UTF8String, PREReadPackage, NULL);
        dispatch_async(dispatch_get_main_queue(), ^{
            self->_busy = NO;
            if (result.english.current && [channel isEqualToString:self.channel])
                self->_english = result.english;
            [self note:!result.ok ? PRELabel(@"更新失败，请检查网络、频道和版本。未校验的文件不会安装。") :
                      identifier.length?PRELabel(@"已下载并校验资源。"):PRELabel(@"已校验最新目录。")];
            if (self->_index == Library || self->_index == Methods) [self update];
        });
    });
}
- (void)filterPacks {
    _filteredPacks = [_packs filter:_filter language:_language group:_group ? _groups[_group] : nil scope:_scope];
    NSInteger chosen = 0;
    for (PREPack *p in _filteredPacks) {
        if ([_selected isEqualToString:p.key]) chosen = _display.count;
        NSString *state = PRELabel(p.state);
        if (p.newer) state = [state stringByAppendingString:PRELabel(@" · 可更新")];
        [_display addObject:@[p.title, p.locale, p.group, state, p.version,
                              [NSString stringWithFormat:@"%lu KB", (unsigned long)p.kib]]];
    }
    [self selectRow:chosen];
}
- (PREEntry *)selectedEntry {
    NSInteger i = _table.selectedRow;
    return i >= 0 && i < (NSInteger)_filteredEntries.count ? _filteredEntries[i] : nil;
}
- (void)filterList {
    [_display removeAllObjects];
    if (_index == Library && !_termPack) { [self filterPacks]; return; }
    BOOL terms = _termPack || (_index == Words && _tab == 2);
    NSString *mode = !terms && _language && _language <= (NSInteger)_modes.count ?
        @(pre_code(_modes[_language - 1].intValue)) : nil;
    _filteredEntries = [_entries filter:_filter mode:mode kind:_termPack ? _termKind : 0];
    NSInteger chosen = 0;
    for (PREEntry *r in _filteredEntries) {
        if (terms) {
            [_display addObject:@[r.text, PRELabel(r.label), r.code, r.note]];
        } else {
            if ([_selected isEqualToString:r.recordKey]) chosen = _display.count;
            if (_tab) {
                NSString *state = r.label.length ? PRELabel(r.label) : @"—";
                [_display addObject:@[modeName(r.mode), r.code, r.text, @(r.count).stringValue, state]];
            } else [_display addObject:@[modeName(r.mode), r.code, r.text, @""]];
        }
    }
    [self selectRow:chosen];
}
- (void)controlTextDidChange:(NSNotification *)event {
    if (event.object != _search || _index == Tools) return;
    _filter = _search.stringValue;
    [self filterList];
    [self note:[NSString stringWithFormat:PRELabel(@"%lu 条匹配结果"), (unsigned long)_display.count]];
}
- (void)searchAt:(CGFloat)x y:(CGFloat)y width:(CGFloat)width hint:(NSString *)hint {
    _search = [[NSSearchField alloc] initWithFrame:NSMakeRect(x, y, width, 28)];
    _search.placeholderString = hint;
    _search.stringValue = _filter;
    _search.delegate = self;
    _search.sendsWholeSearchString = YES;
    [self bind:_search to:^(NSControl *control) {
        self->_filter = control.stringValue;
        if (self->_index == Tools) { self->_offset = 0; [self update]; }
        else [self filterList];
    }];
}

- (void)glossary {
    _entries = [[PREEntries alloc] initWithList:@"interests" pack:_termPack];
    [self button:PRELabel(@"返回词库") x:Left y:108 w:128 primary:NO action:^(NSControl *b){
        self->_termPack = nil; self->_termTitle = nil; self->_filter = self->_packFilter;
        self->_packFilter = nil; [self note:nil]; [self update];
    }];
    [self label:_termTitle x:Left+150 y:110 w:Body-150 size:17];
    [self searchAt:Left y:163 width:481 hint:PRELabel(@"搜索词条、读音或释义")];
    [self picker:@[PRELabel(@"全部类型"), PRELabel(@"词语"), PRELabel(@"短语"), PRELabel(@"特殊写法")] index:_termKind x:Left+500 y:162 w:202
          action:^(NSInteger i){ self->_termKind = i; [self filterList]; }];
    [self makeTable:@[PRELabel(@"词条"), PRELabel(@"类型"), PRELabel(@"读音"), PRELabel(@"释义")] widths:@[@161,@75,@135,@280] y:211 h:331];
    [self filterList];
    [self label:_entries.count ? [NSString stringWithFormat:PRELabel(@"共 %lu 条。选中后可复制原文。"),(unsigned long)_entries.count]
                              : PRELabel(@"读取失败，请重新下载此词库。") x:Left y:569 w:369 size:13];
    [self button:PRELabel(@"查看完整释义") x:Left+380 y:564 w:156 primary:NO action:^(NSControl *b) {
        PREEntry *r = [self selectedEntry]; if (!r) return;
        NSAlert *a = [NSAlert new];
        a.messageText = r.text; a.informativeText = [NSString stringWithFormat:@"%@\n\n%@", r.code, r.note];
        [a runModal];
    }];
    [self button:PRELabel(@"复制词条") x:Left+546 y:564 w:155 primary:YES action:^(NSControl *b) {
        PREEntry *r = [self selectedEntry]; if (!r) return;
        NSPasteboard *p = NSPasteboard.generalPasteboard;
        [p clearContents];
        [self note:[p setString:r.text forType:NSPasteboardTypeString]?PRELabel(@"已复制词条。"):PRELabel(@"复制失败。")];
    }];
}
// All selected files are read on a worker while the provider grants access.
// The keyboard only sees the private copy after full validation.
- (void)localResource:(NSString *)operation source:(NSURL *)url part:(NSString *)part {
    if (_busy) return;
    _localProgress = url ? PRELabel(@"正在验证本地资源…") : PRELabel(@"正在恢复内置资源…");
    _busy = YES;
    [self note:nil];
    [self update];
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY,0), ^{
        BOOL scoped = [url startAccessingSecurityScopedResource];
        NSString *base = part ? [NSBundle.mainBundle.resourcePath stringByAppendingPathComponent:@"data"] : nil;
        NSString *result = PRECommand(operation, url.path, part, base);
        if (scoped) [url stopAccessingSecurityScopedResource];
        dispatch_async(dispatch_get_main_queue(), ^{
            self->_localProgress = nil;
            self->_busy = NO;
            NSString *error = [operation hasPrefix:@"style."] ?
                PRELabel(@"未更改样式，请检查文件类型、版本和存储空间。") : PRELabel(@"切换失败，请检查资源和文件权限。");
            [self note:result ? PRELabel(@"已核验并刷新本地资源") : error];
            [self update];
        });
    });
}
- (void)switchPrediction:(NSURL *)folder {
    if (_busy) return;
    NSString *message = folder ? PRELabel(@"请只导入含 prediction.sha256 的可信文件夹。验证通过后会替换整包并重置所有单项选择，保留个人数据。")
                               : PRELabel(@"将移除导入的中文资源包和所有单项替换，保留个人数据。");
    if ([self confirm:message])
        [self localResource:folder ? @"prediction.install" : @"prediction.restore" source:folder part:nil];
}
- (NSURL *)pickResource:(NSString *)title {
    NSOpenPanel *panel = [NSOpenPanel openPanel];
    panel.canChooseDirectories = NO;
    panel.canChooseFiles = YES;
    panel.allowsMultipleSelection = NO;
    panel.title = title;
    return [panel runModal] == NSModalResponseOK && panel.URL.isFileURL ? panel.URL : nil;
}
- (void)predictionComponent:(PRECatalog *)catalog {
    if (!catalog || catalog.selected < 0) return;
    NSInteger selected = catalog.selected;
    NSMutableArray *names = [NSMutableArray array];
    for (PRECatalogItem *entry in catalog.entries)
        [names addObject:[NSString stringWithFormat:@"%@%@ · %@", entry.active ? @"✓  " : @"",
                            PRELabel(entry.title), entry.format]];
    PRECatalogItem *part = catalog.entries[selected];
    [self label:PRELabel(@"单项替换") x:Left y:366 w:128 size:14];
    [self picker:names index:selected x:Left+131 y:365 w:280 action:^(NSInteger i) {
        self->_componentKey = catalog.entries[i].key; [self update];
    }];
    [self button:PRELabel(@"导入") x:Left+426 y:363 w:103 primary:NO action:^(NSControl *b) {
        NSURL *url = [self pickResource:PRELabel(part.title)];
        if (url && [self confirm:PRELabel(@"仅保存所选文件的本机副本。请只使用可信来源的文件。")])
            [self localResource:@"prediction.set" source:url part:part.key];
    }].enabled = !_busy;
    [self button:PRELabel(@"恢复此项") x:Left+542 y:363 w:162 primary:NO action:^(NSControl *b) {
        if ([self confirm:PRELabel(@"使用当前资源包中的版本，保留其他单项设置。")])
            [self localResource:@"prediction.unset" source:nil part:part.key];
    }].enabled = !_busy && part.active;
}
- (void)modelPacks {
    PRECatalog *catalog = [PRECatalog read:@"prediction" preferred:_componentKey];
    NSString *selected = catalog.selectionDigest;
    BOOL bundled = catalog && !selected.length;
    [self label:PRELabel(@"中文预测资源") x:Left y:174 w:Body size:18];
    NSString *summary = bundled ? PRELabel(@"随应用提供") : selected.length == 64 ?
        [NSString stringWithFormat:@"SHA-256  %@…",[selected substringToIndex:12]] : PRELabel(@"无法读取本地配置。请检查文件权限和格式。");
    [self label:summary x:Left y:215 w:Body size:15];
    NSTextField *tip = [NSTextField wrappingLabelWithString:PRELabel(@"选择含 prediction.sha256 的文件夹。切换后，正在输入的内容仍使用原资源。")];
    tip.frame = NSMakeRect(Left,250,Body,44);
    tip.textColor = NSColor.secondaryLabelColor;
    [_page addSubview:tip];
    [self button:PRELabel(@"导入") x:Left y:306 w:172 primary:YES action:^(NSControl *b) {
        if (self->_busy) return;
        NSOpenPanel *panel = [NSOpenPanel openPanel];
        panel.canChooseDirectories = YES;
        panel.canChooseFiles = NO;
        panel.allowsMultipleSelection = NO;
        panel.title = PRELabel(@"中文预测资源");
        if ([panel runModal] == NSModalResponseOK && panel.URL.isFileURL)
            [self switchPrediction:panel.URL];
    }].enabled = !_busy;
    [self button:PRELabel(@"恢复内置版") x:Left+195 y:306 w:174 primary:NO action:^(NSControl *b) {
        [self switchPrediction:nil];
    }].enabled = !_busy && !bundled;

    [self predictionComponent:catalog];
    if (!_english.current) _english = prelude_english_status(NULL);
    [self label:PRELabel(@"英语 · 词库、候选预测和按键模型") x:Left y:431 w:Body size:18];
    NSString *current = !_english.current || _english.damaged ? PRELabel(@"正在使用离线资源，请检查更新") :
        !_english.downloaded ? PRELabel(@"随应用分发的离线版") : [PRELabel(@"已安装 v") stringByAppendingString:@(_english.current).stringValue];
    [self label:current x:Left y:473 w:Body size:15];
    [self label:!_english.checked ? PRELabel(@"点击「检查更新」查看当前频道版本。") :
        _english.available ? [NSString stringWithFormat:PRELabel(@"频道版本   v%@   %@"), @(_english.available),
        _english.compatible ? @"" : PRELabel(@"不兼容或低于已安装版本")] : PRELabel(@"此频道没有更新。")
              x:Left y:514 w:Body size:14];
    [self picker:@[PRELabel(@"稳定频道"), PRELabel(@"测试频道")] index:[self get:@"beta"] x:Left y:569 w:139
          action:^(NSInteger i) { [self set:@"beta" value:i]; }];
    [self button:PRELabel(@"检查更新") x:Left+155 y:567 w:136 primary:NO
          action:^(NSControl *b){ [self download:nil]; }].enabled = !_busy;
    [self button:PRELabel(@"下载并安装") x:Left+307 y:567 w:172 primary:YES
          action:^(NSControl *b){ [self download:@"en"]; }].enabled = !_busy;
    [self button:PRELabel(@"恢复内置版") x:Left+495 y:567 w:174 primary:NO action:^(NSControl *b){
        if (self->_busy || ![self confirm:PRELabel(@"删除下载的英语资源并恢复离线版？")]) return;
        [self note:PRECommand(@"english.restore",nil,nil,nil)?PRELabel(@"已恢复内置版。"):PRELabel(@"恢复失败。")];
        self->_english = (PreEnglish){0}; [self update];
    }].enabled = !_busy;
}
- (void)library {
    if (_termPack) { [self glossary]; return; }
    [self tabs:@[PRELabel(@"语言包"), PRELabel(@"兴趣词库"), PRELabel(@"预测模型")]];
    if (_tab == PRE_MODELS) { [self modelPacks]; return; }
    [self picker:@[PRELabel(@"稳定频道"), PRELabel(@"测试频道")] index:[self get:@"beta"] x:Left+412 y:110 w:139
          action:^(NSInteger i) { [self set:@"beta" value:i]; }];
    [self button:PRELabel(@"检查更新") x:Left+564 y:108 w:136 primary:YES
          action:^(NSControl *b){ [self download:nil]; }].enabled = !_busy;
    _packs = [[PREPacks alloc] initWithFamily:self.family channel:self.channel languageGroup:PRELabel(@"语言包")];
    NSMutableOrderedSet *groups = [NSMutableOrderedSet orderedSetWithObject:PRELabel(@"全部分类")];
    for (PREPack *p in _packs.items) [groups addObject:p.group];
    _groups = groups.array;
    if (_group >= (NSInteger)_groups.count) _group = 0;
    [self searchAt:Left y:163 width:213 hint:PRELabel(@"搜索名称、分类或语言")];
    [self picker:@[PRELabel(@"全部语言"), PRELabel(@"中文"), @"English", @"日本語", @"한국어", @"Español", @"Français",
        @"Deutsch", @"Português", @"Русский"] index:_language x:Left+223 y:162 w:146
        action:^(NSInteger i){ self->_language = i; [self filterList]; }];
    [self picker:_groups index:_group x:Left+378 y:162 w:170 action:^(NSInteger i){
        self->_group = i; [self filterList];
    }];
    [self picker:@[PRELabel(@"全部状态"), PRELabel(@"已下载"), PRELabel(@"可更新")] index:_scope x:Left+559 y:162 w:145
          action:^(NSInteger i){ self->_scope = i; [self filterList]; }];
    [self makeTable:@[PRELabel(@"名称"), PRELabel(@"语言"), PRELabel(@"分类"), PRELabel(@"状态"), PRELabel(@"版本"), PRELabel(@"大小")]
              widths:@[@189,@73,@98,@112,@80,@81] y:211 h:292];
    [self filterList];
    [self label:!_packs ? PRELabel(@"无法读取目录，请重新检查更新。") : !_packs.items.count ? PRELabel(@"没有本地目录，请选择频道后检查更新。") :
        PRELabel(@"下载语言后可在「输入方式」中启用。停用会保留文件，删除后可以重新下载。") x:Left y:519 w:Body size:13];
    NSArray *titles = @[PRELabel(@"下载或更新"), PRELabel(@"启用"), PRELabel(@"停用"), PRELabel(@"删除"), PRELabel(@"详细信息"), PRELabel(@"查看词条")];
    CGFloat step = _tab ? 118 : 142;
    for (int i = 0; i < (_tab ? 6 : 5); i++) {
        [self button:titles[i] x:Left+i*step y:564 w:step-9 primary:i==0 action:^(NSControl *b){
            NSInteger selected = self->_table.selectedRow;
            if (selected < 0 || selected >= (NSInteger)self->_filteredPacks.count) {
                [self note:PRELabel(@"请先从列表中选择一项。")]; return;
            }
            PREPack *r = self->_filteredPacks[selected];
            self->_selected = r.key;
            if (i == 5) {
                if (!r.installed) { [self note:PRELabel(@"请先下载选中的词库。")]; return; }
                self->_termPack = r.key; self->_termTitle = r.title; self->_termKind = 0;
                self->_packFilter = self->_filter; self->_filter = @"";
                [self note:nil]; [self update]; return;
            }
            if (i == 4) {
                NSAlert *a = [NSAlert new];
                a.messageText = r.title;
                a.informativeText = [NSString stringWithFormat:@"%@\n\n%@   %@   %@\n%@",
                    r.summary, r.key, r.locale, r.group, r.count ? [@(r.count).stringValue stringByAppendingString:PRELabel(@" 个词条")] : @""];
                [a runModal]; return;
            }
            if (self->_busy) return;
            if (i == 0) {
                if (r.available) [self download:r.key];
                else [self note:PRELabel(@"此频道没有可安装的版本。")];
                return;
            }
            if (!r.installed) { [self note:PRELabel(@"请先下载此资源。")]; return; }
            if (i == 3 && ![self confirm:[NSString stringWithFormat:PRELabel(@"从本机删除「%@」？"), r.title]]) return;
            NSString *op = i == 1 ? @"packs.enable" : i == 2 ? @"packs.disable" : @"packs.delete";
            [self note:PRECommand(op, self.family, r.key, self.channel)?PRELabel(@"已更新资源状态。"):PRELabel(@"操作未完成，请保留一种可用的输入方式。")];
            [self update];
        }];
    }
}
- (void)transfer:(BOOL)export kind:(NSString *)kind {
    NSSavePanel *dialog = export ? NSSavePanel.savePanel : NSOpenPanel.openPanel;
    dialog.allowedContentTypes = @[[UTType typeWithFilenameExtension:@"tsv"]];
    if (export) dialog.nameFieldStringValue = [NSString stringWithFormat:@"prelude-%@.tsv",kind];
    if (dialog.runModal != NSModalResponseOK) return;
    if (export) {
        NSString *tsv = PRECommand([kind stringByAppendingString:@".list"], nil, nil, nil);
        BOOL ok = [tsv writeToURL:dialog.URL atomically:YES encoding:NSUTF8StringEncoding error:NULL];
        [self note:ok ? PRELabel(@"已导出本页数据。") : PRELabel(@"导出失败，请检查文件权限。")];
    } else {
        NSFileHandle *file = [NSFileHandle fileHandleForReadingFromURL:dialog.URL error:NULL];
        NSData *bytes = [file readDataUpToLength:(8 << 20)+1 error:NULL];
        [file closeAndReturnError:NULL];
        if (!bytes.length || bytes.length > (8 << 20) || memchr(bytes.bytes, 0, bytes.length)) {
            [self note:PRELabel(@"请选择有效的 UTF-8 TSV 文件，大小不能超过 8 MB。")]; return;
        }
        NSString *tsv = [[NSString alloc] initWithData:bytes encoding:NSUTF8StringEncoding];
        if (!tsv.length) { [self note:PRELabel(@"无法读取 UTF-8 文件。")]; return; }
        if ([kind isEqualToString:@"words"]) {
            PREWordPreview *preview = [PREWordPreview inspect:tsv];
            if (!preview) { [self note:PRELabel(@"请检查词库格式、校验值和版本，最大 512 KB。")]; return; }
            NSString *prompt = [NSString stringWithFormat:PRELabel(@"导入个人词库 v%@ · %@ 词？\n%@\n\n本机会替换已导入的个人词库，保留内置词库和选词记录。请只导入可信文件。\n校验值 %@…"),
                @(preview.version),@(preview.count),preview.sample,[preview.digest substringToIndex:12]];
            if (![self confirm:prompt]) return;
            if (!PRECommand(@"words.import",tsv,preview.approval,nil)) { [self note:PRELabel(@"导入失败，原词库保持不变。")]; return; }
            self->_filter = @""; [self note:PRELabel(@"已载入个人词库。")]; [self update]; return;
        }
        if (![self confirm:PRELabel(@"将条目与本机数据合并？重复导入不会累加次数。")]) return;
        if (!PRECommand([kind stringByAppendingString:@".import"], tsv, nil, nil)) {
            [self note:PRELabel(@"导入失败，请检查列数、语言或编码。")]; return;
        }
        [self note:PRELabel(@"已合并条目。")]; [self update];
    }
}
- (void)personalDictionary {
    _entries = [[PREEntries alloc] initWithList:@"words" pack:nil];
    BOOL loaded = _entries.version != 0;
    [self searchAt:Left+398 y:111 width:306 hint:PRELabel(@"搜索词条、拼音或权重")];
    [self label:loaded ? [NSString stringWithFormat:PRELabel(@"个人词库 v%@ · %@ 词"),@(_entries.version),@(_entries.count)] :
        _entries ? PRELabel(@"尚未导入个人词库") : PRELabel(@"词库损坏，请移除本机副本并重新导入。") x:Left y:169 w:365 size:16];
    if (loaded) [self toggle:PRELabel(@"参与拼音预测") key:@"wordPack" x:Left+365 y:162];
    [self label:PRELabel(@"导入与 Android 通用的 PreludeWords1 文件。最多 5,000 词、512 KB。再次导入更高版本即可更新。")
         x:Left y:209 w:Body size:13];
    [self makeTable:@[PRELabel(@"词条"),PRELabel(@"类型"),PRELabel(@"拼音"),PRELabel(@"权重")] widths:@[@184,@72,@263,@108] y:253 h:295];
    [self filterList];
    for (int i=0;i<2;++i) {
        [self button:i ? PRELabel(@"导出词库") : loaded ? PRELabel(@"更新词库") : PRELabel(@"导入词库") x:Left+177*i y:570 w:167 primary:i==0
              action:^(NSControl *b){ [self transfer:i!=0 kind:@"words"]; }].enabled = !i || loaded;
    }
    [self button:PRELabel(@"复制词条") x:Left+354 y:570 w:167 primary:NO action:^(NSControl *b){
        PREEntry *r = [self selectedEntry]; if (!r) return;
        NSPasteboard *p = NSPasteboard.generalPasteboard;
        [p clearContents];
        [self note:[p setString:r.text forType:NSPasteboardTypeString]?PRELabel(@"已复制词条。"):PRELabel(@"复制失败。")];
    }].enabled = loaded;
    [self button:PRELabel(@"移除词库") x:Left+531 y:570 w:167 primary:NO action:^(NSControl *b){
        if (![self confirm:PRELabel(@"从本机移除个人词库？原始文件、个人短语和记录会保留。")]) return;
        self->_filter = @"";
        [self note:PRECommand(@"words.clear",nil,nil,nil)?PRELabel(@"已移除本机副本。"):PRELabel(@"无法移除词库。")];
        [self update];
    }].enabled=loaded || !_entries;
}
- (void)trainingControls {
    BOOL learning = [self get:@"learn"] && ![self get:@"private"];
    BOOL hasEntries = _entries.approved > 0;
    [self toggle:PRELabel(@"仅使用已训练的记录") key:@"reviewOnly" x:Left y:160 width:283];
    [self label:PRELabel(@"自动训练") x:Left+298 y:164 w:126 size:13];
    NSArray<NSNumber *> *days = @[@0,@1,@7,@30];
    [self picker:@[PRELabel(@"仅手动"),PRELabel(@"1 天"),PRELabel(@"7 天"),PRELabel(@"30 天")]
        index:[days indexOfObject:_prefs[@"trainDays"]] x:Left+427 y:159 w:116
        action:^(NSInteger i){ [self set:@"trainDays" value:days[i].integerValue]; }].enabled = learning;
    [self button:PRELabel(@"立即训练") x:Left+555 y:155 w:149 primary:YES action:^(NSControl *sender){
        BOOL ok = PRECommand(@"history.train",nil,nil,nil) != nil;
        [self note:ok ? PRELabel(@"已更新个人预测模型") : PRELabel(@"请检查选词记录、学习开关和文件权限。")];
        [self update];
    }].enabled = learning && hasEntries;
    NSString *state = PRELabel(@"请检查选词记录、学习开关和文件权限。");
    if (_entries) {
        state = [NSString stringWithFormat:@"%@  %@ / %@", PRELabel(@"已训练"),@(_entries.trained),@(_entries.approved)];
        if (_entries.trainedAt > 0) {
            NSDate *when = [NSDate dateWithTimeIntervalSince1970:_entries.trainedAt];
            NSString *date = [NSDateFormatter localizedStringFromDate:when dateStyle:NSDateFormatterShortStyle timeStyle:NSDateFormatterShortStyle];
            state = [state stringByAppendingFormat:@"    ·    %@  %@",PRELabel(@"上次训练"),date];
        }
    }
    if (!learning) state = PRELabel(@"当前未开启学习。可以在「预测引擎」中启用，或在此删除旧记录。");
    [self label:state x:Left y:207 w:535 size:13];
    [self button:PRELabel(@"重置训练") x:Left+555 y:198 w:149 primary:NO action:^(NSControl *sender){
        if (![self confirm:PRELabel(@"清除训练授权和权重，保留选词记录？")]) return;
        if (!PRECommand(@"history.reset",nil,nil,nil)) [self note:PRELabel(@"操作未完成，请检查文件和权限。")];
        [self update];
    }].enabled = hasEntries || !_entries;
    [self makeTable:@[PRELabel(@"输入方式"),PRELabel(@"编码"),PRELabel(@"内容"),PRELabel(@"次数"),PRELabel(@"训练")]
        widths:@[@120,@146,@205,@62,@120] y:244 h:211];
    for (int i=0; i<2; ++i) {
        [self button:i ? PRELabel(@"移出训练") : PRELabel(@"加入训练") x:Left+i*146 y:467 w:136 primary:NO action:^(NSControl *sender){
            PREEntry *r = [self selectedEntry]; if (!r) return;
            self->_selected = r.recordKey;
            NSString *result = PRECommand(i ? @"history.revoke" : @"history.approve",r.mode,r.code,r.text);
            [self note:result ? PRELabel(@"已保存") : PRELabel(@"请检查选词记录、学习开关和文件权限。")];
            [self update];
        }].enabled = i ? hasEntries : learning && _entries.count > 0;
    }
    [self label:PRELabel(@"周期到期后，下次确认选词时更新。") x:Left+298 y:475 w:406 size:13];
}
- (void)words {
    [self tabs:@[PRELabel(@"自定义短语"),PRELabel(@"选词记录"),PRELabel(@"个人词库")]];
    if (_tab==2) { [self personalDictionary]; return; }
    NSString *kind = _tab ? @"history" : @"phrases";
    _entries = [[PREEntries alloc] initWithList:kind pack:nil];
    if (!_entries) [self note:PRELabel(@"本地数据格式错误，请检查原始文件。")];
    NSMutableArray *modes = [NSMutableArray array];
    for (NSNumber *m in _modes) [modes addObject:PRELabel(@(pre_name(m.intValue)))];
    [self picker:[@[PRELabel(@"全部输入方式")] arrayByAddingObjectsFromArray:modes] index:_language
            x:Left+342 y:110 w:152 action:^(NSInteger i){self->_language = i; [self filterList];}];
    [self searchAt:Left+509 y:111 width:195 hint:PRELabel(@"搜索编码或短语")];
    if (_tab) {
        [self trainingControls];
    } else {
        if (!_phraseMode || ![_modes containsObject:_phraseMode]) _phraseMode = _modes.firstObject;
        [self picker:modes index:[_modes indexOfObject:_phraseMode] x:Left y:164 w:139
              action:^(NSInteger i){ self->_phraseMode = self->_modes[i]; }];
        _code = [NSTextField textFieldWithString:_pendingCode ?: @""];
        _code.frame = NSMakeRect(Left+150,166,141,25);
        _code.placeholderString = PRELabel(@"编码，如 wxsr");
        _word = [NSTextField textFieldWithString:_pendingPhrase ?: @""];
        _word.frame = NSMakeRect(Left+303,166,280,25);
        _word.placeholderString = PRELabel(@"短语，如 闻弦输入法");
        [_page addSubview:_code]; [_page addSubview:_word];
        [self button:PRELabel(@"添加") x:Left+596 y:160 w:105 primary:YES action:^(NSControl *b){
            NSString *code = @(pre_code(self->_phraseMode.intValue));
            NSString *saved = PRECommand(@"phrases.save", code, self->_code.stringValue, self->_word.stringValue);
            if (!saved) {
                [self note:PRELabel(@"无法保存，请检查输入方式、简码和短语")]; return;
            }
            self->_selected = saved;
            self->_code.stringValue = @""; self->_word.stringValue = @"";
            self->_language = 0; self->_filter = @"";
            [self note:PRELabel(@"已添加短语。")]; [self update];
        }];
    }
    if (!_tab) [self makeTable:@[PRELabel(@"输入方式"),PRELabel(@"编码"),PRELabel(@"内容"),@""]
                       widths:@[@124,@192,@289,@55] y:214 h:293];
    [self filterList];
    [self label:[NSString stringWithFormat:PRELabel(@"本机共 %lu 条。导入会合并条目，导出包含本页全部输入方式。"),(unsigned long)_entries.count]
        x:Left y:521 w:Body size:13];
    NSArray *titles = @[PRELabel(@"导入 TSV"),PRELabel(@"导出 TSV"),PRELabel(@"移除选中"),PRELabel(@"清空本页")];
    for (int i = 0; i < 4; ++i) {
        [self button:titles[i] x:Left+i*178 y:565 w:169 primary:NO action:^(NSControl *sender){
            if (i < 2) { [self transfer:i == 1 kind:kind]; return; }
            NSString *result;
            if (i == 2) {
                PREEntry *r = [self selectedEntry]; if (!r) return;
                result = PRECommand([kind stringByAppendingString:@".remove"],r.mode,r.code,r.text);
            } else {
                if (![self confirm:self->_tab?PRELabel(@"清空所有输入方式的本地选词记录？无法撤销。"):PRELabel(@"清空所有自定义短语？无法撤销。")]) return;
                result = PRECommand([kind stringByAppendingString:@".clear"],nil,nil,nil);
            }
            [self note:result ? PRELabel(@"已移除。") : PRELabel(@"移除失败。")]; [self update];
        }];
    }
}

- (void)pickSample:(PREButton *)sender {
    int hit = sender.key == PRE_PAGE_DOWN ? PRE_NEXT_HIT :
              sender.key == PRE_PAGE_UP ? PRE_PREV_HIT : (int)sender.tag;
    PREState *state = _trial.input.state;
    int next = pre_sample_move(_sampleIndex, state.appearance.vertical ? 3 : state.pageSize, hit);
    if (next == _sampleIndex) return;
    _sampleIndex = next;
    [self showSample];
}
- (void)showSample {
    [_sampleCard removeFromSuperview];
    PREState *state = _trial.input.state;
    PREState *sample = [PREState sampleWithAppearance:state.appearance language:(int)[self get:@"uiLanguage"]
        pageSize:(state.appearance.vertical ? 3 : state.pageSize) index:_sampleIndex];
    _sampleCard = [[PRECardView alloc] initWithState:sample width:Body-34 height:NSHeight(_scene.frame)-24
                                               target:self action:@selector(pickSample:)];
    [_sampleCard setFrameOrigin:NSMakePoint(Left+(Body-NSWidth(_sampleCard.frame))/2, 100+(NSHeight(_scene.frame)-NSHeight(_sampleCard.frame))/2)];
    [_page addSubview:_sampleCard];
    if (state.appearance.look != 3) {
        NSShadow *shadow = [NSShadow new];
        shadow.shadowBlurRadius = 9;
        shadow.shadowOffset = NSMakeSize(0, -3);
        shadow.shadowColor = [NSColor colorWithWhite:0 alpha:.23];
        _sampleCard.wantsLayer = YES;
        _sampleCard.shadow = shadow;
    }
}
- (void)changeStyle:(NSString *)operation key:(NSString *)key {
    if (!PRECommand(operation,key,nil,nil))
        [self note:PRELabel(@"未更改样式，请检查文件类型、版本和存储空间。")];
    [self update];
}
- (BOOL)styleSelector {
    PRECatalog *table = [PRECatalog read:@"style" preferred:nil];
    NSArray<PRECatalogItem *> *entries = table.entries;
    NSMutableArray *names = [NSMutableArray arrayWithObject:PRELabel(@"内置样式")];
    NSInteger current = table ? table.selected + 1 : 0;
    for (PRECatalogItem *entry in entries)
        [names addObject:[NSString stringWithFormat:@"%@ · v%lu · %@", entry.title,
                            (unsigned long)entry.version, entry.key]];
    CGFloat y = current ? 449 : 360;
    if (current) [self label:PRELabel(@"样式扩展") x:Left y:y+2 w:139 size:14];
    else {
        // Built-in looks and each preset group share the two rows of buttons below.
        const int look = (int)[self get:@"look"];
        NSMutableArray *groups = [NSMutableArray arrayWithObject:PRELabel(@"内置样式")];
        for (size_t i=0; i<sizeof(pre_preset_groups)/sizeof(*pre_preset_groups); ++i)
            [groups addObject:[NSString stringWithFormat:@"%@ · %@", PRELabel(@"风格预设"), PRELabel(@(pre_preset_groups[i]))]];
        if (!_lookGroup) _lookGroup = pre_is_preset(look) ? @(pre_preset(look)->group+1) : @0;
        [self picker:groups index:_lookGroup.integerValue x:Left y:y w:222 action:^(NSInteger i) {
            self->_lookGroup = @(i); [self update];
        }];
        names[0] = PRELabel(@"样式扩展");
    }
    [self picker:names index:current x:Left+(current ? 142 : 233) y:y w:current ? 272 : 200 action:^(NSInteger i) {
        if (i) [self changeStyle:@"style.activate" key:entries[i-1].key];
        else [self changeStyle:@"style.pause" key:nil];
    }].enabled = !_busy && entries.count;
    [self button:PRELabel(@"导入样式") x:Left+(current ? 430 : 444) y:y-2 w:current ? 151 : 140 primary:NO action:^(NSControl *b) {
        NSURL *url = [self pickResource:PRELabel(@"导入样式")];
        if (url) [self localResource:@"style.install" source:url part:nil];
    }].enabled = !_busy && table;
    [self button:table ? PRELabel(@"删除") : PRELabel(@"清空") x:Left+594 y:y-2 w:110 primary:NO action:^(NSControl *b) {
        if (![self confirm:table ? PRELabel(@"移除样式？") : PRELabel(@"清空损坏的扩展库？")]) return;
        if (table && current) [self changeStyle:@"style.remove" key:entries[current-1].key];
        else if (!table) [self changeStyle:@"style.reset" key:nil];
    }].enabled = !_busy && (current || !table);
    return current > 0;
}
- (void)looks {
    [_trial.input setPrivacy:PRE_NORMAL];
    BOOL custom = [self styleSelector];
    _scene = [[PREBackdrop alloc] initWithFrame:NSMakeRect(Left,100,Body,custom ? 331 : 243)];
    _scene.prefs = _trial.input.state.appearance;
    _scene.plain = _plainSample;
    [_page addSubview:_scene];
    [self showSample];
    [self button:_plainSample?PRELabel(@"配套背景"):PRELabel(@"纯色背景") x:Left+588 y:23 w:116 primary:NO action:^(NSControl *b) {
        self->_plainSample = !self->_plainSample;
        self->_scene.plain = self->_plainSample;
        self->_scene.needsDisplay = YES;
        ((NSButton *)b).title = self->_plainSample ? PRELabel(@"配套背景") : PRELabel(@"纯色背景");
    }];
    const int looks = sizeof(pre_looks)/sizeof(*pre_looks);
    const int columns = _lookGroup.integerValue ? 4 : 6, step = Body / columns;
    for (int i = 0, slot = 0; !custom && i < looks; ++i) {
        if (_lookGroup.integerValue != (pre_is_preset(i) ? pre_preset(i)->group+1 : 0)) continue;
        [self button:PRELabel(@(pre_looks[i].name)) x:Left+step*(slot%columns) y:408+39*(slot/columns) w:step-5
             primary:[self get:@"look"]==i action:^(NSControl *b) { [self set:@"look" value:i]; }];
        ++slot;
    }
    NSMutableArray *swatches = [NSMutableArray arrayWithObject:PRELabel(@"推荐强调色")];
    for (int i = 0; i < 16; ++i) [swatches addObject:PRELabel(@(pre_swatches[i].name))];
    if (!custom) [self picker:swatches index:[self get:@"accent"] x:Left y:500 w:193
          action:^(NSInteger i) { [self set:@"accent" value:i]; }].enabled = !pre_is_preset((int)[self get:@"look"]);
    [self picker:@[PRELabel(@"跟随系统"),PRELabel(@"浅色"),PRELabel(@"深色")] index:[self get:@"theme"] x:Left+208 y:500 w:172
          action:^(NSInteger i) { [self set:@"theme" value:i]; }];
    NSMutableArray *sizes = [NSMutableArray array];
    for (int i=10; i<=22; ++i) [sizes addObject:[NSString stringWithFormat:@"%d pt",i]];
    [self label:PRELabel(@"候选字号") x:Left+416 y:505 w:94 size:14];
    [self picker:sizes index:[self get:@"fontSize"]-10 x:Left+515 y:500 w:123
          action:^(NSInteger i) { [self set:@"fontSize" value:i+10]; }];
    if (!custom) [self toggle:PRELabel(@"按样式记住颜色") key:@"rememberAccent" x:Left y:564 width:219];
    [self toggle:PRELabel(@"竖向排列候选词") key:@"vertical" x:Left+241 y:564 width:219];
    if (!custom) [self toggle:PRELabel(@"减少装饰") key:@"quiet" x:Left+482 y:564 width:219];
}
- (void)tools {
    NSArray *names = @[PRELabel(@"表情"),PRELabel(@"人物"),PRELabel(@"情感与爱心"),PRELabel(@"动物与自然"),PRELabel(@"食物与饮料"),PRELabel(@"旅行与地点"),
                       PRELabel(@"活动"),PRELabel(@"物品"),PRELabel(@"符号"),PRELabel(@"旗帜"),PRELabel(@"颜文字"),PRELabel(@"常用符号")];
    [self picker:names index:_group x:Left y:112 w:200 action:^(NSInteger i) {
        self->_group = i; self->_filter = @""; self->_offset = 0; [self update];
    }];
    [self searchAt:Left+214 y:112 width:330 hint:PRELabel(@"输入 zhu、pig 或单个汉字")];
    [self button:PRELabel(@"搜索") x:Left+555 y:109 w:142 primary:YES action:^(NSControl *b) {
        self->_filter = self->_search.stringValue; self->_offset = 0; [self update];
    }];
    NSString *key = _filter.length ? _filter : _group == 10 ? @"ywz" : _group == 11 ? @"fh" :
        [NSString stringWithFormat:@"emoji%ld",(long)_group+1];
    NSArray<NSString *> *items = [_trial.input assist:key];
    NSInteger n = _group == 10 ? 4 : 9, step = n * 7;
    NSInteger pages = MAX(1, ((NSInteger)items.count+step-1)/step);
    _offset = MAX(0,MIN(pages-1,_offset));
    for (NSInteger i = 0; i < step && _offset*step+i < (NSInteger)items.count; ++i) {
        NSString *item = items[_offset*step+i];
        NSButton *button = [self button:item x:Left+(i%n)*(Body/n) y:169+(i/n)*52 w:Body/n-6 primary:NO action:^(NSControl *b){
            NSPasteboard *p = NSPasteboard.generalPasteboard;
            [p clearContents];
            [self note:[p setString:item forType:NSPasteboardTypeString]?PRELabel(@"已复制。"):PRELabel(@"复制失败。")];
        }];
        button.bezelStyle = NSBezelStyleRegularSquare;
        button.font = [NSFont systemFontOfSize:n==4?15:23];
        [button setFrameSize:NSMakeSize(Body/n-6,45)];
    }
    if (!items.count) [self label:PRELabel(@"没有匹配的表情。输入一个汉字可以在下方查看读音。")
                                x:Left y:207 w:Body size:14];
    [self button:PRELabel(@"上一页") x:Left y:555 w:110 primary:NO action:^(NSControl *b){
        --self->_offset; [self update];
    }].enabled = _offset > 0;
    [self label:[NSString stringWithFormat:@"%ld / %ld",(long)_offset+1,(long)pages] x:Left+131 y:561 w:80 size:14];
    [self button:PRELabel(@"下一页") x:Left+217 y:555 w:110 primary:NO action:^(NSControl *b){
        ++self->_offset; [self update];
    }].enabled = _offset+1 < pages;
    if (_filter.length) {
        NSString *reading = [_trial.input assist:[@"reading:" stringByAppendingString:_filter]].firstObject;
        if (reading.length) [self label:[NSString stringWithFormat:@"%@   %@",_filter,reading] x:Left+385 y:557 w:310 size:17];
    }
}
- (void)refreshInk {
    for (NSUInteger i = 0; i<_characters.count; ++i) {
        NSButton *button = _characters[i];
        PREInkCandidate *row = i<_pad.choices.count ? _pad.choices[i] : nil;
        button.enabled = row != nil;
        NSString *word = row.text ?: @"";
        NSString *hint = [self get:@"readings"] ? row.reading : nil;
        NSMutableParagraphStyle *center = [NSMutableParagraphStyle new];
        center.alignment = NSTextAlignmentCenter;
        NSMutableAttributedString *s = [[NSMutableAttributedString alloc] initWithString:word
            attributes:@{NSFontAttributeName:[NSFont systemFontOfSize:26],
                         NSForegroundColorAttributeName:i ? NSColor.labelColor : NSColor.controlAccentColor,
                         NSParagraphStyleAttributeName:center}];
        if (hint.length) [s appendAttributedString:[[NSAttributedString alloc]
            initWithString:[@"\n" stringByAppendingString:hint]
            attributes:@{NSFontAttributeName:[NSFont systemFontOfSize:12],
                         NSForegroundColorAttributeName:NSColor.secondaryLabelColor,
                         NSParagraphStyleAttributeName:center}]];
        button.attributedTitle = s;
        button.accessibilityLabel = s.string;
    }
    _written.stringValue = _pad.output;
}
- (void)handwriting {
    if (!_pad) {
        _pad = [[PREInk alloc] initWithFrame:NSMakeRect(Left,116,338,338)];
        _pad.input = _trial.input;
        __weak PRESettings *weak = self;
        _pad.changed = ^{ [weak refreshInk]; };
    }
    [_page addSubview:_pad];
    _characters = [NSMutableArray array];
    for (NSUInteger i=0; i<12; ++i) {
        CGFloat x = Left + 362 + 116*(i%3), y = 116 + 86*(i/3);
        NSButton *b = [self button:@"" x:x y:y w:108 primary:NO action:^(NSControl *sender) {
            if (i>=self->_pad.choices.count) return;
            if (self->_pad.output.length>=256) { [self note:PRELabel(@"已满 256 个字，请先复制并清空。")]; return; }
            self->_pad.output = [self->_pad.output stringByAppendingString:self->_pad.choices[i].text];
            [self->_pad clear];
        }];
        b.bezelStyle = NSBezelStyleRegularSquare;
        b.frame = NSMakeRect(x,y,108,80);
        b.cell.wraps = YES;
        [_characters addObject:b];
    }
    [self button:PRELabel(@"撤一笔") x:Left y:474 w:140 primary:NO action:^(NSControl *b){ [self->_pad undoStroke]; }];
    [self button:PRELabel(@"重写") x:Left+153 y:474 w:130 primary:NO action:^(NSControl *b){ [self->_pad clear]; }];
    [self toggle:PRELabel(@"生僻字读音") key:@"readings" x:Left+364 y:476];
    _written = [self label:@"" x:Left y:549 w:385 size:19];
    _written.selectable = YES;
    _written.lineBreakMode = NSLineBreakByTruncatingHead;
    [self button:PRELabel(@"删一字") x:Left+400 y:547 w:89 primary:NO action:^(NSControl *b){
        NSString *s = self->_pad.output;
        if (s.length) self->_pad.output = [s substringToIndex:s.length-1];
        [self refreshInk];
    }];
    [self button:PRELabel(@"清空") x:Left+497 y:547 w:89 primary:NO action:^(NSControl *b){
        self->_pad.output = @""; [self refreshInk];
    }];
    [self button:PRELabel(@"复制") x:Left+594 y:547 w:105 primary:YES action:^(NSControl *b){
        if (!self->_pad.output.length) return;
        NSPasteboard *paste = NSPasteboard.generalPasteboard;
        [paste clearContents];
        [self note:[paste setString:self->_pad.output forType:NSPasteboardTypeString] ?
            PRELabel(@"已复制，可粘贴到当前应用。") : PRELabel(@"无法访问剪贴板。")];
    }];
    [self refreshInk];
}

- (void)system {
    for (int i = 0; i < 2; ++i) {
        NSString *key = i ? @"onClose" : @"onSwitch";
        [self label:i ? PRELabel(@"主动结束输入时") : PRELabel(@"切换输入方式时") x:Left y:132+i*56 w:230 size:14];
        [self picker:@[PRELabel(@"选中首选项"),PRELabel(@"保留原始输入"),PRELabel(@"舍弃剩余输入")] index:[self get:key] x:Left+273 y:126+i*56 w:235
              action:^(NSInteger value) { [self set:key value:value]; }];
    }
    [self label:PRELabel(@"切换编辑器、锁屏和进入密码框时，未完成的输入始终取消。") x:Left y:233 w:Body size:13];
    [self toggle:PRELabel(@"退格优先撤销部分选词") key:@"undoPick" x:Left y:281];
    [self toggle:PRELabel(@"默认使用中文标点") key:@"punctuation" x:Left+365 y:281];
    [self toggle:PRELabel(@"仅在候选栏显示原始输入") key:@"panelPreedit" x:Left y:320 width:Body];
    [self label:PRELabel(@"剪贴板") x:Left y:365 w:Body size:18];
    [self label:PRELabel(@"仅在按下 ⌃ ⇧ F11 时读取一次，选中候选后才粘贴，内容不加入学习记录。") x:Left y:404 w:Body size:13];
    [self toggle:PRELabel(@"开启剪贴板建议") key:@"clipboard" x:Left y:452];
    [self toggle:PRELabel(@"提取复制文本中的验证码") key:@"otp" x:Left+365 y:452];
    [self toggle:PRELabel(@"首次打开新版本时显示提示") key:@"announce" x:Left+375 y:552];
    [self button:PRELabel(@"打开键盘设置") x:Left y:549 w:175 primary:NO action:^(NSControl *b) {
        [NSWorkspace.sharedWorkspace openURL:[NSURL URLWithString:@"x-apple.systempreferences:com.apple.preference.keyboard"]];
    }];
    [self button:PRELabel(@"快捷键和教程") x:Left+193 y:549 w:175 primary:NO action:^(NSControl *b) { [self go:Guide tab:0]; }];
}
- (void)guide {
    NSArray *keys = @[@"Shift", @"⌃ ⇧ G", @"⌃ ⇧ F9", @"⌃ ⇧ E", @"⌃ .", @"⌃ ⇧ F12", @"⌃ ⇧ ;", @"⌃ ⇧ F11", @"Page Up / Page Down"];
    NSArray *actions = @[PRELabel(@"临时切换英文直通，再按一次返回原输入法"), PRELabel(@"切换快捷列表中的输入方式"), PRELabel(@"全部输入法"),
        PRELabel(@"切换英文预测，Tab 主动补全，输入的原文实时上屏"), PRELabel(@"切换中英文标点"), PRELabel(@"切换拼音和五笔"),
        PRELabel(@"表情检索，继续输入拼音或英文关键词"), PRELabel(@"显示剪贴板建议，需要在输入设置中开启"),
        PRELabel(@"翻页。方向键移动，回车提交原文，Esc 取消")];
    for (NSUInteger i=0; i<keys.count; i++) {
        [self label:keys[i] x:Left y:119+34*i w:218 size:14];
        [self label:actions[i] x:Left+227 y:119+34*i w:477 size:14];
    }
    [self label:PRELabel(@"在全拼中试用") x:Left y:445 w:335 size:16];
    [self button:PRELabel(@"查看兴趣词库") x:Left+354 y:434 w:170 primary:NO action:^(NSControl *b){ [self go:Library tab:1]; }];
    [self button:PRELabel(@"试写三个「牛」") x:Left+531 y:434 w:170 primary:NO action:^(NSControl *b){ [self go:Handwriting tab:0]; }];
    NSArray *examples = @[@"chanpinluxiantu", @"cplxt", @"jiagou", @"cifang",
                          @"v20240229", @"v12.5*4", @"uriyue", @"vvzhu"];
    for (NSUInteger i=0;i<examples.count;i++) [self button:examples[i] x:Left+177*(i%4) y:484+47*(i/4) w:170 primary:NO
        action:^(NSControl *b){ [self sample:examples[i] mode:0]; }];
    [self label:PRELabel(@"全拼或简拼输入「产品路线图」。输入 jiagou 选「架构」，输入 cifang 找 ^。")
              x:Left y:584 w:Body size:13];
}
- (void)build {
    [_trial.input setPrivacy:PRE_NORMAL];
    PREDesktopOptions *config = [PREDesktopOptions read];
    _prefs = config.values;
    _modes = config.ordered;
    _available = config.available;
    int next = PRELocale((int)[self get:@"uiLanguage"]);
    if (displayLocale != next) {
        displayLocale = next;
        installMenu();
        self.window.title = PRELabel(@"闻弦输入法");
        _message = nil;
    }
    // Preserve the draft across page, language and theme changes. The
    // selected method is a stable ID even after the method list is sorted.
    if (_code && _word) {
        _pendingCode = _code.stringValue;
        _pendingPhrase = _word.stringValue;
    }
    _table.delegate = nil; _table.dataSource = nil;
    _table = nil; _search = nil; _word = nil; _code = nil;
    _shown = nil; _display = nil; _entries = nil; _filteredEntries = nil;
    _packs = nil; _filteredPacks = nil;
    _page.subviews = @[];
    NSInteger theme = [self get:@"theme"];
    self.window.appearance = theme ? [NSAppearance appearanceNamed:theme == 1 ? NSAppearanceNameAqua : NSAppearanceNameDarkAqua] : nil;
    NSArray *names = @[PRELabel(@"试打"), PRELabel(@"输入方式"), PRELabel(@"预测引擎"), PRELabel(@"语言与词库"), PRELabel(@"短语与记录"),
                       PRELabel(@"外观"), PRELabel(@"表情与工具"), PRELabel(@"手写识字"), PRELabel(@"输入设置"), PRELabel(@"使用指南")];
    NSArray *hints = @[PRELabel(@"试打使用独立会话，不写入选词记录。"), PRELabel(@"单独按 Shift 可切换到英文直通。"),
        PRELabel(@"调整候选来源、上下文和个人习惯。改动会自动保存。"), PRELabel(@"按需下载已签名的资源，可单独启用、停用或删除。"),
        PRELabel(@"按输入方式分别存储。导出的 TSV 可能含个人内容，请妥善保管。"),
        PRELabel(@"点击候选或翻页查看样式。预览背景不会改变桌面。"),
        PRELabel(@"按分类浏览，或输入拼音、英文关键词。点选即可复制。"),
        PRELabel(@"在米字格中写单字，点选候选后继续写。全程离线，离开此页清空。"),
        PRELabel(@"管理切换和退格行为，选择是否允许读取剪贴板。"), PRELabel(@"选择一个例子，进入试打区继续输入。")];
    NSVisualEffectView *bar = [[NSVisualEffectView alloc] initWithFrame:NSMakeRect(0,0,Sidebar,NSHeight(_page.frame))];
    bar.material = NSVisualEffectMaterialSidebar;
    bar.autoresizingMask = NSViewHeightSizable;
    [_page addSubview:bar];
    NSImageView *icon = [NSImageView imageViewWithImage:NSApp.applicationIconImage];
    icon.frame = NSMakeRect(22,35,44,44);
    [_page addSubview:icon];
    [self label:@"闻弦" x:76 y:25 w:103 size:25];
    [self label:@"Prelude" x:77 y:61 w:103 size:12];
    NSArray *symbols = @[@"keyboard", @"arrow.left.arrow.right", @"sparkles", @"book", @"clock.arrow.circlepath",
        @"paintpalette", @"face.smiling", @"pencil", @"slider.horizontal.3", @"info.circle"];
    for (NSInteger i=0;i<(NSInteger)names.count;i++) {
        NSButton *b = [self button:names[i] x:14 y:100+48*i w:156 primary:NO
            action:^(NSControl *sender){ [self go:i tab:0]; }];
        b.bordered = NO;
        b.alignment = NSTextAlignmentLeft;
        b.font = fitLabel(names[i], 119, 15, i == _index ? NSFontWeightSemibold : NSFontWeightRegular);
        b.image = [NSImage imageWithSystemSymbolName:symbols[i] accessibilityDescription:nil];
        b.imagePosition = NSImageLeft;
        b.imageHugsTitle = YES;
        b.title = [@"  " stringByAppendingString:names[i]];
        b.accessibilityLabel = names[i];
        b.wantsLayer = YES;
        b.layer.cornerRadius = 8;
        if (i == _index) {
            b.layer.backgroundColor = [NSColor.controlAccentColor colorWithAlphaComponent:.16].CGColor;
            b.contentTintColor = NSColor.controlAccentColor;
        }
    }
    NSPopUpButton *language = [self picker:@[@"简体中文", @"English", @"日本語", @"한국어", @"Español",
        @"Français", @"Deutsch", @"Português", @"Русский", PRELabel(@"跟随系统")]
        index:[self get:@"uiLanguage"] x:14 y:585 w:156 action:^(NSInteger i){ [self set:@"uiLanguage" value:i]; }];
    language.accessibilityLabel = PRELabel(@"界面语言");
    [self label:[self get:@"private"] ? PRELabel(@"隐私模式已开启") : @"macOS  ·  IMK" x:28 y:634 w:149 size:12];
    [self label:names[_index] x:Left y:28 w:Body size:25];
    NSString *hint = _index == Library && _tab == PRE_MODELS
        ? PRELabel(@"从本机导入中文资源，在线更新英语资源。") : hints[_index];
    [self label:hint x:Left y:70 w:Body size:13];
    _status = [self label:@"" x:Left y:636 w:Body size:13];
    [self note:_prefs?_message:PRELabel(@"无法读取本机配置，请检查文件和权限。")];
    switch (_index) {
        case Start: [self home]; break;
        case Methods: [self methods]; break;
        case Prediction: [self prediction]; break;
        case Library: [self library]; break;
        case Words: [self words]; break;
        case Looks: [self looks]; break;
        case Tools: [self tools]; break;
        case Handwriting: [self handwriting]; break;
        case System: [self system]; break;
        case Guide: [self guide]; break;
    }
}
@end

static void installMenu(void) {
    NSMenu *menu = [NSMenu new];
    NSMenuItem *app = [menu addItemWithTitle:@"闻弦" action:nil keyEquivalent:@""];
    app.submenu = [[NSMenu alloc] initWithTitle:@"闻弦"];
    [app.submenu addItemWithTitle:PRELabel(@"退出设置") action:@selector(terminate:) keyEquivalent:@"q"];
    NSMenuItem *edit = [menu addItemWithTitle:PRELabel(@"编辑") action:nil keyEquivalent:@""];
    edit.submenu = [[NSMenu alloc] initWithTitle:PRELabel(@"编辑")];
    [edit.submenu addItemWithTitle:PRELabel(@"剪切") action:@selector(cut:) keyEquivalent:@"x"];
    [edit.submenu addItemWithTitle:PRELabel(@"复制") action:@selector(copy:) keyEquivalent:@"c"];
    [edit.submenu addItemWithTitle:PRELabel(@"粘贴") action:@selector(paste:) keyEquivalent:@"v"];
    [edit.submenu addItemWithTitle:PRELabel(@"全选") action:@selector(selectAll:) keyEquivalent:@"a"];
    NSApp.mainMenu = menu;
}

void PREOpenSettings(void) {
    static PRESettings *settings;
    displayLocale = PRELocale(prelude_option(NULL, "uiLanguage", -1));
    settings = [PRESettings new];
    NSApp.delegate = settings;
    installMenu();
    [settings build];
    [settings showWindow:nil];
    [NSApp activateIgnoringOtherApps:YES];
}
