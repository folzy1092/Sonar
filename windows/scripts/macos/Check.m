// Настоящий WKWebView и origin Tauri, без профиля приложения и без вывода контрольного сигнала на колонки.
#import <Cocoa/Cocoa.h>
#import <WebKit/WebKit.h>
extern char *sonar_outputs(void);
extern void *sonar_open_output(const char *, double);
extern bool sonar_output_write(void *, const void *, size_t);
extern void sonar_output_idle(void *);
extern void sonar_close_output(void *);

static void checkOutput(void) {
  char *json = sonar_outputs();
  assert(json);
  NSArray *devices = [NSJSONSerialization JSONObjectWithData:[NSData dataWithBytes:json length:strlen(json)] options:0 error:nil];
  free(json);
  assert(devices && !sonar_open_output("missing", 48000));
  int checked = 0;
  for (NSDictionary *device in devices) {
    assert(CFGetTypeID((__bridge CFTypeRef)device[@"primary"]) == CFBooleanGetTypeID());
    if (![device[@"primary"] boolValue]) continue;
    void *out = sonar_open_output([device[@"id"] UTF8String], 48000);
    assert(out);
    float zero[2048] = {0};
    assert(!sonar_output_write(out, zero, 1));
    for (int n=0; n<2; n++) {
      for (int i=0; i<8; i++) {
        assert(sonar_output_write(out, zero, sizeof(zero)));
        usleep(21333);
      }
      usleep(90000);
      sonar_output_idle(out);
    }
    sonar_close_output(out);
    checked++;
  }
  printf("Core Audio: %lu outputs, %d primary tested with silence\n", (unsigned long)devices.count, checked);
}

@interface Check : NSObject<WKURLSchemeHandler, WKScriptMessageHandler>
@property(nonatomic, strong) NSData *code;
@end
@implementation Check
- (void)webView:(WKWebView *)view startURLSchemeTask:(id<WKURLSchemeTask>)task {
  BOOL js = [task.request.URL.path isEqualToString:@"/check.js"];
  NSData *data = js ? self.code : [@"<!doctype html><meta charset=utf-8><script src='/check.js'></script>" dataUsingEncoding:NSUTF8StringEncoding];
  [task didReceiveResponse:[[NSURLResponse alloc] initWithURL:task.request.URL MIMEType:js ? @"application/javascript":@"text/html"
                                        expectedContentLength:data.length textEncodingName:@"UTF-8"]];
  [task didReceiveData:data];
  [task didFinish];
}
- (void)webView:(WKWebView *)view stopURLSchemeTask:(id<WKURLSchemeTask>)task {}
- (void)userContentController:(WKUserContentController *)controller didReceiveScriptMessage:(WKScriptMessage *)message {
  NSLog(@"WKWebView %@", message.body);
  if ([message.body isEqual:@"PASS"]) exit(0);
  if ([message.body hasPrefix:@"FAIL"]) exit(1);
}
@end

int main(int argc, const char *argv[]) {
  @autoreleasepool {
    [NSApplication sharedApplication];
    [NSApp setActivationPolicy:NSApplicationActivationPolicyProhibited];
    checkOutput();
    Check *handler = [Check new];
    handler.code = [NSData dataWithContentsOfFile:[NSString stringWithUTF8String:argv[1]]];
    WKWebViewConfiguration *cfg = [WKWebViewConfiguration new];
    cfg.websiteDataStore = WKWebsiteDataStore.nonPersistentDataStore;
    // Окно без вывода на экран. Как в sonar_schedule_media во время воспроизведения.
    cfg.preferences.inactiveSchedulingPolicy = WKInactiveSchedulingPolicyNone;
    cfg.mediaTypesRequiringUserActionForPlayback = WKAudiovisualMediaTypeNone;
    [cfg setURLSchemeHandler:handler forURLScheme:@"tauri"];
    [cfg.userContentController addScriptMessageHandler:handler name:@"check"];
    WKUserScript *guard = [[WKUserScript alloc] initWithSource:@"window.onerror=(msg,url,n)=>webkit.messageHandlers.check.postMessage('FAIL '+msg+' '+n)"
                                                 injectionTime:WKUserScriptInjectionTimeAtDocumentStart forMainFrameOnly:YES];
    [cfg.userContentController addUserScript:guard];
    NSWindow *window = [[NSWindow alloc] initWithContentRect:NSMakeRect(0,0,320,180) styleMask:NSWindowStyleMaskBorderless
                                                   backing:NSBackingStoreBuffered defer:NO];
    WKWebView *view = [[WKWebView alloc] initWithFrame:window.contentView.bounds configuration:cfg];
    window.contentView = view;
    [view loadRequest:[NSURLRequest requestWithURL:[NSURL URLWithString:@"tauri://localhost/"]]];
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW,60*NSEC_PER_SEC), dispatch_get_main_queue(), ^{
      NSLog(@"FAIL timeout %@", view.URL.host); exit(2);
    });
    [NSApp run];
  }
}
