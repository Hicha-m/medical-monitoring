/*
 * Séjours : admissions, transferts et sorties envoyés par le système d'information de l'hôpital (SIH).
 */
import { $, annoncer } from './commun.js';
import { lireJson } from './reseau.js';
import { chambres, detail, sejours } from './etat.js';
import { lieu, noterService } from './services.js';
import { cartesSales, majAlertesGlobales, planifierRedessin } from './rendu.js';
import { carte, majIdentite, majPlage, parametre, retirerCarte } from './cartes.js';
import { fermerDetail, majDossier, majPlagesDetail, ouvrirDetail } from './detail.js';
import { majExceptions, majSeuils } from './seuils.js';

export async function chargerSejours() {
  const liste = await lireJson('/api/sejours');
  if (!liste) return;
  sejours.clear();
  for (const s of liste) recevoirSejour(s);
  majExceptions();
}

/** Admission (ou mise à jour) : la carte du lit prend l'identité et les seuils du patient. */
export function recevoirSejour(s) {
  sejours.set(s.patientId, s);
  noterService(s.chambre, s.unite);
  for (const c of [...chambres.values()]) if (c.patientId === s.patientId && c.chambre !== s.chambre) deplacerCarte(c, s);
  for (const c of chambres.values()) {
    if (c.patientId === s.patientId || (c.chambre === s.chambre && !sejours.has(c.patientId))) {
      if (c.chambre === s.chambre) carte(c.chambre, s.patientId, s.appareilId);
      majIdentite(c);
      for (const p of c.parametres.values()) majPlage(p);
      planifierRedessin(c.chambre);
    }
  }
  if (detail.chambre === s.chambre) { majDossier(); majPlagesDetail(); majSeuils(); planifierRedessin('detail'); }
}

/** Transfert : la carte quitte l'ancienne chambre, ses courbes suivent le patient dans la nouvelle. */
function deplacerCarte(c, s) {
  const ouverte = detail.chambre === c.chambre;
  if (ouverte) fermerDetail();
  retirerCarte(c);
  const n = carte(s.chambre, s.patientId, s.appareilId);
  for (const p of c.parametres.values()) {
    if (p.points.length) parametre(n, p.type, p.libelle, p.unite).points = p.points;
  }
  n.derniere = c.derniere;
  n.derniereHorodatage = c.derniereHorodatage;
  n.historiqueCharge = c.historiqueCharge;
  annoncer('annonce-info', `Transfert : ${lieu(c.chambre)} vers ${lieu(s.chambre)}.`);
  cartesSales.add(n);
  if (ouverte) ouvrirDetail(s.chambre);
}

/** Sortie : la carte disparaît (le lit est vide), ses alertes ont été closes par le serveur. */
export function recevoirSortie(o) {
  sejours.delete(o.patientId);
  const c = chambres.get(o.chambre);
  if (c && c.patientId === o.patientId) {
    if (detail.chambre === c.chambre) fermerDetail();
    retirerCarte(c);
    $('vide').hidden = chambres.size > 0;
    annoncer('annonce-info', `Chambre ${o.chambre} : sortie du patient (${o.motifLibelle}).`);
    majAlertesGlobales();
  }
}
