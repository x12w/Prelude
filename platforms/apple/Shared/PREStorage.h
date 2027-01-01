#import <Foundation/Foundation.h>
#import <TargetConditionals.h>
#import "prelude_platform.h"

// Only the containing app installs resources. The keyboard may also save
// appearance preferences. Missing App Group access keeps bundled data.
static inline NSString *PREDataDirectory(void) {
#if TARGET_OS_IOS
    NSString *group = [NSBundle.mainBundle objectForInfoDictionaryKey:@"PreludeAppGroup"];
    if (!group.length) return nil;
    NSURL *url = [NSFileManager.defaultManager containerURLForSecurityApplicationGroupIdentifier:group];
    return [url URLByAppendingPathComponent:@"Prelude" isDirectory:YES].path;
#else
    return nil; // use the platform loader's Application Support directory
#endif
}

#if TARGET_OS_IOS
static inline NSString *PREProfileOperation(NSString *name, NSString *source, NSString *key, NSString *bundled) {
    NSString *user = PREDataDirectory();
    if (!user.length) return nil;
    char *result = prelude_command(user.fileSystemRepresentation, name.UTF8String,
                                   source.fileSystemRepresentation, key.UTF8String, bundled.fileSystemRepresentation);
    if (!result) return nil;
    NSString *value = @(result);
    prelude_free_text(result);
    return value;
}
static inline NSString *PREProfileCommand(NSString *name, NSString *source) {
    return PREProfileOperation(name, source, nil, nil);
}
#endif
