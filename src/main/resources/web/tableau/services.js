/*
 * Services surveillés (réanimation, USC) et choix du service affiché (ADR 0037).
 */
import { $ } from './commun.js';
import { comparerChambres } from './formats.js';
import { chambres, etat } from './etat.js';
import { majAlertesGlobales } from './rendu.js';
import { appliquerFiltre, changerFiltre, majIdentite } from './cartes.js';
import { majSeuilsService } from './seuils.js';
import { chercherSortis } from './sortis.js';

/** Services connus de l'écran, dans l'ordre d'affichage ; un code inconnu s'affiche tel quel, après les autres. */
const SERVICES = { REA: { nom: 'Réanimation', court: 'Réa' }, USC: { nom: 'USC', court: 'USC' } };
const CLE_SERVICE = 'medmon.service';
/** chambre -> code du service : reste connu quand le patient est sorti, pour le journal des alertes. */
export const serviceDeChambre = new Map();
/** Service affiché, gardé par ce navigateur ; null : tous. */
let serviceChoisi = localStorage.getItem(CLE_SERVICE);
export const nomService = (code) => SERVICES[code]?.nom || code || '';
export const serviceCourt = (code) => SERVICES[code]?.court || code || '';
/** Codes des services vus, triés. Gardés en liste : chaque carte demande s'il y en a plusieurs. */
let services = [];
const rangService = (code) => { const i = Object.keys(SERVICES).indexOf(code); return i < 0 ? 99 : i; };
export const plusieursServices = () => services.length > 1;
/** Une chambre dont le service est inconnu (patient non identifié) s'affiche toujours : on ne cache pas un doute. */
export const dansService = (code) => !serviceChoisi || !plusieursServices() || !code || code === serviceChoisi;
export const chambreAffichee = (chambre) => dansService(serviceDeChambre.get(chambre));

/** « Réa ch. 115 », ou « Ch. 115 » si le poste ne surveille qu'un service. */
export function lieu(chambre) {
  const s = plusieursServices() && serviceDeChambre.get(chambre);
  return s ? `${serviceCourt(s)} ch. ${chambre}` : `Ch. ${chambre}`;
}

/** Retient le service d'une chambre ; reconstruit les boutons si un service apparaît. */
export function noterService(chambre, code) {
  if (!chambre || !code || serviceDeChambre.get(chambre) === code) return;
  serviceDeChambre.set(chambre, code);
  if (!services.includes(code)) {
    services = [...services, code].sort((a, b) => rangService(a) - rangService(b) || comparerChambres(a, b));
    construireServices();
  }
  const c = chambres.get(chambre);
  if (c) { majIdentite(c); appliquerFiltre(c); }
}

function construireServices() {
  const connus = services;
  const zone = $('filtres-service');
  zone.hidden = connus.length < 2 || etat.vue === 'seuils-service';
  const tous = connus.length === 2 ? 'Les deux services' : 'Tous les services';
  zone.replaceChildren(...[[null, tous, connus.length === 2 ? 'Les deux' : 'Tous'], ...connus.map((s) => [s, nomService(s), serviceCourt(s)])].map(([code, nom, court]) => {
    const b = document.createElement('button');
    b.type = 'button';
    b.dataset.service = code || '';
    b.title = nom;
    for (const [classe, texte] of [['large', nom], ['etroit', court]]) b.append(Object.assign(document.createElement('span'), { className: classe, textContent: texte }));
    b.addEventListener('click', () => changerService(code));
    return b;
  }));
  marquerService();
  for (const c of chambres.values()) { majIdentite(c); appliquerFiltre(c); }
  majSeuilsService();
}

function marquerService() {
  for (const b of $('filtres-service').children) b.setAttribute('aria-pressed', String((b.dataset.service || null) === serviceChoisi));
}

/**
 * Le choix porte sur les patients, le journal, les sortis et les moniteurs. Les alertes en cours (barre, bandeau, badge,
 * son) restent celles de tous les services : un filtre oublié ne doit pas cacher une alarme.
 */
function changerService(code) {
  serviceChoisi = code;
  if (code) localStorage.setItem(CLE_SERVICE, code); else localStorage.removeItem(CLE_SERVICE);
  marquerService();
  changerFiltre(etat.filtre);
  majAlertesGlobales();
  chercherSortis();
  MedmonMoniteurs.afficher();
}
