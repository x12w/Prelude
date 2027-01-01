#import "PREExtensionMenu.h"
#import "PREImport.h"
#import "PRECatalog.h"
#import <UniformTypeIdentifiers/UniformTypeIdentifiers.h>

@interface PREExtensionMenu () <UIDocumentPickerDelegate>
@end

@implementation PREExtensionMenu {
    __weak UIViewController *_host;
    NSString *_title, *_kind;
    void (^_changed)(void);
}
- (instancetype)initWithHost:(UIViewController *)host kind:(NSString *)kind
                       title:(NSString *)title changed:(void (^)(void))changed {
    self = [super init];
    if (self) {
        _host = host;
        _title = [title copy];
        _kind = [kind copy];
        _changed = [changed copy];
        _button = [UIButton buttonWithType:UIButtonTypeSystem];
        _button.showsMenuAsPrimaryAction = YES;
        _button.contentHorizontalAlignment = UIControlContentHorizontalAlignmentLeading;
        _button.titleLabel.font = [UIFont preferredFontForTextStyle:UIFontTextStyleBody];
        _button.titleLabel.adjustsFontForContentSizeCategory = YES;
        _button.titleLabel.numberOfLines = 0;
        [_button.heightAnchor constraintGreaterThanOrEqualToConstant:44].active = YES;
    }
    return self;
}
- (NSString *)command:(NSString *)operation {
    return [NSString stringWithFormat:@"%@.%@", _kind, operation];
}
- (void)perform:(NSString *)operation key:(NSString *)key source:(NSURL *)url {
    _button.enabled = NO;
    NSString *command = [self command:operation];
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
        NSString *result = url ? PREImport(command, url, nil) : PREProfileCommand(command, key);
        dispatch_async(dispatch_get_main_queue(), ^{
            self->_button.enabled = YES;
            self->_changed();
            if (result) return;
            UIAlertController *alert = [UIAlertController alertControllerWithTitle:@"未更改键盘扩展"
                message:@"请检查文件类型、版本和共享存储。每类最多保存 12 个扩展。"
                preferredStyle:UIAlertControllerStyleAlert];
            [alert addAction:[UIAlertAction actionWithTitle:@"好" style:UIAlertActionStyleDefault handler:nil]];
            [self->_host presentViewController:alert animated:YES completion:nil];
        });
    });
}
- (void)choose {
    UIDocumentPickerViewController *picker = [[UIDocumentPickerViewController alloc]
        initForOpeningContentTypes:@[UTTypeData] asCopy:NO];
    picker.allowsMultipleSelection = NO;
    picker.delegate = self;
    [_host presentViewController:picker animated:YES completion:nil];
}
- (void)documentPicker:(UIDocumentPickerViewController *)picker didPickDocumentsAtURLs:(NSArray<NSURL *> *)urls {
    if (urls.count == 1 && urls.firstObject.isFileURL)
        [self perform:@"install" key:nil source:urls.firstObject];
}
- (void)remove:(NSString *)key name:(NSString *)name {
    NSString *title = key ? [NSString stringWithFormat:@"移除「%@」？",name] :
        [NSString stringWithFormat:@"清空损坏的%@库？",_title];
    UIAlertController *alert = [UIAlertController alertControllerWithTitle:title
        message:@"只删除应用内的副本。" preferredStyle:UIAlertControllerStyleAlert];
    [alert addAction:[UIAlertAction actionWithTitle:@"取消" style:UIAlertActionStyleCancel handler:nil]];
    [alert addAction:[UIAlertAction actionWithTitle:@"移除" style:UIAlertActionStyleDestructive handler:^(UIAlertAction *a) {
        [self perform:key ? @"remove" : @"reset" key:key source:nil];
    }]];
    [_host presentViewController:alert animated:YES completion:nil];
}
- (void)refresh {
    PRECatalog *table = [PRECatalog read:_kind preferred:nil];
    NSMutableArray *items = [NSMutableArray array], *removals = [NSMutableArray array];
    __weak typeof(self) weak = self;
    NSString *active = nil;
    for (PRECatalogItem *entry in table.entries) {
        NSString *key = entry.key, *name = [NSString stringWithFormat:@"%@ · v%lu",
                                             entry.title, (unsigned long)entry.version];
        UIAction *item = [UIAction actionWithTitle:name image:nil identifier:nil handler:^(UIAction *a) {
            [weak perform:@"activate" key:key source:nil];
        }];
        if (entry.active) {
            item.state = UIMenuElementStateOn;
            active = entry.title;
        }
        [items addObject:item];
        [removals addObject:[UIAction actionWithTitle:name image:nil identifier:nil handler:^(UIAction *a) {
            [weak remove:key name:name];
        }]];
    }
    if (active) [items addObject:[UIAction actionWithTitle:@"暂停使用" image:nil identifier:nil handler:^(UIAction *a) {
        [weak perform:@"pause" key:nil source:nil];
    }]];
    if (table) [items addObject:[UIAction actionWithTitle:@"导入并使用 TSV 文件…" image:nil identifier:nil
        handler:^(UIAction *a) { [weak choose]; }]];
    else [items addObject:[UIAction actionWithTitle:@"清空损坏的扩展库…" image:nil identifier:nil
        handler:^(UIAction *a) { [weak remove:nil name:nil]; }]];
    if (removals.count) [items addObject:[UIMenu menuWithTitle:@"移除…" children:removals]];
    [_button setTitle:[NSString stringWithFormat:@"%@  ·  %@  ▾", _title, active ?: (table ? @"内置" : @"读取失败")]
        forState:UIControlStateNormal];
    _button.menu = [UIMenu menuWithTitle:_title children:items];
}
@end
