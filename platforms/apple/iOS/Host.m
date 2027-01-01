#import <UIKit/UIKit.h>
#import <QuartzCore/QuartzCore.h>
#import <UniformTypeIdentifiers/UniformTypeIdentifiers.h>
#import "PREUpdate.h"
#import "PRECatalog.h"
#import "PREMaterial.h"
#import "PRELayout.h"
#import "PREImport.h"
#import "PREExtensionMenu.h"

static UILabel *label(NSString *text, UIFontTextStyle style) {
    UILabel *view = [UILabel new];
    view.font = [UIFont preferredFontForTextStyle:style];
    view.adjustsFontForContentSizeCategory = YES;
    view.numberOfLines = 0;
    view.text = text;
    if ([style isEqualToString:UIFontTextStyleLargeTitle] || [style isEqualToString:UIFontTextStyleTitle2])
        view.accessibilityTraits |= UIAccessibilityTraitHeader;
    if ([style isEqualToString:UIFontTextStyleFootnote]) view.textColor = UIColor.secondaryLabelColor;
    return view;
}

@interface PREKeyboardPreview : UIView
@property(nonatomic) PreArt art;
@property(nonatomic,strong) PRELayout *layout;
@end
@implementation PREKeyboardPreview
- (void)setArt:(PreArt)art { _art=art; [self setNeedsDisplay]; }
- (void)drawRect:(CGRect)dirty {
    const CGFloat width=CGRectGetWidth(self.bounds), height=CGRectGetHeight(self.bounds);
    const CGFloat top=height*.2, rowHeight=(height-top)/4;
    const BOOL native=!_art.style, grid=_art.style==PRE_GRID;
    [(native ? UIColor.systemGray5Color : PREColor(_art.c.base)) setFill];
    UIRectFill(self.bounds);
    const BOOL preset=PREPaintDeck(_art,self.bounds.size,top);
    NSString *mode=_layout.previewMode ?: @"qwerty";
    BOOL english=[mode isEqual:@"english"];
    NSArray *bottom=[mode isEqual:@"t9"] ? @[@"123",@"toggle",@"space",@"enter"] :
        @[@"123",@"toggle",english?@",":@"，",@"space",english?@".":@"。",@"enter"];
    NSArray *rows=[PRELetterRows(mode) arrayByAddingObject:bottom];
    NSDictionary *widths=nil;
    NSDictionary *mapped=[_layout mappingFor:mode rows:rows widths:&widths];
    NSDictionary *labels=@{@"123":@"符",@"toggle":english?@"中":@"英",@"space":@"空格",@"enter":@"↵",
                            @"del":@"⌫",@"shift":@"⇧",@"sep":@"分词",@"clear":@"重输"};
    NSMutableParagraphStyle *center = [NSMutableParagraphStyle new]; center.alignment=NSTextAlignmentCenter;
    for (NSInteger row=0;row<4;row++) {
        NSArray *slots=rows[row];
        CGFloat units=0, margin=slots.count==9 && row==1 ? width/20 : 0;
        for (NSString *slot in slots) units+=PRESlotWeight(slot,widths);
        CGFloat unit=(width-2*margin)/units, x=margin;
        for (NSString *slot in slots) {
            NSString *v=mapped[slot] ?: slot;
            NSString *letter=labels[v] ?: v;
            PREKeyParts parts=labels[v] ? PREFunction : 0;
            if ([v isEqual:@"space"]) parts=PRESpace;
            if ([v isEqual:@"enter"]) parts|=PREEnter;
            if ([v isEqual:@"del"] || [v isEqual:@"123"]) parts|=PREDelete;
            CGFloat w=unit*PRESlotWeight(slot,widths);
            CGRect face=CGRectInset(CGRectMake(x, top+row*rowHeight, w, rowHeight), grid ? 0:2,grid ? 0:2.5);
            PREPaintKeyAt(_art,face,row,parts,NO,CGRectGetMidX(face)/width,PREAccentKey(v),2);
            UIFont *font=PRETypeface(_art,MIN(rowHeight*.43,letter.length>1?12:18),NO);
            UIColor *ink=native ? (parts&PREEnter ? UIColor.whiteColor : UIColor.labelColor) :
                PREColor(PREInkColor(_art,parts));
            CGRect label=CGRectMake(x,CGRectGetMidY(face)-font.lineHeight/2,w,font.lineHeight);
            [letter drawInRect:label withAttributes:@{NSFontAttributeName:font,
                NSForegroundColorAttributeName:ink,NSParagraphStyleAttributeName:center}];
            x+=w;
        }
    }
    [(native ? UIColor.systemGray5Color : PREColor(_art.c.deck)) setFill];
    if (!preset) UIRectFill(CGRectMake(0,0,width,top));
    NSArray *words=@[@"花开",@"花海",@"划开",@"化开",@"花"];
    CGFloat w=MIN(88,(width-10)/words.count);
    for (NSUInteger i=0;i<words.count;i++) {
        CGRect r=CGRectMake(5+i*w,0,w,top);
        PREKeyParts parts=PRECandidate|(i==0?PREFocus:0);
        if (!native) PREPaintKey(_art,CGRectInset(r,2,4),0,parts,NO);
        UIFont *font=PRETypeface(_art,MIN(16,top*.43),i==0);
        UIColor *ink=native ? (i?UIColor.labelColor:UIColor.systemBlueColor) :
            PREColor(i ? _art.c.deckInk : PREInkColor(_art,parts));
        r.origin.y=(top-font.lineHeight)/2;
        [words[i] drawInRect:r withAttributes:@{NSFontAttributeName:font,
            NSForegroundColorAttributeName:ink, NSParagraphStyleAttributeName:center}];
    }
}
@end

