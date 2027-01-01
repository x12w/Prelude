#import "PREInput.h"
#import "PREStorage.h"
#import <dispatch/dispatch.h>

#if TARGET_OS_OSX
#import "prelude_card.h"

@implementation PREInkCandidate
- (instancetype)initWithText:(const char *)text reading:(const char *)reading {
    if ((self = [super init])) {
        _text = @(text);
        _reading = @(reading);
    }
    return self;
}
@end

static void appendInk(void *context, const char *text, const char *reading) {
    NSMutableArray *items = (__bridge NSMutableArray *)context;
    [items addObject:[[PREInkCandidate alloc] initWithText:text reading:reading]];
}
#endif

@implementation PREState
#if TARGET_OS_OSX
+ (instancetype)sampleWithAppearance:(PreludeAppearance)appearance language:(int)language pageSize:(int)pageSize index:(int)index {
    PREState *s = [self new];
    s->_appearance = appearance;
    s->_uiLanguage = language;
    s->_pageSize = MAX(3, MIN(pageSize, PRE_PAGE_SIZE));
    s->_preedit = @"wan'xia";
    s->_caret = s->_preedit.length;
    s->_composing = s->_punctuation = YES;
    s->_commit = s->_englishPrefix = @"";
    s->_total = PRE_SAMPLE_WORDS;
    s->_page = index / s->_pageSize;
    s->_highlighted = index % s->_pageSize;
    NSMutableArray *words = [NSMutableArray array], *hints = [NSMutableArray array];
    int start = s->_page * s->_pageSize;
    for (int i = start; i < MIN(s->_total, start+s->_pageSize); ++i) {
        [words addObject:@(pre_sample_word(i))];
        [hints addObject:@""];
    }
    s->_words = words.copy;
    s->_hints = hints.copy;
    return s;
}
#endif
- (instancetype)initWithSession:(PreludeSession *)session changed:(BOOL)changed {
    if (!(self = [super init])) return nil;
    PreludeView v = {0};
    if (!prelude_view(session, &v)) return nil;
    _revision = v.revision;
    _mode = v.mode;
    _composing = v.composing;
    _panelPreedit = prelude_panel_preedit(session);
    _punctuation = v.punctuation;
    _page = v.page;
    _choosingMethod = prelude_choosing_method(session);
    _pageSize = prelude_page_size(session);
    _appearance = prelude_appearance(session);
    _uiLanguage = prelude_ui_language(session);
    _total = v.total;
    _highlighted = v.highlighted;
    _preedit = @(v.preedit);
    _commit = changed ? @(v.commit) : @"";
    const char *prefix = NULL;
    _englishEdit = prelude_english_edit(session, &prefix);
    _englishPrefix = prefix ? @(prefix) : @"";
    for (int i = 0; i < v.cursor && _caret < _preedit.length; ++i) {
        unichar ch = [_preedit characterAtIndex:_caret++];
        if (ch >= 0xd800 && ch <= 0xdbff && _caret < _preedit.length) ++_caret;
    }
    NSMutableArray *words = [NSMutableArray array], *hints = [NSMutableArray array];
    for (int i = 0; i < v.count; ++i) {
        [words addObject:@(v.words[i])];
        [hints addObject:@(v.hints[i])];
    }
    _words = words.copy;
    _hints = hints.copy;
    return self;
}
@end

// A worker session and its keyboard must decode against the same selection.
// A hidden iOS keyboard can release the previous owner before loading again.
@interface PREInputResources : NSObject
@property(nonatomic, readonly) PreludeResources *handle;
#if TARGET_OS_IOS
@property(nonatomic, readonly) NSString *selection;
#endif
@end

@implementation PREInputResources
- (instancetype)init {
    if (!(self = [super init])) return nil;
    NSString *dir = [NSBundle.mainBundle.resourcePath stringByAppendingPathComponent:@"data"];
#if TARGET_OS_IOS
    _selection = PREProfileCommand(@"prediction.status", nil) ?: @"bundled";
#endif
    _handle = prelude_load_user(dir.fileSystemRepresentation, PREDataDirectory().fileSystemRepresentation);
    return _handle ? self : nil;
}
- (void)dealloc { prelude_unload(_handle); }
@end

#if TARGET_OS_OSX
static size_t PREPrevious(const char *text, size_t end) {
    return [@(text) rangeOfComposedCharacterSequenceAtIndex:end - 1].location;
}
#endif

@implementation PREInput {
    PreludeSession *_session;
    PREInputResources *_resources;
}

