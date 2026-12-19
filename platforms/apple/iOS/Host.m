#import <UIKit/UIKit.h>
#import <QuartzCore/QuartzCore.h>
#import "PREUpdate.h"

static UILabel *label(NSString *text, UIFontTextStyle style) {
    UILabel *view = [UILabel new];
    view.font = [UIFont preferredFontForTextStyle:style];
    view.adjustsFontForContentSizeCategory = YES;
    view.numberOfLines = 0;
    view.text = text;
    return view;
}

@interface TryKeyboard : UIViewController
@end

@implementation TryKeyboard {
    PREUpdate *_updates;
    UILabel *_resource;
    UIButton *_check, *_install, *_restore;
}

- (UIStackView *)undoPickOption {
    UISwitch *toggle = [UISwitch new];
    NSString *dir = PREEnglishDirectory();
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
    NSString *dir = PREEnglishDirectory();
    if (dir.length && prelude_undo_pick(dir.fileSystemRepresentation, toggle.isOn) == toggle.isOn) return;
    toggle.on = !toggle.isOn;
    UIAccessibilityPostNotification(UIAccessibilityAnnouncementNotification, @"设置未保存");
}

- (UISegmentedControl *)exitOptions:(int)event {
    UISegmentedControl *options = [[UISegmentedControl alloc] initWithItems:@[@"首选", @"原文", @"舍弃剩余"]];
    options.tag = event;
    options.accessibilityLabel = event == PRE_ON_SWITCH ? @"切换输入方式时" : @"收起键盘时";
    NSString *dir = PREEnglishDirectory();
    int choice = dir.length ? prelude_composition_action(dir.fileSystemRepresentation, event, -1) : -1;
    options.enabled = choice >= 0;
    options.selectedSegmentIndex = options.enabled ? choice : PRE_FIRST;
    [options.heightAnchor constraintGreaterThanOrEqualToConstant:44].active = YES;
    [options addTarget:self action:@selector(changeExit:) forControlEvents:UIControlEventValueChanged];
    return options;
}

- (void)changeExit:(UISegmentedControl *)options {
    NSString *dir = PREEnglishDirectory();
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

- (UIButton *)resourceButton:(NSString *)title operation:(enum PreludeEnglishOperation)operation {
    UIButton *button = [UIButton buttonWithType:UIButtonTypeSystem];
    [button setTitle:title forState:UIControlStateNormal];
    button.tag = operation;
    button.enabled = NO;
    [button.heightAnchor constraintGreaterThanOrEqualToConstant:44].active = YES;
    [button addTarget:self action:@selector(updateEnglish:) forControlEvents:UIControlEventTouchUpInside];
    return button;
}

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
    self.view.backgroundColor = UIColor.systemGroupedBackgroundColor;
    UIScrollView *scroll = [UIScrollView new];
    scroll.translatesAutoresizingMaskIntoConstraints = NO;
    scroll.keyboardDismissMode = UIScrollViewKeyboardDismissModeInteractive;
    [self.view addSubview:scroll];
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
    privacy.textColor = UIColor.secondaryLabelColor;
    _updates = [PREUpdate new];
    _resource = label(@"", UIFontTextStyleSubheadline);
    _check = [self resourceButton:@"检查英文资源更新" operation:PRE_EN_CHECK];
    _install = [self resourceButton:@"下载并使用" operation:PRE_EN_INSTALL];
    _restore = [self resourceButton:@"恢复内置资源" operation:PRE_EN_RESTORE];
    _install.hidden = _restore.hidden = YES;
    UIStackView *stack = [[UIStackView alloc] initWithArrangedSubviews:@[
        label(@"闻弦输入法", UIFontTextStyleLargeTitle),
        label(@"在“设置”中打开“通用 → 键盘 → 键盘 → 添加新键盘”，选择“闻弦”。", UIFontTextStyleBody),
        label(@"轻点下方试打区，长按地球键切换到闻弦。", UIFontTextStyleBody),
        label(@"试试输入 nihao 或 nh，再按空格。", UIFontTextStyleHeadline),
        test, done,
        label(@"点键盘左上角切换拼音、九键、五笔或英文。组词时点“原码”保留拼音，点 × 取消。左右滑动空格键可以移动光标。", UIFontTextStyleBody),
        label(@"英文会直接写入输入框。试试输入 good mor，再点 morning 补全并添加空格。选择“英文直通”可以关闭联想。", UIFontTextStyleBody),
        privacy,
        label(@"未完成的输入", UIFontTextStyleTitle2),
        [self undoPickOption],
        label(@"拼音还没选完时，按删除键先撤销上一次选词，保留原始按键。", UIFontTextStyleFootnote),
        label(@"切换闻弦输入方式时", UIFontTextStyleHeadline), [self exitOptions:PRE_ON_SWITCH],
        label(@"点菜单中的“收起键盘”时", UIFontTextStyleHeadline), [self exitOptions:PRE_ON_CLOSE],
        label(PREEnglishDirectory().length ?
              @"已选的文字会保留。例如 nihao 先选“你”，三种选择分别得到“你好”、“你hao”和“你”。" :
              @"共享存储不可用，暂时使用首选项。", UIFontTextStyleFootnote),
        label(@"英文词库与模型", UIFontTextStyleTitle2),
        _resource, _check, _install, _restore,
        label(@"仅在这里检查或下载稳定版资源。键盘离线读取已验证的词库、候选模型与按键模型。", UIFontTextStyleFootnote)
    ]];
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
        [stack.widthAnchor constraintEqualToAnchor:scroll.frameLayoutGuide.widthAnchor constant:-44],
        [test.heightAnchor constraintEqualToConstant:132]
    ]];
    [self runOperation:PRE_EN_STATUS];
}
@end

@interface PREScene : UIResponder <UIWindowSceneDelegate>
@property(nonatomic, strong) UIWindow *window;
@end

@implementation PREScene
- (void)scene:(UIScene *)scene willConnectToSession:(UISceneSession *)session options:(UISceneConnectionOptions *)options {
    self.window = [[UIWindow alloc] initWithWindowScene:(UIWindowScene *)scene];
    self.window.rootViewController = [TryKeyboard new];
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