// Each tab owns its controls and loads only when first shown. Leaving the
// trial tab resigns the keyboard but keeps the in-memory sample intact.
@interface PREHostPage : UIViewController
- (instancetype)initWithTab:(NSString *)title symbol:(NSString *)symbol;
- (void)showRows:(NSArray<UIView *> *)rows;
@end

@implementation PREHostPage
- (instancetype)initWithTab:(NSString *)title symbol:(NSString *)symbol {
    if ((self = [super initWithNibName:nil bundle:nil])) {
        self.title = title;
        self.tabBarItem = [[UITabBarItem alloc] initWithTitle:title image:[UIImage systemImageNamed:symbol] tag:0];
    }
    return self;
}
- (void)showRows:(NSArray<UIView *> *)rows {
    self.view.backgroundColor = UIColor.systemGroupedBackgroundColor;
    UIScrollView *scroll = [UIScrollView new];
    scroll.translatesAutoresizingMaskIntoConstraints = NO;
    scroll.keyboardDismissMode = UIScrollViewKeyboardDismissModeInteractive;
    [self.view addSubview:scroll];
    UIStackView *stack = [[UIStackView alloc] initWithArrangedSubviews:rows];
    stack.axis = UILayoutConstraintAxisVertical;
    stack.spacing = 16;
    stack.translatesAutoresizingMaskIntoConstraints = NO;
    [scroll addSubview:stack];
    UILayoutGuide *safe = self.view.safeAreaLayoutGuide, *content = scroll.contentLayoutGuide;
    [NSLayoutConstraint activateConstraints:@[
        [scroll.topAnchor constraintEqualToAnchor:safe.topAnchor],
        [scroll.leadingAnchor constraintEqualToAnchor:safe.leadingAnchor],
        [scroll.trailingAnchor constraintEqualToAnchor:safe.trailingAnchor],
        [scroll.bottomAnchor constraintEqualToAnchor:self.view.keyboardLayoutGuide.topAnchor],
        [stack.leadingAnchor constraintEqualToAnchor:content.leadingAnchor constant:22],
        [stack.trailingAnchor constraintEqualToAnchor:content.trailingAnchor constant:-22],
        [stack.topAnchor constraintEqualToAnchor:content.topAnchor constant:24],
        [stack.bottomAnchor constraintEqualToAnchor:content.bottomAnchor constant:-24],
        [stack.widthAnchor constraintEqualToAnchor:scroll.frameLayoutGuide.widthAnchor constant:-44]
    ]];
}
@end

