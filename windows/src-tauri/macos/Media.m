#import <AppKit/AppKit.h>
#import <MediaPlayer/MediaPlayer.h>
#import <ImageIO/ImageIO.h>

// Метаданные целиком заменяются одной операцией. Отдельный номер защищает от запоздалой обложки.
static uint64_t generation;
static NSArray<MPRemoteCommand *> *commands;
static MPMediaItemArtwork *artwork;
static BOOL active;

void sonar_media_attach(void (*callback)(int, uint64_t)) {
  MPRemoteCommandCenter *center = MPRemoteCommandCenter.sharedCommandCenter;
  commands = @[center.togglePlayPauseCommand, center.playCommand, center.pauseCommand,
     center.previousTrackCommand, center.nextTrackCommand, center.stopCommand, center.changePlaybackPositionCommand];
  for (NSInteger i = 0; i < (NSInteger)commands.count; i++) {
    MPRemoteCommand *command = commands[i];
    command.enabled = NO;
    [command addTargetWithHandler:^MPRemoteCommandHandlerStatus(MPRemoteCommandEvent *event) {
      uint64_t ms = 0;
      if (i == 6) {
        if (![event isKindOfClass:MPChangePlaybackPositionCommandEvent.class]) return MPRemoteCommandHandlerStatusCommandFailed;
        double seconds = ((MPChangePlaybackPositionCommandEvent *)event).positionTime;
        if (!isfinite(seconds) || seconds < 0 || seconds > 1.0e12) return MPRemoteCommandHandlerStatusCommandFailed;
        ms = (uint64_t)llround(seconds * 1000);
      }
      callback((int)i, ms);
      return MPRemoteCommandHandlerStatusSuccess;
    }];
  }
}

static void publish(NSDictionary *info, uint64_t version) {
  BOOL playing = [info[@"playing"] boolValue];
  BOOL enabled = [info[@"active"] boolValue];
  if (version != generation || !enabled) artwork = nil;
  generation = version;
  if (!enabled && !active) return;
  MPNowPlayingInfoCenter *center = MPNowPlayingInfoCenter.defaultCenter;
  if (active != enabled) for (MPRemoteCommand *c in commands) c.enabled = enabled;
  active = enabled;
  if (!enabled) {
    center.playbackState = MPNowPlayingPlaybackStateStopped;
    center.nowPlayingInfo = nil;
    return;
  }
  NSMutableDictionary *card = [@{
    MPMediaItemPropertyTitle:info[@"title"], MPMediaItemPropertyArtist:info[@"artist"],
    MPMediaItemPropertyAlbumTitle:info[@"album"], MPNowPlayingInfoPropertyElapsedPlaybackTime:info[@"position"],
    MPNowPlayingInfoPropertyPlaybackRate:playing ? info[@"rate"] : @0,
    MPNowPlayingInfoPropertyDefaultPlaybackRate:info[@"rate"]
  } mutableCopy];
  BOOL seekable = [info[@"duration"] doubleValue] > 0;
  if (seekable) card[MPMediaItemPropertyPlaybackDuration] = info[@"duration"];
  commands.lastObject.enabled = seekable;
  if (artwork) card[MPMediaItemPropertyArtwork] = artwork;
  center.nowPlayingInfo = card;
  center.playbackState = playing ? MPNowPlayingPlaybackStatePlaying : MPNowPlayingPlaybackStatePaused;
}

void sonar_media_update(const uint8_t *data, size_t size, uint64_t version) {
  @autoreleasepool {
    NSData *json = [NSData dataWithBytes:data length:size];
    NSDictionary *info = [NSJSONSerialization JSONObjectWithData:json options:0 error:nil];
    if (info) dispatch_async(dispatch_get_main_queue(), ^{ publish(info, version); });
  }
}

void sonar_media_artwork(const uint8_t *data, size_t size, uint64_t version) {
  @autoreleasepool {
    // Декодируем только уменьшенную копию вне главного потока.
    NSData *bytes = [NSData dataWithBytesNoCopy:(void *)data length:size freeWhenDone:NO];
    CGImageSourceRef source = CGImageSourceCreateWithData((__bridge CFDataRef)bytes, NULL);
    if (!source) return;
    NSDictionary *options = @{
      (__bridge NSString *)kCGImageSourceCreateThumbnailFromImageAlways:@YES,
      (__bridge NSString *)kCGImageSourceCreateThumbnailWithTransform:@YES,
      (__bridge NSString *)kCGImageSourceShouldCacheImmediately:@YES,
      (__bridge NSString *)kCGImageSourceThumbnailMaxPixelSize:@512
    };
    CGImageRef thumbnail = CGImageSourceCreateThumbnailAtIndex(source, 0, (__bridge CFDictionaryRef)options);
    CFRelease(source);
    if (!thumbnail) return;
    NSImage *image = [[NSImage alloc] initWithCGImage:thumbnail size:NSZeroSize];
    CGImageRelease(thumbnail);
    dispatch_async(dispatch_get_main_queue(), ^{
      if (!active || generation != version) return;
      MPNowPlayingInfoCenter *center = MPNowPlayingInfoCenter.defaultCenter;
      NSMutableDictionary *card = [center.nowPlayingInfo mutableCopy];
      if (!card) return;
      artwork = [[MPMediaItemArtwork alloc] initWithBoundsSize:image.size requestHandler:^NSImage *(__unused CGSize size) { return image; }];
      card[MPMediaItemPropertyArtwork] = artwork;
      center.nowPlayingInfo = card;
    });
  }
}
