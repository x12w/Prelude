#import <UIKit/UIKit.h>
#import <QuartzCore/QuartzCore.h>
#import <dispatch/dispatch.h>
#include <math.h>
#include <stdlib.h>
#import "PREInput.h"
#import "PREEnglishEdit.h"
#import "PREMaterial.h"
#import "PRELayout.h"

typedef NS_ENUM(NSInteger, Layer) { Letters, Numbers, Symbols };

@interface PREKeyFace : UIView
@property(nonatomic) PreArt art;
@property(nonatomic) PREKeyParts parts;
@property(nonatomic) NSInteger row;
@property(nonatomic) BOOL pressed, accented;
@property(nonatomic) CGFloat across, margin; // margin leaves room for shadows and joined keys
@end
@implementation PREKeyFace
- (void)drawRect:(CGRect)dirty {
    PREPaintKeyAt(_art, CGRectInset(self.bounds, _margin, _margin), _row, _parts, _pressed, _across, _accented, 3);
}
@end

@interface PREDeckView : UIView
@property(nonatomic) PreArt art;
@property(nonatomic) CGFloat bar;
@end
@implementation PREDeckView
- (void)drawRect:(CGRect)dirty { PREPaintDeck(_art, self.bounds.size, _bar); }
@end

@interface PREKey : UIButton
@property(nonatomic, strong) PREKeyFace *face;
- (void)paint:(PreArt)art row:(NSInteger)row parts:(PREKeyParts)parts;
@property(nonatomic, copy) NSString *value;
@property(nonatomic) CGFloat weight;
@property(nonatomic) uint64_t revision;
@property(nonatomic) CGFloat extraLeft, extraRight;
@end
@implementation PREKey
- (BOOL)pointInside:(CGPoint)p withEvent:(UIEvent *)event {
    CGRect box = self.bounds;
    box.origin.x -= self.extraLeft;
    box.size.width += self.extraLeft + self.extraRight;
    return CGRectContainsPoint(box, p);
}
- (void)setHighlighted:(BOOL)on {
    [super setHighlighted:on];
    if (!_face) { self.alpha = on ? 0.5 : 1; return; }
    _face.pressed = on;
    [_face setNeedsDisplay];
}
- (void)paint:(PreArt)art row:(NSInteger)row parts:(PREKeyParts)parts {
    if (!art.style) return;
    self.layer.shadowOpacity = 0;
    self.backgroundColor = UIColor.clearColor;
    self.tintColor = PREColor(PREInkColor(art, parts));
    [self setTitleColor:self.tintColor forState:UIControlStateNormal];
    self.titleLabel.font = PRETypeface(art,self.titleLabel.font.pointSize,parts & (PREFocus|PREEnter));
    PREKeyFace *face = [[PREKeyFace alloc] initWithFrame:self.bounds];
    face.backgroundColor = UIColor.clearColor;
    face.opaque = NO;
    face.userInteractionEnabled = NO;
    face.contentMode = UIViewContentModeRedraw;
    face.art=art; face.parts=parts; face.row=row;
    [self insertSubview:face atIndex:0];
    self.face = face;
}
- (void)layoutSubviews {
    [super layoutSubviews];
    if (_face) {
        CGRect r = self.bounds;
        if (_face.art.style == PRE_GRID && !(_face.parts & PRECandidate)) {
            CGFloat gap = self.superview.bounds.size.width < 350 ? 4 : 6;
            r=CGRectInset(r,-gap/2,-3);
        }
        if (pre_is_preset(_face.art.style) && !(_face.parts & PRECandidate)) {
            _face.margin=4;
            _face.across=CGRectGetMidX(self.frame)/MAX(1,self.superview.bounds.size.width);
            r=CGRectInset(r,-4,-4);
        }
        _face.frame=r;
    }
}
@end

static PREKey *button(NSString *title, CGFloat size, BOOL special) {
    PREKey *b = [[PREKey alloc] initWithFrame:CGRectZero];
    b.weight = 1;
    [b setTitle:title forState:UIControlStateNormal];
    [b setTitleColor:UIColor.labelColor forState:UIControlStateNormal];
    b.titleLabel.font = [UIFont systemFontOfSize:size weight:UIFontWeightRegular];
    b.titleLabel.adjustsFontSizeToFitWidth = YES;
    b.titleLabel.minimumScaleFactor = 0.7;
    b.backgroundColor = special ? UIColor.systemGray4Color : UIColor.secondarySystemGroupedBackgroundColor;
    b.layer.cornerRadius = 6;
    b.layer.shadowOpacity = 0.24;
    b.layer.shadowOffset = CGSizeMake(0, 1);
    b.layer.shadowRadius = 0.4;
    return b;
}

static NSString *returnTitle(UIReturnKeyType type) {
    switch (type) {
        case UIReturnKeyGo: return @"前往";
        case UIReturnKeySearch: case UIReturnKeyGoogle: case UIReturnKeyYahoo: return @"搜索";
        case UIReturnKeyDone: return @"完成";
        case UIReturnKeyNext: return @"下一项";
        case UIReturnKeyJoin: return @"加入";
        case UIReturnKeySend: return @"发送";
        case UIReturnKeyContinue: return @"继续";
        default: return @"换行";
    }
}

@interface PREKeyboardViewController : UIInputViewController
@end