@interface PRETrialPage : PREHostPage
@end
@implementation PRETrialPage
- (void)viewWillDisappear:(BOOL)animated {
    [self.view endEditing:YES];
    [super viewWillDisappear:animated];
}
- (void)viewDidLoad {
    [super viewDidLoad];
    UITextView *test = [UITextView new];
    test.font = [UIFont preferredFontForTextStyle:UIFontTextStyleTitle3];
    test.adjustsFontForContentSizeCategory = YES;
    test.backgroundColor = UIColor.secondarySystemGroupedBackgroundColor;
    test.layer.cornerRadius = 14;
    test.accessibilityLabel = @"输入法试打区";
    test.textContainerInset = UIEdgeInsetsMake(14, 12, 14, 12);
    UIButton *done = [UIButton buttonWithType:UIButtonTypeSystem];
    [done setTitle:@"收起键盘" forState:UIControlStateNormal];
    [done addTarget:test action:@selector(resignFirstResponder) forControlEvents:UIControlEventTouchUpInside];
    UILabel *privacy = label(@"文字转换在设备上完成，无需开启“允许完全访问”。试打区不会保存输入内容。", UIFontTextStyleFootnote);
    [test.heightAnchor constraintEqualToConstant:132].active = YES;
    [done.heightAnchor constraintGreaterThanOrEqualToConstant:44].active = YES;
    done.titleLabel.font = [UIFont preferredFontForTextStyle:UIFontTextStyleBody];
    done.titleLabel.adjustsFontForContentSizeCategory = YES;
    [self showRows:@[
        label(@"闻弦输入法", UIFontTextStyleLargeTitle),
        label(@"轻点试打区，长按地球键切换到闻弦。", UIFontTextStyleBody),
        label(@"试试输入 nihao 或 nh，再按空格。", UIFontTextStyleHeadline),
        test, done, privacy,
        label(@"添加键盘", UIFontTextStyleTitle2),
        label(@"在“设置”中打开“通用 → 键盘 → 键盘 → 添加新键盘”，选择“闻弦”。", UIFontTextStyleBody),
        label(@"输入技巧", UIFontTextStyleTitle2),
        label(@"点键盘左上角切换拼音、九键、五笔或英文。组词时点“原码”保留拼音，点 × 取消。左右滑动空格键可以移动光标。", UIFontTextStyleBody),
        label(@"英文会直接写入输入框。试试输入 good mor，再点 morning 补全并添加空格。选择“英文直通”可以关闭联想。", UIFontTextStyleBody)
    ]];
}
@end

@interface PREInputPage : PREHostPage
@end
@implementation PREInputPage
- (UIStackView *)undoPickOption {
    UISwitch *toggle = [UISwitch new];
    NSString *dir = PREDataDirectory();
    int saved = dir.length ? prelude_undo_pick(dir.fileSystemRepresentation, -1) : -1;
    toggle.enabled = saved >= 0;
    toggle.on = saved != 0;
    toggle.accessibilityLabel = @"退格撤销选词";
    [toggle addTarget:self action:@selector(changeUndoPick:) forControlEvents:UIControlEventValueChanged];
    UILabel *title = label(toggle.accessibilityLabel, UIFontTextStyleHeadline);
    title.isAccessibilityElement = NO;
    UIStackView *row = [[UIStackView alloc] initWithArrangedSubviews:@[title, toggle]];
    row.alignment = UIStackViewAlignmentCenter;
    row.spacing = 12;
    [row.heightAnchor constraintGreaterThanOrEqualToConstant:44].active = YES;
    return row;
}

- (void)changeUndoPick:(UISwitch *)toggle {
    NSString *dir = PREDataDirectory();
    if (dir.length && prelude_undo_pick(dir.fileSystemRepresentation, toggle.isOn) == toggle.isOn) return;
    toggle.on = !toggle.isOn;
    UIAccessibilityPostNotification(UIAccessibilityAnnouncementNotification, @"设置未保存");
}

- (UISegmentedControl *)exitOptions:(int)event {
    UISegmentedControl *options = [[UISegmentedControl alloc] initWithItems:@[@"首选", @"原文", @"舍弃剩余"]];
    options.tag = event;
    options.accessibilityLabel = event == PRE_ON_SWITCH ? @"切换输入方式时" : @"收起键盘时";
    NSString *dir = PREDataDirectory();
    int choice = dir.length ? prelude_composition_action(dir.fileSystemRepresentation, event, -1) : -1;
    options.enabled = choice >= 0;
    options.selectedSegmentIndex = options.enabled ? choice : PRE_FIRST;
    [options.heightAnchor constraintGreaterThanOrEqualToConstant:44].active = YES;
    [options addTarget:self action:@selector(changeExit:) forControlEvents:UIControlEventValueChanged];
    return options;
}

