#import <Foundation/Foundation.h>
#import "prelude.h"

NS_ASSUME_NONNULL_BEGIN

#if TARGET_OS_OSX
@interface PREInkCandidate : NSObject
@property(nonatomic, readonly) NSString *text, *reading;
@end
#endif

// Snapshots own their strings so host callbacks can re-enter the controller.
@interface PREState : NSObject
#if TARGET_OS_OSX
+ (instancetype)sampleWithAppearance:(PreludeAppearance)appearance language:(int)language pageSize:(int)pageSize index:(int)index;
#endif
@property(nonatomic, readonly) uint64_t revision;
@property(nonatomic, readonly) int mode, page, total, highlighted, uiLanguage;
@property(nonatomic, readonly) BOOL composing, punctuation, choosingMethod, panelPreedit;
@property(nonatomic, readonly) int pageSize;
@property(nonatomic, readonly) PreludeAppearance appearance;
@property(nonatomic, readonly) NSUInteger caret; // UTF-16 index for Cocoa
@property(nonatomic, readonly) NSString *preedit, *commit;
@property(nonatomic, readonly) int englishEdit;
@property(nonatomic, readonly) NSString *englishPrefix;
@property(nonatomic, readonly) NSArray<NSString *> *words, *hints;
@end

@interface PREInput : NSObject
- (nullable instancetype)initWithOptions:(unsigned)options;
#if TARGET_OS_IOS
- (BOOL)selectionChanged;
- (nullable PREInput *)newSessionWithOptions:(unsigned)options;
#endif
- (PREState *)state;
- (void)reset;
- (BOOL)canUseContext;
#if TARGET_OS_OSX
- (unsigned)contextRequest:(unsigned)key modifiers:(unsigned)modifiers;
- (NSString *)trialText;
- (BOOL)trialKey:(unsigned)key modifiers:(unsigned)modifiers;
- (BOOL)trialChoice:(NSInteger)index revision:(uint64_t)revision;
- (void)clearTrial;
- (BOOL)canPaste;
- (void)acknowledge:(uint64_t)revision;
- (nullable PREState *)clipboard:(NSString *)text;
- (NSArray<PREInkCandidate *> *)handwritten:(NSData *)sample;
- (NSArray<NSString *> *)assist:(NSString *)query;
#endif
- (void)setPrivacy:(int)level;
- (void)contextBefore:(nullable NSString *)text;
- (void)anchorEnglish;
- (nullable PREState *)englishAfter:(NSString *)text typed:(nullable NSString *)typed;
- (nullable NSData *)englishKeyProbabilities;
- (nullable PREState *)key:(unsigned)key modifiers:(unsigned)modifiers;
- (nullable PREState *)choose:(NSInteger)index revision:(uint64_t)revision;
@end
NS_ASSUME_NONNULL_END
