// The old fullscreen key remains readable by older settings-profile consumers;
// all new edits use the window scale, including when maximized.
import { settings } from './settings.svelte'
export { SCALE_STEPS } from './window-scale'

export function setWindowScale(percent: number) {
  // Native set_setting applies only after the DB write; a verified imported
  // profile goes through set_profile_v2_preference and its own commit guard.
  settings.set('appearance.scale_window', percent)
}
