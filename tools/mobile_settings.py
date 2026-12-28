"""Реестр мобильных ключей. --check сверяет с кодом, --strict требует закрытия всех пробелов."""
from pathlib import Path
import argparse
import json
import re
import sys

ROOT = Path(__file__).resolve().parents[1]
IOS = ROOT / 'ios/Sonar'
CORE = IOS / 'Core/Settings'
APK = ROOT / 'android/app/src/main'
ANDROID = APK / 'java/com/folzy/sonar'
REPORT = ROOT / 'docs/SONAR_MOBILE_SETTINGS_PARITY_PROGRESS.md'
GROUP = {
 'appearance':'Вид', 'tabs':'Вкладки', 'player':'Вид плеера', 'profile':'Профиль', 'audio':'Аудио',
 'notify':'Общее', 'storage':'Хранилище', 'general':'Общее', 'wave':'Вкус', 'queue':'Очередь',
 'lyrics':'Текст', 'privacy':'Приватность', 'update':'Обновления', 'stats':'Статистика',
 'widget':'Виджет', 'server':'Сервер', 'gestures':'Жесты',
}
TITLES = {
 'appearance': 'mode=Тема|cover_theme=Цвет под обложку|cover_strength=Сила темы под обложку|tint=Подкраска|preset=Цвет|style=Стиль|surface=Поверхность|background=Фон|bg_dim=Затемнение|bg_blur=Размытие|glass=Прозрачность|glass_type=Тип стекла|opacity=Непрозрачность|tab_style=Стиль вкладок|animations=Анимации|mini_background=Фон мини-плеера|cover_shape=Форма обложки|corner_radius=Скругление границ|progress_indicator=Индикаторы прогресса',
 'tabs':'adapt=Подстраивать вкладки|collapse=Сворачивать при прокрутке',
 'player':'style=Стиль плеера|background=Фон плеера|title_align=Выравнивание названия|slider=Ползунок|waveform=Волна на полосе перемотки|play_button=Кнопка «играть»|artist_avatars=Аватарки артистов|wave_why=Почему этот трек|sleep_button=Таймер сна в плеере|pitch=Высота тона|pitch_linked=Связь тона со скоростью|reverb=Реверберация',
 'audio':'quality=Качество звука|sc_via_yandex=SoundCloud в качестве Яндекса|fallback=Резервный сервис|fallback_order=Порядок резервных сервисов|gapless=Бесшовное воспроизведение|normalize=Нормализация громкости|crossfade=Кроссфейд|blend=Сведение|blend_type=Тип сведения|blend_length=Длина сведения|blend_cut=Обрезка|blend_timing=Момент начала|blend_start_before=До конца трека|blend_tempo=Темп|blend_key=Тональность|blend_debug=Диагностика|on_interruption=После звонка и Siri|eq=Эквалайзер|eq_enabled=Включить эквалайзер|eq_headroom=Запас громкости|yt_quality=Качество YouTube Music|space=Пространство',
 'profile':'name=Отображаемое имя|username=Имя пользователя|avatar=Аватар|background=Фон профиля|color=Цвет профиля',
 'queue':'view=Вид очереди|preview=Предпросмотр следующего|add_following=Добавлять следующие',
 'general':'add_position=Добавление|haptics=Тактильный отклик|offline=Офлайн-режим|offline_suggest=Предлагать офлайн-режим|platform=Платформа|restore=При запуске|similar_autoplay=Авто похожие',
 'notify':'releases=Новинки исполнителей|messages=Сообщения|reactions=Реакции',
 'storage':'download_wifi_only=Только по Wi‑Fi|auto_download_liked=Скачивать Любимые|auto_download_limit_gb=Лимит для Любимых|wave_offline=Волна без сети|cache_tracks=Кэш треков|cache_limit_mb=Размер кэша|covers_limit_mb=Кэш обложек',
 'lyrics':'reupload_display=Настоящий артист у перезаливов|mode=Вид текста|size=Размер текста|style=Стиль текста|animation=Анимация текста',
 'privacy':'friend_requests=Кто может добавить в друзья|playlists=Плейлисты|likes=Любимые|now_playing=Что играет сейчас|stats=Статистика|friends=Друзья|hidden_playlists=Скрытые плейлисты|messages=Кто может писать мне|room_invites=Кто может звать в комнату|room_visible=Кто видит мою комнату|improve_mix=Помогать улучшать Sonar Mix и сведение',
 'wave':'mode=Настроение|discovery=Новизна|track_language=Язык треков|genre=Жанр|artist_prefs=Предпочтения артистов',
 'update':'auto_check=Проверять автоматически|channel=Канал',
 'stats':'period=Период|recap_music=Музыка итогов',
 'widget':'quick_playlist=Быстрый плейлист',
}
names = {group+'.'+item.split('=')[0]:item.split('=')[1] for group,items in TITLES.items() for item in items.split('|')}
# Не включаем служебные флаги миграции и производные подписи.
INTERNAL={'appearance.classic_switched','stats.recap_seen','widget.quick_playlist_title','server.enabled'}
known_missing={'widget.quick_playlist'}
names.update({'appearance.mini_player':'Заготовка мини-плеера','general.language':'Язык интерфейса',
              'privacy.online':'В сети','privacy.device':'Устройство','privacy.queue_add':'Кто может кинуть трек в очередь'})
