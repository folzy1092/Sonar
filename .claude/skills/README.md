# Навыки агента для Sonar

Claude Code сам подхватывает навыки из `.claude/skills/` проекта: склонировал репо — они уже есть, ставить ничего
не надо. Вызвать — `/имя` (например, `/ponytail-audit`) или просто попросить словами («сделай аудит», «приведи
экран в порядок»). Добавлены 2026-11-21, отобраны под Sonar из четырёх наборов; 2026-11-28 — ещё три набора
(разработка, интерфейс и UX), ниже отдельными таблицами.

| Навык | Когда | Откуда |
|---|---|---|
| `unslop` | экран выглядит «сгенерированным» — довести отступы, цвет, иконки, текст, шрифты, движение («не слопно») | [heydamir/unslop](https://github.com/heydamir/unslop), CC BY 4.0 |
| `ponytail-audit` | аудит всего репо: баги, дыры, нагрузка, код без тестов, лишнее. Последний — `docs/AUDIT.md` | [DietrichGebert/ponytail](https://github.com/DietrichGebert/ponytail), MIT |
| `ponytail-review` | ревью изменения перед пушем в `main`, с чтением связанного кода | там же |
| `ponytail` | режим «самая маленькая правка, которая решает задачу» | там же |
| `debugging-and-error-recovery` | баг или красный тест — искать причину по шагам, а не гадать | [slicksys/AgentSkills](https://github.com/slicksys/AgentSkills), MIT |
| `performance-optimization` | тормоза: замерить, найти узкое место, проверить, что стало быстрее | там же |
| `security-and-hardening` | сервер, вход, токены сервисов, API — всё, что принимает чужие данные | там же |
| `graphify` | граф кода всего монорепо: что с чем связано (`/graphify .`) | [Graphify-Labs/graphify](https://github.com/Graphify-Labs/graphify), Apache-2.0 / MIT |

`graphify` — единственный, которому нужна программа: `uv tool install graphifyy` (или `pipx install graphifyy`).
`graphify install` и `graphify claude install` **не запускать**: навык уже лежит здесь, а они дописывают свои
строки в CLAUDE.md и ставят хук. Результат — в `graphify-out/` (в `.gitignore`).

Хуки этих наборов (`ponytail`, `AgentSkills`) сюда не перенесены: они встраиваются в каждую сессию.

## Добавлено 2026-11-28

Разработка — [slicksys/AgentSkills](https://github.com/slicksys/AgentSkills), MIT, автор Addy Osmani (тот же набор, что
`debugging-and-error-recovery` выше):

| Навык | Когда |
|---|---|
| `spec-driven-development` | новая фича или большой кусок — сначала спек, потом код |
| `incremental-implementation` | правка больше одного файла — малыми проверяемыми шагами |
| `test-driven-development` | логика и багфиксы: сначала тест, который падает |
| `source-driven-development` | всё, где важна точность API (Bot API, ActivityKit, MediaPlayer) — по документации, со ссылками |
| `code-review-and-quality` | ревью перед вливанием в `main` |
| `frontend-ui-engineering` | любой экран ПК, сайта или iPhone: дизайн-система, доступность, состояния |

Интерфейс — [anti-slop](https://github.com/miqdadbadjuber/anti-slop), MIT. `antislop` — ядро, остальные читаются
вместе с ним:

| Навык | Когда |
|---|---|
| `antislop` | ядро: правила против «сгенерированного» вида и текста |
| `antislop-ui` | цвет, раскладка, компоненты, движение |
| `antislop-layoutmobile` | раскладки под телефон: сетка, переполнение, зоны касания |
| `antislop-copywriting` | тексты сайта, постов канала, бота |
| `antislop-code` | комментарии в коде: убрать пустые, оставить полезные |

UX — [VectorLabAU/skills](https://github.com/VectorLabAU/skills), MIT. Примеры в них — на вебе, правила годятся и
для SwiftUI:

| Навык | Когда |
|---|---|
| `ux-audit` | проверка экрана по всем навыкам ниже перед сдачей |
| `spacing` · `typography` · `colour-palette` | шкала отступов, шрифтов, распределение цвета |
| `anti-slop` · `viewports` · `page-patterns` · `surfaces` | вид, ширины экранов, тип страницы, листы и диалоги |
| `icon-buttons` · `defaults` | кнопки-значки с подписями, умолчания и черновики |
| `motion` · `transitions` · `reduced-motion` | длительности, появление и уход, «меньше движения» |
| `empty-states` · `loaders` | пустые экраны, загрузка |
| `labels` · `errors` · `verbs` | подписи полей, тексты ошибок, глаголы на кнопках |

Навыки VectorLab иногда просят `.ux-profile.md` в корне — у Sonar его нет, вместо него — `CLAUDE.md`,
`docs/PLATFORMS.md` и токены `windows/src/theme/tokens.css`.

## Свой: оркестр (2026-11-28)

`orchestra` — крупная задача из `docs/*.md` по ролям: главная сессия (Opus, high) планирует и коммитит,
`sonar-coder` (Sonnet) пишет код, `sonar-reviewer` (Opus, high) проверяет каждый шаг, `sonar-scout` (Haiku) ищет,
`sonar-advisor` (Fable) — только перед фиксацией плана, при повторной ошибке и перед сдачей. Агенты —
`.claude/agents/sonar-*.md`. Запуск — только по просьбе владельца: `/orchestra` или «делай оркестром»; по умолчанию задания делает один агент
+ `sonar-reviewer` в конце этапа.

## Другие агенты

Навык — обычная папка с `SKILL.md`, его может читать любой агент. Codex берёт навыки из `.agents/skills/`: скопируй
туда нужные папки из `.claude/skills/` (или сделай ссылку). Остальным агентам — дать путь к `SKILL.md` в задании.

**Лицензии.** У каждой папки — лицензия её автора (`LICENSE` рядом с `SKILL.md`), она касается только этой
папки. Код Sonar остаётся под проприетарной лицензией из корневого `LICENSE`. Обновить навык — скачать заново из
источника и заменить папку целиком, не правя внутри: так проще сверяться с автором.