@implementation PREKeyboardViewController {
    PREInput *_input;
    PREState *_state;
    // English inserts immediately. Only the second session runs on this
    // serial queue, never the document proxy or UIKit.
    PREInput *_english;
    NSOperationQueue *_queries;
    NSString *_requested, *_requestedRight, *_typedEnglish;
    NSData *_probabilities;
    NSUInteger _generation;
    BOOL _delivered, _literalField;
    unsigned _lastChinese;
    Layer _layer;
    unsigned _preferredMode;
    BOOL _upper, _caps, _secure, _changing, _hasDocument, _globeVisible;
    NSTimeInterval _lastShift;
    NSUUID *_document;
    UIKeyboardType _type;
    UIReturnKeyType _returnType;
    NSArray<NSArray<PREKey *> *> *_rows;
    UIView *_keyboard, *_strip;
    PreArt _art;
    PREDeckView *_deck;
    NSString *_localStyle;
    PRELayout *_keyLayout;
    PREKey *_mode, *_cancel, *_previous, *_next, *_return;
    UILabel *_marked;
    UIScrollView *_candidates;
    NSTimer *_repeat;
    NSLayoutConstraint *_height;
    NSInteger _panSteps;
}

- (void)viewDidLoad {
    [super viewDidLoad];
    _input = [[PREInput alloc] initWithOptions:PRE_TOUCH | PRE_LIGHT];
    _preferredMode = PRE_SET_PINYIN;
    _lastChinese = PRE_SET_PINYIN;
    _queries = [NSOperationQueue new];
    _queries.maxConcurrentOperationCount = 1;
    _queries.qualityOfService = NSQualityOfServiceUserInitiated;
    _state = _input.state;
    _keyboard = [UIView new];
    _keyboard.backgroundColor = UIColor.systemGray5Color;
    [self.view addSubview:_keyboard];
    _strip = [UIView new]; _strip.userInteractionEnabled = NO;
    [_keyboard addSubview:_strip];
    _mode = button(@"拼音 ▾", 14, NO);
    _mode.showsMenuAsPrimaryAction = YES;
    _marked = [UILabel new];
    _marked.font = [UIFont systemFontOfSize:16 weight:UIFontWeightMedium];
    _marked.lineBreakMode = NSLineBreakByTruncatingHead;
    _marked.userInteractionEnabled = YES;
    [_marked addGestureRecognizer:[[UIPanGestureRecognizer alloc] initWithTarget:self action:@selector(pan:)]];
    _cancel = button(@"×", 20, YES);
    _cancel.accessibilityLabel = @"取消组词";
    [_cancel addTarget:self action:@selector(cancel) forControlEvents:UIControlEventTouchUpInside];
    _previous = button(@"‹", 22, YES);
    _previous.accessibilityLabel = @"上一页";
    _previous.tag = PRE_PAGE_UP;
    _next = button(@"›", 22, YES);
    _next.accessibilityLabel = @"下一页";
    _next.tag = PRE_PAGE_DOWN;
    for (PREKey *key in @[_previous, _next]) {
        [key addTarget:self action:@selector(page:) forControlEvents:UIControlEventTouchUpInside];
    }
    _candidates = [UIScrollView new];
    _candidates.showsHorizontalScrollIndicator = NO;
    for (UIView *v in @[_mode, _marked, _cancel, _previous, _next, _candidates]) {
        if ([v isKindOfClass:UIButton.class]) {
            v.backgroundColor = UIColor.clearColor;
            v.layer.shadowOpacity = 0;
        }
        [_keyboard addSubview:v];
    }
    [self loadMaterial];
    [self rebuild];
    [self refresh];
}

- (void)viewWillAppear:(BOOL)animated {
    [super viewWillAppear:animated];
    // A keyboard extension has a much smaller memory budget than the host
    // app. Swap only between presentations, after the previous composition
    // and any in-flight English lookup have released their shared owner.
    if (!_input || (!_hasDocument && !_queries.operationCount && [_input selectionChanged])) {
        [self discardEnglish];
        _input = nil;
        _input = [[PREInput alloc] initWithOptions:PRE_TOUCH | PRE_LIGHT];
        _state = _input.state;
    }
    _keyLayout = [PRELayout new];
    [self loadMaterial];
    if (!_height) {
        _height = [self.view.heightAnchor constraintEqualToConstant:274];
        _height.priority = UILayoutPriorityRequired - 1;
        _height.active = YES;
    }
    [self synchronize:YES];
}

- (void)viewWillDisappear:(BOOL)animated {
    [self stopRepeat];
    [self discardEnglish];
    [_input reset];
    _hasDocument = NO;
    _document = nil;
    _state = _input.state;
    [self refresh];
    [super viewWillDisappear:animated];
}

