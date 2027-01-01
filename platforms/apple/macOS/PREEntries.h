#import <Foundation/Foundation.h>

@interface PREWordPreview : NSObject
@property(nonatomic, readonly) NSUInteger version, count;
@property(nonatomic, readonly) NSString *sample, *digest, *approval;
+ (instancetype)inspect:(NSString *)content;
@end

@interface PREEntry : NSObject
@property(nonatomic, readonly) NSString *mode, *code, *text, *note, *label;
@property(nonatomic, readonly) NSUInteger count;
@property(nonatomic, readonly) NSString *recordKey;
@end

@interface PREEntries : NSObject
@property(nonatomic, readonly) NSUInteger version, count, approved, trained;
@property(nonatomic, readonly) NSTimeInterval trainedAt;
- (instancetype)initWithList:(NSString *)list pack:(NSString *)pack;
- (NSArray<PREEntry *> *)filter:(NSString *)query mode:(NSString *)mode kind:(NSInteger)kind;
@end
