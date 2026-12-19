import { describe,expect,it } from 'vitest'
import { parseProfile,encodeProfile,fileProfile,shareURL } from '../../../shared/settings-profile'
describe('v1: a preview, never an action',()=>{
  it('round-trips each platform and refuses another platform',()=>{
    for(const platform of ['ios','android','windows'] as const){
      const raw='v1.'+platform+'.mode=focus~language=en'
      const p=parseProfile(raw,platform)!
      expect(encodeProfile(p)).toBe(raw)
      expect(shareURL(p)).toBe('https://try-sonar.ru/settings-share/#'+raw)
      expect(fileProfile(raw+'\r\n',platform)).toEqual(p)
      expect(parseProfile(raw,platform==='ios'?'windows':'ios')).toBeNull()
    }
  })
  it('rejects unknown, duplicate, malformed and empty profiles in full',()=>{
    for (const raw of ['v2.ios.mode=own','v1.android.lyricsMode=words','v1.ios.','v1.ios.mode=own~mode=sad','v1.windows.mode=own~oauth=x','v1.ios.mode=xxx','v1.ios.mode=own~','v1.ios.mode=own\n','v1.ios.__proto__=x','v1.ios.mode=own%2F','a'.repeat(2049)]) expect(parseProfile(raw)).toBeNull()
    expect(fileProfile('v1.ios.mode=own\n\n','ios')).toBeNull()
  })
})
