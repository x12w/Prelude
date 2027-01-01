#import <UIKit/UIKit.h>

@interface PREExtensionMenu : NSObject
@property(nonatomic,readonly) UIButton *button;
- (instancetype)initWithHost:(UIViewController *)host kind:(NSString *)kind
                       title:(NSString *)title changed:(void (^)(void))changed;
- (void)refresh;
@end