- (void)viewDidLayoutSubviews {
    [super viewDidLayoutSubviews];
    if (self.needsInputModeSwitchKey != _globeVisible) [self rebuild];
    CGRect frame = UIEdgeInsetsInsetRect(self.view.bounds, self.view.safeAreaInsets);
    _keyboard.frame = frame;
    CGFloat w = frame.size.width, h = frame.size.height;
    BOOL compact = self.traitCollection.verticalSizeClass == UIUserInterfaceSizeClassCompact;
    CGFloat desired = compact ? 216 : w >= 700 ? 312 : 274;
    if (_height && _height.constant != desired) _height.constant = desired;
    CGFloat top = compact ? 26 : 31, strip = compact ? 35 : 42;
    _strip.frame = CGRectMake(0, 0, w, top+strip);
    if (_deck.bar != top+strip) { _deck.bar = top+strip; [_deck setNeedsDisplay]; }
    _mode.frame = CGRectMake(2, 0, 67, top);
    _cancel.frame = CGRectMake(w - 35, 0, 34, top);
    _marked.frame = CGRectMake(70, 0, MAX(0, w - 104), top);
    BOOL paged = _state.total > PRE_PAGE_SIZE;
    _previous.frame = CGRectMake(w - 70, top, 34, strip);
    _next.frame = CGRectMake(w - 36, top, 34, strip);
    _candidates.frame = CGRectMake(0, top, MAX(0, w - (paged ? 70 : 0)), strip);
    CGFloat x = 3;
    for (PREKey *choice in _candidates.subviews) {
        if (![choice isKindOfClass:PREKey.class]) continue;
        CGFloat width = MAX(42, ceil([choice sizeThatFits:CGSizeMake(CGFLOAT_MAX, strip)].width) + 22);
        choice.frame = CGRectMake(x, 1, width, strip - 4);
        x += width + 3;
    }
    _candidates.contentSize = CGSizeMake(x, strip);
    CGFloat step = MAX(0, h - top - strip) / _rows.count;
    for (NSUInteger i = 0; i < _rows.count; ++i) {
        NSArray<PREKey *> *row = _rows[i];
        CGFloat units = 0;
        for (PREKey *key in row) units += key.weight;
        CGFloat gap = w < 350 ? 4 : 6;
        CGFloat margin = row.count == 9 && i == 1 ? w / 20 : 0;
        CGFloat unit = MAX(0, w - 2 * margin) / MAX(1, units);
        x = margin;
        PREKey *prior = nil;
        float last = 0;
        const float *weights = _probabilities.length == 26 * sizeof(float) ? _probabilities.bytes : NULL;
        for (PREKey *key in row) {
            key.frame = CGRectMake(round(x + gap/2), round(top + strip + i * step + 2),
                                   MAX(0, round(unit * key.weight - gap)), MAX(0, round(step - 6)));
            x += unit * key.weight;
            key.extraLeft = key.extraRight = 0;
            unichar ch = key.value.length == 1 ? [key.value characterAtIndex:0] : 0;
            if (!weights || ch < 'a' || ch > 'z') { prior = nil; continue; }
            float next = weights[ch-'a'];
            if (prior) {
                // Only divide the otherwise untappable gap. No key ever
                // loses any of its visible area, even on a peaked prior.
                CGFloat space = MAX(0, CGRectGetMinX(key.frame) - CGRectGetMaxX(prior.frame));
                CGFloat fraction = MAX(.22, MIN(.78, (last + .025) / (next + last + .05)));
                prior.extraRight = space * fraction;
                key.extraLeft = space - prior.extraRight;
            }
            prior = key;
            last = next;
        }
    }
}

- (void)synchronize:(BOOL)force {
    if (_changing) return;
    id<UITextDocumentProxy> proxy = self.textDocumentProxy;
    BOOL secure = proxy.isSecureTextEntry;
    UIKeyboardType type = proxy.keyboardType;
    NSUUID *document = proxy.documentIdentifier;
    if (force || !_hasDocument || (_document != document && ![_document isEqual:document]) || type != _type ||
        _secure != secure || _returnType != proxy.returnKeyType) {
        [self stopRepeat];
        [self discardEnglish];
        _secure = secure;
        _document = document;
        _hasDocument = YES;
        _type = type;
        _returnType = proxy.returnKeyType;
        _upper = _caps = NO;
        _lastShift = 0;
        BOOL numbers = type == UIKeyboardTypeNumberPad || type == UIKeyboardTypeDecimalPad ||
                       type == UIKeyboardTypeNumbersAndPunctuation || type == UIKeyboardTypeASCIICapableNumberPad ||
                       type == UIKeyboardTypePhonePad;
        _layer = numbers ? Numbers : Letters;
        [_input setPrivacy:secure ? PRE_SECURE : PRE_NORMAL];
        [_input reset];
        // A numeric or address field only overrides the layout temporarily.
        BOOL ascii = numbers || type == UIKeyboardTypeEmailAddress || type == UIKeyboardTypeURL ||
                     type == UIKeyboardTypeASCIICapable;
        _literalField = ascii;
        if (!secure) [_input key:ascii ? PRE_SET_ENGLISH : _preferredMode modifiers:0];
        _state = _input.state;
        [self rebuild];
        [self refresh];
        [self requestEnglish];
    }
}

// English is already in the document. Forget replacement rights on
// movement or external editing without writing anything back.
- (void)externalEdit {
    if (_changing) return;
    if (_state.mode == PRE_ENGLISH_PREDICT) {
        [self synchronize:NO];
        [self requestEnglish];
        return;
    }
    [_input reset];
    _state = _input.state;
    [self synchronize:NO];
    [self refresh];
}
- (void)textDidChange:(id<UITextInput>)textInput { [self externalEdit]; }
- (void)selectionDidChange:(id<UITextInput>)textInput { [self externalEdit]; }

