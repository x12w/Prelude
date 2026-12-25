#import "PREInput.h"
#import "PREStorage.h"
#import <dispatch/dispatch.h>

#if TARGET_OS_OSX
#import "prelude_card.h"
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

@implementation PREInput {
    PreludeSession *_session;
    PreludeResources *_data;
}

- (instancetype)initWithOptions:(unsigned)options {
    if (!(self = [super init])) return nil;
    static PreludeResources *data;
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        NSString *dir = [NSBundle.mainBundle.resourcePath stringByAppendingPathComponent:@"data"];
        data = prelude_load_user(dir.fileSystemRepresentation, PREEnglishDirectory().fileSystemRepresentation);
    });
    _data = data;
    _session = prelude_create(data, options);
    return _session ? self : nil;
}

- (void)dealloc { prelude_destroy(_session); }
- (PREState *)state { return [[PREState alloc] initWithSession:_session changed:NO]; }
- (void)reset { prelude_reset(_session); }
- (BOOL)canUseContext { return prelude_can_context(_session); }
#if TARGET_OS_OSX
- (BOOL)canPaste { return prelude_can_paste(_session); }
- (void)acknowledge:(uint64_t)revision { prelude_acknowledge(_session, revision); }

- (PREState *)clipboard:(NSString *)text {
    if (text.length > 16384 || ![self canPaste] || !prelude_clipboard(_session, text.UTF8String)) return nil;
    return self.state;
}
- (NSString *)handwritten:(NSData *)sample {
    if (!sample.length || sample.length % (3 * sizeof(float))) return nil;
    char *result = prelude_handwriting(_data, sample.bytes, sample.length / (3 * sizeof(float)));
    NSString *text = result ? @(result) : nil;
    prelude_free_text(result);
    return text;
}

- (NSArray<NSString *> *)assist:(NSString *)query {
    char *result = prelude_assist(_data, query.UTF8String);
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