- (instancetype)initWithOptions:(unsigned)options resources:(PREInputResources *)resources {
    if (!(self = [super init])) return nil;
    _resources = resources;
    _session = prelude_create(resources.handle, options);
#if TARGET_OS_OSX
    if (options & PRE_TRIAL) prelude_trial_boundary(_session, PREPrevious);
#endif
    return _session ? self : nil;
}

- (instancetype)initWithOptions:(unsigned)options {
#if TARGET_OS_IOS
    return [self initWithOptions:options resources:[PREInputResources new]];
#else
    static PREInputResources *resources;
    static dispatch_once_t once;
    dispatch_once(&once, ^{ resources = [PREInputResources new]; });
    return [self initWithOptions:options resources:resources];
#endif
}

#if TARGET_OS_IOS
- (BOOL)selectionChanged {
    NSString *current = PREProfileCommand(@"prediction.status", nil);
    return current && ![_resources.selection isEqualToString:current];
}
- (PREInput *)newSessionWithOptions:(unsigned)options {
    return [[PREInput alloc] initWithOptions:options resources:_resources];
}
#endif

- (void)dealloc { prelude_destroy(_session); }
- (PREState *)state { return [[PREState alloc] initWithSession:_session changed:NO]; }
- (void)reset { prelude_reset(_session); }
- (BOOL)canUseContext { return prelude_can_context(_session); }
#if TARGET_OS_OSX
- (unsigned)contextRequest:(unsigned)key modifiers:(unsigned)modifiers {
    return prelude_context_request(_session, key, modifiers);
}
- (NSString *)trialText {
    const char *text = prelude_trial_text(_session);
    return text ? @(text) : @"";
}
- (BOOL)trialKey:(unsigned)key modifiers:(unsigned)modifiers {
    return prelude_trial_key(_session, key, modifiers, key >= 32 && key < 127 ? key : 0);
}
- (BOOL)trialChoice:(NSInteger)index revision:(uint64_t)revision {
    return index >= 0 && index < PRE_PAGE_SIZE && prelude_trial_choose(_session, revision, (int)index);
}
- (void)clearTrial { prelude_trial_clear(_session); }
- (BOOL)canPaste { return prelude_can_paste(_session); }
- (void)acknowledge:(uint64_t)revision { prelude_acknowledge(_session, revision); }

- (PREState *)clipboard:(NSString *)text {
    if (text.length > 16384 || ![self canPaste] || !prelude_clipboard(_session, text.UTF8String)) return nil;
    return self.state;
}
- (NSArray<PREInkCandidate *> *)handwritten:(NSData *)sample {
    if (!sample.length || sample.length % (3 * sizeof(float))) return @[];
    NSMutableArray *items = [NSMutableArray array];
    if (!prelude_ink_candidates(_resources.handle, sample.bytes, sample.length / (3 * sizeof(float)),
                                appendInk, (__bridge void *)items)) return @[];
    return [items copy];
}

- (NSArray<NSString *> *)assist:(NSString *)query {
    char *result = prelude_assist(_resources.handle, query.UTF8String);
    NSString *s = result ? @(result) : nil;
    prelude_free_text(result);
    return s.length ? [s componentsSeparatedByString:@"\n"] : @[];
}

#endif
- (void)anchorEnglish { prelude_english_anchor(_session); }
- (void)setPrivacy:(int)level { prelude_privacy(_session, level); }
- (void)contextBefore:(NSString *)text {
    // Avoid converting the host's entire document to UTF-8.
    if (text.length > 128) {
        NSUInteger start = text.length - 128;
        unichar ch = [text characterAtIndex:start];
        if (ch >= 0xdc00 && ch <= 0xdfff) ++start;
        text = [text substringFromIndex:start];
    }
    prelude_context(_session, text.UTF8String);
}

- (PREState *)englishAfter:(NSString *)text typed:(NSString *)typed {
    if (!prelude_english_after_typed(_session, text.UTF8String, typed.UTF8String)) return nil;
    return self.state;
}

- (NSData *)englishKeyProbabilities {
    float prior[26];
    return prelude_english_keys(_session, prior) ? [NSData dataWithBytes:prior length:sizeof(prior)] : nil;
}

- (PREState *)key:(unsigned)key modifiers:(unsigned)modifiers {
    if (!prelude_key(_session, key, modifiers)) return nil;
    return [[PREState alloc] initWithSession:_session changed:YES];
}

- (PREState *)choose:(NSInteger)index revision:(uint64_t)revision {
    if (index < 0 || index >= PRE_PAGE_SIZE || !prelude_choose(_session, revision, (int)index)) return nil;
    return [[PREState alloc] initWithSession:_session changed:YES];
}
@end
