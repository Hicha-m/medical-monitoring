/*
 * Mesures : réception en direct, et chargement de la dernière minute à l'ouverture de la page.
 */
import { FENETRE_CARTE_MS, RETARD_MAX_MS } from './commun.js';
import { fmtHeure } from './formats.js';
import { lireJson } from './reseau.js';
import { chambres, detail, etat } from './etat.js';
import { cartesSales, planifierRedessin } from './rendu.js';
import { carte, majEtatCarte, parametre, texteValeur } from './cartes.js';
import { compterMesure } from './debit.js';

/**
 * Courbes de la dernière minute de tous les patients en UNE requête (P-01). Avant : une requête /api/historique
 * par carte et par paramètre, ≈ 1 000 à 170 patients, servies 6 par 6 par le navigateur.
 */
export async function chargerRecentes() {
  const liste = await lireJson('/api/recentes?secondes=' + Math.ceil((FENETRE_CARTE_MS + RETARD_MAX_MS) / 1000 + 5));
  if (liste) {
    for (const s of liste) {
      const c = carte(s.chambre, s.patientId, s.appareilId);
      const p = parametre(c, s.type, s.libelle, s.unite);
      const deja = new Set(p.points.map((x) => x.t));
      let t = s.t0;
      for (let i = 0; i < s.v.length; i++) {
        if (i > 0) t += s.dt[i - 1];
        if (!deja.has(t)) p.points.push({ t, v: s.v[i] });
      }
      p.points.sort((a, b) => a.t - b.t);
      const derniere = p.points.at(-1)?.t || 0;
      c.derniere = Math.max(c.derniere, derniere);
      c.derniereHorodatage = Math.max(c.derniereHorodatage || 0, derniere);
      c.historiqueCharge = true;
      cartesSales.add(c);
    }
  }
  // Échec (ancien serveur sans /api/recentes) : chaque carte retombe sur sa propre requête.
  const echec = !liste;
  etat.recentesChargees = true;
  if (echec) for (const c of chambres.values()) for (const p of c.parametres.values()) chargerHistoriqueCarte(c, p);
}

export async function chargerHistoriqueCarte(c, p) {
  const liste = await lireJson(`/api/historique?patient=${encodeURIComponent(c.patientId)}&type=${p.type}&minutes=1`);
  if (!liste) return;
  const deja = new Set(p.points.map((x) => x.t));
  for (const m of liste) if (!deja.has(m.horodatage)) p.points.push({ t: m.horodatage, v: m.valeur });
  p.points.sort((a, b) => a.t - b.t);
  // Une carte créée au chargement (par une alerte) apprend ici depuis quand l'appareil se tait.
  if (p.points.length) {
    const t = p.points.at(-1).t;
    if (t > c.derniere) {
      c.derniere = t;
      c.el.querySelector('.derniere').textContent = fmtHeure.format(t);
      if (p.valeurEl.textContent === '—') p.valeurEl.textContent = texteValeur(c, p);
    }
  }
  c.historiqueCharge = true;
  majEtatCarte(c);
  planifierRedessin(c.chambre);
}

export function recevoirMesure(m) {
  const c = carte(m.chambre, m.patientId, m.appareilId);
  const p = parametre(c, m.type, m.libelle, m.unite);
  const precedent = p.points.at(-1);
  if (precedent && m.horodatage <= precedent.t) {
    // Mesure en retard (reconnexion) : insertion à sa place, la courbe reste ordonnée.
    const i = p.points.findIndex((x) => x.t >= m.horodatage);
    if (p.points[i].t !== m.horodatage) p.points.splice(i, 0, { t: m.horodatage, v: m.valeur });
  } else {
    if (precedent) {
      const ecart = m.horodatage - precedent.t;
      if (ecart > 0 && ecart < 10000) p.intervalle = p.intervalle * 0.8 + ecart * 0.2;
    }
    p.points.push({ t: m.horodatage, v: m.valeur });
  }
  const limite = Date.now() - FENETRE_CARTE_MS - RETARD_MAX_MS - 5000;
  while (p.points.length && p.points[0].t < limite) p.points.shift();
  c.derniere = Date.now();
  c.derniereHorodatage = Math.max(c.derniereHorodatage || 0, m.horodatage);
  compterMesure();
  cartesSales.add(c);   // DOM mis à jour à la prochaine image
  if (detail.chambre === c.chambre) {
    const serie = detail.series.get(m.type);
    if (serie) serie.points.push({ t: m.horodatage, v: m.valeur });
    if (detail.minutes > 10) planifierRedessin('detail');
  }
}

/**
 * Photo des dernières valeurs de chaque patient (tenue en mémoire par le serveur) : la tension et la température,
 * mesurées toutes les 30 s ou chaque minute, s'affichent dès l'ouverture au lieu d'attendre leur prochaine mesure.
 */
export async function chargerDernieres() {
  const liste = await lireJson('/api/dernieres');
  if (!liste) return;
  for (const m of liste) {
    const c = carte(m.chambre, m.patientId, m.appareilId);
    const p = parametre(c, m.type, m.libelle, m.unite);
    if (!p.points.some((x) => x.t === m.horodatage)) {
      p.points.push({ t: m.horodatage, v: m.valeur });
      p.points.sort((a, b) => a.t - b.t);
    }
    c.derniereHorodatage = Math.max(c.derniereHorodatage || 0, m.horodatage);
    c.derniere = Math.max(c.derniere, m.horodatage);
    cartesSales.add(c);
  }
}
