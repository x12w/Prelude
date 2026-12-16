#import "PREStorage.h"

// For the iOS containing app and the explicitly launched macOS resource
// helper only. Never a member of the keyboard extension target.
@interface PREUpdate : NSObject
@property(nonatomic, readonly) BOOL canInstall;
@property(nonatomic, readonly) BOOL canRestore;
@property(nonatomic, readonly) BOOL canCheck;
@property(nonatomic, readonly) NSString *message;
- (void)perform:(enum PreludeEnglishOperation)operation completion:(void (^)(void))completion;
@end