- (BOOL)direct {
    return _secure || !_input || _state.mode == PRE_ENGLISH || _state.mode == PRE_ENGLISH_PREDICT;
}

- (void)discardEnglish {
    ++_generation;
    [_queries cancelAllOperations];
    _english = nil;
    _requested = _requestedRight = _typedEnglish = nil;
    _delivered = NO;
    _probabilities = nil;
}

- (NSString *)englishContext {
    if (_secure || _literalField || !_hasDocument || _layer != Letters || _state.mode != PRE_ENGLISH_PREDICT)
        return nil;
    id<UITextDocumentProxy> proxy = self.textDocumentProxy;
    if (proxy.isSecureTextEntry || proxy.selectedText.length ||
        ![_document isEqual:proxy.documentIdentifier]) return nil;
    NSString *right = proxy.documentContextAfterInput;
    if (right.length) {
        unichar first = [right characterAtIndex:0];
        if ([NSCharacterSet.alphanumericCharacterSet characterIsMember:first] ||
            first == '\'' || first == 0x2019 || first == '@' || first == '_') return nil;
    }
    NSString *before = proxy.documentContextBeforeInput;
    if (!before.length) return @"";
    NSUInteger pos = before.length > 128 ? before.length - 128 : 0;
    if (pos && CFStringIsSurrogateLowCharacter([before characterAtIndex:pos])) ++pos;
    return [before substringFromIndex:pos];
}

- (NSString *)englishRight {
    NSString *right = self.textDocumentProxy.documentContextAfterInput ?: @"";
    return right.length > 32 ? [right substringToIndex:32] : right;
}

- (BOOL)currentEnglish {
    return [_requested isEqualToString:[self englishContext]] &&
           [_requestedRight isEqualToString:[self englishRight]];
}

- (void)requestEnglish { [self requestEnglishAfterKey:nil]; }

- (void)requestEnglishAfterKey:(NSString *)key {
    if (_state.mode != PRE_ENGLISH_PREDICT) return;
    NSString *text = [self englishContext];
    if (!text.length) {
        [self discardEnglish];
        _state = _input.state;
        [self refresh];
        return;
    }
    NSString *right = [self englishRight];
    BOOL sameEdge = [_requestedRight isEqualToString:right];
    if (sameEdge && [_requested isEqualToString:text]) return;
    NSString *typed = (!_requested || sameEdge) ? PRETypedEnglish(_requested, _typedEnglish, key, text) : nil;
    [_queries cancelAllOperations];
    NSUInteger epoch = ++_generation;
    _requested = text.copy;
    _requestedRight = right.copy;
    _typedEnglish = typed;
    _delivered = NO;
    _probabilities = nil;
    [self.view setNeedsLayout];
    if (!_english) {
        _english = [_input newSessionWithOptions:PRE_TOUCH | PRE_LIGHT];
        [_english key:PRE_SET_ENGLISH_PREDICT modifiers:0];
    }
    PREInput *worker = _english;
    __weak typeof(self) weak = self;
    [_queries addOperationWithBlock:^{
        PREState *answer = [worker englishAfter:text typed:typed];
        NSData *weights = [worker englishKeyProbabilities];
        dispatch_async(dispatch_get_main_queue(), ^{
            typeof(self) owner = weak;
            if (!owner || owner->_generation != epoch || !answer ||
                ![owner currentEnglish]) return;
            owner->_state = answer;
            owner->_probabilities = weights;
            owner->_delivered = YES;
            [owner refresh];
        });
    }];
}

- (void)didInsert:(NSString *)key {
    if (_state.mode == PRE_ENGLISH_PREDICT) [self requestEnglishAfterKey:key];
    else [self refresh];
}

