#import <Cocoa/Cocoa.h>
#import <InputMethodKit/InputMethodKit.h>
#import "PREPreferences.h"
#import <string.h>

int main(int argc, const char *argv[]) {
    @autoreleasepool {
        [NSApplication sharedApplication];
        if (argc == 2 && (!strcmp(argv[1], "--settings") || !strcmp(argv[1], "--manage-english"))) {
            [NSApp setActivationPolicy:NSApplicationActivationPolicyRegular];
            PREOpenSettings();
            [NSApp run];
            return 0;
        }
        NSBundle *bundle = NSBundle.mainBundle;
        NSString *connection = [bundle objectForInfoDictionaryKey:@"InputMethodConnectionName"];
        __attribute__((objc_precise_lifetime)) IMKServer *server =
            [[IMKServer alloc] initWithName:connection bundleIdentifier:bundle.bundleIdentifier];
        if (!server) return 1;
        [NSApp run];
    }
    return 0;
}