# Ключ заготовки на Android вычисляется из четырёх полей, без второй копии состояния.
SOURCES = {
    'appearance.mini_player':('MobileLookRows','MobileLook.kt','presets'),
    'tabs.adapt':('MobileLookRows','BottomChrome.kt','MobileLook.ADAPT'),
    'appearance.tab_style':('MobileLookRows','BottomChrome.kt','MobileLook.TAB'),
    'storage.cache_tracks':('TrackCacheSection','TrackCache.kt','storage.cache_tracks'),
    'storage.cache_limit_mb':('TrackCacheSection','TrackCache.kt','storage.cache_limit_mb'),
    'general.similar_autoplay':('SimilarAutoplayRow','PlaybackService.kt','SimilarAutoplay.append'),
    'general.platform':('SourceRoutingRows','HomeFeed.kt','HomeMath.catalogTracks'),
    'general.language':('SettingsScreen','I18n.kt','general.language'),
    'notify.messages':('SettingsScreen','Privacy.kt','notify.messages'),
    'notify.reactions':('SettingsScreen','SocialGraph.kt','notifyReactions = notifyReactions'),
    'storage.covers_limit_mb':('StorageSettings','CoverDiskCache.kt','storage.covers_limit_mb'),
    'audio.gapless':('InterruptionRows','PlaybackService.kt','GaplessPlayback.preload'),
    'audio.on_interruption':('InterruptionRows','PlaybackService.kt','interruption.suppressed'),
}
OPTIONS = {'lyrics.size':'S, M, L, XL','lyrics.style':'normal, scale, blur, cinema, shift','lyrics.mode':'words, lines',
           'lyrics.animation':'normal, fade, blur, flip3d, bounce, wave, float, drift, zoom, ladder',
           'appearance.mini_player':'minimal, capsule, deck, standard, custom','general.language':'система, ru, en, uk, de, pl, es',
           'storage.covers_limit_mb':'128, 256, 512, 1024 МБ','storage.cache_limit_mb':'512, 1024, 2048, 5120, 10240 МБ',
           'audio.on_interruption':'duck, pause, none','general.platform':'soundcloud, yandex, any (Android)',
           'privacy.online':'friends, nobody','privacy.device':'friends, nobody','privacy.queue_add':'friends, nobody'}

ui={'appearance':'MobileLookRows','tabs':'MobileLookRows','profile':'ProfileHeader','queue':'SettingsScreen',
    'privacy':'PrivacyScreen','lyrics':'PlayerLookRows','audio':'SettingsScreen','general':'SettingsScreen','storage':'StorageSettings',
    'gestures':'PlayerParityOptions','player':'PlayerLookRows','wave':'TasteScreen','update':'UpdatesSettingsScreen','notify':'SettingsScreen'}
