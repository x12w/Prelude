#import "PREInput.h"
#import "PREStorage.h"
#import <dispatch/dispatch.h>

@implementation PREState
- (instancetype)initWithSession:(PreludeSession *)session changed:(BOOL)changed {
    if (!(self = [super init])) return nil;
    PreludeView v = {0};
    if (!prelude_view(session, &v)) return nil;
    _revision = v.revision;
    _mode = v.mode;
    _composing = v.composing;
    _punctuation = v.punctuation;
    _page = v.page;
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
}

- (instancetype)initWithOptions:(unsigned)options {
    if (!(self = [super init])) return nil;
    static PreludeResources *data;
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        NSString *dir = [NSBundle.mainBundle.resourcePath stringByAppendingPathComponent:@"data"];
        data = prelude_load_user(dir.fileSystemRepresentation, PREEnglishDirectory().fileSystemRepresentation);
    });
    _session = prelude_create(data, options);
    return _session ? self : nil;
}

- (void)dealloc { prelude_destroy(_session); }
- (PREState *)state { return [[PREState alloc] initWithSession:_session changed:NO]; }
- (void)reset { prelude_reset(_session); }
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
