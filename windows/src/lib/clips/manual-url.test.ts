import { describe, expect, it } from 'vitest'
import { manualVideoId, watchUrl } from './manual-url'
describe('manual video link', () => {
  it('canonicalizes only one explicit watch URL, never shares tracking fields', () => {
    for (const url of ['https://youtu.be/abcdefghijk?si=private','https://m.youtube.com/watch?v=abcdefghijk&t=4']) {
      expect(watchUrl(manualVideoId(url)!)).toBe('https://www.youtube.com/watch?v=abcdefghijk')
    }
  })
  it.each(['youtube.com/watch?v=sFG_1BkjmTw', 'www.youtube.com/watch?feature=share&v=sFG_1BkjmTw#t=4',
    'youtu.be/sFG_1BkjmTw?si=discard#t=4', 'https://www.youtube.com/shorts/sFG_1BkjmTw?feature=share',
    'YOUTUBE.COM/shorts/sFG_1BkjmTw'])('normalizes %s to the same watch ID', url => {
    expect(manualVideoId(url)).toBe('sFG_1BkjmTw')
    expect(watchUrl(manualVideoId(url)!)).toBe('https://www.youtube.com/watch?v=sFG_1BkjmTw')
  })
  it.each(['youtube.com.evil/watch?v=sFG_1BkjmTw', 'evil.com@youtube.com/watch?v=sFG_1BkjmTw',
    'https://evil.com@www.youtube.com/watch?v=sFG_1BkjmTw', 'https://youtube.com:443/watch?v=sFG_1BkjmTw',
    'https://%79outube.com/watch?v=sFG_1BkjmTw', 'https:youtube.com/watch?v=sFG_1BkjmTw',
    '//youtube.com/watch?v=sFG_1BkjmTw', 'https:///youtube.com/watch?v=sFG_1BkjmTw',
    'youtube.com/results?search_query=sFG_1BkjmTw', 'OBLADAET KENNY', 'sFG_1BkjmTw',
    'https://youtube.com/abc/../watch?v=sFG_1BkjmTw', 'https://youtube.com/shorts/sFG_1BkjmTw/extra',
    'https://youtube.com.evil/watch?v=abcdefghijk','https://youtube.com@evil.com/watch?v=abcdefghijk','file:///abc',
    'https://www.youtube.com:555/watch?v=abcdefghijk','http://youtu.be/abcdefghijk','https://youtu.be/abcdefghijk/more',
    'https://youtube.com/watch?v=abcdefghijk&v=aaaaaaaaaaa','https://youtu.be/wrong'])('rejects %s', url => expect(manualVideoId(url)).toBeUndefined())
})
