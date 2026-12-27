<script lang="ts">
  // Интерфейс → Плеер (SETTINGS_NEXT «Плеер»): одна страница вместо «Вид» + «Очередь». Карточки: стиль с
  // живым примером и заголовок · визуализатор · ползунок · обложка · очередь. Канвас — не делаем.
  import Card from '../../components/settings/Card.svelte'
  import Choice from '../../components/settings/Choice.svelte'
  import Switch from '../../components/settings/Switch.svelte'
  import Slider from '../../components/settings/Slider.svelte'
  import { surfaceMaterial, surfaceOpacity } from '../../theme/player-material'
  import PlayerStyle from './PlayerStyle.svelte'
  import PlayerViz from './PlayerViz.svelte'
  import Queue from './Queue.svelte'
  import { settings } from '../../lib/settings.svelte'
  import { t } from '../../lib/i18n.svelte'
</script>

<Card>
  <PlayerStyle />
  <Choice
    title={t('Материал плеера')}
    hint={t('Фон панелей управления и очереди')}
    value={surfaceMaterial(settings.get('player.surface_material'))}
    options={[
      { id: 'matte' as const, label: t('Матовый') },
      { id: 'glass' as const, label: t('Стеклянный') },
    ]}
    onchange={(v) => settings.set('player.surface_material', v)}
  />
  {#if surfaceMaterial(settings.get('player.surface_material')) === 'glass'}
    <Slider
      title={t('Непрозрачность фона плеера')}
      hint={t('Только цвет фона: текст и кнопки не меняются')}
      value={surfaceOpacity(settings.get('player.surface_opacity'))}
      min={5} max={100} step={5} unit="%"
      onchange={(v) => settings.set('player.surface_opacity', surfaceOpacity(v))}
    />
  {/if}
  <Choice
    title={t('Выравнивание заголовка')}
    hint={t('Выберите выравнивание названия трека')}
    icons
    value={settings.get('player.title_align')}
    options={[
      { id: 'left', label: t('Слева'), icon: 'alignLeft' },
      { id: 'center', label: t('По центру'), icon: 'alignCenter' },
      { id: 'right', label: t('Справа'), icon: 'alignRight' },
    ]}
    onchange={(v) => settings.set('player.title_align', v)}
  />
  <Switch
    title={t('Аватарки артистов')}
    hint={t('Отображать аватарки исполнителей перед их именами в плеере и мини плеере')}
    on={settings.get('player.artist_avatars')}
    onchange={(v) => settings.set('player.artist_avatars', v)}
  />
  <Switch
    title={t('Настоящий артист у перезаливов')}
    hint={t('Трек залил не автор. В плеере настоящий артист, а залившего мелко')}
    on={settings.get('lyrics.reupload_display')}
    onchange={(v) => settings.set('lyrics.reupload_display', v)}
  />
  <Switch
    title={t('Почему этот трек')}
    hint={t('Под артистом у треков Sonar Mix видно, откуда трек: похож на твой лайк, разведка, забытый любимый')}
    on={settings.get('player.wave_why')}
    onchange={(v) => settings.set('player.wave_why', v)}
  />
  <Switch
    title={t('Таймер сна в плеере')}
    hint={t('Кнопка с луной рядом со скоростью: выключить музыку через время или в конце трека')}
    on={settings.get('player.sleep_button')}
    onchange={(v) => settings.set('player.sleep_button', v)}
  />
</Card>

<Card title={t('Визуализатор')}>
  <PlayerViz part="viz" />
  <Switch
    title={t('Спектр в полноэкранном плеере')}
    hint={t('Тихая волна звука на дне экрана, за текстом. С «Меньше движения» не рисуется')}
    on={settings.get('player.visualizer_full')}
    onchange={(v) => settings.set('player.visualizer_full', v)}
  />
</Card>

<Card title={t('Ползунок')}>
  <Switch
    title={t('Волна на полосе перемотки')}
    hint={t('Показывать пики звука для локальных файлов. Без анализа останется обычная полоса.')}
    on={settings.get('player.waveform')}
    onchange={(v) => settings.set('player.waveform', v)}
  />
  {#if !settings.get('player.waveform')}
    <PlayerViz part="slider" />
  {/if}
</Card>

<Card title={t('Обложка')}>
  <Choice
    title={t('Позиция обложки')}
    hint={t('Выберите где отображается обложка')}
    icons
    value={settings.get('player.cover_position')}
    options={[
      { id: 'left', label: t('Слева'), icon: 'layoutLeft' },
      { id: 'right', label: t('Справа'), icon: 'layoutRight' },
    ]}
    onchange={(v) => settings.set('player.cover_position', v)}
  />

</Card>

<Card title={t('Очередь')}>
  <Queue />
</Card>