- (void)loadMaterial {
    NSString *dir = PREDataDirectory();
    _localStyle = dir.length ? nil : PRELocalMaterial();
    _art = PREMaterial(dir.length ? dir : _localStyle, self.traitCollection);
    _keyboard.backgroundColor = _art.style ? PREColor(_art.c.base) : UIColor.systemGray5Color;
    self.view.backgroundColor = _art.style ? _keyboard.backgroundColor : UIColor.clearColor;
    _strip.backgroundColor = _art.style ? PREColor(_art.c.deck) : UIColor.clearColor;
    if (!_deck) {
        _deck = [PREDeckView new];
        _deck.userInteractionEnabled = NO;
        _deck.contentMode = UIViewContentModeRedraw;
        _deck.autoresizingMask = UIViewAutoresizingFlexibleWidth | UIViewAutoresizingFlexibleHeight;
        [self.view insertSubview:_deck atIndex:0];
    }
    _deck.frame = self.view.bounds;
    _deck.hidden = !pre_is_preset(_art.style);
    if (!_deck.hidden) {
        _keyboard.backgroundColor = _strip.backgroundColor = UIColor.clearColor;
        self.view.backgroundColor = PREColor(_art.c.deck);
        _deck.art = _art;
        _deck.bar = MAX(44, CGRectGetHeight(_strip.frame));
        [_deck setNeedsDisplay];
    }
    UIColor *fore = _art.style ? PREColor(_art.c.deckInk) : UIColor.labelColor;
    for (PREKey *k in @[_mode,_cancel,_previous,_next]) [k setTitleColor:fore forState:UIControlStateNormal];
    _marked.font = PRETypeface(_art,16,YES);
}
- (void)traitCollectionDidChange:(UITraitCollection *)previous {
    [super traitCollectionDidChange:previous];
    if (_marked && self.traitCollection.userInterfaceStyle!=previous.userInterfaceStyle) {
        [self loadMaterial]; [self rebuild]; [self refresh];
    }
}
- (UIMenu *)styleMenu:(NSString *)title setting:(NSString *)setting names:(NSArray<NSString *> *)names {
    NSMutableArray *actions=[NSMutableArray array];
    int current=PREVisualOption(_localStyle,setting);
    __weak typeof(self) weak=self;
    for (int i=0;i<(int)names.count;++i) {
        UIAction *action=[UIAction actionWithTitle:names[i] image:nil identifier:nil handler:^(UIAction *a) {
            typeof(self) owner=weak;
            if (!owner || !owner->_localStyle) return;
            if (prelude_option(owner->_localStyle.fileSystemRepresentation,setting.UTF8String,i)!=i) return;
            [owner loadMaterial]; [owner rebuild]; [owner refresh];
        }];
        action.state=i==current ? UIMenuElementStateOn : UIMenuElementStateOff;
        [actions addObject:action];
    }
    return [UIMenu menuWithTitle:title children:actions];
}
- (UIMenu *)materialMenu {
    __weak typeof(self) weak=self;
    return [UIMenu menuWithTitle:@"键盘样式" children:PREMaterialMenu(PREVisualOption(_localStyle,@"touchLook"), ^(int i) {
        typeof(self) owner=weak;
        if (!owner || !owner->_localStyle) return;
        if (prelude_option(owner->_localStyle.fileSystemRepresentation,"touchLook",i)!=i) return;
        [owner loadMaterial]; [owner rebuild]; [owner refresh];
    })];
}
- (void)menu {
    NSArray *names = @[@"拼音", @"直通", @"五笔", @"九键", @"英文"];
    unsigned keys[] = { PRE_SET_PINYIN, PRE_SET_ENGLISH, PRE_SET_WUBI, PRE_SET_T9, PRE_SET_ENGLISH_PREDICT };
    NSMutableArray *actions = [NSMutableArray array];
    __weak typeof(self) weak = self;
    for (NSUInteger i = 0; i < names.count; i++) {
        unsigned key = keys[i];
        if (_literalField && key == PRE_SET_ENGLISH_PREDICT) continue;
        NSString *title = key == PRE_SET_ENGLISH_PREDICT ? @"英文预测" : key == PRE_SET_ENGLISH ? @"英文直通" : names[i];
        UIAction *action = [UIAction actionWithTitle:title image:nil identifier:nil handler:^(UIAction *a) {
            [weak switchTo:key];
        }];
        action.state = (int)i == _state.mode ? UIMenuElementStateOn : UIMenuElementStateOff;
        [actions addObject:action];
    }
    if (_localStyle) {
        NSArray *settings = @[[self materialMenu],
            [self styleMenu:@"明暗" setting:@"theme" names:@[@"系统",@"浅色",@"深色"]],
            [self styleMenu:@"强调色" setting:@"accent" names:PREAccentNames()],
            [self styleMenu:@"按样式记住颜色" setting:@"rememberAccent" names:@[@"关闭",@"开启"]],
            [self styleMenu:@"装饰" setting:@"quiet" names:@[@"完整",@"简化"]]];
        [actions addObject:[UIMenu menuWithTitle:@"外观" children:settings]];
    }
    [actions addObject:[UIAction actionWithTitle:@"收起键盘"
        image:[UIImage systemImageNamed:@"keyboard.chevron.compact.down"] identifier:nil
        handler:^(UIAction *a) { [weak closeInput]; }]];
    _mode.enabled = !_secure && _input != nil;
    _mode.menu = [UIMenu menuWithTitle:@"输入方式" children:actions];
    [_mode setTitle:_mode.enabled ? [names[_state.mode] stringByAppendingString:@" ▾"] : @"ABC"
           forState:UIControlStateNormal];
}

