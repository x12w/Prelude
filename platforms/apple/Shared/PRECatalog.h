#pragma once
#import <Foundation/Foundation.h>

// The picker can retain its choice while a document provider is open.
@interface PRECatalogItem : NSObject
@property(nonatomic, readonly) NSString *key, *title, *format, *digest;
@property(nonatomic, readonly) NSUInteger version;
@property(nonatomic, readonly) BOOL active;
@end

@interface PRECatalog : NSObject
@property(nonatomic, readonly) NSArray<PRECatalogItem *> *entries;
@property(nonatomic, readonly) NSInteger selected;
@property(nonatomic, readonly) NSString *selectionDigest;
+ (instancetype)read:(NSString *)kind preferred:(NSString *)key;
@end
