#import <AppKit/AppKit.h>
#import <Carbon/Carbon.h>

// Имена KeyboardEvent.code описывают физические клавиши, независимо от языка ввода.
static NSNumber *virtualKey(NSString *code) {
  static NSDictionary<NSString *, NSNumber *> *keys;
  static dispatch_once_t once;
  dispatch_once(&once, ^{
#define LETTER(c) @"Key" @#c: @(kVK_ANSI_##c)
#define DIGIT(n) @"Digit" @#n: @(kVK_ANSI_##n), @"Numpad" @#n: @(kVK_ANSI_Keypad##n)
#define SAME(c) @#c: @(kVK_##c)
#define ANSI(c) @#c: @(kVK_ANSI_##c)
    keys = @{
      LETTER(A), LETTER(B), LETTER(C), LETTER(D), LETTER(E), LETTER(F), LETTER(G),
      LETTER(H), LETTER(I), LETTER(J), LETTER(K), LETTER(L), LETTER(M), LETTER(N),
      LETTER(O), LETTER(P), LETTER(Q), LETTER(R), LETTER(S), LETTER(T), LETTER(U),
      LETTER(V), LETTER(W), LETTER(X), LETTER(Y), LETTER(Z),
      DIGIT(0), DIGIT(1), DIGIT(2), DIGIT(3), DIGIT(4), DIGIT(5), DIGIT(6), DIGIT(7), DIGIT(8), DIGIT(9),
      SAME(F1), SAME(F2), SAME(F3), SAME(F4), SAME(F5), SAME(F6), SAME(F7), SAME(F8), SAME(F9), SAME(F10),
      SAME(F11), SAME(F12), SAME(F13), SAME(F14), SAME(F15), SAME(F16), SAME(F17), SAME(F18), SAME(F19), SAME(F20),
      SAME(Space), SAME(Tab), SAME(Escape), SAME(Home), SAME(End), SAME(PageUp), SAME(PageDown), SAME(CapsLock),
      ANSI(Equal), ANSI(Minus), ANSI(Semicolon), ANSI(Quote), ANSI(Comma), ANSI(Period), ANSI(Slash), ANSI(Backslash),
      @"BracketLeft":@(kVK_ANSI_LeftBracket), @"BracketRight":@(kVK_ANSI_RightBracket), @"Backquote":@(kVK_ANSI_Grave),
      @"Enter":@(kVK_Return), @"Backspace":@(kVK_Delete), @"Delete":@(kVK_ForwardDelete), @"Insert":@(kVK_Help),
      @"ArrowLeft":@(kVK_LeftArrow), @"ArrowRight":@(kVK_RightArrow),
      @"ArrowUp":@(kVK_UpArrow), @"ArrowDown":@(kVK_DownArrow),
      @"NumLock":@(kVK_ANSI_KeypadClear), @"NumpadEqual":@(kVK_ANSI_KeypadEquals),
      @"NumpadEnter":@(kVK_ANSI_KeypadEnter), @"NumpadDecimal":@(kVK_ANSI_KeypadDecimal),
      @"NumpadMultiply":@(kVK_ANSI_KeypadMultiply), @"NumpadDivide":@(kVK_ANSI_KeypadDivide),
      @"NumpadAdd":@(kVK_ANSI_KeypadPlus), @"NumpadSubtract":@(kVK_ANSI_KeypadMinus),
      @"AudioVolumeUp":@(kVK_VolumeUp), @"AudioVolumeDown":@(kVK_VolumeDown), @"AudioVolumeMute":@(kVK_Mute)
    };
#undef LETTER
#undef DIGIT
#undef SAME
#undef ANSI
  });
  return keys[code];
}

// При обычной регистрации Carbon отвечает успехом даже на занятое эксклюзивное
// сочетание, но события не доставляет. Проверяем его и сразу освобождаем.
// Само сочетание по-прежнему регистрирует общий плагин без захвата чужих клавиш.
bool sonar_shortcut_available(const char *code, bool command, bool control, bool option, bool shift) {
  @autoreleasepool {
    NSNumber *key = virtualKey([NSString stringWithUTF8String:code]);
    if (!key) return true; // Особые клавиши обрабатывает сам плагин.
    UInt32 mods = (command ? cmdKey : 0) | (control ? controlKey : 0) |
                  (option ? optionKey : 0) | (shift ? shiftKey : 0);
    __block bool available = false;
    void (^check)(void) = ^{
      EventHotKeyRef ref = NULL;
      EventHotKeyID id = { 'SnHK', 1 };
      if (RegisterEventHotKey(key.unsignedIntValue, mods, id, GetApplicationEventTarget(),
                              kEventHotKeyExclusive, &ref) == noErr) {
        available = UnregisterEventHotKey(ref) == noErr;
      }
    };
    if (NSThread.isMainThread) check();
    else dispatch_sync(dispatch_get_main_queue(), check);
    return available;
  }
}