def collect():
    fields={}
    for f in [CORE/'SettingsStore.swift',*sorted(CORE.glob('SettingsDefaults+*.swift'))]:
        for key,kind,value in re.findall(r'^ +"([a-z0-9_.]+)": \.(\w+)\(([^\n]+?)\),?$',f.read_text(),re.M):
            if key not in INTERNAL: fields.setdefault(key,(kind,value.strip('"'),f.name))
    for ctx in ['library','queue','mini','player','cover']:
        for side in (['double_tap','triple_tap'] if ctx=='cover' else ['left','right']):
            key=f'gestures.{ctx}.{side}'
            names[key]={'mini':'Мини-плеер','queue':'Очередь','player':'Плеер','library':'Медиатека','cover':'Обложка'}[ctx]+' · '+{'left':'Свайп влево','right':'Свайп вправо','double_tap':'Двойной тап','triple_tap':'Тройной тап'}[side]
            fields[key]=('string',{'library':'play_next','queue':'delete','cover':'off'}.get(ctx,'next' if side=='left' else 'previous'),'Gestures.swift')
    for k,v in [('audio.fallback','true'),('audio.fallback_order','реестр сервисов')]:
        fields[k]=('bool' if v=='true' else 'string',v,'Fallback.swift')
    for k,v in [('mini_player','capsule'), ('mini_background','cover_color'), ('cover_shape','circle'),
                ('corner_radius','pill'), ('progress_indicator','ring')]:
        fields['appearance.'+k]=('string',v,'MiniStyle.swift')
    fields['general.language']=('string','система','I18n.swift')
    privacy=(IOS/'Core/Account/Privacy.swift').read_text()
    for key in re.findall(r'Row\(key: "(privacy\.\w+)"',privacy):
        fields.setdefault(key,('string','friends','Privacy.swift'))
    return fields