- (void)changeExit:(UISegmentedControl *)options {
    NSString *dir = PREDataDirectory();
    int event = (int)options.tag;
    if (dir.length && prelude_composition_action(dir.fileSystemRepresentation, event,
            (int)options.selectedSegmentIndex) == options.selectedSegmentIndex) return;
    int saved = dir.length ? prelude_composition_action(dir.fileSystemRepresentation, event, -1) : -1;
    options.selectedSegmentIndex = saved >= 0 ? saved : PRE_FIRST;
    UIAlertController *alert = [UIAlertController alertControllerWithTitle:@"未能保存选择"
        message:@"请检查共享存储是否可用，稍后再试。" preferredStyle:UIAlertControllerStyleAlert];
    [alert addAction:[UIAlertAction actionWithTitle:@"好" style:UIAlertActionStyleDefault handler:nil]];
    [self presentViewController:alert animated:YES completion:nil];
}

- (void)viewDidLoad {
    [super viewDidLoad];
    [self showRows:@[
        label(@"输入设置", UIFontTextStyleLargeTitle),
        label(@"选词", UIFontTextStyleTitle2),
        [self undoPickOption],
        label(@"拼音还没选完时，按删除键先撤销上一次选词，保留原始按键。", UIFontTextStyleFootnote),
        label(@"未完成的输入", UIFontTextStyleTitle2),
        label(@"切换闻弦输入方式时", UIFontTextStyleHeadline), [self exitOptions:PRE_ON_SWITCH],
        label(@"点菜单中的“收起键盘”时", UIFontTextStyleHeadline), [self exitOptions:PRE_ON_CLOSE],
        label(PREDataDirectory().length ?
              @"已选的文字会保留。例如 nihao 先选“你”，三种选择分别得到“你好”、“你hao”和“你”。" :
              @"共享存储不可用，暂时使用首选项。", UIFontTextStyleFootnote)
    ]];
}
@end

@interface PREAppearancePage : PREHostPage
@end
@implementation PREAppearancePage {
    PREKeyboardPreview *_preview;
    PREExtensionMenu *_layouts, *_styles;
    UIButton *_material, *_tint;
    UISegmentedControl *_theme;
    UISwitch *_simple, *_remember;
}

