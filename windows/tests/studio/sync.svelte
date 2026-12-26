<script lang="ts">
  import '../../src/components/settings/settings-row.css'
  import Card from '../../src/components/settings/Card.svelte'
  import SyncRow from '../../src/pages/settings/SyncRow.svelte'
  import Toast from '../../src/app/Toast.svelte'
  import { t } from '../../src/lib/i18n.svelte'
</script>

<Card title={t('Медиатека')}>
  <SyncRow />
</Card>
<Toast />
