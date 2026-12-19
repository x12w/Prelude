// No keyboard extension or permissions required. On macOS run
// clang -fobjc-arc -fblocks -framework Foundation english-edit.m -o /tmp/prelude-edit
#import "../apple/iOS/PREEnglishEdit.h"
#include <assert.h>
#include <stdio.h>

static void repair(NSString *initial, NSString *typed, NSString *word, NSInteger refuse,
                   NSInteger lostFocus, NSString *expected, NSInteger deletes) {
    NSMutableString *document = initial.mutableCopy;
    __block NSInteger edits = 0, erases = 0;
    BOOL ok = PRERepairEnglish(initial, typed, word, ^NSString *{
        return edits == lostFocus ? nil : document.copy;
    }, ^{
        ++erases;
        if (++edits != refuse) [document deleteCharactersInRange:NSMakeRange(document.length-1, 1)];
    }, ^(NSString *value) {
        if (++edits != refuse) [document appendString:value];
    });
    assert(ok == (refuse < 0 && lostFocus < 0 && [initial hasSuffix:typed]));
    assert([expected isEqualToString:document] && erases == deletes);
}

int main(void) {
    @autoreleasepool {
        assert([PRETypedEnglish(nil, nil, @"t", @"t") isEqual:@"t"]);
        assert([PRETypedEnglish(@"say ", nil, @"t", @"say t") isEqual:@"t"]);
        assert([PRETypedEnglish(@"say te", @"te", @"h", @"say teh") isEqual:@"teh"]);
        assert([PRETypedEnglish(@"say teh", @"teh", @"", @"say te") isEqual:@"te"]);
        assert(!PRETypedEnglish(@"say te", @"te", @"h", @"other teh"));
        assert(!PRETypedEnglish(@"say te", @"te", nil, @"say teh"));
        assert(!PRETypedEnglish(@"say te", @"te", @" ", @"say te "));
        assert(!PRETypedEnglish(@"say te", @"te", @"h", @"say te"));
        repair(@"say teh", @"teh", @"the ", -1, -1, @"say the ", 2);
        repair(@"teh", @"teh", @"the ", -1, -1, @"the ", 2);
        repair(@"i", @"i", @"I ", -1, -1, @"I ", 1);
        repair(@"已输入🐖 wrold", @"wrold", @"world ", -1, -1, @"已输入🐖 world ", 4);
        repair(@"say teh", @"teh", @"the ", 1, -1, @"say teh", 1);
        repair(@"say teh", @"teh", @"the ", 2, -1, @"say teh", 2);
        repair(@"say teh", @"teh", @"the ", 3, -1, @"say teh", 2);
        repair(@"say teh", @"teh", @"the ", -1, 0, @"say teh", 0);
        repair(@"say teh", @"teh", @"the ", -1, 1, @"say te", 1);
        repair(@"say another", @"teh", @"the ", -1, -1, @"say another", 0);
        puts("OK: English typed run, corrections, selection invalidation and document refusal");
    }
}
