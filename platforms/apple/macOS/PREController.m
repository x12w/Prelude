#import <Carbon/Carbon.h>
#import <InputMethodKit/InputMethodKit.h>
#import "PREPanel.h"
#import "prelude_platform.h"
#import "PREPreferences.h"

static const NSRange current = { NSNotFound, 0 };

// The framework sends these messages over a connection to the client app.
// Some clients do not expose surrounding text or the caret rectangle.
static NSString *context(id<IMKTextInput> client) {
    @try {
        NSRange selection = [client selectedRange];
        if (selection.location == 0 || selection.location == NSNotFound) return @"";
        NSUInteger length = MIN(selection.location, 64u);
        NSRange range = NSMakeRange(selection.location - length, length);
        return [[client attributedSubstringFromRange:range] string] ?: @"";
    } @catch (NSException *exception) { return @""; }
}

static NSRect anchor(id<IMKTextInput> client) {
    NSRect rect = NSZeroRect;
    @try {
        [client attributesForCharacterIndex:0 lineHeightRectangle:&rect];
    } @catch (NSException *exception) { rect = NSZeroRect; }
    if (NSIsEmptyRect(rect) && rect.size.height <= 0) rect.origin = NSEvent.mouseLocation;
    return rect;
}

unsigned PRECode(NSEvent *event, unsigned mods) {
    switch (event.keyCode) {
        case kVK_Escape: return PRE_ESCAPE;
        case kVK_Delete: return PRE_BACKSPACE;
        case kVK_ForwardDelete: return PRE_DELETE;
        case kVK_Return: case kVK_ANSI_KeypadEnter: return PRE_RETURN;
        case kVK_LeftArrow: return PRE_LEFT;
        case kVK_RightArrow: return PRE_RIGHT;
        case kVK_Home: return PRE_HOME;
        case kVK_End: return PRE_END;
        case kVK_UpArrow: return PRE_UP;
        case kVK_DownArrow: return PRE_DOWN;
        case kVK_PageUp: return PRE_PAGE_UP;
        case kVK_PageDown: return PRE_PAGE_DOWN;
        case kVK_Tab: return PRE_TAB;
        case kVK_F9: return PRE_F9;
        case kVK_F12: return PRE_F12;
    }
    NSString *text = (mods & PRE_CTRL) ? event.charactersIgnoringModifiers : event.characters;
    if (text.length != 1) return 0;
    unichar ch = [text characterAtIndex:0];
    return ch >= ' ' && ch <= '~' ? ch : 0;
}

@interface PREController : IMKInputController
@end

@implementation PREController {
    PREInput *_input;
    PREPanel *_panel;
    BOOL _shiftAlone, _marked;
    NSUInteger _englishStart;
}

- (id)initWithServer:(IMKServer *)server delegate:(id)delegate client:(id)client {
    if ((self = [super initWithServer:server delegate:delegate client:client])) {
        _input = [[PREInput alloc] initWithOptions:0];
        _panel = [PREPanel new];
        _englishStart = NSNotFound;
    }
    return self;
}

- (NSUInteger)recognizedEvents:(id)sender {
    return NSEventMaskKeyDown | NSEventMaskFlagsChanged;
}

- (void)cancelComposition {
    [_input reset];
    [_panel dismiss];
    _shiftAlone = NO;
    _englishStart = NSNotFound;
    if (_marked) {
        _marked = NO;
        @try { [[self client] setMarkedText:@"" selectionRange:NSMakeRange(0, 0) replacementRange:current]; }
        @catch (NSException *exception) { /* The client may already be gone. */ }
    }
}

- (void)deactivateServer:(id)sender {
    [self cancelComposition];
    [super deactivateServer:sender];
}

- (void)inputControllerWillClose {
    [self cancelComposition];
    [super inputControllerWillClose];
}

