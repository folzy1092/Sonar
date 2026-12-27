// SRC-01. Сравниваем только заявленные действия. Настоящие права и ответ
// поставщика для конкретной записи не следуют из наличия адаптера.
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { expect, it } from 'vitest'
import { SERVICES } from './services'

const columns = ['search', 'stream', 'library', 'playlists', 'similar', 'login', 'key'] as const
const clients = [
  ['iOS', 'ios/Sonar/Core/Models/ServiceRegistry.swift'],
  ['Android', 'android/app/src/main/java/com/folzy/sonar/core/model/ServiceRegistry.kt'],
] as const

it.each(clients)('SRC-01 · %s и ПК одинаково объявляют каталог, поток, импорт коллекций и способы входа', (_, path) => {
  const source = readFileSync(resolve('..', path), 'utf8')
  const rows = [...source.matchAll(/\bid\s*[:=]\s*(?:ServiceID)?\.(\w+),\s*key\s*[:=]\s*"(\w+)"[\s\S]*?caps\s*[:=]\s*ServiceCaps\(([^)]*)\),\s*implemented\s*[:=]\s*(true|false)/g)]
  const actual = rows.map(([,id,key,caps,enabled]) => ({
    id:id.toLowerCase(), key, implemented:enabled === 'true',
    caps:Object.fromEntries([...caps.matchAll(/(\w+)\s*[:=]\s*(true|false)/g)].map(([,k,v]) => [k,v === 'true'])),
  }))
  expect(actual).toHaveLength(6)
  expect(SERVICES.find(s => s.id === 'local')?.implemented).toBe(true)
  expect(actual).toEqual(SERVICES.map(({id,key,caps,implemented}) => ({
    // Локальная папка доступна как источник каталога только на ПК.
    // На телефонах хранилище загрузок не включает этот источник.
    id, key, implemented:id === 'local' ? false : implemented, caps:Object.fromEntries(columns.map(k => [k,caps[k]])),
  })))
})