- (void)saveLook:(NSString *)key value:(int)value {
    NSString *dir=PREDataDirectory();
    if (!dir.length || prelude_option(dir.fileSystemRepresentation,key.UTF8String,value)!=value) {
        UIAlertController *alert=[UIAlertController alertControllerWithTitle:@"外观未保存"
            message:@"请检查共享存储是否可用。" preferredStyle:UIAlertControllerStyleAlert];
        [alert addAction:[UIAlertAction actionWithTitle:@"好" style:UIAlertActionStyleDefault handler:nil]];
        [self presentViewController:alert animated:YES completion:nil];
    }
    [self showLook];
}
- (void)choices:(UIButton *)button title:(NSString *)title names:(NSArray<NSString *> *)names setting:(NSString *)key {
    int current=PREVisualOption(PREDataDirectory(),key);
    if ((NSUInteger)current>=names.count) current=0;
    NSMutableArray *options=[NSMutableArray array];
    __weak typeof(self) weak=self;
    for (int i=0; i<(int)names.count; ++i) {
        UIAction *item=[UIAction actionWithTitle:names[i] image:nil identifier:nil handler:^(UIAction *action){
            [weak saveLook:key value:i];
        }];
        item.state=i==current ? UIMenuElementStateOn : UIMenuElementStateOff;
        [options addObject:item];
    }
    [button setTitle:[NSString stringWithFormat:@"%@  ·  %@  ▾",title,names[current]] forState:UIControlStateNormal];
    button.menu=[UIMenu menuWithTitle:title children:options];
    button.showsMenuAsPrimaryAction=YES;
}
- (void)showLook {
    NSString *dir=PREDataDirectory();
    _preview.layout=[PRELayout new];
    _preview.art=PREMaterial(dir,self.traitCollection);
    [self choices:_material title:@"键盘样式" names:PREMaterialNames() setting:@"touchLook"];
    __weak typeof(self) weak=self;
    _material.menu=[UIMenu menuWithTitle:@"键盘样式" children:PREMaterialMenu(PREVisualOption(dir,@"touchLook"),
        ^(int i) { [weak saveLook:@"touchLook" value:i]; })];
    [self choices:_tint title:@"强调色" names:PREAccentNames() setting:@"accent"];
    _theme.selectedSegmentIndex=PREVisualOption(dir,@"theme");
    _simple.on=_preview.art.quiet;
    _remember.on=PREVisualOption(dir,@"rememberAccent");
    [_layouts refresh];
    [_styles refresh];
    BOOL custom = _preview.art.style == PRE_EXTERNAL;
    _material.enabled = _remember.enabled = !custom;
    _theme.enabled = _preview.art.style != 0;
    _simple.enabled = !custom && _theme.enabled;
    _tint.enabled = _simple.enabled && !pre_is_preset(_preview.art.style);
}
- (void)changeTheme:(UISegmentedControl *)control { [self saveLook:@"theme" value:(int)control.selectedSegmentIndex]; }
- (void)changeMemory:(UISwitch *)control { [self saveLook:@"rememberAccent" value:control.isOn]; }
- (void)changeDetail:(UISwitch *)control { [self saveLook:@"quiet" value:control.isOn]; }
- (void)traitCollectionDidChange:(UITraitCollection *)previous {
    [super traitCollectionDidChange:previous];
    if (_preview && self.traitCollection.userInterfaceStyle!=previous.userInterfaceStyle) [self showLook];
}
- (UIView *)appearances {
    if (!PREDataDirectory().length)
        return label(@"共享存储不可用。点键盘左上角的输入方式，在「外观」中直接更换样式。",UIFontTextStyleBody);
    __weak typeof(self) weak = self;
    _layouts = [[PREExtensionMenu alloc] initWithHost:self kind:@"layout" title:@"键位扩展" changed:^{ [weak showLook]; }];
    _styles = [[PREExtensionMenu alloc] initWithHost:self kind:@"style" title:@"样式扩展" changed:^{ [weak showLook]; }];
    _preview=[[PREKeyboardPreview alloc] initWithFrame:CGRectZero];
    _preview.contentMode=UIViewContentModeRedraw;
    _preview.layer.cornerRadius=15;
    _preview.clipsToBounds=YES;
    _preview.isAccessibilityElement=YES; _preview.accessibilityLabel=@"键盘预览";
    [_preview.heightAnchor constraintEqualToConstant:208].active=YES;
    _material=[UIButton buttonWithType:UIButtonTypeSystem];
    _tint=[UIButton buttonWithType:UIButtonTypeSystem];
    for (UIButton *b in @[_material,_tint]) {
        [b.heightAnchor constraintGreaterThanOrEqualToConstant:44].active=YES;
        b.contentHorizontalAlignment=UIControlContentHorizontalAlignmentLeading;
        b.titleLabel.font=[UIFont preferredFontForTextStyle:UIFontTextStyleBody];
        b.titleLabel.adjustsFontForContentSizeCategory=YES;
        b.titleLabel.numberOfLines=0;
    }
    _theme=[[UISegmentedControl alloc] initWithItems:@[@"系统",@"浅色",@"深色"]];
    _theme.accessibilityLabel=@"键盘主题";
    [_theme.heightAnchor constraintGreaterThanOrEqualToConstant:44].active=YES;
    [_theme addTarget:self action:@selector(changeTheme:) forControlEvents:UIControlEventValueChanged];
    _simple=[UISwitch new];
    _simple.accessibilityLabel=@"简化装饰";
    [_simple addTarget:self action:@selector(changeDetail:) forControlEvents:UIControlEventValueChanged];
    UIStackView *details=[[UIStackView alloc] initWithArrangedSubviews:
        @[label(@"简化装饰",UIFontTextStyleBody),_simple]];
    details.alignment=UIStackViewAlignmentCenter;
    _remember=[UISwitch new];
    _remember.accessibilityLabel=@"按样式记住颜色";
    [_remember addTarget:self action:@selector(changeMemory:) forControlEvents:UIControlEventValueChanged];
    UIStackView *memory=[[UIStackView alloc] initWithArrangedSubviews:
        @[label(@"按样式记住颜色",UIFontTextStyleBody),_remember]];
    memory.alignment=UIStackViewAlignmentCenter;
    UIStackView *stack=[[UIStackView alloc] initWithArrangedSubviews:@[_theme,_preview,_layouts.button,_styles.button,
        label(@"键位支持全键拼音、九键、英文和五笔。暂停扩展可恢复原来的设置。", UIFontTextStyleFootnote),
        _material,_tint,memory,details,
        label(@"重新打开键盘即可使用。原生样式采用系统外观。", UIFontTextStyleFootnote)]];
    stack.axis=UILayoutConstraintAxisVertical;
    stack.spacing=10;
    return stack;
}

