#pragma once
#import <Foundation/Foundation.h>
#import "prelude.h"

// The host preview and the extension each hold their own immutable snapshot.
@interface PRELayout : NSObject
@property(nonatomic, readonly) NSString *previewMode;
- (NSDictionary *)mappingFor:(NSString *)mode rows:(NSArray *)rows widths:(NSDictionary **)widths;
@end

NSArray *PRELetterRows(NSString *mode);

static inline NSString *PRELayoutMode(BOOL direct, NSInteger mode) {
    return direct ? @"english" : mode == PRE_T9 ? @"t9" : mode == PRE_WUBI ? @"wubi" : @"qwerty";
}

static inline double PRESlotWeight(NSString *slot, NSDictionary *widths) {
    if (widths[slot]) return [widths[slot] doubleValue];
    if ([slot isEqual:@"space"]) return 3.5;
    if ([slot isEqual:@"enter"]) return 1.65;
    if ([slot isEqual:@"123"] || [slot isEqual:@"letters"]) return 1.25;
    if ([@[@"del",@"shift",@"sep",@"clear",@"#+="] containsObject:slot]) return 1.4;
    return 1;
}
