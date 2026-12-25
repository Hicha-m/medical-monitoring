/*
 * Petits graphiques SVG des bilans et des alertes revues.
 */
import { couleurType, infoType } from './commun.js';
import { fmtDateHeure, fmtHeureCourte, nombre } from './formats.js';

const SVG = 'http://www.w3.org/2000/svg';
const svgEl = (nom, attrs = {}) => {
  const e = document.createElementNS(SVG, nom);
  for (const [k, v] of Object.entries(attrs)) e.setAttribute(k, v);
  return e;
};

/**
 * Petit graphique SVG : bande min–max (bilan) et/ou courbe, plage normale en fond, repère vertical (début d'une
 * alerte). Les valeurs absentes (null) coupent la courbe : un trou reste un trou.
 */
export function graphe({ type, debut, fin, ligne = [], bande = [], seuil = null, repere = null }) {
  const L = 600, H = 150, G = 38, D = 8, Hh = 10, B = 22;
  const svg = svgEl('svg', { viewBox: `0 0 ${L} ${H}`, class: 'graphe', role: 'img' });
  const valeurs = [...ligne.filter((p) => p[1] != null).map((p) => p[1]), ...bande.flatMap((p) => [p[1], p[2]]).filter((v) => v != null)];
  if (seuil) { if (seuil.min != null) valeurs.push(seuil.min); if (seuil.max != null) valeurs.push(seuil.max); }
  if (!valeurs.length) {
    const t = svgEl('text', { x: L / 2, y: H / 2, class: 'graphe-vide', 'text-anchor': 'middle' });
    t.textContent = 'Aucune mesure';
    svg.appendChild(t);
    return svg;
  }
  let vmin = Math.min(...valeurs), vmax = Math.max(...valeurs);
  const marge = Math.max((vmax - vmin) * 0.08, 1);
  vmin -= marge; vmax += marge;
  const x = (t) => G + ((t - debut) / Math.max(1, fin - debut)) * (L - G - D);
  const y = (v) => Hh + (1 - (v - vmin) / (vmax - vmin)) * (H - Hh - B);
  if (seuil && seuil.min != null && seuil.max != null) {
    svg.appendChild(svgEl('rect', { x: G, y: y(Math.min(seuil.max, vmax)), width: L - G - D,
      height: Math.max(0, y(Math.max(seuil.min, vmin)) - y(Math.min(seuil.max, vmax))), class: 'graphe-zone' }));
  }
  for (const v of [vmin + marge, vmax - marge]) {
    const t = svgEl('text', { x: G - 6, y: y(v) + 4, class: 'graphe-axe', 'text-anchor': 'end' });
    t.textContent = nombre(v, infoType(type).dec);
    svg.appendChild(t);
  }
  for (const [t, ancre] of [[debut, 'start'], [fin, 'end']]) {
    const e = svgEl('text', { x: x(t), y: H - 6, class: 'graphe-axe', 'text-anchor': ancre });
    e.textContent = fin - debut > 36 * 3600e3 ? fmtDateHeure.format(t) : fmtHeureCourte.format(t);
    svg.appendChild(e);
  }
  const couleur = couleurType(type);
  // Bande min–max : un polygone par suite de points présents.
  let suite = [];
  const fermer = () => {
    if (suite.length) {
      const haut = suite.map((p) => `${x(p[0]).toFixed(1)},${y(p[2]).toFixed(1)}`);
      const bas = suite.slice().reverse().map((p) => `${x(p[0]).toFixed(1)},${y(p[1]).toFixed(1)}`);
      svg.appendChild(svgEl('polygon', { points: [...haut, ...bas].join(' '), fill: couleur, 'fill-opacity': '0.22' }));
    }
    suite = [];
  };
  for (const p of bande) { if (p[1] == null) fermer(); else suite.push(p); }
  fermer();
  let d = '';
  let leve = true;
  for (const [t, v] of ligne) {
    if (v == null) { leve = true; continue; }
    d += `${leve ? 'M' : 'L'}${x(t).toFixed(1)},${y(v).toFixed(1)}`;
    leve = false;
  }
  if (d) svg.appendChild(svgEl('path', { d, fill: 'none', stroke: couleur, 'stroke-width': '1.6' }));
  if (repere != null) {
    svg.appendChild(svgEl('line', { x1: x(repere), x2: x(repere), y1: Hh, y2: H - B, class: 'graphe-repere' }));
  }
  return svg;
}

export function blocGraphe(titre, detailTexte, svg) {
  const f = document.createElement('figure');
  f.className = 'bilan-graphe';
  const c = document.createElement('figcaption');
  const t = document.createElement('span'); t.textContent = titre;
  const n = document.createElement('span'); n.className = 'bilan-chiffres'; n.textContent = detailTexte;
  c.append(t, n);
  f.append(c, svg);
  return f;
}
