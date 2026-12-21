<script lang="ts">
  import EqButton from '../../src/player/EqButton.svelte'
  import SettingsPanel from '../../src/pages/SettingsPanel.svelte'
  import { settingsPanel } from '../../src/pages/settings-section.svelte'
</script>
<svelte:window onkeydown={(e) => { if (e.key === 'Escape' && settingsPanel.open) settingsPanel.close() }} />
<SettingsPanel />
<main inert={settingsPanel.open}><EqButton /></main>
<style>
  main { position: fixed; bottom: 30px; right: 72px; }
</style>
