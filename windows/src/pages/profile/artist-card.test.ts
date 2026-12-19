import { describe, expect, it } from 'vitest'
import { artistWithProfileEvidence, profileArtistRef } from './artist-card'

const missing = { name: ' Artist ', ref: null, avatar_url: null, plays: 2 }
const known = { name: 'ARTIST', ref: 'sca:42', avatar_url: 'https://i1.sndcdn.com/art.jpg', cover_url: 'https://i1.sndcdn.com/cover.jpg' }

describe('карточка артиста в профиле друга', () => {
  it('прямой переход только на страницу поддерживаемого артиста', () => {
    expect(profileArtistRef('sca:42')).toBe('sca:42')
    expect(profileArtistRef('yta:UC_name-01')).toBe('yta:UC_name-01')
    for (const bad of [null, 'sc:42', 'ymal:42', 'vka:42', 'sca:', 'sca:1/2', 'sca:/', 'https://fixture.invalid']) {
      expect(profileArtistRef(bad)).toBeNull()
    }
  })
  it('берет уже видимую карточку с точным именем, не присваивает чужое фото', () => {
    expect(artistWithProfileEvidence(missing, [known])).toMatchObject({ name: missing.name, plays: 2, ref: known.ref, avatar_url: known.avatar_url, cover_url: known.cover_url })
    expect(artistWithProfileEvidence(missing, [{ ...known, name: 'Artist Official' }])).toBe(missing)
    expect(artistWithProfileEvidence(missing, [known, { ...known, ref: 'sca:43' }])).toBe(missing)
    const other = { ...missing, ref: 'sca:43' }
    expect(artistWithProfileEvidence(other, [known])).toBe(other)
  })
})
