import { mount } from 'svelte'
import { player } from '../../src/player/player.svelte'
import FullPlayer from '../../src/player/FullPlayer.svelte'
import { api, type Track } from '../../src/lib/api'
const fixtures = ['sc:42', 'sc:44'].map(ref => ({ref, title:ref, artist:'Fixture', artists:[], duration_ms:80_000, cover_url:null}) as Track)
player.tracks = fixtures; player.order = [0,1]; player.pos = 0
const opened: string[] = []
api.openUrl = async u => { opened.push(u) }
Object.assign(window, {fixture: {player, opened}})
mount(FullPlayer, {target: document.querySelector('#fixture')!})