- (BOOL)matchesEnglish:(PREState *)s client:(id<IMKTextInput>)client {
    if (!_input.canUseContext || _englishStart == NSNotFound || !s.englishPrefix.length) return NO;
    @try {
        NSRange word = NSMakeRange(_englishStart, s.englishPrefix.length);
        NSRange caret = [client selectedRange];
        return !caret.length && caret.location == NSMaxRange(word) &&
               [[[client attributedSubstringFromRange:word] string] isEqualToString:s.englishPrefix] &&
               _input.state.revision == s.revision;
    } @catch (NSException *exception) { return NO; }
}

- (void)render:(PREState *)s client:(id<IMKTextInput>)client showMode:(BOOL)showMode {
    if (!s) return;
    @try {
        if (s.commit.length) {
            _marked = NO;
            NSRange range = current;
            if (s.englishEdit >= PRE_EN_APPEND && s.englishPrefix.length && _englishStart != NSNotFound) {
                if (![self matchesEnglish:s client:client]) {
                    [self cancelComposition];
                    return;
                }
                if (s.englishEdit == PRE_EN_REPLACE) range = NSMakeRange(_englishStart, s.englishPrefix.length);
            } else if (s.englishEdit == PRE_EN_REPLACE) {
                [self cancelComposition];
                return;
            }
            [client insertText:s.commit replacementRange:range];
            if (_input.state.revision != s.revision) return;
            [_input acknowledge:s.revision];
        }
        BOOL inlineDraft = s.composing && !s.panelPreedit;
        if (inlineDraft || _marked) {
            _marked = inlineDraft;
            [client setMarkedText:(inlineDraft ? s.preedit : @"")
                   selectionRange:NSMakeRange(inlineDraft ? s.caret : 0, 0) replacementRange:current];
            if (_input.state.revision != s.revision) return;
        }
        if (s.composing || s.words.count || showMode)
            [_panel present:s at:anchor(client) target:self action:@selector(picked:)];
        else
            [_panel dismiss];
    } @catch (NSException *exception) {
        [self cancelComposition];
    }
}

- (void)picked:(PREButton *)sender {
    if (IsSecureEventInputEnabled()) { [self cancelComposition]; return; }
    [_input setPrivacy:PRE_NORMAL];
    if (sender.revision != _input.state.revision) return;
    PREState *s = sender.key ? [_input key:sender.key modifiers:0] :
                               [_input choose:sender.tag revision:sender.revision];
    [self render:s client:[self client] showMode:NO];
}

- (BOOL)handleEvent:(NSEvent *)event client:(id)client {
    if (!_input || IsSecureEventInputEnabled()) {
        [self cancelComposition];
        return NO;
    }
    [_input setPrivacy:PRE_NORMAL];
    unsigned mods = PREModifiers(event.modifierFlags);
    unsigned key;
    if (event.type == NSEventTypeFlagsChanged) {
        BOOL shift = event.keyCode == kVK_Shift || event.keyCode == kVK_RightShift;
        BOOL toggle = _shiftAlone && shift && !mods;
        _shiftAlone = shift && mods == PRE_SHIFT;
        if (!toggle) return NO;
        key = PRE_TOGGLE;
    } else {
        _shiftAlone = NO;
        if (event.type != NSEventTypeKeyDown) return NO;
        if (mods & (PRE_ALT | PRE_META)) {
            if (_input.state.mode == PRE_ENGLISH_PREDICT) [self cancelComposition];
            return NO;
        }
        if (mods == (PRE_CTRL | PRE_SHIFT) && event.keyCode == kVK_F10) {
            if (!event.isARepeat) [self settings:nil];
            return YES;
        }
        if (mods == (PRE_CTRL | PRE_SHIFT) && event.keyCode == kVK_F11) {
            if (!_input.canPaste || event.isARepeat) return NO;
            NSString *text = [NSPasteboard.generalPasteboard stringForType:NSPasteboardTypeString];
            PREState *paste = text.length ? [_input clipboard:text] : nil;
            if (!paste) return NO;
            [self render:paste client:client showMode:NO];
            return YES;
        }
        if ((mods & PRE_CAPS) && _input.state.mode < PRE_ENGLISH_PREDICT) return NO;
        key = PRECode(event, mods);
        if (!key) {
            if (_input.state.mode == PRE_ENGLISH_PREDICT) [self cancelComposition];
            return NO;
        }
    }
    PREState *before = _input.state;
    BOOL start = before.mode == PRE_ENGLISH_PREDICT && before.englishEdit != PRE_EN_TYPING &&
                 !(mods & PRE_CTRL) && ((key >= 'a' && key <= 'z') || (key >= 'A' && key <= 'Z'));
    if (_input.canUseContext && !before.composing && (!before.words.count || start) && before.englishEdit != PRE_EN_TYPING && before.mode != PRE_ENGLISH &&
        !(mods & PRE_CTRL) && key > 32 && key < 127) [_input contextBefore:context(client)];
    if (start) {
        _englishStart = NSNotFound;
        if (_input.canUseContext) @try {
            NSRange selection = [client selectedRange];
            if (selection.location != NSNotFound && !selection.length) {
                _englishStart = selection.location;
                [_input anchorEnglish];
            }
        } @catch (NSException *exception) { /* Completion only. */ }
    }
    PREState *s = [_input key:key modifiers:mods];
    if (!s) {
        if (key == PRE_BACKSPACE && !(mods & ~PRE_CAPS) && before.englishEdit == PRE_EN_TYPING &&
            [self matchesEnglish:before client:client]) {
            PREState *shorter = [_input key:PRE_ENGLISH_ERASED modifiers:0];
            if (shorter) {
                [self render:shorter client:client showMode:NO];
                return NO; // Let the editor actually delete the letter.
            }
        }
        if (before.mode == PRE_ENGLISH_PREDICT) [self cancelComposition];
        return NO;
    }
    [self render:s client:client showMode:s.mode != before.mode || s.punctuation != before.punctuation];
    return YES;
}

