#import <AppKit/AppKit.h>
#import <WebKit/WebKit.h>
#import <CoreServices/CoreServices.h>
#import <ServiceManagement/ServiceManagement.h>
#import <objc/runtime.h>
#include <sys/statvfs.h>

uint32_t sonar_os_major(void) {
  return (uint32_t)NSProcessInfo.processInfo.operatingSystemVersion.majorVersion;
}

// У mainAppService до первой регистрации macOS может вернуть NotFound.
// Для существующего пакета это выключенный автозапуск. Успех включения
// подтверждаем отдельно и только по фактическому статусу Enabled.
static SMAppServiceStatus loginStatus(SMAppService *service) {
  SMAppServiceStatus status = service.status;
  if (status == SMAppServiceStatusNotFound && NSBundle.mainBundle.bundleIdentifier.length &&
      [NSBundle.mainBundle.bundlePath.pathExtension isEqualToString:@"app"] &&
      [NSFileManager.defaultManager isExecutableFileAtPath:NSBundle.mainBundle.executablePath]) {
    return SMAppServiceStatusNotRegistered;
  }
  return status;
}

int sonar_login_state(void) {
  @autoreleasepool { return (int)loginStatus(SMAppService.mainAppService); }
}

// Зарегистрированное, но выключенное в настройках Mac приложение не включаем при старте.
bool sonar_set_login(bool on) {
  @autoreleasepool {
    SMAppService *service = SMAppService.mainAppService;
    if (on && service.status == SMAppServiceStatusEnabled) return true;
    if (!on && loginStatus(service) == SMAppServiceStatusNotRegistered) return true;
    if (on) {
      if (service.status != SMAppServiceStatusRequiresApproval) [service registerAndReturnError:nil];
      if (service.status == SMAppServiceStatusRequiresApproval) {
        dispatch_async(dispatch_get_main_queue(), ^{ [SMAppService openSystemSettingsLoginItems]; });
      }
      return service.status == SMAppServiceStatusEnabled;
    }
    return [service unregisterAndReturnError:nil] && loginStatus(service) == SMAppServiceStatusNotRegistered;
  }
}

bool sonar_login_launch(void) {
  NSAppleEventDescriptor *event = NSAppleEventManager.sharedAppleEventManager.currentAppleEvent;
  return event.eventID == kAEOpenApplication &&
    ([event paramDescriptorForKeyword:keyAEPropData].enumCodeValue == keyAELaunchedAsLogInItem ||
     [event paramDescriptorForKeyword:keyAELaunchedAsLogInItem] != nil);
}

bool sonar_free_bytes(const char *path, uint64_t *bytes) {
  struct statvfs info;
  if (statvfs(path, &info)) return false;
  *bytes = (uint64_t)info.f_bavail * info.f_frsize;
  return true;
}

void sonar_set_icon(const uint8_t *data, size_t size) {
  @autoreleasepool {
    NSData *png = [NSData dataWithBytes:data length:size];
    dispatch_async(dispatch_get_main_queue(), ^{
      NSImage *icon = [[NSImage alloc] initWithData:png];
      if (icon) NSApp.applicationIconImage = icon;
    });
  }
}

// Координаты AppKit задаются в точках от нижнего края. Tauri хранит пиксели от верхнего.
static NSData *screenCache;
static void refreshScreens(void) {
  NSMutableArray *rows = [NSMutableArray array];
  NSArray<NSScreen *> *screens = NSScreen.screens;
  CGFloat top = NSMaxY(screens.firstObject.frame);
  for (NSScreen *screen in screens) {
    CGDirectDisplayID did = [screen.deviceDescription[@"NSScreenNumber"] unsignedIntValue];
    CFUUIDRef uuid = CGDisplayCreateUUIDFromDisplayID(did);
    NSString *key = uuid ? CFBridgingRelease(CFUUIDCreateString(NULL, uuid)) : nil;
    if (uuid) CFRelease(uuid);
    CGRect rect = screen.frame, work = screen.visibleFrame;
    CGFloat k = screen.backingScaleFactor;
    CGDisplayModeRef mode = CGDisplayCopyDisplayMode(did);
    double hz = mode ? CGDisplayModeGetRefreshRate(mode) : 0;
    if (mode) CGDisplayModeRelease(mode);
    [rows addObject:@{@"id":key ?: [NSString stringWithFormat:@"display-%u", did],
      @"number":@(rows.count+1), @"name":screen.localizedName, @"gdi_name":@"",
      @"x":@(llround(rect.origin.x*k)), @"y":@(llround((top-NSMaxY(rect))*k)),
      @"width":@(llround(rect.size.width*k)), @"height":@(llround(rect.size.height*k)),
      @"work_x":@(llround(work.origin.x*k)), @"work_y":@(llround((top-NSMaxY(work))*k)),
      @"work_w":@(llround(work.size.width*k)), @"work_h":@(llround(work.size.height*k)),
      @"scale":@(k), @"refresh_hz":@(hz > 0 ? hz : screen.maximumFramesPerSecond),
      @"primary":@((BOOL)(did == CGMainDisplayID()))}];
  }
  @synchronized (NSApplication.class) {
    screenCache = [NSJSONSerialization dataWithJSONObject:rows options:0 error:nil];
  }
}