- (void)viewDidLoad {
    [super viewDidLoad];
    [self showRows:@[label(@"键盘外观", UIFontTextStyleLargeTitle), [self appearances]]];
}
- (void)viewWillAppear:(BOOL)animated {
    [super viewWillAppear:animated];
    if (_preview) [self showLook];
}
@end

@interface PREResourcesPage : PREHostPage <UIDocumentPickerDelegate>
@end
@implementation PREResourcesPage {
    PREUpdate *_updates;
    UILabel *_resource, *_chinese;
    UIButton *_check, *_install, *_restore, *_choose, *_reset, *_components;
    PRECatalogItem *_pendingPart;
}
- (UIButton *)actionButton:(NSString *)title selector:(SEL)action {
    UIButton *button = [UIButton buttonWithType:UIButtonTypeSystem];
    [button setTitle:title forState:UIControlStateNormal];
    button.titleLabel.font = [UIFont preferredFontForTextStyle:UIFontTextStyleBody];
    button.titleLabel.adjustsFontForContentSizeCategory = YES;
    button.titleLabel.numberOfLines = 0;
    button.enabled = NO;
    [button.heightAnchor constraintGreaterThanOrEqualToConstant:44].active = YES;
    [button addTarget:self action:action forControlEvents:UIControlEventTouchUpInside];
    return button;
}
- (UIButton *)resourceButton:(NSString *)title operation:(enum PreludeEnglishOperation)operation {
    UIButton *button = [self actionButton:title selector:@selector(updateEnglish:)];
    button.tag = operation;
    return button;
}

