#import <Cocoa/Cocoa.h>
#import <InputMethodKit/InputMethodKit.h>
#import "PREUpdate.h"
#import <string.h>

static void present(PREUpdate *updates, enum PreludeEnglishOperation operation) {
    [updates perform:operation completion:^{
        NSAlert *alert = [NSAlert new];
        alert.messageText = @"英文词库与模型";
        alert.informativeText = [updates.message stringByAppendingString:@"\n\n只在检查或下载时访问稳定频道。键盘离线预测，下一个单词开始使用新资源。"];
        [alert addButtonWithTitle:updates.canInstall ? @"下载并使用" : @"检查更新"];
        [alert addButtonWithTitle:@"关闭"];
        if (updates.canRestore) [alert addButtonWithTitle:@"恢复内置版本"];
        [NSApp activateIgnoringOtherApps:YES];
        NSModalResponse result = [alert runModal];
        if (result == NSAlertFirstButtonReturn)
            present(updates, updates.canInstall ? PRE_EN_INSTALL : PRE_EN_CHECK);
        else if (result == NSAlertThirdButtonReturn && updates.canRestore) {
            NSAlert *confirm = [NSAlert new];
            confirm.messageText = @"移除下载的英文资源，恢复内置版本？";
            [confirm addButtonWithTitle:@"取消"];
            [confirm addButtonWithTitle:@"恢复"];
            present(updates, [confirm runModal] == NSAlertSecondButtonReturn ? PRE_EN_RESTORE : PRE_EN_STATUS);
        } else [NSApp terminate:nil];
    }];
}

int main(int argc, const char *argv[]) {
    @autoreleasepool {
        [NSApplication sharedApplication];
        if (argc == 2 && strcmp(argv[1],"--manage-english") == 0) {
            [NSApp setActivationPolicy:NSApplicationActivationPolicyAccessory];
            present([PREUpdate new], PRE_EN_STATUS);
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
