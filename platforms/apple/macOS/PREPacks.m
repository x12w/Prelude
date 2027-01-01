#import "PREPacks.h"
#import "prelude_platform.h"

@implementation PREPack
- (instancetype)initWithRow:(const PrePack *)row {
    if ((self = [super init])) {
        _key = @(row->key);
        _locale = @(row->locale);
        _title = @(row->title);
        _group = @(row->group);
        _summary = @(row->description);
        _state = @(row->state);
        _version = @(row->version);
        _count = row->count;
        _kib = row->kib;
        _installed = row->local != 0;
        _available = row->available != 0;
        _newer = row->newer != 0;
    }
    return self;
}
@end

static void appendPack(void *context, const PrePack *row) {
    [(__bridge NSMutableArray *)context addObject:[[PREPack alloc] initWithRow:row]];
}

static void selectPack(void *context, size_t index) {
    [(__bridge NSMutableIndexSet *)context addIndex:index];
}

@implementation PREPacks {
    PrePacks *_index;
}
- (instancetype)initWithFamily:(NSString *)family channel:(NSString *)channel languageGroup:(NSString *)label {
    if ((self = [super init])) {
        NSMutableArray *items = [NSMutableArray array];
        _index = prelude_packs_open(NULL, family.UTF8String, channel.UTF8String, label.UTF8String,
                                    appendPack, (__bridge void *)items);
        if (!_index) return nil;
        _items = items;
    }
    return self;
}
- (void)dealloc { prelude_packs_close(_index); }
- (NSArray<PREPack *> *)filter:(NSString *)text language:(NSInteger)language
                         group:(NSString *)group scope:(NSInteger)scope {
    NSMutableIndexSet *matches = [NSMutableIndexSet indexSet];
    prelude_packs_filter(_index, text.UTF8String, (uint32_t)language, group.UTF8String,
                         (uint32_t)scope, selectPack, (__bridge void *)matches);
    return [_items objectsAtIndexes:matches];
}
@end
