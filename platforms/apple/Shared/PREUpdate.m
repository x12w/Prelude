#import "PREUpdate.h"
#import <dispatch/dispatch.h>

// A bounded, ephemeral, same-origin request. This delegate has no access to
// an input client. The only request data is a fixed catalog or signed hash.
@interface PREDownload : NSObject <NSURLSessionDataDelegate>
- (NSData *)get:(NSString *)name limit:(NSUInteger)limit;
@end

@implementation PREDownload {
    NSUInteger _limit;
    NSMutableData *_bytes;
    dispatch_semaphore_t _done;
    BOOL _ok;
}

- (NSData *)get:(NSString *)name limit:(NSUInteger)limit {
    _limit = limit;
    _bytes = [NSMutableData data];
    _done = dispatch_semaphore_create(0);
    NSURLSessionConfiguration *config = NSURLSessionConfiguration.ephemeralSessionConfiguration;
    config.timeoutIntervalForRequest = 15;
    config.timeoutIntervalForResource = 90;
    config.HTTPShouldSetCookies = NO;
    config.URLCache = nil;
    config.URLCredentialStorage = nil;
    NSURLSession *session = [NSURLSession sessionWithConfiguration:config delegate:self delegateQueue:nil];
    NSString *base = [name hasPrefix:@"/prelude/"] ? @"https://apps.x12w.com" :
                      @"https://apps.x12w.com/prelude/languages/v1/stable/";
    NSURL *url = [NSURL URLWithString:[base stringByAppendingString:name]];
    NSURLSessionDataTask *task = [session dataTaskWithURL:url];
    [task resume];
    if (dispatch_semaphore_wait(_done, dispatch_time(DISPATCH_TIME_NOW, 95LL * NSEC_PER_SEC))) {
        [session invalidateAndCancel];
        return nil;
    }
    [session finishTasksAndInvalidate];
    return _ok ? _bytes : nil;
}

- (void)URLSession:(NSURLSession *)session task:(NSURLSessionTask *)task
    willPerformHTTPRedirection:(NSHTTPURLResponse *)response newRequest:(NSURLRequest *)request
    completionHandler:(void (^)(NSURLRequest *))handler {
    handler(nil);
}
- (void)URLSession:(NSURLSession *)session dataTask:(NSURLSessionDataTask *)task
    didReceiveResponse:(NSURLResponse *)response completionHandler:(void (^)(NSURLSessionResponseDisposition))handler {
    BOOL accept = [response isKindOfClass:NSHTTPURLResponse.class] &&
        ((NSHTTPURLResponse *)response).statusCode == 200 && response.expectedContentLength <= (int64_t)_limit;
    handler(accept ? NSURLSessionResponseAllow : NSURLSessionResponseCancel);
}
- (void)URLSession:(NSURLSession *)session dataTask:(NSURLSessionDataTask *)task didReceiveData:(NSData *)data {
    if (data.length > _limit - _bytes.length) { [task cancel]; return; }
    [_bytes appendData:data];
}
- (void)URLSession:(NSURLSession *)session task:(NSURLSessionTask *)task didCompleteWithError:(NSError *)error {
    _ok = error == nil && _bytes.length > 0;
    dispatch_semaphore_signal(_done);
}
@end

@implementation PREUpdate {
    NSData *_catalog;
    NSString *_archive;
    NSUInteger _size;
    BOOL _busy;
}

- (void)perform:(enum PreludeEnglishOperation)operation completion:(void (^)(void))completion {
    if (_busy) return;
    _busy = YES;
    NSData *previous = _catalog;
    NSString *name = _archive;
    NSUInteger size = _size;
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
        NSString *path = PREEnglishDirectory();
        BOOL allowed = YES;
#if TARGET_OS_IOS
        allowed = path.length > 0;
#endif
        NSData *catalog = nil, *pack = nil;
        if (allowed && operation == PRE_EN_CHECK)
            catalog = [[PREDownload new] get:@"manifest.json" limit:32768];
        if (allowed && operation == PRE_EN_INSTALL && previous.length && name.length) {
            catalog = previous;
            pack = [[PREDownload new] get:name limit:size];
        }
        PreludeEnglishInfo info = {0};
        BOOL ok = allowed && prelude_english_update(path.fileSystemRepresentation, operation, 0,
            catalog.bytes, catalog.length, pack.bytes, pack.length, &info);
        if (allowed && !ok)
            prelude_english_update(path.fileSystemRepresentation, PRE_EN_STATUS, 0, NULL, 0, NULL, 0, &info);
        NSString *status = info.current > 1 ? [NSString stringWithFormat:@"已安装 v%u",info.current] : @"内置 v1";
        BOOL install = ok && operation == PRE_EN_CHECK && info.compatible &&
            (info.available > info.current || info.damaged);
        NSString *message;
        if (!allowed) message = @"当前使用内置资源。请检查主应用和键盘的 App Group 配置。";
        else if (!ok) message = [status stringByAppendingString:@" · 操作失败，请检查网络与资源版本后重试。"];
        else if (install) message = [NSString stringWithFormat:@"%@ · 可更新至 v%u，%.1f MB",
            status, info.available, info.size / 1048576.0];
        else if (info.damaged) message = @"更新文件损坏，已使用内置资源。请重新检查更新。";
        else if (operation == PRE_EN_CHECK) message = [status stringByAppendingString:@" · 暂无适用更新"];
        else message = status;
        NSString *file = install ? [[NSString stringWithUTF8String:info.sha] stringByAppendingString:@".plp"] : nil;
        dispatch_async(dispatch_get_main_queue(), ^{
            self->_canCheck = allowed;
            self->_canInstall = install;
            self->_canRestore = allowed && (info.current > 1 || info.damaged);
            self->_message = message;
            self->_catalog = install ? catalog : nil;
            self->_archive = file;
            self->_size = info.size;
            self->_busy = NO;
            completion();
        });
    });
}
@end

#if TARGET_OS_OSX
size_t PREReadPackage(void *context, const char *path, uint8_t *dest, size_t cap) {
    @autoreleasepool {
        NSString *name = @(path);
        if (![name hasPrefix:@"/prelude/languages/v1/"] &&
            ![name hasPrefix:@"/prelude/interests/v1/"]) return 0;
        NSData *data = [[PREDownload new] get:name limit:cap];
        if (!data.length || data.length > cap) return 0;
        [data getBytes:dest length:data.length];
        return data.length;
    }
}
#endif
