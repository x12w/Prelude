#import <Cocoa/Cocoa.h>
#import "PREInput.h"

@interface PREButton : NSButton
@property(nonatomic) uint64_t revision;
@property(nonatomic) unsigned key;
@end

@interface PRECardView : NSView
- (instancetype)initWithState:(PREState *)state width:(CGFloat)width height:(CGFloat)height
                        target:(id)target action:(SEL)action;
@end

@interface PREPanel : NSPanel
- (void)present:(PREState *)state at:(NSRect)caret target:(id)target action:(SEL)action;
- (void)dismiss;
@end
