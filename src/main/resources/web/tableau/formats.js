/*
 * Mise en forme : dates, durées, nombres, libellés et limites de seuils.
 */
import { infoType } from './commun.js';

export const fmtHeure = new Intl.DateTimeFormat('fr-FR', { hour: '2-digit', minute: '2-digit', second: '2-digit' });
export const fmtHeureCourte = new Intl.DateTimeFormat('fr-FR', { hour: '2-digit', minute: '2-digit' });
export const fmtJour = new Intl.DateTimeFormat('fr-FR', { day: '2-digit', month: '2-digit', year: 'numeric', timeZone: 'UTC' });
export const fmtDateHeure = new Intl.DateTimeFormat('fr-FR', { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' });
export const fmtJourHeure = new Intl.DateTimeFormat('fr-FR', { weekday: 'short', hour: '2-digit', minute: '2-digit' });
export const instantMs = (v) => (typeof v === 'number' ? v : Date.parse(v));
export const fmtDate = new Intl.DateTimeFormat('fr-FR', { weekday: 'short', day: 'numeric', month: 'short' });
// Formateurs créés une fois : toLocaleString à chaque appel coûte cher à des milliers de mesures/s.
const formatsNombre = [0, 1, 2].map((d) => new Intl.NumberFormat('fr-FR', { minimumFractionDigits: d, maximumFractionDigits: d }));
export const nombre = (v, dec = 0) => (v == null || Number.isNaN(v) ? '—' : formatsNombre[dec].format(v));
export const valeurAffichee = (v, type) => nombre(v, infoType(type).dec);

export function duree(ms) {
  const s = Math.max(0, Math.floor(ms / 1000));
  if (s < 60) return `${s} s`;
  const m = Math.floor(s / 60);
  if (m < 60) return `${m} min ${String(s % 60).padStart(2, '0')}`;
  return `${Math.floor(m / 60)} h ${String(m % 60).padStart(2, '0')}`;
}
// Un seul comparateur créé une fois : localeCompare(…, options) en recrée un à chaque appel, et le tri des
// chambres à chaque nouvelle carte coûtait 330 ms de calcul au chargement de 170 patients (P-04).
export const comparerChambres = new Intl.Collator('fr', { numeric: true }).compare;

export function abreviation(type, libelle) {
  return infoType(type).abr || libelle || type;
}

/** Limite d'un seuil : sans décimale inutile (« 38 »), mais jamais arrondie (« 110,5 »). */
export const limite = (v, type) => nombre(v, Number.isInteger(v) ? 0 : Math.max(1, infoType(type).dec));

export const patients = (n) => `${n} patient${n > 1 ? 's' : ''}`;

export function libelleType(t) {
  return { FREQUENCE_CARDIAQUE: 'Fréquence cardiaque', SATURATION_OXYGENE: 'Saturation en oxygène',
    PRESSION_SYSTOLIQUE: 'Pression artérielle systolique', PRESSION_DIASTOLIQUE: 'Pression artérielle diastolique',
    FREQUENCE_RESPIRATOIRE: 'Fréquence respiratoire', TEMPERATURE: 'Température' }[t] || t;
}
