#import <Foundation/Foundation.h>

@interface PREPack : NSObject
@property(nonatomic, readonly) NSString *key, *locale, *title, *group, *summary;
@property(nonatomic, readonly) NSString *state, *version;
@property(nonatomic, readonly) NSUInteger count, kib;
@property(nonatomic, readonly) BOOL installed, available, newer;
@end

@interface PREPacks : NSObject
@property(nonatomic, readonly) NSArray<PREPack *> *items;
- (instancetype)initWithFamily:(NSString *)family channel:(NSString *)channel languageGroup:(NSString *)label;
- (NSArray<PREPack *> *)filter:(NSString *)text language:(NSInteger)language
                         group:(NSString *)group scope:(NSInteger)scope;
@end
