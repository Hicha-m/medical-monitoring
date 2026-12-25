/*
 * Quand redessiner. Les événements ne font que modifier l'état ; une seule boucle applique les changements à l'écran.
 */
import { IMAGE_MIN_MS } from './commun.js';
import { fmtHeure } from './formats.js';
import { chambres, detail, etat } from './etat.js';
import { prevoirSon } from './son.js';
import { dessinerParametreCarte, majEtatCarte, texteValeur } from './cartes.js';
import { majAppelMedecin, majBadge, majBandeau, majIndicateurs } from './bandeau.js';
import { majJournal } from './journal.js';
import { dessinerDetail, majDetailAlertes, majValeursDetail } from './detail.js';

/*
 * Les événements SSE ne font que mettre à jour l'état (points, dernière valeur, carte « sale »).
 * Une seule boucle requestAnimationFrame, plafonnée à 30 images/s et en pause quand l'onglet est
 * caché, applique les changements au DOM et redessine uniquement les cartes visibles à l'écran.
 * Le coût de la page dépend donc du nombre de cartes affichées, pas du débit de mesures :
 * 1 000 patients à 4 Hz (4 000 événements/s) ne déclenchent pas 4 000 redessins par seconde.
 */
export const cartesSales = new Set();
const cartesALecran = new Set();
export const observateur = 'IntersectionObserver' in window ? new IntersectionObserver((entrees) => {
  for (const e of entrees) {
    const c = chambres.get(e.target.dataset.chambre);
    if (!c) continue;
    if (e.isIntersecting) cartesALecran.add(c); else cartesALecran.delete(c);
  }
}, { rootMargin: '100px' }) : null;
let derniereImage = 0, derniereMajGlobale = 0;
export const statsRendu = { images: 0, msDessin: 0, mesures: 0 };   // lu par le parcours de test (window.medmonRendu)

export function boucleRendu(ts) {
  requestAnimationFrame(boucleRendu);
  if (document.hidden || ts - derniereImage < IMAGE_MIN_MS - 2) return;
  derniereImage = ts;
  const t0 = performance.now();
  // Bandeau, indicateurs et journal : au plus 4 fois par seconde (à 1000 patients les alertes
  // changent sans arrêt, reconstruire la liste à chaque image coûtait une mise en page à chaque fois).
  if (alertesSales && ts - derniereMajGlobale >= 250) { derniereMajGlobale = ts; appliquerAlertesGlobales(); }
  // Seules les cartes visibles reçoivent leurs nouveaux chiffres ; les autres attendent d'apparaître.
  for (const c of cartesSales) {
    if (observateur && !cartesALecran.has(c) && detail.chambre !== c.chambre) continue;
    appliquerCarte(c);
    cartesSales.delete(c);
  }
  if (etat.vue === 'ensemble') {
    const maintenant = Date.now();
    for (const c of (observateur ? cartesALecran : chambres.values())) {
      if (c.el.hidden) continue;
      for (const p of c.parametres.values()) dessinerParametreCarte(c, p, maintenant);
    }
  }
  // Détail : rendu continu sur les fenêtres courtes ; au-delà de 10 min un pixel vaut plusieurs
  // secondes, le redessin à chaque mesure (planifierRedessin) suffit.
  if (detail.chambre && detail.minutes <= 10) dessinerDetail(false);
  statsRendu.images++;
  statsRendu.msDessin += performance.now() - t0;
}

/** Applique au DOM l'état d'une carte modifiée par des mesures depuis la dernière image. */
function appliquerCarte(c) {
  for (const p of c.parametres.values()) {
    if (p.points.length) p.valeurEl.textContent = texteValeur(c, p);
  }
  if (c.derniereHorodatage) c.el.querySelector('.derniere').textContent = fmtHeure.format(c.derniereHorodatage);
  majEtatCarte(c);
  if (detail.chambre === c.chambre) majValeursDetail();
}

const aRedessiner = new Set();
let redessinPrevu = false;

export function planifierRedessin(cle) {
  aRedessiner.add(cle);
  if (!redessinPrevu) {
    redessinPrevu = true;
    requestAnimationFrame(() => {
      redessinPrevu = false;
      for (const k of aRedessiner) {
        if (k === 'detail') dessinerDetail(true);
        else { const c = chambres.get(k); if (c) for (const p of c.parametres.values()) dessinerParametreCarte(c, p); }
      }
      aRedessiner.clear();
    });
  }
}

/** Les vues globales (bandeau, indicateurs, journal) sont reconstruites par la boucle de rendu, au plus 4 fois/s. */
let alertesSales = false;

export function majAlertesGlobales() {
  alertesSales = true;
  // Le son ne passe pas par la boucle de rendu : elle s'arrête quand l'onglet est caché, l'alarme non.
  prevoirSon();
}

function appliquerAlertesGlobales() {
  alertesSales = false;
  majBandeau();
  majAppelMedecin();
  majIndicateurs();
  majBadge();
  if (etat.vue === 'journal') majJournal();
  if (detail.chambre) majDetailAlertes();
}
