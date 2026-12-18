<script lang="ts">
  import LocalVideoControls from '../../src/components/LocalVideoControls.svelte'
  import LocalVideoBackdrop from '../../src/components/LocalVideoBackdrop.svelte'
  let trackRef = $state('sc:123'), positionMs = $state(1200), playing = $state(false), rate = $state(1), visible = $state(true)
</script>
<div style="position:relative;width:320px;height:180px;background:#222"><LocalVideoBackdrop {trackRef} {positionMs} {playing} {rate} {visible}/></div>
<LocalVideoControls {trackRef}/>
<button data-control="play" onclick={() => playing = !playing}>Toggle audio</button>
<button data-control="rate" onclick={() => rate = 1.5}>Rate 1.5</button>
<button data-control="end" onclick={() => positionMs = 20_000}>End</button>
<button data-control="repeat" onclick={() => positionMs = 0}>Repeat</button>
<button data-control="hide" onclick={() => visible = !visible}>Toggle surface</button>
<button data-control="track" onclick={() => trackRef = trackRef === 'sc:123' ? 'sc:456' : 'sc:123'}>Next</button>
