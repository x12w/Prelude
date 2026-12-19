#pragma once
#import <Foundation/Foundation.h>

// Only continue a run after observing our own edit in this very document.
// Never claim the preceding letters of pasted or pre-existing text. An empty
// key represents one Backspace, nil represents an external edit.
static inline NSString *PRETypedEnglish(NSString *old, NSString *typed, NSString *key, NSString *now) {
    if (!key || !now.length) return nil;
    if (!key.length) {
        if (typed.length < 2 || ![old hasSuffix:typed] ||
            ![now hasSuffix:[old substringToIndex:old.length-1]]) return nil;
        return [typed substringToIndex:typed.length-1];
    }
    if (key.length != 1 || ![now hasSuffix:key]) return nil;
    unichar c = [key characterAtIndex:0];
    if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c == '\'' && typed.length))) return nil;
    NSString *before = [now substringToIndex:now.length-1];
    if (!old.length) return before.length ? nil : key;
    if (before.length < MIN(old.length, 32u) || ![old hasSuffix:before]) return nil;
    if (!typed.length) return key;
    if (typed.length >= 32 || ![before hasSuffix:typed]) return nil;
    return [typed stringByAppendingString:key];
}

// A keyboard extension has no atomic range replacement. Retain the common
// prefix and check each edit. read() returns nil if the document, selection,
// privacy or right edge changes. A refusal may only restore our own suffix.
static inline BOOL PRERepairEnglish(NSString *before, NSString *typed, NSString *word,
                                    NSString *(^read)(void), void (^erase)(void),
                                    void (^insert)(NSString *)) {
    if (!typed.length || typed.length > 32 || ![before hasSuffix:typed] ||
        ![typed canBeConvertedToEncoding:NSASCIIStringEncoding] || !word.length ||
        ![before isEqualToString:read()]) return NO;
    NSUInteger common = 0;
    while (common < typed.length && common < word.length &&
           [word characterAtIndex:common] == [typed characterAtIndex:common]) ++common;
    NSString *current = before;
    for (NSUInteger i = typed.length; i > common; --i) {
        erase();
        NSString *next = read();
        if (!next) return NO;
        if ([next isEqualToString:current]) {
            if (i < typed.length) insert([typed substringFromIndex:i]);
            return NO;
        }
        // A bounded context can reveal one more preceding character.
        NSString *expected = [current substringToIndex:current.length-1];
        if (next.length > current.length || (expected.length ? ![next hasSuffix:expected] : next.length != 0))
            return NO;
        current = next;
    }
    insert([word substringFromIndex:common]);
    if ([current isEqualToString:read()]) {
        insert([typed substringFromIndex:common]);
        return NO;
    }
    return YES;
}
