#import "PRECatalog.h"
#import "PREStorage.h"

@implementation PRECatalogItem
- (instancetype)initWithRow:(const PreExtension *)row {
    if ((self = [super init])) {
        _key = @(row->key);
        _title = @(row->title);
        _format = @(row->format);
        _digest = @(row->digest);
        _version = row->version;
        _active = row->active != 0;
    }
    return self;
}
@end

static void collect(void *context, const PreExtension *row) {
    NSMutableArray *entries = (__bridge NSMutableArray *)context;
    [entries addObject:[[PRECatalogItem alloc] initWithRow:row]];
}

@implementation PRECatalog
+ (instancetype)read:(NSString *)kind preferred:(NSString *)key {
    NSMutableArray *entries = [NSMutableArray array];
    PreCatalog state = prelude_catalog(PREDataDirectory().fileSystemRepresentation, kind.UTF8String,
                                       key.UTF8String, collect, (__bridge void *)entries);
    if (!state.readable) return nil;
    PRECatalog *result = [PRECatalog new];
    result->_entries = [entries copy];
    result->_selected = state.selected;
    result->_selectionDigest = [NSString stringWithUTF8String:state.selection_digest];
    return result;
}
@end
