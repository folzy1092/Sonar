// Выход только для Sonar. Системный маршрут не меняем и аудиовход не открываем.
#import <AppKit/AppKit.h>
#import <AudioToolbox/AudioToolbox.h>
#import <CoreAudio/CoreAudio.h>
#import <CommonCrypto/CommonDigest.h>
#include <stdatomic.h>

static AudioObjectPropertyAddress address(AudioObjectPropertySelector key) {
  return (AudioObjectPropertyAddress){key, kAudioObjectPropertyScopeGlobal, kAudioObjectPropertyElementMain};
}

static UInt32 number(AudioObjectID object, AudioObjectPropertySelector key) {
  AudioObjectPropertyAddress a = address(key);
  UInt32 value = 0, bytes = sizeof(value);
  return !AudioObjectGetPropertyData(object, &a, 0, NULL, &bytes, &value) ? value : 0;
}

static NSString *stringProperty(AudioObjectID object, AudioObjectPropertySelector key) {
  AudioObjectPropertyAddress a = address(key);
  CFStringRef value = NULL;
  UInt32 bytes = sizeof(value);
  if (AudioObjectGetPropertyData(object, &a, 0, NULL, &bytes, &value)) return nil;
  return CFBridgingRelease(value);
}

static NSData *objects(AudioObjectPropertySelector key) {
  AudioObjectPropertyAddress a = address(key);
  UInt32 size = 0;
  if (AudioObjectGetPropertyDataSize(kAudioObjectSystemObject, &a, 0, NULL, &size) || !size) return nil;
  NSMutableData *data = [NSMutableData dataWithLength:size];
  if (AudioObjectGetPropertyData(kAudioObjectSystemObject, &a, 0, NULL, &size, data.mutableBytes)) return nil;
  data.length = size;
  return data;
}

static BOOL isOutput(AudioDeviceID device) {
  AudioObjectPropertyAddress a = address(kAudioDevicePropertyStreams);
  a.mScope = kAudioObjectPropertyScopeOutput;
  UInt32 bytes = 0;
  return number(device, kAudioDevicePropertyDeviceIsAlive) &&
    !AudioObjectGetPropertyDataSize(device, &a, 0, NULL, &bytes) && bytes >= sizeof(AudioStreamID);
}

// UID может содержать адрес беспроводного устройства. В настройках остаётся только локальный ключ.
static NSString *routeKey(NSString *uid) {
  NSData *data = [uid dataUsingEncoding:NSUTF8StringEncoding];
  unsigned char digest[CC_SHA256_DIGEST_LENGTH];
  CC_SHA256(data.bytes, (CC_LONG)data.length, digest);
  NSMutableString *result = [NSMutableString stringWithString:@"mac:"];
  for (size_t i = 0; i < sizeof(digest); i++) [result appendFormat:@"%02x", digest[i]];
  return result;
}

static NSString *outputs(NSString *wanted, NSMutableArray *rows) {
  AudioDeviceID main = number(kAudioObjectSystemObject, kAudioHardwarePropertyDefaultOutputDevice);
  NSData *data = objects(kAudioHardwarePropertyDevices);
  const AudioDeviceID *devices = data.bytes;
  for (NSUInteger i = 0; i < data.length / sizeof(*devices); i++) {
    AudioDeviceID device = devices[i];
    if (!isOutput(device)) continue;
    NSString *uid = stringProperty(device, kAudioDevicePropertyDeviceUID);
    if (!uid.length) continue;
    NSString *key = routeKey(uid);
    if ([wanted isEqualToString:key]) return uid;
    if (rows) [rows addObject:@{@"id":key, @"label":stringProperty(device, kAudioObjectPropertyName) ?: @"", @"primary":@((BOOL)(device == main))}];
  }
  return nil;
}

char *sonar_outputs(void) {
  @autoreleasepool {
    NSMutableArray *rows = [NSMutableArray array];
    outputs(nil, rows);
    NSData *data = [NSJSONSerialization dataWithJSONObject:rows options:0 error:nil];
    return data ? strndup(data.bytes, data.length) : NULL;
  }
}

// На 14.2+ отличаем активную запись от воспроизведения на гарнитуре с общим входом и выходом.
bool sonar_input_busy(void) {
  @autoreleasepool {
    AudioObjectPropertyAddress list = address(kAudioHardwarePropertyProcessObjectList);
    if (AudioObjectHasProperty(kAudioObjectSystemObject, &list)) {
      NSData *data = objects(kAudioHardwarePropertyProcessObjectList);
      const AudioObjectID *all = data.bytes;
      for (NSUInteger i = 0; i < data.length / sizeof(*all); i++) {
        if (!number(all[i], kAudioProcessPropertyIsRunningInput)) continue;
        pid_t pid = (pid_t)number(all[i], kAudioProcessPropertyPID);
        if (pid > 0 && pid != getpid()) return true;
      }
      return false;
    }
    AudioDeviceID input = number(kAudioObjectSystemObject, kAudioHardwarePropertyDefaultInputDevice);
    return input && !isOutput(input) && number(input, kAudioDevicePropertyDeviceIsRunningSomewhere);
  }
}

