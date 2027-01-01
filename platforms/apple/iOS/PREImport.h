#pragma once
#import "PREStorage.h"

// Host-only. Keep the security scope for the coordinated read, never store
// an external URL in a profile or pass it to the keyboard extension.
static inline NSString *PREImport(NSString *operation, NSURL *source, NSString *key) {
    NSString *bundled = nil;
    if (key) {
        // The host embeds the keyboard. Its data directory is the only
        // packaged Chinese dictionary, so validate against that exact copy.
        NSURL *plugin = [NSBundle.mainBundle.builtInPlugInsURL URLByAppendingPathComponent:@"PreludeKeyboard.appex"];
        NSBundle *keyboard = plugin ? [NSBundle bundleWithURL:plugin] : nil;
        bundled = [keyboard.resourcePath stringByAppendingPathComponent:@"data"];
        if (!bundled.length) return nil;
    }
    if (!source) return PREProfileOperation(operation, nil, key, bundled);
    if (!source.isFileURL) return nil;
    BOOL scoped = [source startAccessingSecurityScopedResource];
    __block NSString *result = nil;
    NSFileCoordinator *reader = [[NSFileCoordinator alloc] initWithFilePresenter:nil];
    [reader coordinateReadingItemAtURL:source options:0 error:nil byAccessor:^(NSURL *file) {
        result = PREProfileOperation(operation, file.path, key, bundled);
    }];
    if (scoped) [source stopAccessingSecurityScopedResource];
    return result;
}
