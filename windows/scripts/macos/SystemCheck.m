// Тестовый процесс без профиля Sonar. Ни регистрация при входе, ни запрос доступа к уведомлениям не вызываются.
#import <AppKit/AppKit.h>
#import <Carbon/Carbon.h>
#import <ServiceManagement/ServiceManagement.h>
extern int sonar_login_state(void);
extern bool sonar_login_launch(void);
extern bool sonar_shortcut_available(const char *, bool, bool, bool, bool);
extern void sonar_setup_window(void *);
extern char *sonar_screens(void);
extern bool sonar_free_bytes(const char *, uint64_t *);
extern bool sonar_setup_dock(void (*)(int));
extern void sonar_dock_labels(const uint8_t *, size_t);
extern void sonar_reply_quit(void);
extern int sonar_notification_preference(int);

@interface CheckDelegate : NSObject <NSApplicationDelegate>
@end
@implementation CheckDelegate
- (void)applicationWillTerminate:(NSNotification *)note { puts("AppKit quit: PASS"); }
@end

static int lastAction = -1;
static void perform(int action) {
  lastAction = action;
  if (action == 4) {
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC/10), dispatch_get_global_queue(0,0), ^{
      sonar_reply_quit();
    });
  }
}

static void checkShortcut(void) {
  // Конфликт и освобождение по одному и тому же физическому коду. Нажатий нет.
  EventHotKeyRef held = NULL;
  EventHotKeyID id = { 'SnQA', 1 };
  UInt32 mods = cmdKey | optionKey | controlKey | shiftKey;
  const char *key = "KeyJ";
  assert(sonar_shortcut_available(key, true, true, true, true));
  assert(RegisterEventHotKey(kVK_ANSI_J, mods, id, GetApplicationEventTarget(), kEventHotKeyExclusive, &held) == noErr);
  assert(!sonar_shortcut_available(key, true, true, true, true));
  assert(UnregisterEventHotKey(held) == noErr);
  assert(sonar_shortcut_available(key, true, true, true, true));
  puts("AppKit hotkey: PASS");
}

static void checkWindow(void) {
  NSWindow *window = [[NSWindow alloc] initWithContentRect:NSMakeRect(-30000, 30000, 3000, 3500)
    styleMask:NSWindowStyleMaskBorderless | NSWindowStyleMaskResizable backing:NSBackingStoreBuffered defer:NO];
  sonar_setup_window((__bridge void *)window);
  assert(window.screen);
  assert(NSContainsRect(NSInsetRect(window.screen.visibleFrame, -1, -1), window.frame));
  assert(window.collectionBehavior & NSWindowCollectionBehaviorFullScreenPrimary);
  assert([window.frameAutosaveName isEqual:@"SonarMainWindow"]);
  char *json = sonar_screens();
  assert(json);
  NSArray *rows = [NSJSONSerialization JSONObjectWithData:[NSData dataWithBytes:json length:strlen(json)] options:0 error:nil];
  free(json);
  assert(rows.count == NSScreen.screens.count && rows.count);
  int primaries = 0;
  for (NSDictionary *row in rows) {
    assert([row[@"id"] length] > 0);
    assert([row[@"scale"] doubleValue] >= 1);
    assert([row[@"work_w"] integerValue] <= [row[@"width"] integerValue]);
    assert(CFGetTypeID((__bridge CFTypeRef)row[@"primary"]) == CFBooleanGetTypeID());
    if ([row[@"primary"] boolValue]) primaries++;
  }
  assert(primaries == 1);
  uint64_t bytes;
  assert(sonar_free_bytes(NSTemporaryDirectory().fileSystemRepresentation, &bytes) && bytes > 0);
  printf("AppKit window: %lu display(s), %.1fx, available %llu MiB\n", (unsigned long)rows.count, window.backingScaleFactor, bytes/1048576);
  [window setFrameAutosaveName:@""];
  [NSWindow removeFrameUsingName:@"SonarMainWindow"];
}

int main(void) {
  @autoreleasepool {
    [NSApplication sharedApplication];
    [NSApp setActivationPolicy:NSApplicationActivationPolicyProhibited];
    if ([NSProcessInfo.processInfo.arguments containsObject:@"--check-login"]) {
      assert([NSBundle.mainBundle.bundleIdentifier hasPrefix:@"com.folzy.sonar.tests.login."]);
      SMAppServiceStatus before = SMAppService.mainAppService.status;
      assert(before == SMAppServiceStatusNotRegistered || before == SMAppServiceStatusNotFound);
      assert(sonar_login_state() == SMAppServiceStatusNotRegistered);
      assert(!sonar_login_launch());
      assert(SMAppService.mainAppService.status == before);
      printf("AppKit login: OFF (status %ld), no registration\n", (long)before);
      return 0;
    }
    CheckDelegate *delegate = [CheckDelegate new];
    NSApp.delegate = delegate;
    assert(sonar_setup_dock(perform));
    checkShortcut();
    checkWindow();
    assert(sonar_notification_preference(-1) == 3);
    NSData *labels = [NSJSONSerialization dataWithJSONObject:@[@"Open", @"Previous", @"Pause", @"Next"] options:0 error:nil];
    sonar_dock_labels(labels.bytes, labels.length);
    dispatch_async(dispatch_get_main_queue(), ^{
      NSMenu *dock = [delegate applicationDockMenu:NSApp];
      assert(dock.numberOfItems == 5 && [[dock itemAtIndex:1] isSeparatorItem]);
      assert([[dock itemAtIndex:3].title isEqual:@"Pause"]);
      for (NSInteger i=0; i<5; i++) {
        if (i==1) continue;
        [dock performActionForItemAtIndex:i];
        assert(lastAction == (i ? i-1 : 0));
      }
      puts("AppKit Dock: PASS");
      [NSApp terminate:nil];
    });
    [NSApp run];
    return 2;
  }
}
