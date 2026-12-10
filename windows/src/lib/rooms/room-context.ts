// Контекст плеера в комнате: `room:<id>`. По нему автоплей не дописывает «похожие» к очереди из одного трека,
// а слушатель понимает, что играет под комнату (`room-playback.svelte.ts`).
export const ROOM_CONTEXT_PREFIX = 'room:'

export const roomContext = (roomId: string) => ROOM_CONTEXT_PREFIX + roomId

export const isRoomContext = (context: string | null | undefined): boolean => !!context && context.startsWith(ROOM_CONTEXT_PREFIX)

/** Повтор в комнате не работает: очередь общая и её ведёт сервер, трек из одного элемента не должен зацикливаться. */
export const repeatIn = <R extends string>(context: string | null | undefined, repeat: R): R | 'off' => (isRoomContext(context) ? 'off' : repeat)
