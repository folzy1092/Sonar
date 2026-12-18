import { describe, expect, it } from 'vitest'
import { manualVideoId, watchUrl } from './manual-url'
describe('manual video link', () => {
  it('canonicalizes only one explicit watch URL, never shares tracking fields', () => {
    for (const url of ['https://youtu.be/abcdefghijk?si=private','https://m.youtube.com/watch?v=abcdefghijk&t=4']) {
      expect(watchUrl(manualVideoId(url)!)).toBe('https://www.youtube.com/watch?v=abcdefghijk')
    }
  })
  it.each(['https://youtube.com.evil/watch?v=abcdefghijk','https://youtube.com@evil.com/watch?v=abcdefghijk','file:///abc',
    'https://www.youtube.com:555/watch?v=abcdefghijk','http://youtu.be/abcdefghijk','https://youtu.be/abcdefghijk/more',
    'https://youtube.com/watch?v=abcdefghijk&v=aaaaaaaaaaa','https://youtu.be/wrong'])('rejects %s', url => expect(manualVideoId(url)).toBeUndefined())
})