- (void)commitComposition:(id)sender {
    if (IsSecureEventInputEnabled()) { [self cancelComposition]; return; }
    [self render:[_input key:PRE_CLOSE modifiers:0] client:[self client] showMode:NO];
}

- (void)setAction:(int)action forEvent:(int)event {
    if (prelude_composition_action(NULL, event, action) != action) NSBeep();
}

// InputMethodKit may forward a command dictionary instead of the NSMenuItem.
// Do not depend on the sender's class or on tags surviving that round trip.
- (void)switchFirst:(id)sender   { [self setAction:PRE_FIRST forEvent:PRE_ON_SWITCH]; }
- (void)switchRaw:(id)sender     { [self setAction:PRE_RAW forEvent:PRE_ON_SWITCH]; }
- (void)switchDiscard:(id)sender { [self setAction:PRE_DISCARD forEvent:PRE_ON_SWITCH]; }
- (void)closeFirst:(id)sender    { [self setAction:PRE_FIRST forEvent:PRE_ON_CLOSE]; }
- (void)closeRaw:(id)sender      { [self setAction:PRE_RAW forEvent:PRE_ON_CLOSE]; }
- (void)closeDiscard:(id)sender  { [self setAction:PRE_DISCARD forEvent:PRE_ON_CLOSE]; }
- (void)toggleUndoPick:(id)sender {
    int enabled = prelude_undo_pick(NULL, -1);
    if (enabled < 0 || prelude_undo_pick(NULL, !enabled) != !enabled) NSBeep();
}

// IMK may replace a menu sender. Encode each selection in the selector
// instead of reading a tag or relying on NSMenuItem.representedObject.
- (void)appearance:(const char *)key value:(int)value {
    if (prelude_option(NULL,key,value)!=value) { NSBeep(); return; }
    if (IsSecureEventInputEnabled()) { [self cancelComposition]; return; }
    [_input setPrivacy:PRE_NORMAL];
    PREState *state = _input.state;
    // Only redraw the panel. Replaying the host transaction can insert the
    // previous commit again when changing themes after a selection.
    if (state.composing || state.words.count)
        [_panel present:state at:anchor(self.client) target:self action:@selector(picked:)];
}
#define LOOK(N) - (void)material##N:(id)sender { [self appearance:"look" value:N]; }
LOOK(0) LOOK(1) LOOK(2) LOOK(3) LOOK(4) LOOK(5) LOOK(6) LOOK(7) LOOK(8) LOOK(9) LOOK(10) LOOK(11)
#undef LOOK
- (void)followTheme:(id)sender { [self appearance:"theme" value:0]; }
- (void)lightTheme:(id)sender { [self appearance:"theme" value:1]; }
- (void)darkTheme:(id)sender { [self appearance:"theme" value:2]; }
- (void)toggleQuiet:(id)sender { [self appearance:"quiet" value:!prelude_option(NULL,"quiet",-1)]; }

