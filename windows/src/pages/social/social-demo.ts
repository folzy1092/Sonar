// Форма данных чата для `ChatView` (треды и сообщения). Демо комнаты и чата убраны: комнаты — живые
// (`lib/rooms/room-live.svelte.ts`), сообщения — `dm-live` и `groups-live`.
import type { DMMessage, DMThread } from '../../lib/dm/dm-core'

export interface DemoChat {
  threads: DMThread[]
  messages: DMMessage[]
}