- (void)confirmPart:(PRECatalogItem *)part source:(NSURL *)url {
    NSString *title = [NSString stringWithFormat:@"%@%@？", url ? @"替换" : @"恢复", part.title];
    NSString *message = url ? @"仅保存所选文件的本机副本。请只使用可信来源的文件。" :
        @"使用当前资源包中的版本，保留其他单项设置。";
    UIAlertController *alert = [UIAlertController alertControllerWithTitle:title message:message
        preferredStyle:UIAlertControllerStyleAlert];
    [alert addAction:[UIAlertAction actionWithTitle:@"取消" style:UIAlertActionStyleCancel handler:nil]];
    [alert addAction:[UIAlertAction actionWithTitle:url ? @"导入" : @"恢复" style:UIAlertActionStyleDefault
        handler:^(UIAlertAction *action) {
            [self loadChinese:url ? @"prediction.set" : @"prediction.unset" source:url key:part.key];
        }]];
    [self presentViewController:alert animated:YES completion:nil];
}
- (void)componentMenu:(PRECatalog *)table {
    NSMutableArray *items = [NSMutableArray array];
    __weak typeof(self) weak = self;
    int count = 0;
    for (PRECatalogItem *part in table.entries) {
        NSMutableArray *actions = [NSMutableArray arrayWithObject:[UIAction actionWithTitle:@"导入并使用…"
            image:nil identifier:nil handler:^(UIAction *action) { [weak choosePart:part]; }]];
        BOOL active = part.active;
        if (active) {
            count++;
            [actions addObject:[UIAction actionWithTitle:@"恢复此项" image:nil identifier:nil
                handler:^(UIAction *action) { [weak confirmPart:part source:nil]; }]];
        }
        NSString *info = active ? [NSString stringWithFormat:@" · %@…", [part.digest substringToIndex:8]] : @"";
        NSString *title = [NSString stringWithFormat:@"%@ · %@%@", part.title, part.format, info];
        [items addObject:[UIMenu menuWithTitle:title children:actions]];
    }
    _components.enabled = items.count > 0;
    [_components setTitle:count ? [NSString stringWithFormat:@"单项替换 · %d  ▾",count] : @"单项替换  ▾"
                forState:UIControlStateNormal];
    _components.menu = [UIMenu menuWithTitle:@"单项替换" children:items];
}
- (void)loadChinese:(NSString *)operation source:(NSURL *)source key:(NSString *)key {
    if (!PREDataDirectory().length) {
        _chinese.text = @"共享存储不可用，键盘使用内置资源。";
        _choose.enabled = NO;
        return;
    }
    _choose.enabled = _reset.enabled = _components.enabled = NO;
    _chinese.text = @"正在校验本地资源…";
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
        NSString *result = PREImport(operation, source, key);
        PRECatalog *table = [PRECatalog read:@"prediction" preferred:nil];
        NSString *current = result ?: PREProfileCommand(@"prediction.verify", nil);
        dispatch_async(dispatch_get_main_queue(), ^{
            BOOL bundled = [current isEqualToString:@"bundled"];
            NSString *summary = bundled ? @"使用内置资源" : current.length == 64 ?
                [NSString stringWithFormat:@"已导入 · SHA-256 %@…", [current substringToIndex:12]] : @"本地资源损坏，请恢复内置资源。";
            if (!result && current) summary = [@"操作失败，请检查手机版资源包和目录权限。\n" stringByAppendingString:summary];
            self->_chinese.text = summary;
            self->_choose.enabled = YES;
            [self componentMenu:table];
            self->_reset.hidden = bundled;
            self->_reset.enabled = !bundled;
            UIAccessibilityPostNotification(UIAccessibilityAnnouncementNotification, summary);
        });
    });
}
- (void)chooseFolder { [self choosePart:nil]; }
- (void)choosePart:(PRECatalogItem *)part {
    _pendingPart = part;
    UIDocumentPickerViewController *picker = [[UIDocumentPickerViewController alloc]
        initForOpeningContentTypes:@[part ? UTTypeData : UTTypeFolder] asCopy:NO];
    picker.allowsMultipleSelection = NO;
    picker.delegate = self;
    [self presentViewController:picker animated:YES completion:nil];
}
- (void)confirmFolder:(NSURL *)folder {
    NSString *message = folder ?
        @"请只导入可信来源的手机版文件夹。验证通过后会替换整包并重置所有单项选择。" :
        @"将移除导入的中文资源包和所有单项替换，保留个人数据。";
    UIAlertController *alert = [UIAlertController alertControllerWithTitle:folder ? @"导入中文预测资源？" : @"恢复内置中文资源？"
        message:message preferredStyle:UIAlertControllerStyleAlert];
    [alert addAction:[UIAlertAction actionWithTitle:@"取消" style:UIAlertActionStyleCancel handler:nil]];
    [alert addAction:[UIAlertAction actionWithTitle:folder ? @"导入" : @"恢复"
        style:folder ? UIAlertActionStyleDefault : UIAlertActionStyleDestructive handler:^(UIAlertAction *action) {
            [self loadChinese:folder ? @"prediction.install" : @"prediction.restore" source:folder key:nil];
        }]];
    [self presentViewController:alert animated:YES completion:nil];
}
- (void)documentPicker:(UIDocumentPickerViewController *)picker didPickDocumentsAtURLs:(NSArray<NSURL *> *)urls {
    PRECatalogItem *part = _pendingPart;
    _pendingPart = nil;
    if (urls.count != 1 || !urls.firstObject.isFileURL) return;
    if (part) [self confirmPart:part source:urls.firstObject];
    else [self confirmFolder:urls.firstObject];
}
- (void)restoreChinese { [self confirmFolder:nil]; }

- (void)runOperation:(enum PreludeEnglishOperation)operation {
    _check.enabled = _install.enabled = _restore.enabled = NO;
    _resource.text = operation == PRE_EN_INSTALL ? @"正在下载并验证…" :
                     operation == PRE_EN_CHECK ? @"正在检查英文资源…" : @"正在读取英文资源…";
    [_updates perform:operation completion:^{
        self->_resource.text = self->_updates.message;
        self->_check.enabled = self->_updates.canCheck;
        self->_install.hidden = !self->_updates.canInstall;
        self->_install.enabled = self->_updates.canInstall;
        self->_restore.hidden = !self->_updates.canRestore;
        self->_restore.enabled = self->_updates.canRestore;
    }];
}