- (PREKey *)makeKey:(NSString *)value {
    BOOL special = value.length > 1 && ![value containsString:@" "];
    NSDictionary *labels = @{ @"shift": _caps ? @"⇪" : @"⇧", @"del": @"⌫",
      @"enter": returnTitle(_returnType), @"space": [self direct] ? @"space" : @"空格",
      @"toggle": [self direct] ? @"中" : @"英", @"sep": @"分词",
      @"letters": [self direct] ? @"ABC" : @"返回", @"clear": @"重输" };
    NSString *label = labels[value] ?: value;
    if ([self direct] && (_upper || _caps) && value.length == 1) label = value.uppercaseString;
    PREKey *key = button(label, label.length > 1 ? 15 : 21, special);
    key.value = value;
    if ([value isEqualToString:@"globe"]) {
        key.accessibilityLabel = @"切换系统键盘";
        [key setImage:[UIImage systemImageNamed:@"globe"] forState:UIControlStateNormal];
        [key setTitle:nil forState:UIControlStateNormal];
        key.tintColor = UIColor.labelColor;
        [key addTarget:self action:@selector(handleInputModeListFromView:withEvent:)
      forControlEvents:UIControlEventAllTouchEvents];
    } else if ([value isEqualToString:@"del"]) {
        key.accessibilityLabel = @"退格";
        [key addTarget:self action:@selector(startRepeat) forControlEvents:UIControlEventTouchDown];
        [key addTarget:self action:@selector(stopRepeat)
      forControlEvents:UIControlEventTouchUpInside | UIControlEventTouchUpOutside |
                       UIControlEventTouchDragExit | UIControlEventTouchCancel];
    } else {
        [key addTarget:self action:@selector(press:) forControlEvents:UIControlEventTouchUpInside];
        if ([value isEqualToString:@"space"]) {
            key.backgroundColor = UIColor.secondarySystemGroupedBackgroundColor;
            key.accessibilityHint = @"左右滑动移动光标";
            [key addGestureRecognizer:[[UIPanGestureRecognizer alloc] initWithTarget:self action:@selector(pan:)]];
        } else if ([value isEqualToString:@"enter"]) {
            _return = key;
            key.backgroundColor = UIColor.systemBlueColor;
            [key setTitleColor:UIColor.whiteColor forState:UIControlStateNormal];
        } else if ([value isEqualToString:@"shift"]) {
            key.accessibilityLabel = _caps ? @"锁定大写" : @"大写";
            if (_upper || _caps) key.backgroundColor = UIColor.systemBackgroundColor;
        }
    }
    [_keyboard addSubview:key];
    return key;
}

- (void)rebuild {
    [self stopRepeat];
    for (NSArray *row in _rows) for (UIView *key in row) [key removeFromSuperview];
    _globeVisible = self.needsInputModeSwitchKey;
    BOOL direct = [self direct];
    NSString *mode = PRELayoutMode(direct, _state.mode);
    NSArray *layout;
    if (_layer == Numbers) {
        layout = @[@[@"1",@"2",@"3",@"4",@"5",@"6",@"7",@"8",@"9",@"0"],
                   direct ? @[@"-",@"/",@":",@";",@"(",@")",@"¥",@"&",@"@",@"\""]
                          : @[@"-",@"/",@"：",@"；",@"（",@"）",@"¥",@"&",@"@",@"“"],
                   // Keep the decimal point even when the dedicated bottom key is 。.
                   direct ? @[@"#+=",@".",@",",@"?",@"!",@"'",@"%",@"#",@"del"]
                          : @[@"#+=",@".",@"，",@"？",@"！",@"‘",@"%",@"#",@"del"]];
    } else if (_layer == Symbols && !direct) {
        layout = @[@[@"【",@"】",@"｛",@"｝",@"`",@"%",@"^",@"*",@"+",@"="],
                   @[@"_",@"\\",@"|",@"～",@"《",@"》",@"€",@"$",@"£",@"·"],
                   @[@"123",@"…",@"—",@"“",@"”",@"‘",@"’",@"、",@"del"]];
    } else if (_layer == Symbols) {
        layout = @[@[@"[",@"]",@"{",@"}",@"`",@"%",@"^",@"*",@"+",@"="],
                   @[@"_",@"\\",@"|",@"~",@"<",@">",@"€",@"$",@"£",@"·"],
                   @[@"123",@"…",@"—",@"《",@"》",@"“",@"”",@"～",@"del"]];
    } else {
        layout = PRELetterRows(mode);
    }
    NSMutableArray *bottom = [NSMutableArray arrayWithObject:_layer == Letters ? @"123" : @"letters"];
    if (_globeVisible) [bottom addObject:@"globe"];
    if (!_secure && _input) [bottom addObject:@"toggle"];
    if (_type == UIKeyboardTypeEmailAddress) [bottom addObject:@"@"];
    else if (_type == UIKeyboardTypeURL) [bottom addObject:@"/"];
    else if (direct || _state.mode != PRE_T9 || _layer != Letters) [bottom addObject:direct ? @"," : @"，"];
    [bottom addObject:@"space"];
    if (direct || _state.mode != PRE_T9 || _layer != Letters) [bottom addObject:direct ? @"." : @"。"];
    [bottom addObject:@"enter"];
    NSMutableArray *rows = [NSMutableArray array];
    NSArray *slots = [layout arrayByAddingObject:bottom];
    NSDictionary *widths = nil;
    NSDictionary *mapping = _layer == Letters && !_secure && !_literalField && _input ?
        [_keyLayout mappingFor:mode rows:slots widths:&widths] : nil;
    for (NSArray *values in slots) {
        NSMutableArray *row = [NSMutableArray array];
        for (NSString *slot in values) {
            NSString *v = mapping[slot] ?: slot;
            PREKey *key=[self makeKey:v];
            key.weight = PRESlotWeight(slot, widths);
            PREKeyParts parts = v.length>1 && ![v containsString:@" "] ? PREFunction : 0;
            if ([v isEqualToString:@"space"]) parts = PRESpace;
            if ([v isEqualToString:@"del"] || [v isEqualToString:@"123"]) parts |= PREDelete;
            if ([v isEqualToString:@"enter"] || ([v isEqualToString:@"shift"] && (_upper || _caps))) parts |= PREEnter;
            [key paint:_art row:rows.count parts:parts];
            key.face.accented = PREAccentKey(v);
            [row addObject:key];
        }
        [rows addObject:row];
    }
    _rows = rows;
    [self menu];
    [self.view setNeedsLayout];
}

