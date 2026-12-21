import { describe, expect, it } from 'vitest'
import {
  communityEqItemPath, communityEqName, communityEqPath, communityEqStorageKey, mergeCommunityEq,
  parseCommunityEqCopy, parseCommunityEqPage, parseCommunityEqPreset, parseCommunityEqSaved, validCommunityEqGains,
} from './community-eq'

const row = { version: 1 as const, id: 'a', name: 'Басы', author_display_name: 'Аня', gains: Array(12).fill(0), is_mine: false, created_at: 1700000000000 }

describe('Community EQ wire and private snapshot', () => {
  it('uses 24 Unicode codepoints, NFC, and disallows controls after trimming', () => {
    expect(communityEqName('\u0085 e\u0301 \u001c')).toBe('é')
    expect(communityEqName('\ufeffa')).toBe('\ufeffa')
    expect(communityEqName('🔥'.repeat(24))).toBe('🔥'.repeat(24))
    for (const name of ['', ' ', '\u202Ehide', '\u061Crtl', '\uD800', 'A\u0000B', 'a\nb', 'a\u2028b', '🔥'.repeat(25)]) {
      expect(communityEqName(name)).toBeNull()
    }
  })
  it('accepts 12 finite values within the inclusive v1 range', () => {
    expect(validCommunityEqGains([-12, 12, 1.234, ...Array(9).fill(0)])).toBe(true)
    for (const bad of [12.01, -12.0001, NaN, Infinity, '-2', true, null]) {
      expect(validCommunityEqGains([bad, ...Array(11).fill(0)])).toBe(false)
    }
    expect(validCommunityEqGains(Array(12))).toBe(false)
    expect(validCommunityEqGains(Array(11).fill(0))).toBe(false)
  })
  it('does not silently treat an incompatible response as an empty catalog', () => {
    expect(parseCommunityEqPage({ items: [], next_before: null })).toEqual({ items: [], next_before: null })
    expect(parseCommunityEqPage({ items: [row], next_before: '123.a' })).toEqual({ items: [row], next_before: '123.a' })
    expect(parseCommunityEqPage({ items: [null], next_before: null })).toBeNull()
    expect(parseCommunityEqPage({ items: [row], next_before: '' })).toBeNull()
    expect(parseCommunityEqPage({ items: Array(25).fill(row), next_before: null })).toBeNull()
    expect(parseCommunityEqPreset({ ...row, version: 2 })).toBeNull()
    expect(parseCommunityEqPreset({ ...row, is_mine: 'true' })).toBeNull()
    expect(parseCommunityEqPreset({ ...row, created_at: Infinity })).toBeNull()
    expect(parseCommunityEqPreset({ ...row, id: '../friends' })).toBeNull()
  })
  it('deduplicates ID but preserves two identically named entries; saves only the required fields', () => {
    const second = { ...row, id: 'b' }
    expect(mergeCommunityEq([row], [row, second]).map(p => p.id)).toEqual(['a', 'b'])
    const copy = parseCommunityEqCopy(row)!
    expect(copy).toEqual({ id: row.id, name: row.name, author_display_name: row.author_display_name, gains: row.gains, version: 1 })
    expect(copy.gains).not.toBe(row.gains)
    expect(parseCommunityEqSaved(JSON.stringify([row, { id: 'broken' }, row, second])).map(p => p.id)).toEqual(['a', 'b'])
    expect(parseCommunityEqSaved('not JSON')).toEqual([])
  })
  it('scopes saved copies by account and server without requiring connectivity', () => {
    const a = communityEqStorageKey('https://one.example/api/', 'A')
    expect(communityEqStorageKey('https://one.example', 'A')).toBe(a)
    expect(communityEqStorageKey('https://one.example', 'B')).not.toBe(a)
    expect(communityEqStorageKey('https://two.example', 'A')).not.toBe(a)
    expect(communityEqStorageKey('https://one.example', '')).toBeNull()
    expect(communityEqStorageKey('file:///tmp', 'A')).toBeNull()
  })
  it('encodes an opaque cursor and rejects unsafe preset paths', () => {
    expect(communityEqPath('1/a?limit=999')).toBe('community/eq-presets?limit=24&before=1%2Fa%3Flimit%3D999')
    expect(communityEqItemPath('my-id_9')).toBe('community/eq-presets/my-id_9')
    expect(() => communityEqItemPath('..')).toThrow()
    expect(() => communityEqItemPath('a/b')).toThrow()
  })
})