char *sonar_screens(void) {
  @synchronized (NSApplication.class) {
    return screenCache ? strndup(screenCache.bytes, screenCache.length) : NULL;
  }
}

static void fitWindow(NSWindow *window) {
  if (window.styleMask & NSWindowStyleMaskFullScreen) return;
  NSScreen *screen = window.screen ?: NSScreen.screens.firstObject;
  if (!screen) return;
  NSRect work = screen.visibleFrame, frame = window.frame;
  NSSize minimum = NSMakeSize(MIN(960, work.size.width), MIN(640, work.size.height));
  window.minSize = minimum;
  frame.size.width = MIN(work.size.width, MAX(minimum.width, frame.size.width));
  frame.size.height = MIN(work.size.height, MAX(minimum.height, frame.size.height));
  frame.origin.x = MIN(MAX(NSMinX(work), frame.origin.x), NSMaxX(work)-frame.size.width);
  frame.origin.y = MIN(MAX(NSMinY(work), frame.origin.y), NSMaxY(work)-frame.size.height);
  if (!NSEqualRects(window.frame, frame)) [window setFrame:frame display:YES];
}

// WebKit сам определяет, закрыто ли окно другим окном. Во время воспроизведения
// оставляем очередь событий активной, а после паузы возвращаем экономию.
void sonar_schedule_media(void *ptr, bool throttle) {
  NSCAssert(NSThread.isMainThread, @"WebKit");
  WKWebView *web = (__bridge WKWebView *)ptr;
  web.underPageBackgroundColor = NSColor.clearColor;
  if (@available(macOS 14.0, *)) {
    WKPreferences *prefs = web.configuration.preferences;
    prefs.inactiveSchedulingPolicy = throttle ? WKInactiveSchedulingPolicyThrottle : WKInactiveSchedulingPolicyNone;
  }
}

void sonar_setup_window(void *ptr) {
  NSCAssert(NSThread.isMainThread, @"AppKit");
  NSWindow *window = (__bridge NSWindow *)ptr;
  refreshScreens();
  NSString *name = @"SonarMainWindow";
  // Отложенный center в Tauri срабатывает уже после setup и затирает сохранённую позицию.
  if (![window setFrameUsingName:name]) [window center];
  fitWindow(window);
  [window setFrameAutosaveName:name];
  window.collectionBehavior |= NSWindowCollectionBehaviorFullScreenPrimary;
  __weak NSWindow *weakWindow = window;
  [NSNotificationCenter.defaultCenter addObserverForName:NSApplicationDidChangeScreenParametersNotification
      object:nil queue:NSOperationQueue.mainQueue usingBlock:^(__unused NSNotification *note) {
    refreshScreens();
    NSWindow *current = weakWindow;
    if (current) fitWindow(current);
  }];
}

// Сохраняем делегат Tauri и его обработчики открытия URL, возврата из Dock и завершения.
// Два необязательных метода NSApplicationDelegate добавляем только при их отсутствии.
static void (*dispatchAction)(int);
static NSArray<NSString *> *dockTitles;
@interface SonarDock : NSObject
@end
@implementation SonarDock
+ (void)performMenuItem:(NSMenuItem *)item { dispatchAction((int)item.tag); }
@end

static NSMenu *dockMenu(__unused id self, __unused SEL cmd, __unused NSApplication *app) {
  NSMenu *menu = [[NSMenu alloc] initWithTitle:@"Sonar"];
  for (NSInteger i = 0; i < 4; ++i) {
    if (i == 1) [menu addItem:NSMenuItem.separatorItem];
    NSMenuItem *item = [menu addItemWithTitle:dockTitles[i] action:@selector(performMenuItem:) keyEquivalent:@""];
    item.tag = i;
    item.target = SonarDock.class;
  }
  return menu;
}

static NSApplicationTerminateReply requestQuit(__unused id self, __unused SEL cmd, __unused NSApplication *app) {
  dispatchAction(4);
  return NSTerminateLater;
}