def check():
    fields=collect()
    files={str(f.relative_to(ANDROID)):f.read_text() for f in sorted(ANDROID.rglob('*.kt'))}
    index=files['features/settings/SettingsDirectory.kt']
    model=files['ui/theme/MobileLook.kt']
    ids=dict(re.findall(r'const val (\w+) = "([^"]+)"',model))
    values={ids[n]:v for n,v in re.findall(r'\b(\w+) to "([a-z_, ]+)"',model) if n in ids}
    flags={ids[n]:v for n,v in re.findall(r'\b(\w+) to (true|false)',model) if n in ids}
    ranges={ids[n]:v for n,v in re.findall(r'\b(\w+) to (\d+\.\.\d+)',model) if n in ids}
    look=(IOS/'Features/Settings/Look/LookSettingsView.swift').read_text()
    prefs=(IOS/'Playback/PlayerPrefs.swift').read_text()
    errors=[]
    # Сервисы Android сохраняют дополнительную точку входа Spotify.
    profile=(IOS/'Features/Profile/ProfileView.swift').read_text()
    groups=re.findall(r'section\("([^"]+)", \d+\) \{(.*?)\n            \}',profile,re.S)
    sequence=[(g,'mini' if k=='miniPlayer' else k.lower()) for g,block in groups for k in re.findall(r'link\(\.(\w+)',block)]
    actual=[(g,k.lower()) for k,g in re.findall(r'^    (\w+)\("([^"]+)"',index.split('companion object')[0],re.M)]
    if not sequence or [x for x in actual if x!=('Сервисы','spotify')]!=sequence or actual.count(('Сервисы','spotify'))!=1:
        errors.append('Изменился порядок разделов ProfileView и SettingsDirectory')
    for key,(screen,path,marker) in SOURCES.items():
        if not any(p.endswith('/'+path) and marker in body for p,body in files.items()):
            errors.append('Нет применения '+key)
        if not any(p.endswith('/'+screen+'.kt') for p in files):
            errors.append('Нет экрана '+key)
    for path,marker in [('features/settings/SettingsScreen.kt','item { SimilarAutoplayRow() }'),
                        ('features/settings/SettingsScreen.kt','item { HomePlatformRow() }'),
                        ('features/settings/StorageSettings.kt','{ TrackCacheSection() }'),
                        ('playback/PlaybackService.kt','SonarApp.trackCache.heard'),
                        ('playback/PlaybackService.kt','CachePlaybackSource(')]:
        if marker not in files[path]:errors.append('Недоступен параметр '+marker)
    for key,path,pattern in [('storage.cache_limit_mb','core/storage/TrackCache.kt',r'const val DEFAULT_MB = (\d+)'),
                             ('storage.covers_limit_mb','ui/components/CoverDiskCache.kt',r'const val DEFAULT = (\d+)')]:
        number=re.search(pattern,files[path])
        if not number or number[1]!=fields[key][1]:errors.append('Умолчание кэша '+key)
    if 'item { InterruptionRows() }' not in files['features/settings/SettingsScreen.kt']:
        errors.append('Нет перехода к настройкам прерывания')
    for field in ['NOTIFY_MESSAGES','NOTIFY_REACTIONS']:
        if 'change(PrivacyKey.'+field not in files['features/settings/SettingsScreen.kt']:
            errors.append('Нет записи настройки '+field)
    for marker in ['account.withCurrentOwner(owner)', 'if (account.signedIn) privacy.setNotification', 'if (owner == null) return@SettingsSection']:
        if marker not in files['features/settings/SettingsScreen.kt']:errors.append('Уведомления вне аккаунта')
    mini=(IOS/'Features/Player/MiniStyle.swift').read_text()
    for name,art,progress,shape,corners in re.findall(r'\.(\w+): MiniStyle\(background: \.(\w+), progress: \[\.(\w+)\], cover: \.(\w+), corners: \.(\w+)\)',mini):
        art='cover_color' if art=='coverColor' else art
        if f'"{name}" to Mini("{art}", "{shape}", "{corners}", "{progress}")' not in model:
            errors.append('Заготовка мини-плеера '+name)
    for name in ['minimal','capsule','standard','deck']:
        if '.'+name+': MiniStyle(' not in mini: errors.append('Нет заготовки iPhone '+name)
    for key in set(values)|set(flags)|set(ranges):
        if key not in names: errors.append('Новая настройка Android '+key)
    for key in ranges:
        if key in fields and (ids and not any(id_key==key and n+' to '+fields[key][1] in model for n,id_key in ids.items())):
            errors.append('Умолчание числа '+key)

    for label,key in [('Затемнение','appearance.bg_dim'),('Размытие','appearance.bg_blur')]:
        rng=re.search(r'LookSlider\(title: "'+label+r'", range: (\d+) \.\.\. (\d+)',look)
        if not rng or '..'.join(rng.groups())!=ranges.get(key): errors.append('Диапазон '+key)
    for key,group in [('player.style','PlayerStyle'),('player.background','PlayerBackground'),('player.title_align','TitleAlign'),('player.slider','SliderStyle'),('player.play_button','PlayButtonStyle')]:
        default=re.search(r'static let fallback = '+group+r'\.(\w+)',prefs)
        if not default or default[1]!=values.get(key,'').split(' ')[0]:errors.append('Умолчание '+key)
    for key in set(values)|set(flags):
        if key not in fields: errors.append('Нет ключа iOS '+key)
        elif fields[key][2].startswith('SettingsDefaults') and not fields[key][1].endswith('.rawValue'):
            if flags.get(key,values.get(key,'').split(' ')[0])!=fields[key][1]:errors.append('Разные умолчания '+key)
    for lang in ['en','uk','es','de','pl']:
        d=json.loads((APK/'assets/i18n'/f'{lang}.json').read_text())
        for label in set(re.findall(r'"([^"\n]*[А-Яа-яёЁ][^"\n]*)"',index.split('companion object')[0])):
            if not d.get(label): errors.append(lang+' '+label)
    for key,consumer in [('player.style','FullPlayerScreen'),('queue.preview','FullPlayerScreen'),('audio.sc_via_yandex','SonarApp'),('general.add_position','AddToPlaylistSheet')]:
        files_for_key=[s for path,s in files.items() if path.endswith('/'+consumer+'.kt') or path==consumer+'.kt']
        marker={'player.style':'PLAYER_STYLE','queue.preview':'ChromeOption.Preview'}.get(key,key)
        if not any(marker in s for s in files_for_key): errors.append('Нет применения '+key)
    for label in ['Тройной тап','Двойной тап','Порядок резервных сервисов','Добавление','Вид очереди','Сила темы под обложку','Таймер сна в плеере','Бесшовное воспроизведение','При прерывании','Размер кэша обложек','Реакции друзей на твой трек','Сообщения в Telegram, когда Sonar закрыт','Кеширование треков','Размер кэша треков','Авто похожие','Платформа']:
        if '"'+label+'"' not in index.split('companion object')[0]:errors.append('Нет в поиске '+label)
    for key in set(fields)-set(names): errors.append('Новая настройка требует сопоставления '+key)
    lines=['# Реестр мобильных значений','',
           'Одна строка на ключ из SettingsStore.base, SettingsDefaults и явно перечисленных динамических семейств. В ID входит постоянный ключ. Проверка статическая. Область применения указана файлом потребителя или местом чтения. Внешние действия без ключа и скрытые переключатели сверяются отдельно. Статус «частично» не доказывает совпадения поведения.','',
           '| ID | iPhone → Android | Файл iPhone | Android, экран и чтение | Тип и значения | По умолчанию iOS | Условие | Хранение и синхронизация | Статус |',
           '|---|---|---|---|---|---|---|---|---|']
    missing=[]
    for key,(kind,value,src) in sorted(fields.items()):
        group=key.split('.')[0]
        page=GROUP.get(group,group)
        if key in ['storage.wave_offline','player.wave_why','general.restore','general.similar_autoplay']:page='Очередь'
        if key=='lyrics.reupload_display':page='Вид плеера'
        if key.startswith('appearance.mini') or key.endswith(('cover_shape','corner_radius','progress_indicator')):page='Мини-плеер'
        if key=='appearance.tab_style':page='Вкладки'
        file=ui.get(group,'—')
        if key in ['audio.fallback','audio.fallback_order','audio.sc_via_yandex','general.add_position']:file='SourceRoutingRows'
        if key.startswith(('gestures.library','gestures.queue')):file='ListGestures'
        if key in ['audio.quality','audio.yt_quality']:file='QualitySettings'
        if key=='storage.wave_offline':file='StorageSettings'
        found=[path.rsplit('/',1)[-1] for path,body in files.items() if '"'+key+'"' in body and not path.startswith('core/share/')]
        if key.startswith('gestures.'): found=[file+'.kt']
        if key in SOURCES:
            file,consumer,_=SOURCES[key]
            found=[consumer]
        if group=='lyrics' and key!='lyrics.reupload_display':
            file='LyricsAppearanceRows'
            page='Плеер / меню текста'
            if found:found=['LyricsPane.kt','LyricsAppearance.kt']
            if 'LyricsAppearanceRows()' not in files['features/player/LyricsMenu.kt'] or 'lyricsAppearance()' not in files['features/player/LyricsPane.kt']:
                errors.append('Нет применения '+key)
        if key in known_missing: status='Нет аналога в проверенном экране'; missing.append(key)
        elif not found: status='Нужна ручная сверка';missing.append(key)
        else: status='Частично'
        android='—' if key in known_missing else (file+'.kt · '+', '.join(found[:2]) if found else '—')
        options=values.get(key,ranges.get(key,'да/нет' if kind=='bool' else kind))
        if group=='gestures':options='off, like, '+('play_next, enqueue, delete' if file=='ListGestures' else 'next, previous')
        if key=='general.add_position':options='start, end'
        if key=='audio.quality':options='low, medium, high, max'
        options=OPTIONS.get(key,options)
        if key=='audio.on_interruption':value='duck'
        if value.endswith('.rawValue'):
            match=re.search(r'static let fallback = '+re.escape(value.split('.')[0])+r'\.(\w+)',prefs)
            if match:value=match[1]
        control='переключатель' if kind=='bool' else 'ползунок' if key in ranges else 'выбор' if key in OPTIONS or key in values or group=='gestures' else kind
        condition={'appearance.bg_blur':'свой фон / обложка, API 31+', 'appearance.bg_dim':'свой фон / обложка','appearance.cover_strength':'подкраска обложки','appearance.glass_type':'стекло','audio.fallback_order':'резерв включён','storage.auto_download_limit_gb':'автозагрузка'}.get(key,'аккаунт' if group in ['profile','privacy'] else 'уточнить')
        store='профиль / сервер' if group in ('privacy','profile') else 'детали не сверены'
        if key in values or key in flags or group=='gestures' or file=='SourceRoutingRows':store='SharedPreferences, локально'
        if key in ranges or key in SOURCES:store='локально, без синка'
        if group=='privacy' or key in ['notify.messages','notify.reactions']:store='PrivacyStore, синхронизация setting'
        if key in known_missing:store='—'
        if key in ['notify.messages','notify.reactions']:condition='бот при привязанном Telegram и синхронизации'
        if key=='notify.reactions':condition='вход для настройки, локальное уведомление, Telegram для бота'
        if key=='general.platform':condition='Android сохраняет прежнее значение «Любой сервис» до явного выбора'
        if key=='audio.on_interruption':condition='временная потеря аудиофокуса'
        if key=='audio.gapless':condition='обычная очередь без сведения'
        if key=='storage.covers_limit_mb':condition='дисковый кэш Coil'
        if key=='general.language':condition='системный или ручной выбор'
        if key.startswith('storage.cache_'):condition='явно разрешённый временный кэш, безлимитный Wi-Fi, от 90% прослушивания'
        if key=='general.similar_autoplay':condition='конец обычной очереди, без повтора и ограниченных строк'
        if key=='widget.quick_playlist':condition='iOS скрыто, Features.widgetsVisible = false'
        if group=='lyrics' and key!='lyrics.reupload_display':
            condition='долгое нажатие на текст'
            store='локально, профиль V2'
        title=page+' / '+names.get(key,key)
        destination={'audio.on_interruption':'Аудио / При прерывании','notify.messages':'Общее / Сообщения в Telegram, когда Sonar закрыт','notify.reactions':'Общее / Реакции друзей на твой трек','storage.covers_limit_mb':'Хранилище / Размер кэша обложек','storage.cache_limit_mb':'Хранилище / Размер кэша треков','storage.cache_tracks':'Хранилище / Кеширование треков'}.get(key,title)
        lines.append(f'| M.{key} | {title} → '+('—' if key in known_missing else destination)+f' | {src} | {android} | {control} · {options} | {value or "пусто"} | {condition} | {store} | {status} |')
    lines[3:3]=[f'Ключей в реестре — {len(fields)}. Частично сопоставлено {len(fields)-len(missing)}, отсутствуют в проверенном экране {len(known_missing)}, ручная сверка {len(missing)-len(known_missing)}. Полностью подтверждено на двух устройствах 0.','']
    return '\n'.join(lines)+'\n',errors,missing

if __name__=='__main__':
    cli=argparse.ArgumentParser()
    cli.add_argument('--check',action='store_true')
    cli.add_argument('--strict',action='store_true')
    cli.add_argument('--write',action='store_true')
    args=cli.parse_args()
    body,errors,missing=check()
    if args.write: REPORT.write_text(body)
    if args.check and (not REPORT.exists() or body!=REPORT.read_text()): errors.append('Реестр изменился. Проверьте diff после --write.')
    if args.strict: errors.extend('Нет подтверждения '+k for k in missing)
    print(body.splitlines()[3])
    print('\n'.join(errors))
    sys.exit(int(bool(errors)))
