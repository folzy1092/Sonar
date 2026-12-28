// Каждый запуск проверяет четыре собственных случайных WKWebsiteDataStore.
// Только синтетические данные в .test, без обращения к сайтам, Keychain и стандартному профилю.
#import <Cocoa/Cocoa.h>
#import <WebKit/WebKit.h>

static BOOL done;
static void waitForWebKit(void) {
  NSDate *deadline = [NSDate dateWithTimeIntervalSinceNow:12];
  while (!done && deadline.timeIntervalSinceNow > 0) {
    [NSRunLoop.mainRunLoop runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.03]];
  }
  assert(done);
  done = NO;
}

int main(int argc, char **argv) {
  @autoreleasepool {
    assert(argc == 7);
    [NSApplication sharedApplication];
    [NSApp setActivationPolicy:NSApplicationActivationPolicyProhibited];
    [NSApp finishLaunching];
    NSString *step = [NSString stringWithUTF8String:argv[1]];
    // До удаления отдельных каталогов WebKit должен получить основной run loop.
    WKWebViewConfiguration *bootstrap = [WKWebViewConfiguration new];
    bootstrap.websiteDataStore = WKWebsiteDataStore.nonPersistentDataStore;
    NSMutableArray<WKWebView *> *views = [NSMutableArray arrayWithObject:[[WKWebView alloc]
      initWithFrame:NSMakeRect(0,0,320,180) configuration:bootstrap]];
    for (int i = 0; i < 4; i++) @autoreleasepool {
      NSUUID *uuid = [[NSUUID alloc] initWithUUIDString:[NSString stringWithUTF8String:argv[2+i]]];
      assert(uuid);
      if ([step isEqualToString:@"clean"]) {
        [WKWebsiteDataStore removeDataStoreForIdentifier:uuid completionHandler:^(NSError *error) {
          if (error) NSLog(@"WebKit cleanup: %@", error.localizedDescription);
          assert(!error);
          done = YES;
        }];
        waitForWebKit();
        continue;
      }
      WKWebsiteDataStore *store = [WKWebsiteDataStore dataStoreForIdentifier:uuid];
      assert(store.persistent && [store.identifier isEqual:uuid]);
      WKWebViewConfiguration *config = [WKWebViewConfiguration new];
      config.websiteDataStore = store;
      WKWebView *view = [[WKWebView alloc] initWithFrame:NSMakeRect(0,0,320,180) configuration:config];
      [views addObject:view];
      assert(view.configuration.websiteDataStore == store);
      NSString *value = [NSString stringWithFormat:@"fixture-%d",i];
      // Настоящий ответ первой стороны на loopback, как при входе через окно сервиса.
      NSString *address = [NSString stringWithFormat:@"http://127.0.0.1:%s/%@/%d",argv[6],step,i];
      [view loadRequest:[NSURLRequest requestWithURL:[NSURL URLWithString:address]]];
      NSDate *deadline = [NSDate dateWithTimeIntervalSinceNow:10];
      while ((view.loading || !view.title.length) && deadline.timeIntervalSinceNow > 0) {
        [NSRunLoop.mainRunLoop runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.02]];
      }
      if (![view.title isEqual:@"ok"]) {
        fprintf(stderr, "Profile %d %s failed at local request\n", i, step.UTF8String);
        exit(1);
      }
      [store.httpCookieStore getAllCookies:^(NSArray<NSHTTPCookie *> *cookies) {
        if (cookies.count != 1 || ![cookies.firstObject.value isEqual:value]) {
          fprintf(stderr, "Profile %d failed in %s, %lu rows\n", i, step.UTF8String, (unsigned long)cookies.count);
          exit(1);
        }
        assert(cookies.firstObject.HTTPOnly && !cookies.firstObject.isSessionOnly);
        done = YES;
      }];
      waitForWebKit();
    }
    if ([step isEqualToString:@"save"]) [NSRunLoop.mainRunLoop runUntilDate:[NSDate dateWithTimeIntervalSinceNow:7.0]];
    printf("WKWebsiteDataStore %s: 4 distinct profiles PASS\n", argv[1]);
    assert(views.count >= 1);
    [NSApp terminate:nil];
  }
}
