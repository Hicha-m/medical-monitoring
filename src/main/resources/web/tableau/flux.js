/*
 * Flux temps réel /events (SSE) : connexion, reconnexion, aiguillage de chaque événement, photo complète de l'état.
 */
import { $ } from './commun.js';
import { lireJson } from './reseau.js';
import {
  chargerAcquittements, chargerAlertes, chargerEscalades, recevoirAcquittement, recevoirAlerte, recevoirEscalade,
} from './alertes.js';
import { chargerDernieres, chargerRecentes, recevoirMesure } from './mesures.js';
import { chargerService, recevoirService } from './seuils.js';
import { chargerSejours, recevoirSejour, recevoirSortie } from './sejours.js';

const RECONNEXION_MAX_MS = 30000;

/**
 * Photo complète de l'état : tout part en même temps (P-02). Avant, les requêtes s'enchaînaient
 * (seuils → flux temps réel → séjours → dernières valeurs → historiques) : 4 à 5 allers-retours avant
 * d'identifier les patients. Les séjours passent avant les courbes pour que chaque carte naisse identifiée.
 */
function chargerPhoto() {
  const sejoursCharges = chargerSejours();
  return Promise.all([
    chargerService(), chargerAlertes(), chargerAcquittements(), chargerEscalades(), MedmonMoniteurs.chargerRefus(),
    sejoursCharges.then(() => Promise.all([chargerDernieres(), chargerRecentes()])),
  ]);
}

/** Flux temps réel et photo de l'état en parallèle, sans s'attendre. @return la promesse de la photo */
export function demarrerFlux() {
  photoInitiale = chargerPhoto();
  connecter();
  return photoInitiale;
}

let photoInitiale = null;
let premiereOuverture = true;
let source = null;
let delai = 1000;
let minuterie = null;

function etatConnexion(classe, texte) {
  const el = $('connexion');
  el.className = `connexion ${classe}`;
  el.querySelector('.texte').textContent = texte;
}

/** Ouvre le flux, ou le rouvre avec la session en cours. */
export function connecter() {
  clearTimeout(minuterie);
  if (source) source.close();
  etatConnexion('attente', 'Connexion…');
  source = new EventSource('/events');
  source.addEventListener('open', () => {
    delai = 1000;
    etatConnexion('ok', 'Temps réel');
    // Le premier chargement est déjà parti avec la page (demarrerFlux) ; après une coupure, on resynchronise.
    if (premiereOuverture) {
      premiereOuverture = false;
      // Une alerte levée entre la photo et l'ouverture du flux ne serait dans aucun des deux : on relit
      // l'état des alertes une fois le flux ouvert, après la photo (chargerAlertes ne se chevauche pas).
      photoInitiale.finally(() => { chargerSejours(); chargerAlertes(); chargerAcquittements(); chargerEscalades(); });
      return;
    }
    chargerPhoto();
  });
  source.addEventListener('mesure', (e) => lire(e, recevoirMesure));
  // Mesures regroupées par le serveur (une cinquantaine de ms) : un seul événement pour toutes.
  source.addEventListener('mesures', (e) => lire(e, (liste) => { for (const m of liste) recevoirMesure(m); }));
  source.addEventListener('alerte', (e) => lire(e, (a) => recevoirAlerte(a, true)));
  source.addEventListener('acquittement', (e) => lire(e, recevoirAcquittement));
  source.addEventListener('escalade', (e) => lire(e, recevoirEscalade));
  source.addEventListener('sejour', (e) => lire(e, recevoirSejour));
  // Seuils du service changés : un seul événement, puis chaque écran relit les seuils de ses patients.
  source.addEventListener('seuils', (e) => lire(e, (s) => { recevoirService(s); chargerSejours(); }));
  source.addEventListener('sortie', (e) => lire(e, recevoirSortie));
  source.addEventListener('lits', (e) => lire(e, MedmonMoniteurs.recevoirRefus));
  source.addEventListener('error', () => {
    if (source.readyState === EventSource.CLOSED) {
      etatConnexion('perdue', 'Connexion perdue');
      // Le poste a redémarré ou la session est fermée : l'écran resterait figé, sans alarme. lireJson renvoie à la connexion.
      lireJson('/api/session');
      minuterie = setTimeout(connecter, delai);
      delai = Math.min(delai * 2, RECONNEXION_MAX_MS);
    } else {
      etatConnexion('attente', 'Reconnexion…');
    }
  });
}

function lire(evenement, traiter) {
  try { traiter(JSON.parse(evenement.data)); } catch (e) { console.error('événement illisible', e, evenement.data); }
}
