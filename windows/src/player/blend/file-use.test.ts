import { expect, it } from 'vitest'
import { readingAudio, withAudioFile } from './file-use.svelte'

it('не отдаёт общий файл на очистку до завершения последнего читателя', async () => {
  let finish!: () => void
  const slow = withAudioFile('sc:1', () => new Promise<void>(resolve => { finish = resolve }))
  await withAudioFile('sc:1', async () => {
    expect(readingAudio()).toEqual(['sc:1'])
    await expect(withAudioFile('ym:2', async () => {
      expect(readingAudio()).toEqual(['sc:1', 'ym:2'])
      throw new Error('отмена')
    })).rejects.toThrow('отмена')
  })
  expect(readingAudio()).toEqual(['sc:1'])
  finish()
  await slow
  expect(readingAudio()).toEqual([])
})