- (void)refresh {
    BOOL active = _state.composing;
    [_return setTitle:active ? @"原码" : returnTitle(_returnType) forState:UIControlStateNormal];
    if (active) {
        NSMutableString *preedit = _state.preedit.mutableCopy;
        [preedit insertString:@"│" atIndex:_state.caret];
        _marked.text = preedit;
        _marked.textColor = UIColor.labelColor;
    } else {
        _marked.text = _state.words.count ? @"联想" : _input ? @"闻弦" : @"词库未载入 · 英文键盘";
        _marked.textColor = UIColor.secondaryLabelColor;
    }
    if (_art.style) _marked.textColor = PREColor(_art.c.deckInk);
    _cancel.hidden = !active && !_state.words.count;
    _next.hidden = _previous.hidden = _state.total <= PRE_PAGE_SIZE;
    _previous.enabled = _state.page > 0;
    _next.enabled = (_state.page + 1) * PRE_PAGE_SIZE < _state.total;
    for (UIView *key in _candidates.subviews.copy)
        if ([key isKindOfClass:PREKey.class]) [key removeFromSuperview];
    BOOL suggestions = _state.words.count > 0;
    NSArray<NSString *> *items = suggestions ? _state.words :
        active ? @[] : _layer == Letters ? @[@"1",@"2",@"3",@"4",@"5",@"6",@"7",@"8",@"9",@"0"] :
                       @[@"，",@"。",@"？",@"！",@"：",@"；",@"、",@"…",@"～",@"·"];
    for (NSUInteger i = 0; i < items.count; ++i) {
        NSString *title = items[i];
        if (suggestions && [_state.hints[i] length])
            title = [title stringByAppendingFormat:@"  %@", _state.hints[i]];
        PREKey *choice = button(title, suggestions ? 18 : 17, NO);
        choice.backgroundColor = UIColor.clearColor;
        choice.layer.shadowOpacity = 0;
        choice.tag = (NSInteger)i;
        choice.revision = _state.revision;
        choice.value = items[i];
        if (suggestions && choice.tag == _state.highlighted)
            [choice setTitleColor:UIColor.systemBlueColor forState:UIControlStateNormal];
        BOOL focused = suggestions && choice.tag == _state.highlighted;
        [choice paint:_art row:0 parts:PRECandidate|(focused ? PREFocus : 0)];
        if (_art.style && !focused) [choice setTitleColor:PREColor(_art.c.deckInk) forState:UIControlStateNormal];
        [choice addTarget:self action:suggestions ? @selector(choose:) : @selector(press:)
         forControlEvents:UIControlEventTouchUpInside];
        [_candidates addSubview:choice];
    }
    _candidates.contentOffset = CGPointZero;
    [self.view setNeedsLayout];
}

- (void)apply:(PREState *)next {
    if (!next) return;
    BOOL layoutChanged = next.mode != _state.mode;
    _state = next;
    if (next.commit.length) {
        _changing = YES;
        [self.textDocumentProxy insertText:next.commit];
        _changing = NO;
    }
    if (layoutChanged) [self rebuild];
    [self refresh];
}

- (BOOL)send:(unsigned)key {
    if (!_input || _secure) return NO;
    if (!_state.composing && !_state.words.count && ![self direct])
        [_input contextBefore:self.textDocumentProxy.documentContextBeforeInput];
    PREState *next = [_input key:key modifiers:0];
    if (!next) return NO;
    [self apply:next];
    return YES;
}

- (void)closeInput {
    [self synchronize:NO];
    [self discardEnglish];
    if (!_secure && _state.composing) [self send:PRE_CLOSE];
    [self dismissKeyboard];
}

- (void)insert:(NSString *)text {
    if (_state.composing) [self send:PRE_FINISH];
    [_input reset];
    if (_state.mode != PRE_ENGLISH_PREDICT) _state = _input.state;
    _changing = YES;
    [self.textDocumentProxy insertText:text];
    _changing = NO;
    [self didInsert:text];
}

- (void)switchTo:(unsigned)key {
    [self synchronize:NO];
    if (_secure) return;
    if (key == PRE_TOGGLE)
        key = [self direct] ? _lastChinese : (_literalField ? PRE_SET_ENGLISH : PRE_SET_ENGLISH_PREDICT);
    if (key == PRE_SET_ENGLISH_PREDICT && _literalField) return;
    [self discardEnglish];
    _layer = Letters;
    _upper = _caps = NO;
    _lastShift = 0;
    int old = _state.mode;
    if ([self send:key]) {
        if (key != PRE_SET_ENGLISH && key != PRE_SET_ENGLISH_PREDICT) _lastChinese = key;
        if (!_literalField) _preferredMode = key;
    }
    if (old == _state.mode) [self rebuild];
    [self requestEnglish];
}

