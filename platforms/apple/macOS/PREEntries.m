#import "PREEntries.h"
#import "prelude_platform.h"

@implementation PREWordPreview
static void copyPreview(void *ctx, const PreWordPreview *row) {
    PREWordPreview *preview = (__bridge PREWordPreview *)ctx;
    preview->_version = row->version;
    preview->_count = row->count;
    preview->_sample = @(row->sample);
    preview->_digest = @(row->digest);
    preview->_approval = @(row->approval);
}
+ (instancetype)inspect:(NSString *)content {
    PREWordPreview *preview = [self new];
    if (!prelude_preview_words(NULL, (const uint8_t *)content.UTF8String,
                               [content lengthOfBytesUsingEncoding:NSUTF8StringEncoding],
                               copyPreview, (__bridge void *)preview)) return nil;
    return preview;
}
@end

@implementation PREEntry
- (instancetype)initWithRow:(PreEntry)row {
    if ((self = [super init])) {
        _recordKey = @(row.record_key);
        _mode = @(row.mode);
        _code = @(row.code);
        _text = @(row.text);
        _note = @(row.note);
        _label = @(row.label);
        _count = row.count;
    }
    return self;
}
@end

static void selectEntry(void *context, size_t position) {
    [(__bridge NSMutableIndexSet *)context addIndex:position];
}

@implementation PREEntries {
    PreEntries *_index;
    NSArray<PREEntry *> *_items;
}
- (instancetype)initWithList:(NSString *)list pack:(NSString *)pack {
    if ((self = [super init])) {
        PreEntryList info = prelude_entries_open(NULL, list.UTF8String, pack.UTF8String);
        if (!info.index) return nil;
        _index = info.index;
        _version = info.version;
        _count = info.count;
        _approved = info.approved;
        _trained = info.trained;
        _trainedAt = info.trained_at;
        NSMutableArray *items = [NSMutableArray arrayWithCapacity:_count];
        for (NSUInteger i = 0; i < _count; ++i)
            [items addObject:[[PREEntry alloc] initWithRow:prelude_entries_at(_index, i)]];
        _items = items;
    }
    return self;
}
- (void)dealloc { prelude_entries_close(_index); }
- (NSArray<PREEntry *> *)filter:(NSString *)query mode:(NSString *)mode kind:(NSInteger)kind {
    NSMutableIndexSet *matches = [NSMutableIndexSet indexSet];
    prelude_entries_filter(_index, query.UTF8String, mode.UTF8String, (uint32_t)kind,
                           selectEntry, (__bridge void *)matches);
    return [_items objectsAtIndexes:matches];
}
@end