- (void)updateEnglish:(UIButton *)sender {
    if (sender == _restore) {
        UIAlertController *sheet = [UIAlertController alertControllerWithTitle:@"恢复内置英文资源？"
            message:@"移除下载的版本，保留内置词库和模型。" preferredStyle:UIAlertControllerStyleAlert];
        [sheet addAction:[UIAlertAction actionWithTitle:@"取消" style:UIAlertActionStyleCancel handler:nil]];
        [sheet addAction:[UIAlertAction actionWithTitle:@"恢复" style:UIAlertActionStyleDestructive
            handler:^(UIAlertAction *action) { [self runOperation:PRE_EN_RESTORE]; }]];
        [self presentViewController:sheet animated:YES completion:nil];
    } else [self runOperation:(enum PreludeEnglishOperation)sender.tag];
}

- (void)viewDidLoad {
    [super viewDidLoad];
    _chinese = label(@"", UIFontTextStyleSubheadline);
    _components = [UIButton buttonWithType:UIButtonTypeSystem];
    _components.showsMenuAsPrimaryAction = YES;
    _components.enabled = NO;
    [_components.heightAnchor constraintGreaterThanOrEqualToConstant:44].active = YES;
    [_components setTitle:@"单项替换" forState:UIControlStateNormal];
    _choose = [self actionButton:@"导入手机资源包" selector:@selector(chooseFolder)];
    _reset = [self actionButton:@"恢复内置中文资源" selector:@selector(restoreChinese)];
    _reset.hidden = YES;
    _updates = [PREUpdate new];
    _resource = label(@"", UIFontTextStyleSubheadline);
    _check = [self resourceButton:@"检查英文资源更新" operation:PRE_EN_CHECK];
    _install = [self resourceButton:@"下载并使用" operation:PRE_EN_INSTALL];
    _restore = [self resourceButton:@"恢复内置资源" operation:PRE_EN_RESTORE];
    _install.hidden = _restore.hidden = YES;
    [self showRows:@[
        label(@"预测资源", UIFontTextStyleLargeTitle),
        label(@"中文词库与模型", UIFontTextStyleTitle2),
        _chinese, _components, _choose, _reset,
        label(@"单项可独立替换。整包导入会重置单项选择，需包含 prediction.sha256 和九键文件。重新打开键盘生效。", UIFontTextStyleFootnote),
        label(@"英文词库与模型", UIFontTextStyleTitle2),
        _resource, _check, _install, _restore,
        label(@"仅在这里检查或下载稳定版资源。键盘离线读取已验证的词库、候选模型与按键模型。", UIFontTextStyleFootnote)
    ]];
    [self loadChinese:@"prediction.verify" source:nil key:nil];
    [self runOperation:PRE_EN_STATUS];
}
@end

@interface PREScene : UIResponder <UIWindowSceneDelegate>
@property(nonatomic, strong) UIWindow *window;
@end

@implementation PREScene
- (void)scene:(UIScene *)scene willConnectToSession:(UISceneSession *)session options:(UISceneConnectionOptions *)options {
    self.window = [[UIWindow alloc] initWithWindowScene:(UIWindowScene *)scene];
    UITabBarController *tabs = [UITabBarController new];
    tabs.viewControllers = @[
        [[PRETrialPage alloc] initWithTab:@"试打" symbol:@"keyboard"],
        [[PREInputPage alloc] initWithTab:@"输入" symbol:@"slider.horizontal.3"],
        [[PREAppearancePage alloc] initWithTab:@"外观" symbol:@"paintpalette"],
        [[PREResourcesPage alloc] initWithTab:@"资源" symbol:@"square.and.arrow.down"]
    ];
    self.window.rootViewController = tabs;
    [self.window makeKeyAndVisible];
}
@end

@interface PREApp : UIResponder <UIApplicationDelegate>
@end
@implementation PREApp
@end

int main(int argc, char **argv) {
    @autoreleasepool {
        return UIApplicationMain(argc, argv, nil, NSStringFromClass(PREApp.class));
    }
}
