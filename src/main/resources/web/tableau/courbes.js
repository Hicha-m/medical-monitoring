/*
 * Tracé des courbes sur canvas : cartes, dossier ouvert et débit.
 */
import { C, couleur } from './commun.js';
import { fmtHeure, fmtHeureCourte, fmtJourHeure, nombre } from './formats.js';
import { etat } from './etat.js';
import { estClinique, estCritique } from './alertes.js';
import { planifierRedessin } from './rendu.js';

/*
 * Taille des canvas suivie par ResizeObserver : lire getBoundingClientRect à chaque image forcerait
 * le navigateur à recalculer la mise en page de toute la grille (mesuré : 40 % du temps à 1000 cartes).
 */
const tailles = new WeakMap();
const observateurTaille = 'ResizeObserver' in window ? new ResizeObserver((entrees) => {
  for (const e of entrees) {
    tailles.set(e.target, { width: e.contentRect.width, height: e.contentRect.height });
    if (e.target.id === 'detail-canvas') planifierRedessin('detail');
  }
}) : null;

export function preparer(canvas) {
  let r = tailles.get(canvas);
  if (!r && observateurTaille) {
    // Taille inconnue : l'observateur la donnera avant le prochain affichage, on dessinera alors.
    // (getBoundingClientRect ici, pour 1000 cartes créées d'un coup, coûtait une mise en page complète chacune.)
    tailles.set(canvas, r = { width: 0, height: 0 });
    observateurTaille.observe(canvas);
  } else if (!r) {
    r = canvas.getBoundingClientRect();
  }
  const dpr = window.devicePixelRatio || 1;
  const w = Math.max(1, Math.round(r.width * dpr)), h = Math.max(1, Math.round(r.height * dpr));
  if (canvas.width !== w || canvas.height !== h) { canvas.width = w; canvas.height = h; }
  const ctx = canvas.getContext('2d');
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  ctx.clearRect(0, 0, r.width, r.height);
  return { ctx, w: r.width, h: r.height };
}

function alpha(hex, a) {
  const n = parseInt(hex.replace('#', ''), 16);
  return `rgba(${(n >> 16) & 255}, ${(n >> 8) & 255}, ${n & 255}, ${a})`;
}

/** Bornes verticales : la plage normale reste visible, les valeurs ne sortent jamais du cadre. */
function bornesY(type, valeurs, s = etat.seuils[type]) {
  // Marges proportionnelles à la plage : 15 bpm conviennent à la FC, pas à la température (36–38 °C).
  const marge = s ? Math.max((s.max - s.min) * 0.4, 1) : 5;
  let lo = s ? s.min - marge : Infinity, hi = s ? s.max + marge : -Infinity;
  for (const v of valeurs) { if (v < lo) lo = v - marge / 3; if (v > hi) hi = v + marge / 3; }
  if (!Number.isFinite(lo)) { lo = 0; hi = 1; }
  return { lo, hi };
}

/**
 * Trace une série temporelle façon moniteur : seuils en pointillés, courbe,
 * point sur la dernière valeur. Utilisé par les cartes et par la vue détail.
 */
