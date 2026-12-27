import { describe, expect, it } from 'vitest'
import { artistWithProfileEvidence, matchingPortrait, profileArtistRef, profileArtistTarget, portraitUrl } from './artist-card'

const missing = { name: ' Artist ', ref: null, avatar_url: null, plays: 2 }
const known = { name: 'ARTIST', ref: 'sca:42', ref_verified: true, avatar_url: 'https://i1.sndcdn.com/art.jpg', cover_url: 'https://i1.sndcdn.com/cover.jpg' }
const common = { ...missing, ref: 'sca:42', ref_verified: true }

describe('карточка артиста в профиле друга', () => {
  it('прямой переход только на страницу поддерживаемого и подтверждённого артиста', () => {
    expect(profileArtistRef('sca:42')).toBe('sca:42')
    expect(profileArtistRef('yta:UC_name-01')).toBe('yta:UC_name-01')
    expect(profileArtistRef('spa:7dGJo4pcD2V6oG8kP0tJRR')).toBe('spa:7dGJo4pcD2V6oG8kP0tJRR')
    for (const bad of [null, 'sc:42', 'ymal:42', 'vka:42', 'sca:', 'sca:1/2', 'sca:/', 'sca:0', 'sca:01', 'sca:42\n', 'sca:name', 'spa:42', 'https://fixture.invalid']) {
      expect(profileArtistRef(bad)).toBeNull()
    }
    expect(profileArtistTarget(common, true)).toEqual({ page: 'artist', ref: known.ref })
    expect(profileArtistTarget({ ...common, ref_verified: false }, false)).toEqual({ page: 'search', name: 'Artist' })
  })
  it('берет уже видимую карточку с подтверждённым id и точным именем, не присваивает чужое фото', () => {
    expect(artistWithProfileEvidence(missing, [known])).toBe(missing)
    expect(artistWithProfileEvidence(common, [known])).toMatchObject({ name: missing.name, plays: 2, ref: known.ref, avatar_url: known.avatar_url, cover_url: known.cover_url })
    expect(artistWithProfileEvidence(common, [{ ...known, name: 'Artist Official' }])).toBe(common)
    expect(artistWithProfileEvidence(common, [{ ...known, ref: 'sca:43' }])).toBe(common)
    expect(artistWithProfileEvidence(common, [{ ...known, ref_verified: false }])).toBe(common)
    expect(artistWithProfileEvidence(common, [known, { ...known, avatar_url: 'https://wrong.invalid/photo' }])).toBe(common)
  })
  it('проверяет ответ шапки и никогда не использует обложку в качестве фото', () => {
    expect(matchingPortrait(common, known)).toBe(known.avatar_url)
    expect(matchingPortrait(missing, known)).toBeNull()
    expect(matchingPortrait(common, { ...known, ref: 'sca:43' })).toBeNull()
    expect(matchingPortrait(common, { ...known, name: 'Someone else' })).toBeNull()
    expect(matchingPortrait(common, { ...known, avatar_url: null })).toBeNull()
    for (const bad of ['http://fixture.invalid/photo','https://user:pass@fixture.invalid/photo','file:///photo','broken'])
      expect(portraitUrl(bad)).toBeNull()
  })
})
