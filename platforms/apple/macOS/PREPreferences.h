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

@interface PREDesktopOptions : NSObject
@property(nonatomic, readonly) NSDictionary<NSString *, NSNumber *> *values;
@property(nonatomic, readonly) NSArray<NSNumber *> *ordered, *available;
+ (instancetype)read;
@end

static inline NSString *PREModeKey(NSString *prefix, NSInteger mode) {
    return [prefix stringByAppendingString:@(pre_code((int)mode))];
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