export function tracerSerie(canvas, { type, points, debut, fin, couleurLigne, periodesAlerte = [], axes = false, tRendu = null,
                               seuil = etat.seuils[type], bande = false }) {
  const { ctx, w, h } = preparer(canvas);
  if (w < 10 || h < 10) return;   // pas encore mis en page
  const marge = axes ? { g: 34, d: 8, h: 8, b: 22 } : { g: 2, d: 6, h: 6, b: 6 };
  const lw = w - marge.g - marge.d, lh = h - marge.h - marge.b;
  const { lo, hi } = bornesY(type, bande ? points.flatMap((p) => [p.min ?? p.v, p.max ?? p.v]) : points.map((p) => p.v), seuil);
  const X = (t) => marge.g + ((t - debut) / (fin - debut)) * lw;
  const Y = (v) => marge.h + (1 - (v - lo) / (hi - lo)) * lh;

  // Périodes en alerte (vue détail).
  for (const p of periodesAlerte) {
    const x0 = Math.max(marge.g, X(p.debut)), x1 = Math.min(marge.g + lw, X(p.fin ?? fin));
    if (x1 <= x0) continue;
    ctx.fillStyle = alpha(estCritique(p) ? C.critique : estClinique(p) ? C.avertissement : C.signal, 0.18);
    ctx.fillRect(x0, marge.h, x1 - x0, lh);
  }

  // Plage normale (celle du patient).
  const s = seuil;
  if (s) {
    const y0 = Y(s.max), y1 = Y(s.min);
    ctx.fillStyle = alpha(C.texte3, 0.09);
    ctx.fillRect(marge.g, y0, lw, y1 - y0);
    ctx.setLineDash([3, 4]);
    ctx.strokeStyle = alpha(C.texte3, 0.45);
    ctx.lineWidth = 1;
    for (const y of [y0, y1]) { ctx.beginPath(); ctx.moveTo(marge.g, y); ctx.lineTo(marge.g + lw, y); ctx.stroke(); }
    ctx.setLineDash([]);
  }

  // Axes (vue détail).
  if (axes) {
    ctx.fillStyle = C.texte3;
    ctx.font = `11px ${couleur('--police-chiffres')}`;
    ctx.textAlign = 'right'; ctx.textBaseline = 'middle';
    // Pas des graduations : 4 à 6 lignes quelle que soit l'échelle du paramètre.
    const pas = [0.5, 1, 2, 5, 10, 20, 40, 50, 100].find((x) => (hi - lo) / x <= 6) || 100;
    ctx.strokeStyle = C.filet; ctx.lineWidth = 1;
    for (let v = Math.ceil(lo / pas) * pas; v <= hi; v += pas) {
      ctx.fillText(nombre(v, pas < 1 ? 1 : 0), marge.g - 6, Y(v));
      ctx.beginPath(); ctx.moveTo(marge.g, Y(v)); ctx.lineTo(marge.g + lw, Y(v)); ctx.stroke();
    }
    ctx.textAlign = 'center'; ctx.textBaseline = 'top';
    const nbTicks = 5;
    for (let i = 0; i <= nbTicks; i++) {
      const t = debut + ((fin - debut) * i) / nbTicks;
      ctx.textAlign = i === 0 ? 'left' : i === nbTicks ? 'right' : 'center';
      ctx.fillText((fin - debut < 10 * 60000 ? fmtHeure : fin - debut > 36 * 3600e3 ? fmtJourHeure : fmtHeureCourte).format(t), X(t), marge.h + lh + 6);
    }
  }

  const visibles = pointsVisibles(points, debut, fin, tRendu);
  if (visibles.length === 0) return;
  // La courbe entre par le bord gauche (point juste avant « debut ») : on la coupe à la zone de tracé.
  ctx.save();
  ctx.beginPath();
  ctx.rect(marge.g, 0, lw, h);
  ctx.clip();

  // Bande minimum–maximum : une chute brève reste visible, la moyenne seule l'effacerait.
  if (bande) {
    ctx.beginPath();
    visibles.forEach((p, i) => (i ? ctx.lineTo(X(p.t), Y(p.max ?? p.v)) : ctx.moveTo(X(p.t), Y(p.max ?? p.v))));
    for (let i = visibles.length - 1; i >= 0; i--) ctx.lineTo(X(visibles[i].t), Y(visibles[i].min ?? visibles[i].v));
    ctx.closePath();
    ctx.fillStyle = alpha(couleurLigne, 0.22);
    ctx.fill();
  }

  ctx.beginPath();
  visibles.forEach((p, i) => (i ? ctx.lineTo(X(p.t), Y(p.v)) : ctx.moveTo(X(p.t), Y(p.v))));
  ctx.strokeStyle = couleurLigne;
  ctx.lineWidth = axes ? 1.8 : 1.6;
  ctx.lineJoin = 'round';
  ctx.stroke();

  // Dernière valeur.
  const d = visibles.at(-1);
  ctx.beginPath();
  ctx.arc(X(d.t), Y(d.v), 3, 0, Math.PI * 2);
  ctx.fillStyle = couleurLigne;
  ctx.fill();
  ctx.restore();
}

/**
 * Points à tracer sur [debut, fin]. Avec tRendu (rendu continu), on garde le dernier point
 * avant « debut » pour que la courbe sorte proprement à gauche, et on termine par un point
 * interpolé exactement à tRendu : la tête de la courbe avance alors à chaque image au lieu
 * de sauter d'une mesure à l'autre.
 */
function pointsVisibles(points, debut, fin, tRendu) {
  if (tRendu == null) return points.filter((p) => p.t >= debut && p.t <= fin);
  const res = [];
  let avant = null;
  for (const p of points) {
    if (p.t < debut) { avant = p; continue; }
    if (p.t <= tRendu) { if (!res.length && avant) res.push(avant); res.push(p); continue; }
    // Premier point après tRendu : on interpole entre le précédent et lui.
    const prec = res.at(-1) || avant;
    if (prec) {
      if (!res.length) res.push(prec);
      const k = (tRendu - prec.t) / (p.t - prec.t);
      res.push({ t: tRendu, v: prec.v + (p.v - prec.v) * k });
    }
    break;
  }
  return res;
}

export function sparkline(canvas, valeurs) {
  const { ctx, w, h } = preparer(canvas);
  const max = Math.max(1, ...valeurs);
  const pas = w / (valeurs.length - 1);
  ctx.beginPath();
  valeurs.forEach((v, i) => {
    const x = i * pas, y = h - 2 - (v / max) * (h - 6);
    i ? ctx.lineTo(x, y) : ctx.moveTo(x, y);
  });
  ctx.strokeStyle = alpha(C.vital, 0.85);
  ctx.lineWidth = 1.4;
  ctx.stroke();
  ctx.lineTo(w, h); ctx.lineTo(0, h); ctx.closePath();
  ctx.fillStyle = alpha(C.vital, 0.08);
  ctx.fill();
}
