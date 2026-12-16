#import <Foundation/Foundation.h>
#import <TargetConditionals.h>
#import "prelude_platform.h"

// Only the containing iOS app writes here. Without an App Group the
// extension continues to use its bundled English model and dictionary.
static inline NSString *PREEnglishDirectory(void) {
#if TARGET_OS_IOS
    NSString *group = [NSBundle.mainBundle objectForInfoDictionaryKey:@"PreludeAppGroup"];
    if (!group.length) return nil;
    NSURL *url = [NSFileManager.defaultManager containerURLForSecurityApplicationGroupIdentifier:group];
    return [url URLByAppendingPathComponent:@"Prelude" isDirectory:YES].path;
#else
    return nil; // use the platform loader's Application Support directory
#endif
}
