#import <Carbon/Carbon.h>
#import <InputMethodKit/InputMethodKit.h>
#import "PREPanel.h"
#import "prelude_platform.h"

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

static unsigned code(NSEvent *event, unsigned mods) {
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
    if (_englishStart == NSNotFound || !s.englishPrefix.length) return NO;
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
        }
        if (s.composing || _marked) {
            _marked = s.composing;
            [client setMarkedText:s.preedit selectionRange:NSMakeRange(s.caret, 0) replacementRange:current];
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
    NSEventModifierFlags f = event.modifierFlags;
    unsigned mods = ((f & NSEventModifierFlagShift) ? PRE_SHIFT : 0)
                  | ((f & NSEventModifierFlagControl) ? PRE_CTRL : 0)
                  | ((f & NSEventModifierFlagOption) ? PRE_ALT : 0)
                  | ((f & NSEventModifierFlagCommand) ? PRE_META : 0)
                  | ((f & NSEventModifierFlagCapsLock) ? PRE_CAPS : 0);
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
        if ((mods & PRE_CAPS) && _input.state.mode != PRE_ENGLISH_PREDICT) return NO;
        key = code(event, mods);
        if (!key) {
            if (_input.state.mode == PRE_ENGLISH_PREDICT) [self cancelComposition];
            return NO;
        }
    }
    PREState *before = _input.state;
    BOOL start = before.mode == PRE_ENGLISH_PREDICT && before.englishEdit != PRE_EN_TYPING &&
                 !(mods & PRE_CTRL) && ((key >= 'a' && key <= 'z') || (key >= 'A' && key <= 'Z'));
    if (!before.composing && (!before.words.count || start) && before.englishEdit != PRE_EN_TYPING && before.mode != PRE_ENGLISH &&
        (!(mods & PRE_CTRL) || key == ';')) [_input contextBefore:context(client)];
    if (start) {
        _englishStart = NSNotFound;
        @try {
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

- (NSMenu *)menu {
    NSMenu *menu = [[NSMenu alloc] initWithTitle:@"闻弦"];
    PREState *s = _input.state;
    NSArray *titles = @[@"全拼与简拼", @"英文直通", @"英文预测", @"五笔 86"];
    SEL actions[] = { @selector(pinyin:), @selector(english:), @selector(predictEnglish:), @selector(wubi:) };
    int modes[] = { PRE_PINYIN, PRE_ENGLISH, PRE_ENGLISH_PREDICT, PRE_WUBI };
    for (NSUInteger i = 0; i < titles.count; ++i) {
        NSMenuItem *item = [menu addItemWithTitle:titles[i] action:actions[i] keyEquivalent:@""];
        item.target = self;
        item.state = s.mode == modes[i] ? NSControlStateValueOn : NSControlStateValueOff;
    }
    [menu addItem:NSMenuItem.separatorItem];
    int undoPick = prelude_undo_pick(NULL, -1);
    NSMenuItem *undo = [menu addItemWithTitle:@"退格撤销选词" action:@selector(toggleUndoPick:) keyEquivalent:@""];
    undo.target = self;
    undo.enabled = undoPick >= 0;
    undo.state = undoPick ? NSControlStateValueOn : NSControlStateValueOff;
    NSArray *events = @[@"切换输入方式时", @"结束组词时"];
    NSArray *choices = @[@"选中首选项", @"输入原始文本", @"舍弃剩余输入"];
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
    NSMenuItem *resources = [menu addItemWithTitle:@"英文词库与模型…" action:@selector(manageEnglish:) keyEquivalent:@""];
    resources.target = self;
    return menu;
}

- (void)manageEnglish:(id)sender {
    // A separate process with no IMKServer or document references.
    NSTask *task = [NSTask new];
    task.executableURL = NSBundle.mainBundle.executableURL;
    task.arguments = @[@"--manage-english"];
    if (![task launchAndReturnError:NULL]) NSBeep();
}

- (void)useMode:(unsigned)key {
    if (IsSecureEventInputEnabled()) { [self cancelComposition]; return; }
    [self render:[_input key:key modifiers:0] client:[self client] showMode:YES];
}
- (void)pinyin:(id)sender { [self useMode:PRE_SET_PINYIN]; }
- (void)english:(id)sender { [self useMode:PRE_SET_ENGLISH]; }
- (void)predictEnglish:(id)sender { [self useMode:PRE_SET_ENGLISH_PREDICT]; }
- (void)wubi:(id)sender { [self useMode:PRE_SET_WUBI]; }
@end