- (void)choose:(PREKey *)sender {
    [self synchronize:NO];
    if (_state.mode == PRE_ENGLISH_PREDICT) {
        // A callback from an old row can never replace text or select a
        // result from another field. The worker is idle after delivery.
        if (!_delivered || sender.superview != _candidates || ![self currentEnglish]) return;
        PREState *pick = [_english choose:sender.tag revision:sender.revision];
        if (!pick.commit.length) return;
        if (pick.englishEdit == PRE_EN_APPEND) {
            [self insert:pick.commit];
        } else if (pick.englishEdit == PRE_EN_REPLACE && [pick.englishPrefix isEqualToString:_typedEnglish]) {
            _changing = YES;
            PRERepairEnglish(_requested, _typedEnglish, pick.commit, ^NSString *{
                NSString *text = [self englishContext];
                return text && [self->_requestedRight isEqualToString:[self englishRight]] ? text : nil;
            }, ^{
                [self.textDocumentProxy deleteBackward];
            }, ^(NSString *suffix) {
                [self.textDocumentProxy insertText:suffix];
            });
            _changing = NO;
            [self discardEnglish];
            _state = _input.state;
            [self refresh];
            [self requestEnglish];
        }
        return;
    }
    if (!_secure) [self apply:[_input choose:sender.tag revision:sender.revision]];
}

- (void)page:(UIButton *)sender {
    [self synchronize:NO];
    if (_state.mode == PRE_ENGLISH_PREDICT) {
        if (_delivered && [self currentEnglish])
            [self apply:[_english key:(unsigned)sender.tag modifiers:0]];
        return;
    }
    [self send:(unsigned)sender.tag];
}
- (void)cancel {
    if (_state.mode == PRE_ENGLISH_PREDICT) {
        [self discardEnglish];
        _state = _input.state;
        [self refresh];
    } else [self send:PRE_ESCAPE];
}

- (void)press:(PREKey *)sender {
    [self synchronize:NO];
    NSString *v = sender.value;
    if ([v isEqualToString:@"toggle"]) {
        [self switchTo:PRE_TOGGLE];
    } else if ([v isEqualToString:@"shift"]) {
        NSTimeInterval now = NSProcessInfo.processInfo.systemUptime;
        BOOL lock = _upper && !_caps && now - _lastShift < 0.35;
        _upper = !_caps && !_upper && !lock;
        _caps = lock;
        _lastShift = lock ? 0 : now;
        [self rebuild];
    } else if ([@[@"123", @"#+=", @"letters"] containsObject:v]) {
        if (_state.mode == PRE_ENGLISH_PREDICT) [self cancel];
        [self send:PRE_FINISH];
        _layer = [v isEqualToString:@"letters"] ? Letters : [v isEqualToString:@"123"] ? Numbers : Symbols;
        [self rebuild];
        [self refresh];
        [self requestEnglish];
    } else if ([v isEqualToString:@"space"]) {
        if ([self direct] || ![self send:' ']) [self insert:@" "];
    } else if ([v isEqualToString:@"enter"]) {
        if (![self send:PRE_RETURN]) [self insert:@"\n"];
    } else if ([v isEqualToString:@"clear"]) {
        [self cancel];
    } else if ([v isEqualToString:@"sep"] || [v isEqualToString:@"1 分词"]) {
        if (_state.composing) [self send:'\''];
        else [self insert:[v isEqualToString:@"sep"] ? @"'" : @"1"];
    } else if (_layer == Letters && ![self direct] && _state.mode == PRE_T9 && [v containsString:@" "]) {
        [self send:[v characterAtIndex:0]];
    } else if (_layer == Letters && ![self direct] && v.length == 1 &&
               [v characterAtIndex:0] >= 'a' && [v characterAtIndex:0] <= 'z') {
        [self send:[v characterAtIndex:0]];
    } else {
        [self insert:(_upper || _caps) ? v.uppercaseString : v];
        if (_upper) { _upper = NO; [self rebuild]; }
        _lastShift = 0;
    }
}

- (void)backspace {
    if ([self send:PRE_BACKSPACE]) return;
    [_input reset];
    if (_state.mode != PRE_ENGLISH_PREDICT) _state = _input.state;
    _changing = YES;
    [self.textDocumentProxy deleteBackward];
    _changing = NO;
    [self didInsert:@""];
}

- (void)startRepeat {
    [self synchronize:NO];
    [self stopRepeat];
    [self backspace];
    __weak typeof(self) weak = self;
    _repeat = [NSTimer timerWithTimeInterval:0.085 repeats:YES block:^(NSTimer *timer) {
        if (weak) [weak backspace];
        else [timer invalidate];
    }];
    _repeat.fireDate = [NSDate dateWithTimeIntervalSinceNow:0.42];
    [NSRunLoop.mainRunLoop addTimer:_repeat forMode:NSRunLoopCommonModes];
}

- (void)stopRepeat {
    [_repeat invalidate];
    _repeat = nil;
}

- (void)pan:(UIPanGestureRecognizer *)gesture {
    if (gesture.state == UIGestureRecognizerStateBegan) {
        [self synchronize:NO];
        _panSteps = 0;
    }
    if (gesture.state != UIGestureRecognizerStateChanged) return;
    NSInteger steps = (NSInteger)([gesture translationInView:self.view].x / 12.0);
    NSInteger delta = steps - _panSteps;
    _panSteps = steps;
    if (delta == 0) return;
    if (_state.composing) {
        for (NSInteger i = 0; i < labs(delta); i++) [self send:delta > 0 ? PRE_RIGHT : PRE_LEFT];
    } else {
        [self.textDocumentProxy adjustTextPositionByCharacterOffset:delta];
        [self cancel];
    }
}
@end