- (NSMenu *)appearanceMenu:(int)locale {
    NSMenu *list = [[NSMenu alloc] initWithTitle:PREString(locale, @"外观样式")];
    SEL looks[] = {@selector(material0:), @selector(material1:), @selector(material2:), @selector(material3:),
                   @selector(material4:), @selector(material5:), @selector(material6:), @selector(material7:),
                   @selector(material8:), @selector(material9:), @selector(material10:), @selector(material11:)};
    SEL themes[] = {@selector(followTheme:), @selector(lightTheme:), @selector(darkTheme:)};
    const PreludeAppearance prefs = _input.state.appearance;
    for (int i=0; i<12; ++i) {
        NSMenuItem *item = [list addItemWithTitle:PREString(locale, @(pre_looks[i].name)) action:looks[i] keyEquivalent:@""];
        item.target = self;
        item.state = i==prefs.look ? NSControlStateValueOn : NSControlStateValueOff;
    }
    // Presets are chosen in the settings window. Show the active one here.
    if (pre_is_preset(prefs.look)) {
        NSMenuItem *item = [list addItemWithTitle:PREString(locale, @(pre_looks[prefs.look].name)) action:NULL keyEquivalent:@""];
        item.enabled = NO;
        item.state = NSControlStateValueOn;
    }
    [list addItem:NSMenuItem.separatorItem];
    NSArray *names = @[PREString(locale, @"跟随系统"),PREString(locale, @"浅色"),PREString(locale, @"深色")];
    for (int i=0; i<3; ++i) {
        NSMenuItem *item = [list addItemWithTitle:names[i] action:themes[i] keyEquivalent:@""];
        item.target = self;
        item.state = i==prefs.theme ? NSControlStateValueOn : NSControlStateValueOff;
    }
    NSMenuItem *quiet = [list addItemWithTitle:PREString(locale, @"简化装饰") action:@selector(toggleQuiet:) keyEquivalent:@""];
    quiet.target = self;
    quiet.state = prefs.quiet ? NSControlStateValueOn : NSControlStateValueOff;
    return list;
}

