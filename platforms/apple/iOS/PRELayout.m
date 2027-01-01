#import "PRELayout.h"
#import "PREKeyRows.h"
#import "PREStorage.h"

// Physical controls and localized key captions stay in the UIKit adapter.
NSArray *PRELetterRows(NSString *mode) {
    if ([mode isEqual:@"t9"]) {
        NSArray *groups = PRE_T9_GROUPS;
        NSArray *trailing = @[@"del", @"，", @"。"];
        NSMutableArray *board = [NSMutableArray array];
        for (NSUInteger row = 0; row < 3; row++) {
            NSMutableArray *keys = [NSMutableArray array];
            for (NSUInteger n = row * 3; n < row * 3 + 3; n++) {
                NSString *group = n ? groups[n - 1] : @"分词";
                [keys addObject:[NSString stringWithFormat:@"%lu %@", (unsigned long)n + 1, group]];
            }
            [keys addObject:trailing[row]];
            [board addObject:keys];
        }
        return board;
    }
    NSString *left = [mode isEqual:@"english"] ? @"shift" : ([mode isEqual:@"wubi"] ? @"clear" : @"sep");
    NSArray *rows = PRE_LETTER_ROWS;
    return @[rows[0], rows[1], [[@[left] arrayByAddingObjectsFromArray:rows[2]] arrayByAddingObject:@"del"]];
}

@implementation PRELayout {
    PreLayout *_layout;
}
- (instancetype)init {
    if ((self = [super init])) _layout = prelude_layout_open(PREDataDirectory().fileSystemRepresentation);
    return self;
}
- (void)dealloc { prelude_layout_close(_layout); }

- (NSString *)previewMode {
    for (NSString *mode in @[@"qwerty", @"t9", @"english", @"wubi"])
        if (prelude_layout_has(_layout, mode.UTF8String)) return mode;
    return @"qwerty";
}

- (NSDictionary *)mappingFor:(NSString *)mode rows:(NSArray *)rows widths:(NSDictionary **)widths {
    *widths = nil;
    if (!prelude_layout_has(_layout, mode.UTF8String)) return nil;
    NSDictionary *fixed = @{@"del":@"DEL", @"enter":@"ENTER", @"，":@"COMMA",
                            @",":@"COMMA", @"。":@"DOT", @".":@"DOT"};
    NSMutableArray *buttons = [NSMutableArray array];
    __attribute__((objc_precise_lifetime)) NSMutableData *storage = [NSMutableData data];
    // Keep generated IDs alive while Rust borrows their UTF-8 storage.
    __attribute__((objc_precise_lifetime)) NSMutableArray *ids = [NSMutableArray array];
    for (NSUInteger row = 0; row < rows.count; row++) {
        for (NSString *button in rows[row]) {
            NSString *slot = fixed[button] ?: button;
            if ([mode isEqual:@"t9"] && [button containsString:@" "])
                slot = [@"T" stringByAppendingString:[button substringToIndex:1]];
            [ids addObject:slot];
            [buttons addObject:button];
            PreKeySlot item = { slot.UTF8String, (uint32_t)row, 0, 0 };
            [storage appendBytes:&item length:sizeof(item)];
        }
    }
    PreKeySlot *items = storage.mutableBytes;
    if (!prelude_layout_apply(_layout, mode.UTF8String, items, buttons.count)) return nil;
    NSMutableDictionary *mapping = [NSMutableDictionary dictionary];
    NSMutableDictionary *sizes = [NSMutableDictionary dictionary];
    for (NSUInteger i = 0; i < buttons.count; i++) {
        if (items[i].action != i) mapping[buttons[i]] = buttons[items[i].action];
        if (items[i].weight > 0) sizes[buttons[i]] = @(items[i].weight);
    }
    *widths = sizes;
    return mapping;
}
@end
