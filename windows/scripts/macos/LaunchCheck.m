// Проверяет подписанный пакет только на одноразовом компьютере CI.
// Нужны лишь PID и размеры окна. Снимок экрана и доступ к клавиатуре не требуются.
#import <AppKit/AppKit.h>

static BOOL mainWindow(pid_t pid) {
  NSArray *windows = CFBridgingRelease(CGWindowListCopyWindowInfo(
      kCGWindowListOptionOnScreenOnly | kCGWindowListExcludeDesktopElements, kCGNullWindowID));
  for (NSDictionary *row in windows) {
    if ([row[(id)kCGWindowOwnerPID] intValue] != pid || [row[(id)kCGWindowLayer] intValue] != 0) continue;
    CGRect frame;
    if (CGRectMakeWithDictionaryRepresentation((__bridge CFDictionaryRef)row[(id)kCGWindowBounds], &frame) &&
        frame.size.width >= 640 && frame.size.height >= 420) return YES;
  }
  return NO;
}

static BOOL waitFor(NSTimeInterval seconds, BOOL (^done)(void)) {
  NSDate *end = [NSDate dateWithTimeIntervalSinceNow:seconds];
  do {
    if (done()) return YES;
    [NSRunLoop.currentRunLoop runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.2]];
  } while (end.timeIntervalSinceNow > 0);
  return NO;
}

int main(int argc, const char *argv[]) {
  @autoreleasepool {
    NSDictionary *env = NSProcessInfo.processInfo.environment;
    if (argc != 2 || ![env[@"RUNNER_ENVIRONMENT"] isEqual:@"github-hosted"] ||
        ![env[@"GITHUB_ACTIONS"] isEqual:@"true"] || ![env[@"GITHUB_REF"] isEqual:@"refs/heads/task/macos-local"]) return 2;
    NSString *identifier = @"com.folzy.sonar";
    NSBundle *bundle = [NSBundle bundleWithPath:[NSString stringWithUTF8String:argv[1]]];
    if (![bundle.bundleIdentifier isEqual:identifier] ||
        [NSRunningApplication runningApplicationsWithBundleIdentifier:identifier].count ||
        [NSFileManager.defaultManager fileExistsAtPath:@"/tmp/com_folzy_sonar_si.sock"]) return 3;
    NSTask *app = [NSTask launchedTaskWithExecutableURL:bundle.executableURL arguments:@[] error:nil terminationHandler:nil];
    if (!app || !waitFor(40, ^BOOL{ return !app.running || mainWindow(app.processIdentifier); }) || !app.running) {
      fputs("Sonar: no main window\n", stderr);
      return 4;
    }
    NSTask *second = [NSTask launchedTaskWithExecutableURL:bundle.executableURL arguments:@[] error:nil terminationHandler:nil];
    if (!second || !waitFor(20, ^BOOL{ return !second.running; }) || second.terminationStatus != 0 ||
        !app.running || !mainWindow(app.processIdentifier)) {
      fputs("Sonar: second launch did not return to the first window\n", stderr);
      return 5;
    }
    NSRunningApplication *running = [NSRunningApplication runningApplicationWithProcessIdentifier:app.processIdentifier];
    if (![running.bundleIdentifier isEqual:identifier] || !app.running || ![running terminate] ||
        !waitFor(20, ^BOOL{ return !app.running; }) || app.terminationStatus != 0) {
      fputs("Sonar: no clean exit\n", stderr);
      return 6;
    }
    puts("Sonar.app: main window, second launch and clean exit PASS");
  }
  return 0;
}