bool sonar_setup_dock(void (*action)(int)) {
  dispatchAction = action;
  dockTitles = @[@"Открыть", @"Предыдущий трек", @"Играть", @"Следующий трек"];
  Class delegate = object_getClass(NSApp.delegate);
  if (!delegate) return false;
  SEL dock = @selector(applicationDockMenu:), quit = @selector(applicationShouldTerminate:);
  BOOL installed = !class_getInstanceMethod(delegate, dock) && class_addMethod(delegate, dock, (IMP)dockMenu, "@@:@");
  if (!class_getInstanceMethod(delegate, quit)) class_addMethod(delegate, quit, (IMP)requestQuit, "Q@:@");
  return installed;
}

void sonar_dock_labels(const uint8_t *data, size_t size) {
  @autoreleasepool {
    NSData *json = [NSData dataWithBytes:data length:size];
    NSArray *labels = [NSJSONSerialization JSONObjectWithData:json options:0 error:nil];
    if (labels.count >= 4) dispatch_async(dispatch_get_main_queue(), ^{ dockTitles = labels; });
  }
}

void sonar_reply_quit(void) {
  CFRunLoopRef main = CFRunLoopGetMain();
  CFRunLoopPerformBlock(main, kCFRunLoopCommonModes, ^{ [NSApp replyToApplicationShouldTerminate:YES]; });
  CFRunLoopWakeUp(main);
}

#import <UserNotifications/UserNotifications.h>
static NSString * const notifyKey = @"sonar.notifyEnabled";
@interface SonarNotifications : NSObject <UNUserNotificationCenterDelegate>
@end
@implementation SonarNotifications
- (void)userNotificationCenter:(UNUserNotificationCenter *)center
  didReceiveNotificationResponse:(UNNotificationResponse *)response withCompletionHandler:(void (^)(void))finish {
  if ([response.actionIdentifier isEqualToString:UNNotificationDefaultActionIdentifier]) {
    dispatch_async(dispatch_get_main_queue(), ^{ dispatchAction(0); });
  }
  finish();
}
@end

static UNUserNotificationCenter *notifyCenter(void) {
  if (!NSBundle.mainBundle.bundleIdentifier.length || ![NSBundle.mainBundle.bundlePath.pathExtension isEqual:@"app"]) return nil;
  static SonarNotifications *handler;
  static dispatch_once_t once;
  UNUserNotificationCenter *center = UNUserNotificationCenter.currentNotificationCenter;
  dispatch_once(&once, ^{ handler = [SonarNotifications new]; center.delegate = handler; });
  return center;
}

// Функция вызывается только из фонового потока. Простое чтение не запрашивает согласия.
int sonar_notification_preference(int change) {
  @autoreleasepool {
    NSUserDefaults *prefs = NSUserDefaults.standardUserDefaults;
    UNUserNotificationCenter *center = notifyCenter();
    if (!center) return 3;
    if (change == 0) {
      [prefs setBool:NO forKey:notifyKey];
      [center removeDeliveredNotificationsWithIdentifiers:@[@"sonar.0", @"sonar.1", @"sonar.2"]];
      return 0;
    }
    dispatch_semaphore_t done = dispatch_semaphore_create(0);
    __block int result = 3;
    if (change == 1) {
      [center requestAuthorizationWithOptions:UNAuthorizationOptionAlert completionHandler:^(BOOL granted, NSError *error) {
        result = error ? 3 : (granted ? 1 : 2);
        dispatch_semaphore_signal(done);
      }];
    } else {
      [center getNotificationSettingsWithCompletionHandler:^(UNNotificationSettings *settings) {
        result = settings.authorizationStatus == UNAuthorizationStatusDenied ? 2 :
            (settings.authorizationStatus == UNAuthorizationStatusAuthorized && [prefs boolForKey:notifyKey] ? 1 : 0);
        dispatch_semaphore_signal(done);
      }];
    }
    if (dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, (change == 1 ? 120LL : 5LL)*NSEC_PER_SEC))) return 3;
    if (change == 1 && result == 1) [prefs setBool:YES forKey:notifyKey];
    return result;
  }
}

void sonar_notify(int kind, const uint8_t *data, size_t size) {
  @autoreleasepool {
    if (![NSUserDefaults.standardUserDefaults boolForKey:notifyKey]) return;
    NSString *message = [[NSString alloc] initWithBytes:data length:size encoding:NSUTF8StringEncoding];
    dispatch_async(dispatch_get_main_queue(), ^{
      if (NSApp.isActive || !message.length || ![NSUserDefaults.standardUserDefaults boolForKey:notifyKey]) return;
      UNMutableNotificationContent *content = [UNMutableNotificationContent new];
      content.title = @"Sonar";
      content.body = message;
      NSString *key = [NSString stringWithFormat:@"sonar.%d", kind];
      [notifyCenter() addNotificationRequest:[UNNotificationRequest requestWithIdentifier:key content:content trigger:nil]
                          withCompletionHandler:nil];
    });
  }
}
