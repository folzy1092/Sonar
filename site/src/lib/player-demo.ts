// Illustrative durations. Audio, account and recommendation services are never contacted.
export const tracks = [
  { title: 'thunderbird', artist: 'ONDA ANDAR', art: 4, avatar: '/shots/av-onda.jpg', duration: 126 },
  { title: 'gates', artist: 'cowboyclicker', art: 1, avatar: '/shots/av/cowboyclicker.jpg', duration: 157 },
  { title: 'coinflip', artist: 'cowboyclicker', art: 2, avatar: '/shots/av/cowboyclicker.jpg', duration: 141 },
] as const
export const clock = (s: number) => `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}`
export function createDemo() {
  let index = 0, seconds = 0, playing = false
  const favorites = new Set<number>()
  const select = (i: number) => { index = (i + tracks.length) % tracks.length; seconds = 0 }
  return {
    get index() { return index }, get seconds() { return seconds }, get playing() { return playing },
    get liked() { return favorites.has(index) }, get track() { return tracks[index] },
    get next() { return tracks[(index + 1) % tracks.length] },
    select, step(d: -1 | 1) { select(index + d) }, toggle() { playing = !playing },
    like() { if (favorites.has(index)) favorites.delete(index); else favorites.add(index) },
    pause() { playing = false },
    seek(s: number) { if (Number.isFinite(s)) seconds = Math.max(0, Math.min(tracks[index].duration, Math.floor(s))) },
    tick() {
      if (!playing) return
      if (seconds >= tracks[index].duration - 1) {
        if (index + 1 < tracks.length) select(index + 1)
        else { seconds = tracks[index].duration; playing = false }
      } else seconds++
    },
  }
}