// Уведомления HAL приходят в главную очередь, не в callback отрисовки звука.
void sonar_watch_audio(void (*event)(int)) {
  for (NSNumber *key in @[@(kAudioHardwarePropertyDevices), @(kAudioHardwarePropertyDefaultOutputDevice)]) {
    AudioObjectPropertyAddress a = address(key.unsignedIntValue);
    AudioObjectAddPropertyListenerBlock(kAudioObjectSystemObject, &a, dispatch_get_main_queue(),
      ^(__unused UInt32 n, __unused const AudioObjectPropertyAddress *changes) { event(0); });
  }
  NSNotificationCenter *center = NSWorkspace.sharedWorkspace.notificationCenter;
  [center addObserverForName:NSWorkspaceWillSleepNotification object:nil queue:NSOperationQueue.mainQueue
                 usingBlock:^(__unused NSNotification *note) { event(1); }];
  [center addObserverForName:NSWorkspaceDidWakeNotification object:nil queue:NSOperationQueue.mainQueue
                 usingBlock:^(__unused NSNotification *note) { event(2); }];
}

// После обработки Web Audio передаёт ровно 1024 стереокадра Float32 за раз.
// Пул ограничен. Callback только возвращает буфер, не вызывает WebKit и не ждёт блокировок.
enum { BufferCount = 8, PacketBytes = 1024 * 2 * sizeof(float) };
typedef struct {
  AudioQueueRef queue;
  AudioQueueBufferRef buffers[BufferCount];
  atomic_bool busy[BufferCount];
  unsigned int primed;
} SonarOutput;

static void returned(__unused void *data, __unused AudioQueueRef queue, AudioQueueBufferRef buffer) {
  atomic_store_explicit((atomic_bool *)buffer->mUserData, false, memory_order_release);
}

void sonar_close_output(SonarOutput *out) {
  if (!out) return;
  if (out->queue) AudioQueueDispose(out->queue, true);
  free(out);
}

SonarOutput *sonar_open_output(const char *key, double rate) {
  @autoreleasepool {
    NSString *uid = outputs([NSString stringWithUTF8String:key], nil);
    if (!uid) return NULL;
    SonarOutput *out = calloc(1, sizeof(SonarOutput));
    if (!out) return NULL;
    AudioStreamBasicDescription format = {
      .mSampleRate=rate, .mFormatID=kAudioFormatLinearPCM, .mFormatFlags=kAudioFormatFlagsNativeFloatPacked,
      .mBytesPerPacket=8, .mFramesPerPacket=1, .mBytesPerFrame=8, .mChannelsPerFrame=2, .mBitsPerChannel=32
    };
    CFStringRef device = (__bridge CFStringRef)uid;
    if (AudioQueueNewOutput(&format, returned, out, NULL, NULL, 0, &out->queue) ||
        AudioQueueSetProperty(out->queue, kAudioQueueProperty_CurrentDevice, &device, sizeof(device))) goto fail;
    CFStringRef actual = NULL;
    UInt32 size = sizeof(actual);
    if (AudioQueueGetProperty(out->queue, kAudioQueueProperty_CurrentDevice, &actual, &size)) goto fail;
    BOOL matches = actual && CFEqual(actual, device);
    if (actual) CFRelease(actual);
    if (!matches) goto fail;
    for (size_t i = 0; i < BufferCount; i++) {
      if (AudioQueueAllocateBuffer(out->queue, PacketBytes, &out->buffers[i])) goto fail;
      atomic_init(&out->busy[i], false);
      out->buffers[i]->mUserData = &out->busy[i];
    }
    return out;
  fail:
    sonar_close_output(out);
    return NULL;
  }
}

bool sonar_output_write(SonarOutput *out, const void *samples, size_t size) {
  if (size != PacketBytes) return false;
  for (size_t i = 0; i < BufferCount; i++) {
    if (atomic_exchange_explicit(&out->busy[i], true, memory_order_acquire)) continue;
    AudioQueueBufferRef buffer = out->buffers[i];
    memcpy(buffer->mAudioData, samples, size);
    buffer->mAudioDataByteSize = (UInt32)size;
    if (AudioQueueEnqueueBuffer(out->queue, buffer, 0, NULL)) return false;
    if (out->primed < 2 && ++out->primed == 2 && AudioQueueStart(out->queue, NULL)) return false;
    return true;
  }
  // Накопившаяся при задержке системы очередь не должна расти без ограничения.
  return true;
}

void sonar_output_idle(SonarOutput *out) {
  AudioQueueStop(out->queue, true);
  out->primed = 0;
}
