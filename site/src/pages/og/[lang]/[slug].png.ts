// Карточки превью страниц (docs/PACK_1.md §4.4): `/og/<язык>/<имя>.png`, собираются при сборке сайта из SVG
// (`lib/og.ts`) через sharp. Шрифт — системный DejaVu Sans сборочной машины (кириллица есть).
import type { APIRoute, GetStaticPaths } from 'astro'
import { readFileSync } from 'node:fs'
import sharp from 'sharp'
import { LANGS, useT, type Lang } from '../../../i18n'
import { OG_PAGES, cardSvg } from '../../../lib/og'

const ICON = `data:image/png;base64,${readFileSync(new URL('../../../../../brand/icon/sonar_icon_dark.png', import.meta.url)).toString('base64')}`

export const getStaticPaths: GetStaticPaths = () =>
  LANGS.flatMap((lang) => Object.values(OG_PAGES).map((p) => ({ params: { lang, slug: p.slug }, props: { title: p.title } })))

export const GET: APIRoute = async ({ params, props }) => {
  const { t } = useT(params.lang as Lang)
  const png = await sharp(Buffer.from(cardSvg(t(props.title as string), ICON))).png({ compressionLevel: 9 }).toBuffer()
  return new Response(new Uint8Array(png), { headers: { 'Content-Type': 'image/png' } })
}
