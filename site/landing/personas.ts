// The home page's persona band, from personas.yml: four cards in the landing page's own lp-* markup.
import fs from 'node:fs';
import { parse as parseYaml } from 'yaml';
import type { PageContext } from '../convert/src/convert.ts';
import type { SourcePage } from '../convert/src/jekyll.ts';
import { rewriteTarget } from '../convert/src/links.ts';

interface Persona {
  eyebrow: string;
  title: string;
  text: string;
  links: Array<{ label: string; href: string }>;
}

const esc = (s: string): string => s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');

export function renderPersonaBand(ctx: PageContext, page: SourcePage): string {
  const file = new URL('./personas.yml', import.meta.url);
  const data = parseYaml(fs.readFileSync(file, 'utf8')) as { heading: string; intro: string; personas: Persona[] };
  const link = (href: string): string => {
    const r = rewriteTarget(ctx.links, page, href);
    if ('error' in r) throw new Error(`landing/personas.yml: ${r.error}`);
    return r.target;
  };
  const cards = data.personas.map(
    (p) =>
      `<li class="lp-card lp-persona"><p class="lp-card__kicker">${esc(p.eyebrow)}</p><h3>${esc(p.title)}</h3><p>${esc(p.text)}</p>` +
      `<p class="lp-persona__links">${p.links.map((l) => `<a href="${link(l.href)}">${esc(l.label)}</a>`).join(' ')}</p></li>`,
  );
  return [
    '<section class="lp-section lp-personas" aria-labelledby="personas-heading">',
    '<div class="lp-wrap">',
    `<header class="lp-section__head"><h2 id="personas-heading">${esc(data.heading)}</h2><p>${esc(data.intro)}</p></header>`,
    `<ul class="lp-grid lp-grid--4">${cards.join('')}</ul>`,
    '</div>',
    '</section>',
  ].join('\n');
}