- (NSMenu *)menu {
    NSMenu *menu = [[NSMenu alloc] initWithTitle:@"闻弦"];
    if (IsSecureEventInputEnabled()) [self cancelComposition];
    else [_input setPrivacy:PRE_NORMAL];
    PREState *s = _input.state;
    SEL actions[] = { @selector(pinyin:), @selector(english:), @selector(wubi:), NULL,
        @selector(predictEnglish:), @selector(ja:), @selector(ko:), @selector(es:), @selector(fr:),
        @selector(de:), @selector(pt:), @selector(ru:) };
    NSDictionary *options = PREPreferences();
    const int locale = PRELocale([options[@"uiLanguage"] intValue]);
    NSMutableArray<NSNumber *> *modes = [PREModes(options, YES) mutableCopy];
    if (!modes.count) [modes addObject:@(PRE_PINYIN)];
    [modes addObject:@(PRE_ENGLISH)];
    for (NSNumber *mode in modes) {
        int m = mode.intValue;
        if (!actions[m]) continue;
        NSString *title = m == PRE_ENGLISH_PREDICT ? PREString(locale, @"英文预测") : PREString(locale, @(pre_name(m)));
        NSMenuItem *item = [menu addItemWithTitle:title action:actions[m] keyEquivalent:@""];
        item.target = self;
        item.state = s.mode == m ? NSControlStateValueOn : NSControlStateValueOff;
    }
    [menu addItem:NSMenuItem.separatorItem];
    NSMenuItem *look = [menu addItemWithTitle:PREString(locale, @"外观样式") action:NULL keyEquivalent:@""];
    look.submenu = [self appearanceMenu:locale];
    int undoPick = prelude_undo_pick(NULL, -1);
    NSMenuItem *undo = [menu addItemWithTitle:PREString(locale, @"退格撤销选词") action:@selector(toggleUndoPick:) keyEquivalent:@""];
    undo.target = self;
    undo.enabled = undoPick >= 0;
    undo.state = undoPick ? NSControlStateValueOn : NSControlStateValueOff;
    NSArray *events = @[PREString(locale, @"切换输入方式时"), PREString(locale, @"结束组词时")];
    NSArray *choices = @[PREString(locale, @"选中首选项"), PREString(locale, @"输入原始文本"), PREString(locale, @"舍弃剩余输入")];
    SEL handlers[][3] = {
        { @selector(switchFirst:), @selector(switchRaw:), @selector(switchDiscard:) },
        { @selector(closeFirst:), @selector(closeRaw:), @selector(closeDiscard:) }
    };
    for (int event = PRE_ON_SWITCH; event <= PRE_ON_CLOSE; ++event) {
        NSMenuItem *heading = [menu addItemWithTitle:events[event] action:NULL keyEquivalent:@""];
        NSMenu *options = [[NSMenu alloc] initWithTitle:events[event]];
        options.autoenablesItems = NO;
        int currentAction = prelude_composition_action(NULL, event, -1);
        for (int choice = PRE_FIRST; choice <= PRE_DISCARD; ++choice) {
            NSMenuItem *item = [options addItemWithTitle:choices[choice] action:handlers[event][choice] keyEquivalent:@""];
            item.target = self;
            item.enabled = currentAction >= 0;
            item.state = choice == currentAction ? NSControlStateValueOn : NSControlStateValueOff;
        }
        heading.submenu = options;
    }
    [menu addItem:NSMenuItem.separatorItem];
    NSMenuItem *resources = [menu addItemWithTitle:PREString(locale, @"闻弦设置…") action:@selector(settings:) keyEquivalent:@""];
    resources.target = self;
    return menu;
}

- (void)settings:(id)sender {
    // A separate process with no IMKServer or document references.
    NSTask *task = [NSTask new];
    task.executableURL = NSBundle.mainBundle.executableURL;
    task.arguments = @[@"--settings"];
    if (![task launchAndReturnError:NULL]) NSBeep();
}

- (void)useMode:(unsigned)key {
    if (IsSecureEventInputEnabled()) { [self cancelComposition]; return; }
    [_input setPrivacy:PRE_NORMAL];
    [self render:[_input key:key modifiers:0] client:[self client] showMode:YES];
}
- (void)pinyin:(id)sender { [self useMode:PRE_SET_PINYIN]; }
- (void)english:(id)sender { [self useMode:PRE_SET_ENGLISH]; }
- (void)predictEnglish:(id)sender { [self useMode:PRE_SET_ENGLISH_PREDICT]; }
- (void)wubi:(id)sender { [self useMode:PRE_SET_WUBI]; }
- (void)ja:(id)sender { [self useMode:PRE_SET_MODE + PRE_JAPANESE]; }
- (void)ko:(id)sender { [self useMode:PRE_SET_MODE + PRE_KOREAN]; }
- (void)es:(id)sender { [self useMode:PRE_SET_MODE + PRE_SPANISH]; }
- (void)fr:(id)sender { [self useMode:PRE_SET_MODE + PRE_FRENCH]; }
- (void)de:(id)sender { [self useMode:PRE_SET_MODE + PRE_GERMAN]; }
- (void)pt:(id)sender { [self useMode:PRE_SET_MODE + PRE_PORTUGUESE]; }
- (void)ru:(id)sender { [self useMode:PRE_SET_MODE + PRE_RUSSIAN]; }
@end
