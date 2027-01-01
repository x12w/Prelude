#import "PREPreferences.h"

@interface PREDesktopOptions ()
@property(nonatomic, strong) NSMutableDictionary *options;
@property(nonatomic, strong) NSMutableArray *modes, *usable;
@end

static void collectOption(void *context, const char *key, int32_t value) {
    PREDesktopOptions *result = (__bridge PREDesktopOptions *)context;
    result.options[@(key)] = @(value);
}

static void collectMode(void *context, int32_t mode, int32_t usable) {
    PREDesktopOptions *result = (__bridge PREDesktopOptions *)context;
    [result.modes addObject:@(mode)];
    if (usable) [result.usable addObject:@(mode)];
}

@implementation PREDesktopOptions
+ (instancetype)read {
    PREDesktopOptions *result = [self new];
    result.options = [NSMutableDictionary dictionary];
    result.modes = [NSMutableArray array];
    result.usable = [NSMutableArray array];
    if (!prelude_read_settings(NULL, (__bridge void *)result, collectOption, collectMode)) return nil;
    return result;
}
- (NSDictionary *)values { return _options; }
- (NSArray *)ordered { return _modes; }
- (NSArray *)available { return _usable; }
@end
