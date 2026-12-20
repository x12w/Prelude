#import <Cocoa/Cocoa.h>
#import "prelude_platform.h"
#import "prelude_card.h"

static inline int PRELocale(int setting) {
    return setting == 9 ? prelude_ui_locale(setting, NSLocale.preferredLanguages.firstObject.UTF8String) : setting;
}

// Only static UI labels belong in the catalog, never candidate or user text.
static inline NSString *PREString(int locale, NSString *label) {
    return locale ? @(prelude_ui_label(locale, label.UTF8String)) : label;
}

static inline NSString *PRETake(char *result) {
    if (!result) return nil;
    NSString *s = @(result);
    prelude_free_text(result);
    return s;
}

static inline NSString *PRECommand(NSString *op, NSString *a, NSString *b, NSString *c) {
    return PRETake(prelude_command(NULL, op.UTF8String, a.UTF8String, b.UTF8String, c.UTF8String));
}

static inline NSDictionary<NSString *, NSNumber *> *PREPreferences(void) {
    NSString *summary = PRECommand(@"settings", nil, nil, nil);
    if (!summary) return nil;
    NSMutableDictionary *prefs = [NSMutableDictionary dictionary];
    for (NSString *line in [summary componentsSeparatedByString:@"\n"]) {
        NSArray<NSString *> *fields = [line componentsSeparatedByString:@"\t"];
        if (fields.count == 2) prefs[fields[0]] = @(fields[1].integerValue);
    }
    return prefs;
}

static inline NSString *PREModeKey(NSString *prefix, NSInteger mode) {
    return [prefix stringByAppendingString:@(pre_code((int)mode))];
}

static inline NSArray<NSNumber *> *PREModes(NSDictionary<NSString *, NSNumber *> *prefs, BOOL filter) {
    NSMutableArray *result = [NSMutableArray array];
    for (NSNumber *number in @[@0, @4, @2, @3, @5, @6, @7, @8, @9, @10, @11]) {
        int m = number.intValue;
        if (filter && (!prefs[PREModeKey(@"enable.", m)].boolValue ||
                       !prefs[PREModeKey(@"installed.", m)].boolValue)) continue;
        [result addObject:number];
    }
    [result sortUsingComparator:^NSComparisonResult(NSNumber *a, NSNumber *b) {
        int i = prefs[PREModeKey(@"order.", a.intValue)].intValue ?: 100;
        int j = prefs[PREModeKey(@"order.", b.intValue)].intValue ?: 100;
        return [@(i) compare:@(j)];
    }];
    return result;
}
static inline unsigned PREModifiers(NSEventModifierFlags f) {
    return ((f & NSEventModifierFlagShift) ? PRE_SHIFT : 0)
         | ((f & NSEventModifierFlagControl) ? PRE_CTRL : 0)
         | ((f & NSEventModifierFlagOption) ? PRE_ALT : 0)
         | ((f & NSEventModifierFlagCommand) ? PRE_META : 0)
         | ((f & NSEventModifierFlagCapsLock) ? PRE_CAPS : 0);
}
unsigned PRECode(NSEvent *event, unsigned mods);
void PREOpenSettings(void);
